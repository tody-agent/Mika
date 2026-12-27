package com.wangzan101.mika.core.model.muse

import com.wangzan101.mika.core.model.ModelError
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MuseAccountPoolTest {
    @Test
    fun parsesCookieHeaderMultiLineJsonAndEditThisCookieFormats() {
        val singleHeader = "Cookie: hatch_sess=abc; hatch_native_auth_device=dev1; other=val"
        val r1 = MuseCookieParser.parseAccounts(singleHeader)
        assertEquals(1, r1.size)
        assertEquals("abc", r1[0]["hatch_sess"])
        assertEquals("dev1", r1[0]["hatch_native_auth_device"])

        val multiLine = """
            hatch_sess=one; hatch_native_auth_device=d1
            Cookie: hatch_sess=two; hatch_native_auth_device=d2
            ignored=line
        """.trimIndent()
        val r2 = MuseCookieParser.parseAccounts(multiLine)
        assertEquals(2, r2.size)
        assertEquals(listOf("one", "two"), r2.map { it["hatch_sess"] })

        val jsonBundle = """{"accounts":[{"cookies":{"hatch_sess":"j1","hatch_native_auth_device":"jd1"}},{"hatch_sess":"j2"}]}"""
        val r3 = MuseCookieParser.parseAccounts(jsonBundle)
        assertEquals(2, r3.size)
        assertEquals(listOf("j1", "j2"), r3.map { it["hatch_sess"] })

        val editThisCookie = """
            [
              {"domain": ".muse.ai", "name": "hatch_sess", "value": "etc1"},
              {"domain": ".meta.ai", "name": "hatch_native_auth_device", "value": "dev-etc"},
              {"domain": ".example.com", "name": "hatch_sess", "value": "wrong-domain"}
            ]
        """.trimIndent()
        val r4 = MuseCookieParser.parseAccounts(editThisCookie)
        assertEquals(1, r4.size)
        assertEquals("etc1", r4[0]["hatch_sess"])
        assertEquals("dev-etc", r4[0]["hatch_native_auth_device"])
    }

    @Test
    fun stickyAffinityFailover401TextCooldownAndIndependentVideoCooldown() = runTest {
        var now = 1_000_000L
        var pool = MuseAccountPoolData(
            listOf(
                MuseAccountEntry(id = "a1", label = "A1", cookies = mapOf("hatch_sess" to "s1"), lastUsedAtMs = 10),
                MuseAccountEntry(id = "a2", label = "A2", cookies = mapOf("hatch_sess" to "s2"), lastUsedAtMs = 20),
            ),
        )
        val evicted = ArrayList<String>()
        val scheduler = MuseAccountScheduler(
            loadPool = { pool },
            savePool = { pool = it },
            onEvict = { evicted += it },
            clock = { now },
        )

        // First call picks LRU (a1), binds sticky affinity for "conv-1".
        val first = scheduler.executeWithFailover(MuseChannel.Chat, "conv-1") { it.id }
        assertEquals("a1", first)
        now += 100
        // Second call stays sticky on a1 even though a2 is now LRU.
        val sticky = scheduler.executeWithFailover(MuseChannel.Chat, "conv-1") { it.id }
        assertEquals("a1", sticky)

        // Video budget exhaustion on a1 (preferred via sticky affinity) puts a1 on 7d video cooldown without blocking chat.
        now += 100
        val videoPicked = scheduler.executeWithFailover(MuseChannel.Video, "conv-1") { acc ->
            if (acc.id == "a1") throw MuseQuotaException("video_daily_budget", isVideoBudget = true)
            acc.id
        }
        assertEquals("a2", videoPicked)
        val a1AfterVideo = pool.accounts.first { it.id == "a1" }
        assertEquals(now + MuseAccountScheduler.VIDEO_COOLDOWN_MS, a1AfterVideo.videoCooldownUntilMs)
        assertTrue(a1AfterVideo.isHealthy(MuseChannel.Chat, now))
        assertFalse(a1AfterVideo.isHealthy(MuseChannel.Video, now))

        // 401 on a1 (made LRU) marks it needsReauth, evicts its connection, and fails over to a2.
        now += 100
        pool = pool.copy(accounts = pool.accounts.map { if (it.id == "a1") it.copy(lastUsedAtMs = 1L) else it })
        val authRecovered = scheduler.executeWithFailover(MuseChannel.Chat, null) { acc ->
            if (acc.id == "a1") throw MuseAuthException("expired")
            acc.id
        }
        assertEquals("a2", authRecovered)
        assertEquals(listOf("a1"), evicted)
        assertTrue(pool.accounts.first { it.id == "a1" }.needsReauth)

        // Text quota exhaustion on a2 puts a2 on 1h text cooldown; pool then throws QuotaExceeded.
        var threwQuota = false
        try {
            scheduler.executeWithFailover(MuseChannel.Chat, null) {
                throw MuseQuotaException("usage limit", isVideoBudget = false)
            }
        } catch (_: ModelError.QuotaExceeded) {
            threwQuota = true
        }
        assertTrue(threwQuota)
        assertEquals(now + MuseAccountScheduler.TEXT_COOLDOWN_MS, pool.accounts.first { it.id == "a2" }.textCooldownUntilMs)
    }

    @Test
    fun workspaceUnavailableFailsOverWithoutCooldownAndRethrowsWhenAllUnassigned() = runTest {
        val now = 2_000_000L
        var pool = MuseAccountPoolData(
            listOf(
                MuseAccountEntry(id = "u1", label = "U1", cookies = mapOf("hatch_sess" to "s1"), lastUsedAtMs = 1),
                MuseAccountEntry(id = "u2", label = "U2", cookies = mapOf("hatch_sess" to "s2"), lastUsedAtMs = 2),
            ),
        )
        val scheduler = MuseAccountScheduler(
            loadPool = { pool },
            savePool = { pool = it },
            clock = { now },
        )

        // Fail over from unassigned u1 to assigned u2 without putting u1 into cooldown.
        val picked = scheduler.executeWithFailover(MuseChannel.Chat, null) { acc ->
            if (acc.id == "u1") {
                throw MuseWorkspaceUnavailableException(
                    MuseUnavailableKind.GeoGated,
                    sessionStatus = "unavailable",
                    message = "Muse workspace is not assigned (status=unavailable)",
                )
            }
            acc.id
        }
        assertEquals("u2", picked)
        val u1 = pool.accounts.first { it.id == "u1" }
        assertEquals(0L, u1.textCooldownUntilMs)
        assertFalse(u1.needsReauth)
        assertTrue(u1.isHealthy(MuseChannel.Chat, now))

        // When every account is unassigned, rethrow MuseWorkspaceUnavailableException rather than QuotaExceeded.
        var caught: MuseWorkspaceUnavailableException? = null
        try {
            scheduler.executeWithFailover(MuseChannel.Chat, null) {
                throw MuseWorkspaceUnavailableException(
                    MuseUnavailableKind.OnboardingPending,
                    sessionStatus = "unavailable",
                    leaseHttpCode = 403,
                    message = "Muse workspace is not assigned (status=unavailable)",
                )
            }
        } catch (e: MuseWorkspaceUnavailableException) {
            caught = e
        }
        assertEquals(MuseUnavailableKind.OnboardingPending, caught?.kind)
        assertEquals("unavailable", caught?.sessionStatus)
        assertTrue(pool.accounts.all { it.textCooldownUntilMs == 0L && !it.needsReauth })
    }
}
