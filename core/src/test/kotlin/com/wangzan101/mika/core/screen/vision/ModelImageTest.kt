package com.wangzan101.mika.core.screen.vision

import com.wangzan101.mika.core.model.Part
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** 发给模型的图只有两种结果:转好的 JPEG,或一句「这张图读不了」;不会把原图(WebP、HEIC…)原样发出去。 */
class ModelImageTest {
    @After fun reset() { ModelImage.installed = null }

    private val big = JvmTestImageOps.encode(3000, 1500) { x, y -> (x + y) % 256 }
    private val small = JvmTestImageOps.encode(400, 300) { x, y -> (x + y) % 256 }

    @Test fun callerWithoutEncoderStillGetsJpegFromInstalledOne() {
        ModelImage.installed = JvmTestImageOps
        val p = ModelImage.part(big, null, 7) as Part.Image
        assertEquals("image/jpeg", p.mime)
        assertEquals(1024 to 512, p.width to p.height)
        assertEquals(7, p.screenshotId)
    }

    @Test fun supportsThreeTierProfilesWithoutUpscalingSmallImages() {
        val confirm = ModelImage.part(big, JvmTestImageOps, profile = ImageProfile.DECISION_CONFIRM) as Part.Image
        assertEquals(768 to 384, confirm.width to confirm.height)

        val standard = ModelImage.part(big, JvmTestImageOps, profile = ImageProfile.SCREEN_STANDARD) as Part.Image
        assertEquals(1024 to 512, standard.width to standard.height)

        val detail = ModelImage.part(big, JvmTestImageOps, profile = ImageProfile.VISION_DETAIL) as Part.Image
        assertEquals(1280 to 640, detail.width to detail.height)

        val unscaled = ModelImage.part(small, JvmTestImageOps, profile = ImageProfile.DECISION_CONFIRM) as Part.Image
        assertEquals(400 to 300, unscaled.width to unscaled.height)

        val b64 = ModelImage.jpegBase64(big, JvmTestImageOps, ImageProfile.DECISION_CONFIRM)
        assertNotNull(b64)
        assertEquals(768 to 384, JvmTestImageOps.size(Base64.getDecoder().decode(b64)))
        assertNull(ModelImage.jpegBase64(big, null, ImageProfile.DECISION_CONFIRM))
    }

    @Test fun undecodableImageIsANoteNotRawBytes() {
        val cannotDecode = object : ImageOps by JvmTestImageOps {
            override fun toJpeg(img: ByteArray, maxSide: Int, quality: Int): ByteArray = throw IllegalArgumentException("not a decodable image")
            override fun toJpeg(img: ByteArray, maxSide: Int, quality: Int, maxBytes: Int, minQuality: Int): ByteArray =
                toJpeg(img, maxSide, quality)
        }
        val webp = "RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)
        val heic = "\u0000\u0000\u0000\u0018ftypheic".toByteArray(Charsets.ISO_8859_1)
        for (img in listOf(webp, heic, ByteArray(16))) {
            // 传了编码器、只装了编码器,两条路一样
            for (ops in listOf(cannotDecode, null)) {
                ModelImage.installed = cannotDecode
                val p = ModelImage.part(img, ops)
                assertTrue("$p", p is Part.Text && "could not be decoded" in p.text)
            }
        }
    }
}
