package com.wangzan101.mika.core.model.muse

import com.google.protobuf.ByteString
import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ImageAspect
import com.wangzan101.mika.core.model.ImageCapabilities
import com.wangzan101.mika.core.model.ImageRequest
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.Role
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.model.VideoJobStage
import com.wangzan101.mika.core.model.VideoRequest
import com.wangzan101.mika.core.model.muse.proto.ApplicationResponse
import com.wangzan101.mika.core.model.muse.proto.BodyChunk
import com.wangzan101.mika.core.model.muse.proto.ServiceFrame
import com.wangzan101.mika.core.model.muse.proto.ServiceRequest
import com.wangzan101.mika.core.model.muse.proto.ServiceResponse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class MuseModelsTest {
    private lateinit var server: MockWebServer
    private val json = Json { ignoreUnknownKeys = true }

    // Valid 1x1 transparent PNG
    private val tinyPng: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
    )
    private val fakeMp4: ByteArray = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '2'.code.toByte())

    @Volatile private var mode: String = "chat"
    private val sessionCalls = AtomicInteger(0)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/session") -> {
                        val n = sessionCalls.incrementAndGet()
                        if (n == 1) {
                            MockResponse().setResponseCode(200)
                                .setHeader("Set-Cookie", "hatch_sess=rotated-sess; Max-Age=3600; Path=/")
                                .setBody("""{"status":"unassigned","vm_type":"standard","account_email":"test@muse.ai"}""")
                        } else {
                            MockResponse().setResponseCode(200)
                                .setBody("""{"status":"assigned","vm_id":"vm-1","vm_name":"box-1","vm_state":"RUNNING","vm_type":"standard","endpoint_url":"https://vm-1.example","account_email":"test@muse.ai"}""")
                        }
                    }
                    path == "/api/hatch/lease-vm" -> {
                        MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    }
                    path == "/api/hatch/token" -> {
                        MockResponse().setResponseCode(200).setBody("""{"token":"hatch-auth-1","notary_token":"plain-notary"}""")
                    }
                    path.startsWith("/v1/noise") -> {
                        MockResponse().withWebSocketUpgrade(FakeHatchResponder())
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        testHttp.connectionPool.evictAll()
        testHttp.dispatcher.executorService.shutdown()
        server.shutdown()
    }

    private inner class FakeHatchResponder : WebSocketListener() {
        private val handshake = NoiseXXHandshake()
        private var step = 0
        private var sendCipher: NoiseCipherState? = null
        private var recvCipher: NoiseCipherState? = null
        private val assembler = NoiseFrameAssembler()
        private var subscribeStreamId: Long = -1L

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            val arr = bytes.toByteArray()
            when (step) {
                0 -> {
                    handshake.readMsg1(arr)
                    webSocket.send(handshake.writeMsg2().toByteString())
                    step = 1
                }
                1 -> {
                    handshake.readMsg3(arr)
                    val (s, r) = handshake.splitResponder()
                    sendCipher = s
                    recvCipher = r
                    step = 2
                }
                else -> {
                    val rCipher = recvCipher ?: return
                    val raw = assembler.pushEncrypted(arr, rCipher) ?: return
                    val serviceReq = ServiceRequest.parseFrom(raw)
                    val frame = ServiceFrame.parseFrom(serviceReq.payload)
                    val req = frame.request
                    handleRpc(webSocket, frame.streamId, req.path, req.body.toStringUtf8())
                }
            }
        }

        private fun handleRpc(ws: WebSocket, streamId: Long, path: String, body: String) {
            when (path) {
                "/chat/subscribe" -> {
                    subscribeStreamId = streamId
                    val ack = """{"status":"ok"}""" + "\n"
                    sendResponse(ws, streamId, 200, ack.toByteArray(Charsets.UTF_8), endBody = false)
                }
                "/chat/stream" -> {
                    val parsed = json.parseToJsonElement(body).jsonObject
                    val nodeId = parsed["node_id"]!!.jsonPrimitive.content
                    sendResponse(ws, streamId, 200, """{"ok":true}""".toByteArray(Charsets.UTF_8), endBody = true)
                    when (mode) {
                        "chat" -> {
                            val reply = "```json\n{\"tool_calls\":[{\"name\":\"get_time\",\"arguments\":{}}]}\n```"
                            pushEvent(ws, """{"seq":1,"event":"delta.text_append","payload":{"chat_context":{"device_id":"$nodeId"},"text":${Json.encodeToString(kotlinx.serialization.serializer<String>(), reply)}}}""")
                            pushEvent(ws, """{"seq":2,"event":"delta.message_done","payload":{"chat_context":{"device_id":"$nodeId"},"status":"completed"}}""")
                        }
                        "image" -> {
                            pushEvent(ws, """{"seq":1,"event":"delta.presentation","payload":{"chat_context":{"device_id":"$nodeId"},"path":"workspace/out/gen.png","mime_type":"image/png","width":1,"height":1}}""")
                            pushEvent(ws, """{"seq":2,"event":"delta.message_done","payload":{"chat_context":{"device_id":"$nodeId"},"status":"completed"}}""")
                        }
                        "video" -> {
                            pushEvent(ws, """{"seq":1,"event":"delta.presentation","payload":{"chat_context":{"device_id":"$nodeId"},"path":"workspace/out/gen.mp4","mime_type":"video/mp4","width":1280,"height":720}}""")
                            pushEvent(ws, """{"seq":2,"event":"delta.message_done","payload":{"chat_context":{"device_id":"$nodeId"},"status":"completed"}}""")
                        }
                    }
                }
                "/fs/read" -> {
                    val parsed = json.parseToJsonElement(body).jsonObject
                    val target = parsed["path"]!!.jsonPrimitive.content
                    val data = if (target.endsWith(".mp4")) fakeMp4 else tinyPng
                    val b64 = Base64.getEncoder().encodeToString(data)
                    val jsonBody = """{"result":{"data_base64":"$b64","len":${data.size},"eof":true}}"""
                    sendResponse(ws, streamId, 200, jsonBody.toByteArray(Charsets.UTF_8), endBody = true)
                }
                "/api/ping" -> {
                    sendResponse(ws, streamId, 200, """{"ok":true}""".toByteArray(Charsets.UTF_8), endBody = true)
                }
                else -> sendResponse(ws, streamId, 404, ByteArray(0), endBody = true)
            }
        }

        private fun sendResponse(ws: WebSocket, streamId: Long, status: Int, body: ByteArray, endBody: Boolean) {
            val sCipher = sendCipher ?: return
            val frame = ServiceFrame.newBuilder()
                .setStreamId(streamId)
                .setResponse(
                    ApplicationResponse.newBuilder()
                        .setStatus(status)
                        .setBody(ByteString.copyFrom(body))
                        .setEndBody(endBody)
                        .build(),
                )
                .build()
            val svc = ServiceResponse.newBuilder().setPayload(frame.toByteString()).build()
            packNoiseFrames(svc.toByteArray(), sCipher).forEach { ws.send(it.toByteString()) }
        }

        private fun pushEvent(ws: WebSocket, ndjsonLine: String) {
            if (subscribeStreamId < 0) return
            val sCipher = sendCipher ?: return
            val frame = ServiceFrame.newBuilder()
                .setStreamId(subscribeStreamId)
                .setBodyChunk(
                    BodyChunk.newBuilder()
                        .setData(ByteString.copyFromUtf8(ndjsonLine + "\n"))
                        .setEndBody(false)
                        .build(),
                )
                .build()
            val svc = ServiceResponse.newBuilder().setPayload(frame.toByteString()).build()
            packNoiseFrames(svc.toByteArray(), sCipher).forEach { ws.send(it.toByteString()) }
        }
    }

    private val testHttp = OkHttpClient()

    private fun runtime(): Pair<MuseRuntimeClient, () -> MuseAccountPoolData> {
        var poolData = MuseAccountPoolData(
            listOf(MuseAccountEntry("acc1", "Acc 1", mapOf("hatch_sess" to "initial-sess"))),
        )
        val base = server.url("/").toString().trimEnd('/')
        val wsUrl = base.replaceFirst("http://", "ws://") + "/v1/noise"
        val scheduler = MuseAccountScheduler(loadPool = { poolData }, savePool = { poolData = it })
        val pool = MuseConnectionPool(
            http = testHttp,
            sessionHttp = MuseSessionHttp(testHttp, base, wakePollDelayMs = 10L),
            wsBaseUrl = wsUrl,
            origin = base,
            onCookiesUpdated = { id, cookies, exp, label, vmType ->
                scheduler.updateCookies(id, cookies, exp, label, vmType)
            },
        )
        return MuseRuntimeClient(scheduler, pool) to { poolData }
    }

    @Test
    fun endToEndChatToolCallImageAndVideoOverNoiseWebSocket() = runBlocking {
        val (rt, poolState) = runtime()
        try {
            // 1. Chat with emulated tool call + zero leaked JSON in streaming deltas.
            mode = "chat"
            val streamed = ArrayList<String>()
            val chat = MuseChatModel(
                name = MuseCatalog.MODEL_SPARK,
                capabilities = Capabilities(toolCalls = true, vision = true, contextTokens = 1_000_000, reasoning = true),
                runtime = rt,
            )
            val tool = ToolSpec("get_time", "Get current time", """{"type":"object","properties":{}}""")
            val reply = chat.completeStreaming("sys", listOf(Message(Role.User, listOf(Part.Text("time?")), com.wangzan101.mika.core.model.Author.User)), listOf(tool)) {
                streamed += it
            }
            assertEquals(StopReason.ToolUse, reply.stopReason)
            val call = reply.parts.filterIsInstance<Part.ToolCall>().single()
            assertEquals("get_time", call.name)
            assertTrue("Tool markup must not leak during streaming: $streamed", streamed.isEmpty())
            assertEquals("rotated-sess", poolState().accounts.single().cookies["hatch_sess"])

            // 2. Image generation returns decoded PNG bytes.
            mode = "image"
            val img = MuseImageModel(
                name = MuseCatalog.MODEL_IMAGE,
                capabilities = ImageCapabilities(
                    supportsEdit = true,
                    maxReferences = 10,
                    maxCount = 1,
                    aspects = setOf(ImageAspect.Square),
                ),
                runtime = rt,
            )
            val imgResp = img.generate(ImageRequest(prompt = "a cat", aspect = ImageAspect.Square))
            assertEquals(1, imgResp.images.size)
            assertArrayEquals(tinyPng, imgResp.images[0].bytes)

            // 3. Video generation reports progress and returns MP4 bytes.
            mode = "video"
            val stages = ArrayList<VideoJobStage>()
            val video = MuseVideoModel(
                name = MuseCatalog.MODEL_VIDEO,
                capabilities = MuseVideos.capabilities(MuseCatalog.MODEL_VIDEO),
                runtime = rt,
            )
            val videoOut = video.generate(
                VideoRequest(prompt = "waves", aspect = "16:9", durationSec = 5, resolution = "720p"),
                onProgress = { stages += it },
            )
            assertArrayEquals(fakeMp4, videoOut.bytes)
            assertEquals("video/mp4", videoOut.mime)
            assertTrue(VideoJobStage.Submitted in stages)
            assertTrue(VideoJobStage.Running in stages)
        } finally {
            rt.closeAll()
        }
    }

    @Test
    fun bootstrapRejectsUnavailableSessionClassifiesGeoAndOnboardingPreservesRotatedCookiesAndSkipsEmptyWake() = runBlocking {
        val wakeCalls = AtomicInteger(0)
        val leaseCodes = java.util.concurrent.ConcurrentLinkedQueue(listOf(503, 503, 403))
        val accessBodies = java.util.concurrent.ConcurrentLinkedQueue(
            listOf(
                """<html><script>{"isGeoGated":true,"hasHatchAccess":false}</script></html>""",
                """<html><script>{"hasHatchAccess":false,"waitlistStatus":"waitlisted"}</script></html>""",
            ),
        )
        val localServer = MockWebServer()
        localServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/session") -> MockResponse().setResponseCode(200)
                        .addHeader("Set-Cookie", "hatch_sess=rotated-unavail; Max-Age=3600; Path=/")
                        .addHeader("Set-Cookie", "hatch_gw=; Max-Age=0; Path=/")
                        .setBody("""{"status":"unavailable","account_email":"vn@muse.ai"}""")
                    path == "/api/hatch/lease-vm" -> MockResponse().setResponseCode(leaseCodes.poll() ?: 403)
                        .setBody("""{"error":"forbidden"}""")
                    path == "/api/hatch/vm/wake" -> {
                        wakeCalls.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody("""{"ok":true}""")
                    }
                    path == "/access" -> MockResponse().setResponseCode(200)
                        .setBody(accessBodies.poll().orEmpty())
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        localServer.start()
        try {
            val base = localServer.url("/").toString().trimEnd('/')
            val sessionHttp = MuseSessionHttp(testHttp, base, wakePollAttempts = 3, wakePollDelayMs = 1_000L)

            // 1. Geo-gated unavailable session with acquireToken=false must still throw and emit rotated cookies.
            var rotatedCookies: Map<String, String>? = null
            var rotatedLabel: String? = null
            val geoEx = try {
                sessionHttp.bootstrap(
                    cookies = mapOf("hatch_sess" to "old-sess", "hatch_gw" to "stale-gw"),
                    wakeVm = true,
                    acquireToken = false,
                    allowConfidentialLease = true,
                    onCookiesRotated = { cookies, _, label ->
                        rotatedCookies = cookies
                        rotatedLabel = label
                    },
                )
                null
            } catch (e: MuseWorkspaceUnavailableException) {
                e
            }
            assertEquals(MuseUnavailableKind.GeoGated, geoEx?.kind)
            assertEquals("unavailable", geoEx?.sessionStatus)
            assertEquals(0, wakeCalls.get())
            assertEquals("rotated-unavail", rotatedCookies?.get("hatch_sess"))
            assertEquals(false, rotatedCookies?.containsKey("hatch_gw"))
            assertEquals("vn@muse.ai", rotatedLabel)

            // 2. HTTP 403 on standard lease-vm classifies OnboardingPending without attempting confidential lease.
            val onboardingEx = try {
                sessionHttp.bootstrap(
                    cookies = mapOf("hatch_sess" to "old-sess"),
                    wakeVm = true,
                    acquireToken = false,
                    allowConfidentialLease = true,
                )
                null
            } catch (e: MuseWorkspaceUnavailableException) {
                e
            }
            assertEquals(MuseUnavailableKind.OnboardingPending, onboardingEx?.kind)
            assertEquals(403, onboardingEx?.leaseHttpCode)
            assertEquals(0, wakeCalls.get())
        } finally {
            localServer.shutdown()
        }
    }

    @Test
    fun bootstrapFallsBackToConfidentialLeaseWhenStandardReturns503() = runBlocking {
        val sessionCount = AtomicInteger(0)
        val leaseBodies = java.util.concurrent.CopyOnWriteArrayList<String>()
        val localServer = MockWebServer()
        localServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/session") -> {
                        if (sessionCount.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(200).setBody("""{"status":"unavailable"}""")
                        } else {
                            MockResponse().setResponseCode(200)
                                .setBody("""{"status":"assigned","vm_type":"cvm","vm_id":"cvm-1","account_email":"cvm@muse.ai"}""")
                        }
                    }
                    path == "/api/hatch/lease-vm" -> {
                        val body = request.body.readUtf8()
                        leaseBodies += body
                        if ("\"standard\"" in body) {
                            MockResponse().setResponseCode(503).setBody("""{"error":"capacity"}""")
                        } else {
                            MockResponse().setResponseCode(200).setBody("""{"status":"assigned","vmType":"confidential"}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        localServer.start()
        try {
            val base = localServer.url("/").toString().trimEnd('/')
            val sessionHttp = MuseSessionHttp(testHttp, base, wakePollDelayMs = 10L)
            val result = sessionHttp.bootstrap(
                cookies = mapOf("hatch_sess" to "sess-1"),
                wakeVm = true,
                acquireToken = true,
                allowConfidentialLease = true,
            )
            assertTrue("Expected ConfidentialVm fallback result", result is MuseBootstrapResult.ConfidentialVm)
            val cvm = result as MuseBootstrapResult.ConfidentialVm
            assertEquals("cvm@muse.ai", cvm.accountLabel)
            assertEquals(2, leaseBodies.size)
            assertTrue(leaseBodies[0].contains("standard"))
            assertTrue(leaseBodies[1].contains("confidential"))
        } finally {
            localServer.shutdown()
        }
    }
}
