package com.wangzan101.mika.core.model.muse

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ImageCapabilities
import com.wangzan101.mika.core.model.ImageError
import com.wangzan101.mika.core.model.ImageModel
import com.wangzan101.mika.core.model.ImageRequest
import com.wangzan101.mika.core.model.ImageResponse
import com.wangzan101.mika.core.model.ListedModel
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.ModelReply
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.StopReason
import com.wangzan101.mika.core.model.StreamingChatModel
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.model.VideoBackend
import com.wangzan101.mika.core.model.VideoCapabilities
import com.wangzan101.mika.core.model.VideoEndpoint
import com.wangzan101.mika.core.model.VideoJobStage
import com.wangzan101.mika.core.model.VideoModel
import com.wangzan101.mika.core.model.VideoModelError
import com.wangzan101.mika.core.model.VideoOutput
import com.wangzan101.mika.core.model.VideoRequest
import com.wangzan101.mika.core.model.decodeImage
import com.wangzan101.mika.core.model.extensionOf
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object MuseCatalog {
    const val BASE_URL = "https://muse.ai"
    const val HATCH_NOISE_WS_URL = "wss://hatch.metaaivm.com/v1/noise"
    const val MODEL_SPARK = "muse-spark-1.3"
    const val MODEL_CHAT = "muse-chat"
    const val MODEL_IMAGE = "muse-image-2.0"
    const val MODEL_VIDEO = "muse-video-2.0"

    fun listedModels(): List<ListedModel> = listOf(
        ListedModel(
            id = MODEL_SPARK,
            displayName = "Muse Spark 1.3",
            toolCalls = true,
            vision = true,
            contextTokens = 1_000_000,
            reasoning = true,
            chat = true,
        ),
        ListedModel(
            id = MODEL_CHAT,
            displayName = "Muse Chat",
            toolCalls = true,
            vision = true,
            contextTokens = 1_000_000,
            reasoning = false,
            chat = true,
        ),
        ListedModel(
            id = MODEL_IMAGE,
            displayName = "Muse Image 2.0",
            chat = false,
            imageOutput = true,
        ),
        ListedModel(
            id = MODEL_VIDEO,
            displayName = "Muse Video 2.0",
            chat = false,
            videoOutput = true,
        ),
    )
}

/** Shared facade pairing an account pool scheduler with its warm Hatch connection pool. */
class MuseRuntimeClient(
    val scheduler: MuseAccountScheduler,
    val pool: MuseConnectionPool,
) {
    fun closeAll() = pool.closeAll()
    fun evict(accountId: String) = pool.evict(accountId)
}

class MuseChatModel(
    override val name: String,
    override val capabilities: Capabilities,
    private val runtime: MuseRuntimeClient,
    private val sessionKey: String? = null,
    private val timeoutMs: Long = 180_000L,
) : StreamingChatModel {
    override suspend fun complete(system: String, messages: List<Message>, tools: List<ToolSpec>): ModelReply =
        completeStreaming(system, messages, tools) {}

    override suspend fun completeStreaming(
        system: String,
        messages: List<Message>,
        tools: List<ToolSpec>,
        onText: (String) -> Unit,
    ): ModelReply {
        val prompt = MuseToolBridge.formatPrompt(system, messages, tools)
        val rawText = try {
            runtime.scheduler.executeWithFailover(MuseChannel.Chat, sessionKey) { account ->
                val filter = MuseStreamingFilter(hasTools = tools.isNotEmpty(), onText = onText)
                val full = runtime.pool.streamChat(account, prompt.text, prompt.attachments, timeoutMs) { delta ->
                    filter.append(delta)
                }
                full.ifEmpty { filter.rawText() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModelError) {
            throw e
        } catch (e: MuseConfidentialVmException) {
            throw ModelError.Server(503, e.message)
        } catch (e: MuseProtocolException) {
            throw ModelError.BadResponse(e.message.orEmpty(), e, inStream = true)
        } catch (e: Exception) {
            throw ModelError.BadResponse(e.message.orEmpty(), e)
        }

        val parsed = MuseToolBridge.extractToolCalls(rawText, tools)
        val parts = ArrayList<Part>()
        if (parsed.visibleText.isNotEmpty()) parts += Part.Text(parsed.visibleText)
        parts.addAll(parsed.toolCalls)
        if (parts.isEmpty()) parts += Part.Text("")
        val stop = if (parsed.toolCalls.isNotEmpty()) StopReason.ToolUse else StopReason.EndTurn
        return ModelReply(parts, stop, usage = null)
    }
}

class MuseImageModel(
    override val name: String,
    override val capabilities: ImageCapabilities,
    private val runtime: MuseRuntimeClient,
    private val timeoutMs: Long = 240_000L,
) : ImageModel {
    override suspend fun generate(request: ImageRequest): ImageResponse {
        if (request.aspect !in capabilities.aspects) {
            throw ImageError.Unsupported("Aspect ratio ${request.aspect.wire} is not supported by $name")
        }
        if (request.references.isNotEmpty() && !capabilities.supportsEdit) {
            throw ImageError.Unsupported("Image editing is not supported by $name")
        }
        if (request.references.size > capabilities.maxReferences) {
            throw ImageError.Unsupported("Too many reference images (${request.references.size} > ${capabilities.maxReferences})")
        }
        val refs = request.references.mapIndexed { idx, ref ->
            MuseInlineMedia(ref.bytes, ref.mime, "reference-${idx + 1}.${extensionOf(ref.mime)}")
        }
        val prompt = buildMuseImagePrompt(request)
        val media = try {
            runtime.scheduler.executeWithFailover(MuseChannel.Image, null) { account ->
                runtime.pool.generateMedia(account, prompt, "image", refs, timeoutMs) {}
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModelError) {
            throw e
        } catch (e: ImageError) {
            throw e
        } catch (e: MuseConfidentialVmException) {
            throw ModelError.Server(503, e.message)
        } catch (e: MuseProtocolException) {
            throw ModelError.BadResponse(e.message.orEmpty(), e)
        } catch (e: Exception) {
            throw ModelError.BadResponse(e.message.orEmpty(), e)
        }
        return ImageResponse(listOf(decodeImage(media.bytes)))
    }

    private fun buildMuseImagePrompt(request: ImageRequest): String {
        val base = if (request.references.isEmpty()) {
            "Generate a brand new image from text only (do not reference previous images): ${request.prompt.trim()}"
        } else {
            "Generate or edit an image using the attached reference image(s): ${request.prompt.trim()}"
        }
        return "$base. Output one image strictly in ${request.aspect.wire} aspect ratio."
    }
}

class MuseVideoModel(
    override val name: String,
    override val capabilities: VideoCapabilities,
    private val runtime: MuseRuntimeClient,
    private val timeoutMs: Long = 420_000L,
) : VideoModel {
    override suspend fun generate(
        request: VideoRequest,
        onProgress: suspend (VideoJobStage) -> Unit,
    ): VideoOutput {
        val refs = if (request.firstFrame != null) {
            val mime = request.firstFrameMime?.takeIf { it.isNotBlank() } ?: "image/png"
            listOf(MuseInlineMedia(request.firstFrame, mime, "first-frame.${extensionOf(mime)}"))
        } else {
            emptyList()
        }
        val prompt = buildMuseVideoPrompt(request, hasFirstFrame = refs.isNotEmpty())
        onProgress(VideoJobStage.Submitted)
        val media = try {
            runtime.scheduler.executeWithFailover(MuseChannel.Video, null) { account ->
                runtime.pool.generateMedia(account, prompt, "video", refs, timeoutMs) { pct ->
                    if (pct >= 15) onProgress(VideoJobStage.Running)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ModelError) {
            throw e
        } catch (e: VideoModelError) {
            throw e
        } catch (e: MuseConfidentialVmException) {
            throw ModelError.Server(503, e.message)
        } catch (e: MuseProtocolException) {
            throw VideoModelError.Failed(e.message.orEmpty())
        } catch (e: Exception) {
            throw VideoModelError.Failed(e.message.orEmpty())
        }
        return VideoOutput(
            bytes = media.bytes,
            mime = media.mime.ifBlank { "video/mp4" },
            durationMs = request.durationSec * 1_000L,
        )
    }

    private fun buildMuseVideoPrompt(request: VideoRequest, hasFirstFrame: Boolean): String {
        val prefix = if (hasFirstFrame) {
            "Generate a video using the attached image strictly as the first frame"
        } else {
            "Generate a brand new video from text only (do not reference previous images or context)"
        }
        return "$prefix: ${request.prompt.trim()}. Strict requirements: aspect ratio ${request.aspect}, duration ${request.durationSec} seconds, resolution ${request.resolution}, with synchronized audio."
    }
}

object MuseVideos : VideoBackend {
    override val id: String = "muse-videos"
    override val modelHint: String = MuseCatalog.MODEL_VIDEO
    override val models: List<String> = listOf(MuseCatalog.MODEL_VIDEO)

    override fun serves(baseUrl: String): Boolean {
        val parsed = baseUrl.trim().toHttpUrlOrNull() ?: return false
        return parsed.isHttps && parsed.host == "muse.ai"
    }

    override fun capabilities(model: String): VideoCapabilities = VideoCapabilities(
        durations = 4..30,
        aspects = setOf("16:9", "9:16", "1:1", "4:3", "3:4"),
        resolutions = setOf("720p", "1080p"),
        supportsFirstFrame = true,
        firstFrameKeepsAspect = false,
        supportsAudio = true,
    )

    override fun create(endpoint: VideoEndpoint): VideoModel {
        var poolData = MuseAccountPoolData.fromJson(endpoint.apiKey)
        val scheduler = MuseAccountScheduler(
            loadPool = { poolData },
            savePool = { poolData = it },
        )
        val pool = MuseConnectionPool(
            http = endpoint.http,
            sessionHttp = MuseSessionHttp(endpoint.http, endpoint.baseUrl.ifBlank { MuseCatalog.BASE_URL }),
            onCookiesUpdated = { id, cookies, exp, label, vmType ->
                scheduler.updateCookies(id, cookies, exp, label, vmType)
            },
        )
        return MuseVideoModel(endpoint.model, capabilities(endpoint.model), MuseRuntimeClient(scheduler, pool))
    }
}
