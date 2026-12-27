package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.Capabilities
import com.wangzan101.mika.core.model.ImageAspect
import com.wangzan101.mika.core.model.ImageCapabilities
import com.wangzan101.mika.core.model.muse.MuseAccountEntry
import com.wangzan101.mika.core.model.muse.MuseCatalog
import com.wangzan101.mika.core.model.muse.MuseFallbackTransport
import com.wangzan101.mika.core.model.muse.MuseGeneratedMedia
import com.wangzan101.mika.core.model.muse.MuseImageModel
import com.wangzan101.mika.core.model.muse.MuseInlineMedia
import com.wangzan101.mika.core.model.muse.MuseVideoModel
import com.wangzan101.mika.core.model.muse.MuseVideos
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator

class MuseProviderTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val cipher = AesGcmKeyCipher { key }

    private val fakeFallback = object : MuseFallbackTransport {
        override suspend fun streamChat(
            account: MuseAccountEntry,
            prompt: String,
            attachments: List<MuseInlineMedia>,
            timeoutMs: Long,
            onDelta: (String) -> Unit,
        ): String {
            val reply = "```json\n{\"tool_calls\":[{\"name\":\"get_time\",\"arguments\":{}}]}\n```"
            onDelta(reply)
            return reply
        }

        override suspend fun generateMedia(
            account: MuseAccountEntry,
            prompt: String,
            expectKind: String,
            references: List<MuseInlineMedia>,
            timeoutMs: Long,
            onProgress: suspend (Int) -> Unit,
        ): MuseGeneratedMedia = MuseGeneratedMedia(byteArrayOf(1, 2, 3), "image/png", "fallback.png")
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun store(fallback: MuseFallbackTransport? = fakeFallback) =
        ProviderStore(tmp.root, cipher, userAgent = "Mika/Test", museFallback = fallback)

    private val museImageCaps = ImageCapabilities(
        supportsEdit = true,
        maxReferences = 10,
        maxCount = 1,
        aspects = ImageAspect.entries.toSet(),
    )

    @Test
    fun poolIsEncryptedOnDiskAndReloadsAcrossStoreInstances() {
        val s = store()
        val a1 = MuseAccountEntry(
            id = "acc-1",
            label = "Muse One",
            cookies = mapOf("hatch_sess" to "super-secret-cookie-1", "hatch_native_auth_device" to "dev-1"),
        )
        val a2 = MuseAccountEntry(
            id = "acc-2",
            label = "Muse Two",
            cookies = mapOf("hatch_sess" to "super-secret-cookie-2", "hatch_native_auth_device" to "dev-2"),
        )

        val p = s.connectMuseAccounts(listOf(a1, a2))
        assertEquals(ProviderConfig.Kind.Muse, p.kind)
        assertEquals(ProviderStore.MUSE_NAME, p.name)
        assertEquals(MuseCatalog.BASE_URL, p.baseUrl)
        assertTrue("providerKeys must be empty for Muse pool JSON", s.providerKeys(p.id).isEmpty())

        // Re-connecting updates in place instead of adding a duplicate provider.
        val updated = s.connectMuseAccounts(listOf(a1.copy(label = "Muse One Updated")))
        assertEquals(p.id, updated.id)
        assertEquals(1, s.providers.value.count { it.kind == ProviderConfig.Kind.Muse })

        // Verify cookies are encrypted on disk.
        tmp.root.walk().filter(File::isFile).forEach { file ->
            val content = file.readText()
            assertFalse("Plaintext cookie leaked in ${file.name}", content.contains("super-secret-cookie-"))
        }

        // Verify reload from disk matches exactly.
        val reloaded = store()
        val reloadedPool = reloaded.musePool(p.id)
        assertEquals(2, reloadedPool.accounts.size)
        assertEquals("Muse One Updated", reloadedPool.accounts.first { it.id == "acc-1" }.label)
        assertEquals("super-secret-cookie-2", reloadedPool.accounts.first { it.id == "acc-2" }.cookies["hatch_sess"])
    }

    @Test
    fun imageVideoAndProbeWorkAndSignOutClearsPool() = runBlocking {
        val s = store()
        val p = s.connectMuseAccounts(
            listOf(
                MuseAccountEntry(
                    id = "acc-1",
                    label = "Muse 1",
                    cookies = mapOf("hatch_sess" to "sess-1"),
                    needsReauth = true,
                    textCooldownUntilMs = System.currentTimeMillis() + 60_000L,
                    videoCooldownUntilMs = System.currentTimeMillis() + 60_000L,
                ),
            ),
        )
        // Reactivate clears reauth and cooldown flags.
        s.reactivateMuseAccounts(p.id)
        val active = s.musePool(p.id).accounts.single()
        assertFalse(active.needsReauth)
        assertEquals(0L, active.textCooldownUntilMs)
        assertEquals(0L, active.videoCooldownUntilMs)

        // Image wiring
        assertTrue(p.canGenerateImages())
        assertEquals(ImageProtocol.MuseWeb, p.imageProtocol())
        val imgModel = s.imageModel(ImageChoice(p.id, MuseCatalog.MODEL_IMAGE, ImageProtocol.MuseWeb), museImageCaps)
        assertTrue(imgModel is MuseImageModel)

        // Video wiring
        val compat = VideoProviders.compatible(s.providers.value)
        assertTrue(compat.any { it.provider.id == p.id && it.backend == MuseVideos })
        val vidModel = s.videoModel(VideoChoice(p.id, MuseCatalog.MODEL_VIDEO, MuseVideos.id))
        assertTrue(vidModel is MuseVideoModel)

        // Probe against MockWebServer returning a CVM session -> delegates to fakeFallback -> ToolCalled
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"status":"assigned","vm_type":"cvm","account_email":"u@muse.ai"}"""),
        )
        val caps = Capabilities(toolCalls = true, vision = true, contextTokens = 1_000_000, reasoning = true)
        val mockUrl = server.url("/").toString().trimEnd('/')
        val probe = s.probe(
            kind = ProviderConfig.Kind.Muse,
            baseUrl = mockUrl,
            apiKey = null,
            sessionHeader = null,
            model = MuseCatalog.MODEL_SPARK,
            endpoint = null,
            caps = caps,
            providerId = p.id,
        )
        assertEquals(ProbeResult.ToolCalled, probe)

        // removeMuseAccount removes only that account.
        val added = s.connectMuseAccounts(
            listOf(MuseAccountEntry("acc-2", "Muse 2", mapOf("hatch_sess" to "sess-2"))),
        )
        assertEquals(2, s.musePool(added.id).accounts.size)
        s.removeMuseAccount(added.id, "acc-1")
        assertEquals(listOf("acc-2"), s.musePool(added.id).accounts.map { it.id })

        // signOutMuse clears pool; imageModel and videoModel become null.
        s.signOutMuse(p.id)
        assertTrue(s.musePool(p.id).accounts.isEmpty())
        assertNull(s.imageModel(ImageChoice(p.id, MuseCatalog.MODEL_IMAGE, ImageProtocol.MuseWeb), museImageCaps))
        assertNull(s.videoModel(VideoChoice(p.id, MuseCatalog.MODEL_VIDEO, MuseVideos.id)))
        assertNotNull(s.museProvider())
    }

    @Test
    fun connectMatchesExistingAccountByEmailLabel() {
        val s = store()
        val p = s.connectMuseAccounts(
            listOf(
                MuseAccountEntry(
                    id = "fp-1",
                    label = "user@muse.ai",
                    cookies = mapOf("hatch_sess" to "old-cookie"),
                ),
            ),
        )
        s.connectMuseAccounts(
            listOf(
                MuseAccountEntry(
                    id = "fp-2",
                    label = "USER@muse.ai",
                    cookies = mapOf("hatch_sess" to "new-cookie"),
                ),
            ),
        )
        val accounts = s.musePool(p.id).accounts
        assertEquals(1, accounts.size)
        assertEquals("new-cookie", accounts.single().cookies["hatch_sess"])
    }
}
