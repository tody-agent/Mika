package com.wangzan101.mika.core.screen.uistate

import com.wangzan101.mika.core.screen.visual.Shots
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UltrafastSnapshotTest {
    private class StubPort(
        private val snap: ScreenSnapshot,
        private val revision: Long? = 42L,
    ) : ScreenPort {
        override suspend fun snapshot(): ScreenSnapshot = snap
        override suspend fun peek(): ScreenSnapshot = snap
        override suspend fun screenshotPng(): ByteArray? = null
        override suspend fun isProtected(): Boolean = snap.protected
        override suspend fun tapRef(ref: String, snapshotId: String) = ActionResult.Ok()
        override suspend fun tapXY(x: Int, y: Int) = ActionResult.Ok()
        override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = ActionResult.Ok()
        override suspend fun clearText(ref: String?, snapshotId: String?) = ActionResult.Ok()
        override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = ActionResult.Ok()
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ActionResult.Ok()
        override suspend fun back() = ActionResult.Ok()
        override suspend fun pressKey(keyCode: Int) = ActionResult.Ok()
        override suspend fun openApp(packageName: String, cold: Boolean) = ActionResult.Ok()
        override suspend fun waitStable(timeoutMs: Long) = true
        override suspend fun listApps() = emptyList<Pair<String, String>>()
        override suspend fun uiRevision(): Long? = revision
    }

    private fun el(
        i: Int,
        name: String = "Item $i",
        editable: Boolean = false,
        secret: Boolean = false,
        hint: Boolean = false,
        placeholder: String? = null,
        clickable: Boolean = true,
    ) = UiElement(
        ref = "@e$i",
        role = if (editable) "textfield" else "button",
        name = name,
        centerX = 100,
        centerY = (i * 50) % 2000,
        bounds = listOf(10, (i * 30) % 900, 900, ((i * 30) % 900) + 40),
        resourceId = null,
        clickable = clickable,
        editable = editable,
        scrollable = false,
        hint = hint,
        secret = secret,
        placeholder = placeholder,
    )

    @Test fun phoneSnapshotRedactsSecretAndCapsAt250MeaningfulControls() = runTest {
        val els = buildList {
            add(el(1, name = "hunter2", editable = true, secret = true))
            add(el(2, name = "Search apps", editable = true, hint = true))
            add(el(3, name = "hello world", editable = true, hint = false))
            add(el(4, name = "", clickable = false)) // not meaningful
            repeat(260) { idx -> add(el(idx + 10, name = "Row $idx")) }
        }
        val snap = ScreenSnapshot("s1", "com.demo.app", els, 1080, 2400)
        val session = ScreenSession(
            Surface(ScreenFamily("phone", "p"), StubPort(snap), { it }, "pkg"),
            stableRefs = false, visionEnabled = false, recordFrames = false,
            lastRead = { null }, shots = Shots(),
        )
        assertNull("no snapshot yet", session.ultrafastSnapshot())

        session.observe(withImage = false, recordFrame = false)
        val uf = session.ultrafastSnapshot()
        assertNotNull(uf)
        uf!!
        assertEquals("phone", uf.surfaceId)
        assertEquals("s1", uf.snapshotId)
        assertEquals("com.demo.app", uf.place)
        assertTrue(uf.treeAdequate)
        assertFalse(uf.paymentPage)
        assertEquals(250, uf.controls.size)
        assertNull("secret value must never be exposed", uf.controls.first { it.ref == "@e1" }.value)
        assertNull("hint must not be treated as typed value", uf.controls.first { it.ref == "@e2" }.value)
        assertEquals("hello world", uf.controls.first { it.ref == "@e3" }.value)
        assertTrue(uf.controls.none { it.ref == "@e4" })

        session.movedByMika()
        assertNull("stale session returns null", session.ultrafastSnapshot())
    }

    @Test fun webSnapshotChecksDialogAndPlaceholderValueAndPaymentFlag() = runTest {
        val web = WebInfo(url = "https://shop.example/pay", title = "Checkout", tabId = "t1", httpStatus = 200, dialog = null)
        val els = listOf(
            el(1, name = "Enter email", editable = true, placeholder = "Enter email"),
            el(2, name = "alice@example.com", editable = true, placeholder = "Enter email"),
            el(3, name = "Confirm payment ¥199", clickable = true),
            el(4, name = "Pay now", clickable = true),
        )
        val snap = ScreenSnapshot("w1", null, els, 1080, 2400, web = web)
        val session = ScreenSession(
            Surface(ScreenFamily("web", "w"), StubPort(snap, revision = null), { it }, "host"),
            stableRefs = false, visionEnabled = false, recordFrames = false,
            lastRead = { null }, shots = Shots(),
        )
        session.observe(withImage = false, recordFrame = false)
        val uf = session.ultrafastSnapshot()!!
        assertEquals("web", uf.surfaceId)
        assertEquals("https://shop.example/pay", uf.place)
        assertEquals("Checkout", uf.title)
        assertTrue(uf.treeAdequate)
        assertNull(uf.controls[0].value)
        assertEquals("alice@example.com", uf.controls[1].value)

        val dialogSnap = snap.copy(snapshotId = "w2", web = web.copy(dialog = PageDialog("alert", "Wait")))
        val dialogSession = ScreenSession(
            Surface(ScreenFamily("web", "w"), StubPort(dialogSnap, revision = null), { it }, "host"),
            stableRefs = false, visionEnabled = false, recordFrames = false,
            lastRead = { null }, shots = Shots(),
        )
        dialogSession.observe(withImage = false, recordFrame = false)
        assertFalse(dialogSession.ultrafastSnapshot()!!.treeAdequate)
    }

    @Test fun phoneSparseTreeIsMarkedNotAdequate() = runTest {
        val snap = ScreenSnapshot("s1", "com.map.app", listOf(el(1, "Pin")), 1080, 2400)
        val session = ScreenSession(
            Surface(ScreenFamily("phone", "p"), StubPort(snap), { it }, "pkg"),
            stableRefs = false, visionEnabled = false, recordFrames = false,
            lastRead = { null }, shots = Shots(),
        )
        session.observe(withImage = false, recordFrame = false)
        assertFalse(session.ultrafastSnapshot()!!.treeAdequate)
    }
}
