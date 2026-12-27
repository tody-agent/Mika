// Hatch Noise WebSocket multiplexer, /chat/subscribe fan-out, and /fs RPCs adapted from lichao199208/muse2api (MIT License, Copyright (c) 2026 MUSE2API Authors).
package com.wangzan101.mika.core.model.muse

import com.google.protobuf.ByteString
import com.wangzan101.mika.core.model.HttpSupport
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.muse.proto.ApplicationRequest
import com.wangzan101.mika.core.model.muse.proto.Header
import com.wangzan101.mika.core.model.muse.proto.ServiceFrame
import com.wangzan101.mika.core.model.muse.proto.ServiceRequest
import com.wangzan101.mika.core.model.muse.proto.ServiceResponse
import com.wangzan101.mika.core.model.muse.proto.ServiceType
import com.wangzan101.mika.core.model.takeWhole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class MuseInlineMedia(
    val bytes: ByteArray,
    val mime: String,
    val filename: String,
)

data class MuseGeneratedMedia(
    val bytes: ByteArray,
    val mime: String,
    val remotePath: String,
    val width: Int = 0,
    val height: Int = 0,
)

/** Optional Android WebView fallback used only when Meta assigns a Confidential VM (cvm) to an account. */
interface MuseFallbackTransport {
    suspend fun streamChat(
        account: MuseAccountEntry,
        prompt: String,
        attachments: List<MuseInlineMedia>,
        timeoutMs: Long,
        onDelta: (String) -> Unit,
    ): String

    suspend fun generateMedia(
        account: MuseAccountEntry,
        prompt: String,
        expectKind: String,
        references: List<MuseInlineMedia>,
        timeoutMs: Long,
        onProgress: suspend (Int) -> Unit,
    ): MuseGeneratedMedia
}

internal data class HatchResponse(
    val status: Int,
    val body: ByteArray,
    val resetCode: Int? = null,
    val resetReason: String = "",
) {
    fun text(): String = body.toString(Charsets.UTF_8)
}

internal data class MediaCandidate(
    val path: String,
    val mime: String,
    val width: Int,
    val height: Int,
) {
    val kind: String
        get() {
            val m = mime.lowercase()
            if (m.startsWith("video/")) return "video"
            if (m.startsWith("image/")) return "image"
            val ext = path.substringAfterLast('.', "").lowercase()
            return if (ext in setOf("mp4", "webm", "mov")) "video" else "image"
        }
}

internal class MuseHatchSession(
    private val http: OkHttpClient,
    private val wsBaseUrl: String,
    private val origin: String,
    private val bootstrap: MuseBootstrapResult.StandardVm,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sendMutex = Mutex()
    private val mediaMutex = Mutex()
    private val nextStreamId = AtomicLong(1L)
    private val streams = ConcurrentHashMap<Long, StreamState>()
    private val listeners = ConcurrentHashMap<String, Channel<JsonObject>>()
    private val assembler = NoiseFrameAssembler()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var sendCipher: NoiseCipherState? = null
    @Volatile private var recvCipher: NoiseCipherState? = null
    @Volatile private var heartbeatJob: Job? = null
    @Volatile private var closed = false

    private var subscribeAckDeferred: CompletableDeferred<JsonObject>? = null
    private val subscribeLineBuffer = StringBuilder()

    val isOpen: Boolean get() = !closed && ws != null && sendCipher != null && recvCipher != null

    private class StreamState(
        val onChunk: ((ByteArray) -> Unit)? = null,
    ) {
        val status = CompletableDeferred<Int>()
        val done = CompletableDeferred<HatchResponse>()
        val body = ByteArrayOutputStream()
        @Volatile var statusCode: Int = 0
    }

    suspend fun connect(timeoutMs: Long = 30_000L) {
        val httpBase = wsBaseUrl
            .replaceFirst(Regex("^wss://", RegexOption.IGNORE_CASE), "https://")
            .replaceFirst(Regex("^ws://", RegexOption.IGNORE_CASE), "http://")
        val url = (httpBase.toHttpUrlOrNull() ?: throw MuseProtocolException("Invalid Hatch WebSocket URL"))
            .newBuilder()
            .addQueryParameter("vm_id", bootstrap.vmId)
            .addQueryParameter("auth_token", bootstrap.authToken)
            .addQueryParameter("app_id", "hatch-web")
            .addQueryParameter("request_id", UUID.randomUUID().toString())
            .apply {
                bootstrap.notaryToken?.takeIf { it.isNotBlank() }?.let { addQueryParameter("notary_token", it) }
            }
            .build()
        val req = Request.Builder()
            .url(url)
            .header("Origin", origin)
            .header("User-Agent", MuseSessionHttp.MUSE_USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cache-Control", "no-cache")
            .header("Pragma", "no-cache")
            .build()

        val opened = CompletableDeferred<Unit>()
        val msg2Deferred = CompletableDeferred<ByteArray>()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                ws = webSocket
                opened.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                val arr = bytes.toByteArray()
                if (!msg2Deferred.isCompleted) {
                    msg2Deferred.complete(arr)
                } else {
                    handleEncryptedFrame(arr)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!msg2Deferred.isCompleted) {
                    msg2Deferred.completeExceptionally(MuseProtocolException("Unexpected text frame during Noise handshake"))
                } else {
                    failAll(MuseProtocolException("Unexpected text frame on Noise transport"))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val err = if (response?.code == 401) {
                    MuseAuthException("Hatch WebSocket unauthorized (HTTP 401)")
                } else if (t is IOException) {
                    HttpSupport.networkError(http, req, t)
                } else {
                    MuseProtocolException("Hatch WebSocket failure: ${t.message.orEmpty()}", t)
                }
                opened.completeExceptionally(err)
                msg2Deferred.completeExceptionally(err)
                failAll(err)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed = true
                val err = MuseProtocolException("Hatch WebSocket closed ($code)")
                opened.completeExceptionally(err)
                msg2Deferred.completeExceptionally(err)
                failAll(err)
            }
        }

        val socket = http.newWebSocket(req, listener)
        ws = socket
        try {
            withTimeoutOrNull(timeoutMs) { opened.await() }
                ?: throw MuseProtocolException("Timed out opening Hatch WebSocket")

            val noise = NoiseXXHandshake()
            val msg1 = noise.writeMsg1()
            if (!socket.send(msg1.toByteString())) {
                throw MuseProtocolException("Failed to send Noise msg1")
            }
            val msg2 = withTimeoutOrNull(timeoutMs) { msg2Deferred.await() }
                ?: throw MuseProtocolException("Timed out waiting for Noise msg2")
            noise.readMsg2(msg2)
            val msg3 = noise.writeMsg3()
            if (!socket.send(msg3.toByteString())) {
                throw MuseProtocolException("Failed to send Noise msg3")
            }
            val (sendC, recvC) = noise.splitInitiator()
            sendCipher = sendC
            recvCipher = recvC
        } catch (e: CancellationException) {
            close()
            throw e
        } catch (e: Throwable) {
            close()
            throw e
        }

        subscribe(timeoutMs)
        heartbeatJob = scope.launch {
            while (!closed) {
                delay(30_000L)
                runCatching { request("POST", "/api/ping", """{"presence":"active"}""", 15_000L) }
            }
        }
    }

    private fun handleEncryptedFrame(ciphertext: ByteArray) {
        try {
            val cipher = recvCipher ?: return
            val raw = assembler.pushEncrypted(ciphertext, cipher) ?: return
            val serviceResponse = ServiceResponse.parseFrom(raw)
            val frame = ServiceFrame.parseFrom(serviceResponse.payload)
            val state = streams[frame.streamId] ?: return
            when (frame.kindCase) {
                ServiceFrame.KindCase.RESPONSE -> {
                    val resp = frame.response
                    state.statusCode = resp.status
                    state.status.complete(resp.status)
                    val bytes = resp.body.toByteArray()
                    if (bytes.isNotEmpty()) {
                        state.body.write(bytes)
                        state.onChunk?.invoke(bytes)
                    }
                    if (resp.endBody) {
                        streams.remove(frame.streamId)
                        state.done.complete(HatchResponse(state.statusCode, state.body.toByteArray()))
                    }
                }
                ServiceFrame.KindCase.BODY_CHUNK -> {
                    val chunk = frame.bodyChunk
                    val bytes = chunk.data.toByteArray()
                    if (bytes.isNotEmpty()) {
                        state.body.write(bytes)
                        state.onChunk?.invoke(bytes)
                    }
                    if (chunk.endBody) {
                        streams.remove(frame.streamId)
                        state.done.complete(HatchResponse(state.statusCode, state.body.toByteArray()))
                    }
                }
                ServiceFrame.KindCase.RESET -> {
                    streams.remove(frame.streamId)
                    val reset = frame.reset
                    val resp = HatchResponse(state.statusCode, state.body.toByteArray(), reset.codeValue, reset.reason)
                    state.status.complete(state.statusCode)
                    state.done.complete(resp)
                }
                else -> Unit
            }
        } catch (e: Exception) {
            failAll(MuseProtocolException("Noise receive failed: ${e.message.orEmpty()}", e))
        }
    }

    private fun failAll(error: Throwable) {
        closed = true
        subscribeAckDeferred?.completeExceptionally(error)
        val errEvent = buildJsonObject {
            put("type", "pool_error")
            put("message", error.message.orEmpty())
        }
        listeners.values.forEach { ch -> ch.trySend(errEvent) }
        streams.values.forEach { st ->
            st.status.completeExceptionally(error)
            st.done.completeExceptionally(error)
        }
        streams.clear()
    }

    private suspend fun sendRequest(
        verb: String,
        path: String,
        bodyJson: String?,
        onChunk: ((ByteArray) -> Unit)? = null,
    ): Pair<Long, StreamState> = sendMutex.withLock {
        if (closed) throw MuseProtocolException("Hatch session is closed")
        val socket = ws ?: throw MuseProtocolException("Hatch WebSocket unavailable")
        val cipher = sendCipher ?: throw MuseProtocolException("Noise send cipher unavailable")
        val streamId = nextStreamId.getAndIncrement()
        val state = StreamState(onChunk)
        streams[streamId] = state

        val reqBuilder = ApplicationRequest.newBuilder()
            .setVerb(verb)
            .setPath(path)
            .addHeaders(Header.newBuilder().setKey("x-request-id").setValue(UUID.randomUUID().toString()))
            .addHeaders(Header.newBuilder().setKey("x-app-id").setValue("hatch-web"))
            .addHeaders(Header.newBuilder().setKey("Accept-Language").setValue("en-US"))
            .addHeaders(Header.newBuilder().setKey("Accept-Encoding").setValue("identity"))
            .setEndBody(true)
        if (bodyJson != null) {
            reqBuilder.addHeaders(Header.newBuilder().setKey("Content-Type").setValue("application/json"))
            reqBuilder.setBody(ByteString.copyFromUtf8(bodyJson))
        }
        val frame = ServiceFrame.newBuilder()
            .setStreamId(streamId)
            .setRequest(reqBuilder.build())
            .build()
        val serviceReq = ServiceRequest.newBuilder()
            .setService(ServiceType.SERVICE_DAEMON)
            .setPayload(frame.toByteString())
            .build()
        for (encrypted in packNoiseFrames(serviceReq.toByteArray(), cipher)) {
            if (!socket.send(encrypted.toByteString())) {
                streams.remove(streamId)
                throw MuseProtocolException("Failed to send Noise frame for $path")
            }
        }
        streamId to state
    }

    internal suspend fun request(verb: String, path: String, bodyJson: String? = null, timeoutMs: Long = 45_000L): HatchResponse {
        val (streamId, state) = sendRequest(verb, path, bodyJson)
        val resp = withTimeoutOrNull(timeoutMs) { state.done.await() }
            ?: run {
                streams.remove(streamId)
                throw MuseProtocolException("Hatch request timeout for $path")
            }
        if (resp.resetCode != null) {
            throw MuseProtocolException("Hatch stream reset for $path (${resp.resetCode}: ${resp.resetReason})")
        }
        return resp
    }

    private suspend fun subscribe(timeoutMs: Long) {
        val ack = CompletableDeferred<JsonObject>()
        subscribeAckDeferred = ack
        val body = """{"after_stream_seq":0,"after_chat_event_seq":0,"capabilities":[]}"""
        val (streamId, state) = sendRequest("POST", "/chat/subscribe", body) { chunk ->
            onSubscribeChunk(chunk)
        }
        val status = withTimeoutOrNull(timeoutMs) { state.status.await() }
            ?: run {
                streams.remove(streamId)
                throw MuseProtocolException("Timed out waiting for chat.subscribe headers")
            }
        if (status != 200) {
            streams.remove(streamId)
            if (status == 401) throw MuseAuthException("chat.subscribe unauthorized (HTTP 401)")
            throw MuseProtocolException("chat.subscribe HTTP $status")
        }
        val ackObj = withTimeoutOrNull(timeoutMs) { ack.await() }
            ?: throw MuseProtocolException("Timed out waiting for chat.subscribe ack")
        val ackStatus = (ackObj["status"] as? JsonPrimitive)?.contentOrNull
        if (ackStatus != "ok") {
            throw MuseProtocolException("chat.subscribe rejected: $ackStatus")
        }
    }

    private fun onSubscribeChunk(chunk: ByteArray) {
        val lines = synchronized(subscribeLineBuffer) {
            subscribeLineBuffer.append(chunk.toString(Charsets.UTF_8))
            val completed = ArrayList<String>()
            while (true) {
                val nl = subscribeLineBuffer.indexOf('\n')
                if (nl < 0) break
                val line = subscribeLineBuffer.substring(0, nl).trim()
                subscribeLineBuffer.delete(0, nl + 1)
                if (line.isNotEmpty()) completed.add(line)
            }
            completed
        }
        for (line in lines) {
            val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
            val pendingAck = subscribeAckDeferred
            if (pendingAck != null && !pendingAck.isCompleted) {
                pendingAck.complete(obj)
                continue
            }
            for (ch in listeners.values) {
                ch.trySend(obj)
            }
        }
    }

    suspend fun uploadFileRef(media: MuseInlineMedia): JsonObject {
        val safeName = media.filename.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('.', '_').ifEmpty { "attachment.bin" }
        val dot = safeName.lastIndexOf('.')
        val stem = if (dot > 0) safeName.substring(0, dot) else safeName
        val ext = if (dot >= 0) safeName.substring(dot).lowercase() else defaultExtFor(media.mime)
        val finalPath = "workspace/user/files/${stem}_0_${UUID.randomUUID().toString().replace("-", "").takeWhole(8)}$ext"
        val stagingPath = "workspace/user/files/.upload-${UUID.randomUUID()}.part"
        try {
            val chunkSize = 512 * 1024
            if (media.bytes.isEmpty()) {
                val body = buildJsonObject {
                    put("path", stagingPath)
                    put("data_base64", "")
                    put("overwrite", true)
                    put("append", false)
                    put("create_parent", true)
                }.toString()
                val resp = request("POST", "/fs/write", body, 90_000L)
                if (resp.status != 200) throw MuseProtocolException("fs.write HTTP ${resp.status}")
            } else {
                var offset = 0
                var index = 0
                while (offset < media.bytes.size) {
                    val end = minOf(media.bytes.size, offset + chunkSize)
                    val encoded = Base64.getEncoder().encodeToString(media.bytes.copyOfRange(offset, end))
                    val body = buildJsonObject {
                        put("path", stagingPath)
                        put("data_base64", encoded)
                        put("overwrite", index == 0)
                        put("append", index != 0)
                        put("create_parent", index == 0)
                    }.toString()
                    val resp = request("POST", "/fs/write", body, 90_000L)
                    if (resp.status != 200) throw MuseProtocolException("fs.write HTTP ${resp.status}")
                    offset = end
                    index++
                }
            }
            val statResp = request("POST", "/fs/stat", buildJsonObject { put("path", stagingPath) }.toString(), 40_000L)
            val statRoot = runCatching { json.parseToJsonElement(statResp.text()).jsonObject }.getOrNull()
            val stat = runCatching { statRoot?.get("result")?.jsonObject }.getOrNull() ?: statRoot
            val kind = stat?.str("kind")
            val size = stat?.int("size")
            if (statResp.status != 200 || kind != "file" || size != media.bytes.size) {
                throw MuseProtocolException("Uploaded file failed verification ($kind, $size vs ${media.bytes.size})")
            }
            val renameResp = request(
                "POST",
                "/fs/rename",
                buildJsonObject {
                    put("source", stagingPath)
                    put("destination", finalPath)
                    put("create_parent", true)
                    put("overwrite", true)
                }.toString(),
                60_000L,
            )
            if (renameResp.status != 200) throw MuseProtocolException("fs.rename HTTP ${renameResp.status}")
            return buildJsonObject {
                put("type", "file_ref")
                put("mime_type", media.mime)
                put("path", finalPath)
                put("filename", media.filename)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatching {
                request(
                    "POST",
                    "/fs/delete",
                    buildJsonObject { put("path", stagingPath); put("recursive", false) }.toString(),
                    20_000L,
                )
            }
            throw e
        }
    }

    suspend fun readSandboxFile(sandboxOrWorkspacePath: String, maxBytes: Int): ByteArray {
        val remotePath = sandboxOrWorkspacePath.removePrefix("sandbox://")
        if (remotePath.isBlank()) throw MuseProtocolException("Generated resource has no sandbox path")
        val output = ByteArrayOutputStream()
        var offset = 0
        while (true) {
            val body = buildJsonObject {
                put("path", remotePath)
                put("offset", offset)
                put("len", FS_READ_CHUNK_BYTES)
            }.toString()
            val resp = request("POST", "/fs/read", body, 60_000L)
            if (resp.status != 200) throw MuseProtocolException("fs.read HTTP ${resp.status}")
            val root = runCatching { json.parseToJsonElement(resp.text()).jsonObject }.getOrNull()
                ?: throw MuseProtocolException("Invalid fs.read JSON")
            val result = runCatching { root["result"]?.jsonObject }.getOrNull() ?: root
            val b64 = result.str("data_base64")
            val chunk = if (b64.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(b64)
            val expectedLen = result.int("len") ?: chunk.size
            if (chunk.size != expectedLen) throw MuseProtocolException("fs.read length mismatch")
            if (output.size() + chunk.size > maxBytes) {
                throw MuseProtocolException("Generated media exceeds max size ($maxBytes bytes)")
            }
            output.write(chunk)
            val eof = (result["eof"] as? JsonPrimitive)?.booleanOrNull ?: false
            if (eof) break
            if (chunk.isEmpty()) throw MuseProtocolException("fs.read returned empty non-EOF chunk")
            offset += chunk.size
        }
        return output.toByteArray()
    }

    suspend fun streamChat(
        prompt: String,
        attachments: List<MuseInlineMedia>,
        timeoutMs: Long,
        onDelta: (String) -> Unit,
    ): String {
        val nodeId = UUID.randomUUID().toString()
        val channel = Channel<JsonObject>(Channel.UNLIMITED)
        listeners[nodeId] = channel
        try {
            val items = buildItems(prompt, attachments)
            val body = buildJsonObject {
                put("items", items)
                put("node_id", nodeId)
                put("capabilities", buildJsonObject {})
            }.toString()
            val sent = request("POST", "/chat/stream", body, 60_000L)
            if (sent.status != 200) {
                if (sent.status == 401) throw MuseAuthException("chat.stream unauthorized (HTTP 401)")
                checkQuotaError(sent.text(), isVideo = false)
                throw MuseProtocolException("chat.stream HTTP ${sent.status}")
            }

            val deadline = System.currentTimeMillis() + timeoutMs
            val seenSeq = HashSet<Long>()
            val textParts = StringBuilder()
            while (true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) throw MuseProtocolException("Muse chat timed out")
                val event = withTimeoutOrNull(minOf(remaining, 1_000L)) { channel.receive() } ?: continue
                if (event.str("type") == "pool_error") {
                    throw MuseProtocolException(event.str("message").ifBlank { "Noise connection closed" })
                }
                val seq = (event["seq"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                if (seq != null && !seenSeq.add(seq)) continue
                val name = event.str("event").ifBlank { event.str("type") }
                if (name == "res") continue
                val payload = runCatching { event["payload"]?.jsonObject }.getOrNull() ?: continue
                if (payloadDeviceId(payload) != nodeId) continue

                when (name) {
                    "delta.text_append" -> {
                        val delta = payload.str("text")
                        if (delta.isNotEmpty()) {
                            textParts.append(delta)
                            onDelta(delta)
                        }
                    }
                    "delta.message_removed" -> {
                        throw MuseProtocolException("Muse removed the reply before completion")
                    }
                    "delta.message_done" -> {
                        val status = payload.str("status")
                        if (status.isNotEmpty() && status != "completed") {
                            checkQuotaError(payload.toString(), isVideo = false)
                            throw MuseProtocolException("Muse generation failed: $status")
                        }
                        if (textParts.isEmpty()) {
                            val fallbackText = extractTranscriptText(payload)
                            if (fallbackText.isNotEmpty()) {
                                textParts.append(fallbackText)
                                onDelta(fallbackText)
                            }
                        }
                        val full = textParts.toString()
                        checkQuotaError(full, isVideo = false)
                        return full
                    }
                }
            }
        } finally {
            listeners.remove(nodeId)
            channel.close()
        }
    }

    suspend fun generateMedia(
        prompt: String,
        expectKind: String,
        references: List<MuseInlineMedia>,
        timeoutMs: Long,
        onProgress: suspend (Int) -> Unit,
    ): MuseGeneratedMedia = mediaMutex.withLock {
        val nodeId = UUID.randomUUID().toString()
        val channel = Channel<JsonObject>(Channel.UNLIMITED)
        listeners[nodeId] = channel
        val maxBytes = if (expectKind == "video") MAX_VIDEO_BYTES else MAX_IMAGE_BYTES_MUSE
        try {
            val items = buildItems(prompt, references)
            val body = buildJsonObject {
                put("items", items)
                put("node_id", nodeId)
                put("capabilities", buildJsonObject {})
            }.toString()
            val sent = request("POST", "/chat/stream", body, 60_000L)
            if (sent.status != 200) {
                if (sent.status == 401) throw MuseAuthException("chat.stream unauthorized (HTTP 401)")
                checkQuotaError(sent.text(), isVideo = expectKind == "video")
                throw MuseProtocolException("chat.stream HTTP ${sent.status}")
            }
            onProgress(15)

            val deadline = System.currentTimeMillis() + timeoutMs
            val seenSeq = HashSet<Long>()
            val candidates = ArrayList<MediaCandidate>()
            val textBuf = StringBuilder()
            var presentationReady = false
            var doneAtMs: Long? = null

            while (true) {
                val now = System.currentTimeMillis()
                val remaining = deadline - now
                if (remaining <= 0L) throw MuseProtocolException("Muse $expectKind generation timed out")
                val event = withTimeoutOrNull(minOf(remaining, 1_000L)) { channel.receive() }
                if (event != null) {
                    if (event.str("type") == "pool_error") {
                        throw MuseProtocolException(event.str("message").ifBlank { "Noise connection closed" })
                    }
                    val seq = (event["seq"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
                    if (seq != null && !seenSeq.add(seq)) continue
                    val name = event.str("event").ifBlank { event.str("type") }
                    if (name == "res") continue
                    val payload = runCatching { event["payload"]?.jsonObject }.getOrNull() ?: continue
                    val ours = payloadDeviceId(payload) == nodeId
                    when (name) {
                        "delta.text_append" -> if (ours) textBuf.append(payload.str("text"))
                        "delta.presentation", "delta.tool_done", "delta.placeholder" -> {
                            val before = candidates.size
                            collectMediaCandidates(payload, candidates)
                            if (name == "delta.presentation" && candidates.size > before) {
                                presentationReady = true
                            }
                        }
                        "delta.message_done" -> {
                            collectMediaCandidates(payload, candidates)
                            val status = payload.str("status")
                            if (ours && status.isNotEmpty() && status != "completed") {
                                checkQuotaError(payload.toString(), isVideo = expectKind == "video")
                                throw MuseProtocolException("Muse $expectKind generation failed: $status")
                            }
                            if (ours || presentationReady || candidates.isNotEmpty()) {
                                doneAtMs = System.currentTimeMillis()
                                onProgress(85)
                            }
                        }
                        "delta.message_removed" -> if (ours) {
                            throw MuseProtocolException("Muse removed $expectKind generation before completion")
                        }
                    }
                }

                val match = candidates.lastOrNull { it.kind == expectKind }
                if (match != null && (doneAtMs != null || presentationReady)) {
                    val data = readSandboxFile(match.path, maxBytes)
                    onProgress(100)
                    val mime = match.mime.ifBlank { if (expectKind == "video") "video/mp4" else "image/png" }
                    return@withLock MuseGeneratedMedia(data, mime, match.path, match.width, match.height)
                }
                if (doneAtMs != null && System.currentTimeMillis() - doneAtMs >= 12_000L) {
                    checkQuotaError(textBuf.toString(), isVideo = expectKind == "video")
                    throw MuseProtocolException("Muse completed without producing a $expectKind artifact")
                }
            }
            @Suppress("UNREACHABLE_CODE")
            throw MuseProtocolException("Muse $expectKind generation loop exited unexpectedly")
        } finally {
            listeners.remove(nodeId)
            channel.close()
        }
    }

    private suspend fun buildItems(prompt: String, attachments: List<MuseInlineMedia>): JsonArray = buildJsonArray {
        for (att in attachments) {
            val isImage = att.mime.lowercase().startsWith("image/")
            if (!isImage && att.bytes.size >= FILE_REF_THRESHOLD_BYTES) {
                add(uploadFileRef(att))
            } else {
                addJsonObject {
                    put("type", if (isImage) "image" else "file")
                    put("mime_type", att.mime)
                    put("data_base64", Base64.getEncoder().encodeToString(att.bytes))
                    put("filename", att.filename)
                }
            }
        }
        addJsonObject {
            put("type", "text")
            put("text", prompt)
        }
    }

    fun close() {
        closed = true
        heartbeatJob?.cancel()
        runCatching { ws?.close(1000, "closed") }
        ws = null
        scope.cancel()
        failAll(MuseProtocolException("Hatch session closed"))
    }

    private fun extractTranscriptText(payload: JsonObject): String {
        val transcript = runCatching { payload["transcript"]?.jsonObject }.getOrNull() ?: return ""
        val messages = runCatching { transcript["messages"]?.jsonArray }.getOrNull() ?: return ""
        val out = StringBuilder()
        for (msg in messages) {
            val parts = runCatching { msg.jsonObject["content"]?.jsonArray }.getOrNull() ?: continue
            for (part in parts) {
                val obj = runCatching { part.jsonObject }.getOrNull() ?: continue
                if (obj.str("type") == "text") out.append(obj.str("text"))
            }
        }
        return out.toString()
    }

    private fun payloadDeviceId(payload: JsonObject): String? =
        runCatching { payload["chat_context"]?.jsonObject?.str("device_id") }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun collectMediaCandidates(element: JsonElement, out: MutableList<MediaCandidate>) {
        when (element) {
            is JsonObject -> {
                val metaRaw = (element["metadata"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val metaObj = if (metaRaw != null && metaRaw.trimStart().startsWith("{")) {
                    runCatching { json.parseToJsonElement(metaRaw).jsonObject }.getOrNull()
                } else {
                    runCatching { element["metadata"]?.jsonObject }.getOrNull()
                }
                if (metaObj != null) collectMediaCandidates(metaObj, out)

                val rawPath = element.str("path")
                    .ifBlank { element.str("uri") }
                    .ifBlank { element.str("image_path") }
                    .ifBlank { element.str("video_path") }
                    .ifBlank { metaObj?.str("path").orEmpty() }
                    .ifBlank { metaObj?.str("uri").orEmpty() }
                val normalized = normalizeMediaPath(rawPath)
                if (normalized != null && out.none { it.path == normalized }) {
                    val mime = element.str("mime")
                        .ifBlank { element.str("mime_type") }
                        .ifBlank { metaObj?.str("mime_type").orEmpty() }
                    val w = element.int("width") ?: metaObj?.int("width") ?: 0
                    val h = element.int("height") ?: metaObj?.int("height") ?: 0
                    out += MediaCandidate(normalized, mime, w, h)
                }
                for ((k, v) in element) {
                    if (k != "request" && k != "data_base64") {
                        collectMediaCandidates(v, out)
                    }
                }
            }
            is JsonArray -> element.forEach { collectMediaCandidates(it, out) }
            else -> Unit
        }
    }

    private fun normalizeMediaPath(path: String): String? {
        if (path.isBlank()) return null
        val (uri, remote) = when {
            path.startsWith("sandbox://") -> path to path.removePrefix("sandbox://")
            path.startsWith("workspace/") -> "sandbox://$path" to path
            else -> return null
        }
        if (remote.startsWith("workspace/user/")) return null
        return uri
    }

    private fun checkQuotaError(text: String, isVideo: Boolean) {
        val low = text.lowercase()
        val videoLimit = "video_daily_budget" in low || "video daily budget" in low || "weekly video" in low
        val generalLimit = "out of credits" in low || "usage limit" in low || "limit reached" in low || "token limit" in low
        if (videoLimit || (isVideo && "daily_budget" in low)) {
            throw MuseQuotaException("Muse video budget exhausted", isVideoBudget = true)
        }
        if (generalLimit && text.length < 400) {
            throw MuseQuotaException("Muse usage quota reached", isVideoBudget = isVideo)
        }
    }

    private fun defaultExtFor(mime: String): String = when (mime.lowercase()) {
        "image/png" -> ".png"
        "image/jpeg", "image/jpg" -> ".jpg"
        "image/webp" -> ".webp"
        "image/gif" -> ".gif"
        "text/plain" -> ".txt"
        "application/pdf" -> ".pdf"
        "video/mp4" -> ".mp4"
        else -> ".bin"
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    companion object {
        private const val FS_READ_CHUNK_BYTES = 1_048_576
        private const val FILE_REF_THRESHOLD_BYTES = 10 * 1024 * 1024
        private const val MAX_IMAGE_BYTES_MUSE = 20 * 1024 * 1024
        private const val MAX_VIDEO_BYTES = 120 * 1024 * 1024
    }
}

/**
 * Warm per-account Hatch session pool with automatic cookie renewal callback and CVM WebView fallback.
 */
class MuseConnectionPool(
    private val http: OkHttpClient,
    private val sessionHttp: MuseSessionHttp = MuseSessionHttp(http),
    private val wsBaseUrl: String = MuseCatalog.HATCH_NOISE_WS_URL,
    private val origin: String = MuseCatalog.BASE_URL,
    private val fallbackTransport: MuseFallbackTransport? = null,
    private val onCookiesUpdated: (accountId: String, cookies: Map<String, String>, expires: Map<String, Long>, label: String?, vmType: String?) -> Unit = { _, _, _, _, _ -> },
) {
    private val connectMutexes = ConcurrentHashMap<String, Mutex>()
    private val sessions = ConcurrentHashMap<String, MuseHatchSession>()

    private fun mutexFor(accountId: String): Mutex = connectMutexes.getOrPut(accountId) { Mutex() }

    fun evict(accountId: String) {
        sessions.remove(accountId)?.close()
    }

    fun closeAll() {
        val all = sessions.values.toList()
        sessions.clear()
        all.forEach(MuseHatchSession::close)
    }

    suspend fun streamChat(
        account: MuseAccountEntry,
        prompt: String,
        attachments: List<MuseInlineMedia>,
        timeoutMs: Long,
        onDelta: (String) -> Unit,
    ): String = withSessionOrFallback(
        account = account,
        onFallback = { fb -> fb.streamChat(account, prompt, attachments, timeoutMs, onDelta) },
        onHatch = { s -> s.streamChat(prompt, attachments, timeoutMs, onDelta) },
    )

    suspend fun generateMedia(
        account: MuseAccountEntry,
        prompt: String,
        expectKind: String,
        references: List<MuseInlineMedia>,
        timeoutMs: Long,
        onProgress: suspend (Int) -> Unit,
    ): MuseGeneratedMedia = withSessionOrFallback(
        account = account,
        onFallback = { fb -> fb.generateMedia(account, prompt, expectKind, references, timeoutMs, onProgress) },
        onHatch = { s -> s.generateMedia(prompt, expectKind, references, timeoutMs, onProgress) },
    )

    private suspend fun <T> withSessionOrFallback(
        account: MuseAccountEntry,
        onFallback: suspend (MuseFallbackTransport) -> T,
        onHatch: suspend (MuseHatchSession) -> T,
    ): T {
        val warm = sessions[account.id]?.takeIf { it.isOpen }
        if (warm != null) {
            try {
                return onHatch(warm)
            } catch (e: CancellationException) {
                throw e
            } catch (e: MuseAuthException) {
                evict(account.id)
                throw e
            } catch (e: MuseQuotaException) {
                throw e
            } catch (_: MuseProtocolException) {
                evict(account.id)
                // Retry once with a fresh session below.
            }
        }

        val choice: Pair<MuseHatchSession?, MuseFallbackTransport?> = mutexFor(account.id).withLock {
            sessions[account.id]?.takeIf { it.isOpen }?.let { return@withLock it to null }
            val result = sessionHttp.bootstrap(
                account.cookies,
                account.cookieExpires,
                wakeVm = true,
                acquireToken = true,
                allowConfidentialLease = fallbackTransport != null,
                onCookiesRotated = { cookies, expires, label ->
                    onCookiesUpdated(account.id, cookies, expires, label, account.vmType)
                },
            )
            when (result) {
                is MuseBootstrapResult.ConfidentialVm -> {
                    onCookiesUpdated(account.id, result.cookies, result.cookieExpires, result.accountLabel, result.vmType)
                    val fb = fallbackTransport ?: throw MuseConfidentialVmException(result.reason)
                    null to fb
                }
                is MuseBootstrapResult.StandardVm -> {
                    onCookiesUpdated(account.id, result.cookies, result.cookieExpires, result.accountLabel, result.vmType)
                    val created = MuseHatchSession(http, wsBaseUrl, origin, result)
                    created.connect()
                    sessions[account.id] = created
                    created to null
                }
            }
        }
        val hatch = choice.first
        val fb = choice.second
        return when {
            hatch != null -> onHatch(hatch)
            fb != null -> onFallback(fb)
            else -> throw MuseProtocolException("Unable to open Muse transport")
        }
    }
}
