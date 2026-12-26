package com.wangzan101.mika.core.screen.vision

import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.prompt.Feedback
import kotlinx.coroutines.CancellationException
import java.util.Base64
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Three-tier JPEG compression profiles tuned by downstream purpose.
 * Keeps `image/jpeg` across every endpoint so Decisions API providers that reject WebP stay compatible.
 */
enum class ImageProfile(
    val maxSide: Int,
    val initialQuality: Int,
    val minQuality: Int,
    val maxBytes: Int,
) {
    DECISION_CONFIRM(maxSide = 768, initialQuality = 68, minQuality = 48, maxBytes = 70 * 1024),
    SCREEN_STANDARD(maxSide = 1024, initialQuality = 75, minQuality = 52, maxBytes = 120 * 1024),
    VISION_DETAIL(maxSide = 1280, initialQuality = 80, minQuality = 60, maxBytes = 200 * 1024),
}

/**
 * 发给任何模型的图片按 [ImageProfile] 三档压缩，统一输出 JPEG。
 * 哪些画面不能发(受保护页面、付款页)由调用方决定,这里只管编码。
 */
object ModelImage {
    val MAX_SIDE: Int = ImageProfile.SCREEN_STANDARD.maxSide
    val QUALITY: Int = ImageProfile.SCREEN_STANDARD.initialQuality

    /**
     * 进程里的图像处理实现,app 启动时装上。调用方没传 [ImageOps] 时用它:哪条路径(子代理、以后新加的)
     * 漏传了都照样按 JPEG 发,不会把原图原样发出去。纯 JVM 环境(单元测试)里没装,为空。
     */
    @Volatile var installed: ImageOps? = null

    /**
     * 编码成发给模型的一张图;[ops] 为空时用 [installed]。[screenshotId]:是哪次读屏的画面;不是屏幕画面时为 null。
     * 有编码器却解不开(损坏、系统不认的格式)时不发原图(按原格式发,服务常常整次请求报错),换成一句说明,让模型如实告诉用户。
     * 两者都没有(单元测试)时原样发出,按文件头认 mime,尺寸能读出就带上。
     */
    fun part(
        img: ByteArray,
        ops: ImageOps?,
        screenshotId: Int? = null,
        profile: ImageProfile = ImageProfile.SCREEN_STANDARD,
    ): Part {
        val encoder = ops ?: installed ?: return raw(img, screenshotId)
        val jpeg = attempt { encoder.toJpeg(img, profile.maxSide, profile.initialQuality, profile.maxBytes, profile.minQuality) }
            ?: return Part.Text(Feedback["image_unreadable"])
        val size = attempt { encoder.size(jpeg) }
        return Part.Image(Base64.getEncoder().encodeToString(jpeg), "image/jpeg", size?.first ?: 0, size?.second ?: 0, screenshotId)
    }

    /** Encodes [img] to a Base64 JPEG string using [profile], returning null if no encoder is available or decoding fails. */
    fun jpegBase64(
        img: ByteArray,
        ops: ImageOps?,
        profile: ImageProfile = ImageProfile.DECISION_CONFIRM,
    ): String? {
        val encoder = ops ?: installed ?: return null
        val jpeg = attempt { encoder.toJpeg(img, profile.maxSide, profile.initialQuality, profile.maxBytes, profile.minQuality) }
            ?: return null
        return Base64.getEncoder().encodeToString(jpeg)
    }

    private fun raw(img: ByteArray, screenshotId: Int?): Part.Image {
        val size = pngSize(img)
        return Part.Image(Base64.getEncoder().encodeToString(img), mimeOf(img), size?.first ?: 0, size?.second ?: 0, screenshotId)
    }

    /** 按 [maxSide] 缩放后的尺寸(和 [ImageOps.toJpeg] 同一算法);估算用。 */
    fun scaled(width: Int, height: Int, maxSide: Int = ImageProfile.SCREEN_STANDARD.maxSide): Pair<Int, Int> {
        val f = maxSide.toDouble() / max(width, height)
        if (f >= 1.0) return width to height
        return max(1, (width * f).roundToInt()) to max(1, (height * f).roundToInt())
    }

    private inline fun <T> attempt(block: () -> T): T? = try { block() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    private fun mimeOf(b: ByteArray): String = when {
        b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() -> "image/jpeg"
        b.size >= 12 && String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "image/webp"
        b.size >= 4 && String(b, 0, 4, Charsets.ISO_8859_1) == "GIF8" -> "image/gif"
        else -> "image/png"
    }

    /** PNG 的 IHDR 里直接读宽高;不是 PNG 为 null。 */
    private fun pngSize(b: ByteArray): Pair<Int, Int>? {
        if (b.size < 24 || b[0] != 0x89.toByte() || b[1] != 'P'.code.toByte() || b[2] != 'N'.code.toByte() || b[3] != 'G'.code.toByte()) return null
        fun int(at: Int) = ((b[at].toInt() and 0xFF) shl 24) or ((b[at + 1].toInt() and 0xFF) shl 16) or ((b[at + 2].toInt() and 0xFF) shl 8) or (b[at + 3].toInt() and 0xFF)
        return int(16) to int(20)
    }
}
