package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.action.ActionExecutor
import com.wangzan101.mika.core.action.ActionRecorder
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.learn.replay.Selector
import com.wangzan101.mika.core.model.Message
import com.wangzan101.mika.core.model.decision.DecisionAnswer
import com.wangzan101.mika.core.model.decision.DecisionCallOptions
import com.wangzan101.mika.core.model.decision.DecisionModel
import com.wangzan101.mika.core.model.decision.DecisionQuestion
import com.wangzan101.mika.core.model.decision.DecisionResult
import com.wangzan101.mika.core.model.decision.DecisionState
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.safety.guard.OperationGuards
import com.wangzan101.mika.core.screen.map.ScreenGraph
import com.wangzan101.mika.core.screen.map.ScreenMapStore
import com.wangzan101.mika.core.screen.map.ScreenNode
import com.wangzan101.mika.core.screen.map.Transition
import com.wangzan101.mika.core.screen.map.TransitionEffect
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GraphNavigatorTest {
    private class MemMapStore(private val map: MutableMap<String, ScreenGraph>) : ScreenMapStore {
        override fun load(app: String) = map[app]
        override fun save(app: String, graph: ScreenGraph) { map[app] = graph }
        override fun apps() = map.keys.toList()
    }

    private class FlowScreen(private var screens: List<ScreenSnapshot>) : ScreenPort {
        var idx = 0
        val taps = mutableListOf<String>()
        override suspend fun snapshot(): ScreenSnapshot = screens[idx]
        override suspend fun peek(): ScreenSnapshot = screens[idx]
        override suspend fun screenshotPng(): ByteArray? = null
        override suspend fun isProtected() = false
        override suspend fun tapRef(ref: String, snapshotId: String): ActionResult {
            taps += ref
            if (idx < screens.lastIndex) idx++
            return ActionResult.Ok(changed = true)
        }
        override suspend fun tapXY(x: Int, y: Int) = ActionResult.Ok(changed = true)
        override suspend fun typeText(ref: String?, snapshotId: String?, text: String) = ActionResult.Ok(changed = true)
        override suspend fun clearText(ref: String?, snapshotId: String?) = ActionResult.Ok(changed = true)
        override suspend fun scroll(ref: String?, snapshotId: String?, down: Boolean) = ActionResult.Ok(changed = true)
        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) = ActionResult.Ok(changed = true)
        override suspend fun back() = ActionResult.Ok(changed = true)
        override suspend fun pressKey(keyCode: Int) = ActionResult.Ok(changed = true)
        override suspend fun openApp(packageName: String, cold: Boolean) = ActionResult.Ok(changed = true)
        override suspend fun waitStable(timeoutMs: Long) = true
        override suspend fun listApps() = listOf("com.demo" to "Demo")
    }

    private fun el(ref: String, name: String, rid: String? = null) =
        UiElement(ref, "button", name, 100, 100, listOf(10, 10, 200, 60), rid, clickable = true, editable = false, scrollable = false)

    private fun decisionPicking(target: String, prob: Double = 0.94, applicable: Double = 0.95): Pair<DecisionModel, MutableList<Map<String, DecisionQuestion>>> {
        val seen = mutableListOf<Map<String, DecisionQuestion>>()
        val model = object : DecisionModel {
            override suspend fun choose(
                state: kotlinx.serialization.json.JsonElement,
                instructions: String,
                options: Map<String, String>,
                applicability: String?,
            ) = error("unused")

            override suspend fun evaluate(
                state: DecisionState,
                questions: Map<String, DecisionQuestion>,
                options: DecisionCallOptions,
            ): DecisionResult {
                seen += questions
                return DecisionResult(
                    mapOf(
                        "target_screen" to DecisionAnswer.Choice(target, mapOf(target to prob)),
                        "applicable" to DecisionAnswer.Noul(applicable),
                    ),
                    "google/gemini-decision-2",
                )
            }
        }
        return model to seen
    }

    private val selSettings = Selector("button", "Settings", "id/settings", listOf(10, 10, 200, 60), 0, uniqueAtRecord = true)
    private val selAccount = Selector("button", "Account", "id/account", listOf(10, 10, 200, 60), 0, uniqueAtRecord = true)
    private val selPay = Selector("button", "Pay now", "id/pay", listOf(10, 10, 200, 60), 0, uniqueAtRecord = true)

    private fun buildGraph(includeSelector: Boolean = true, offTrack: Int = 0): ScreenGraph {
        val tSettings = Transition("phone_tap", "Settings", TransitionEffect.NAVIGATED, "settings", count = 2, offTrack = offTrack, selector = if (includeSelector) selSettings else null)
        val tPay = Transition("phone_tap", "Pay now", TransitionEffect.NAVIGATED, "pay", count = 2, selector = selPay)
        val tAccount = Transition("phone_tap", "Account", TransitionEffect.NAVIGATED, "account", count = 1, selector = selAccount)
        val home = ScreenNode(
            id = "home", app = "com.demo", anchors = mapOf("Home" to 1, "Settings" to 1),
            transitions = mapOf(
                tSettings.key() to tSettings,
                tPay.key() to tPay,
            ),
        )
        val settings = ScreenNode(
            id = "settings", app = "com.demo", anchors = mapOf("SettingsPage" to 1, "Account" to 1),
            transitions = mapOf(
                tAccount.key() to tAccount,
            ),
        )
        val account = ScreenNode(id = "account", app = "com.demo", anchors = mapOf("AccountPage" to 1, "Email" to 1))
        val pay = ScreenNode(id = "pay", app = "com.demo", anchors = mapOf("Checkout" to 1))
        return ScreenGraph("com.demo", mapOf("home" to home, "settings" to settings, "account" to account, "pay" to pay), schemaVersion = 2)
    }

    @Test fun executesMultiHopPathZeroLlmAndFiltersIrreversibleAndNullSelectors() = runTest {
        val screen = FlowScreen(listOf(
            ScreenSnapshot("s1", "com.demo", listOf(el("@e1", "Settings", "id/settings"), el("@e2", "Home")), 1080, 2400),
            ScreenSnapshot("s2", "com.demo", listOf(el("@e1", "Account", "id/account"), el("@e2", "SettingsPage")), 1080, 2400),
            ScreenSnapshot("s3", "com.demo", listOf(el("@e1", "AccountPage"), el("@e2", "Email")), 1080, 2400),
        ))
        val tools = toolDispatcher(screen)
        val executor = ActionExecutor(tools, OperationGuards(20), null, gate = {}, recorder = ActionRecorder(RunSink.NONE))
        val (dec, seen) = decisionPicking("account")
        val nav = GraphNavigator(dec, MemMapStore(mutableMapOf("com.demo" to buildGraph())), tools, gate = {}, show = {}, emit = {})
        val history = mutableListOf<Message>()
        val track = StepTrack()

        val place = nav.tryNavigate("com.demo", "Open account settings", history, executor, ContextBuilder(), track)
        assertNotNull(place)
        assertEquals(listOf("@e1", "@e1"), screen.taps)
        val options = (seen.single()["target_screen"] as DecisionQuestion.Choice).criteria
        assertTrue("account" in options)
        assertFalse("irreversible edge must be excluded", "pay" in options)
        assertTrue("completed graph nav must not force recovery so ultrafast continues", track.ultrafastEligible())
        assertTrue(history.isNotEmpty())

        // Second call for same package is skipped (max 1/app/run)
        assertNull(nav.tryNavigate("com.demo", "Open account settings", history, executor, ContextBuilder(), track))
        assertEquals(1, seen.size)

        // Null selector tap edge is excluded from reachable options
        val (dec2, seen2) = decisionPicking("settings")
        val navNoSel = GraphNavigator(dec2, MemMapStore(mutableMapOf("com.demo" to buildGraph(includeSelector = false))), tools, gate = {}, show = {}, emit = {})
        screen.idx = 0
        assertNull(navNoSel.tryNavigate("com.demo", "Open settings", mutableListOf(), executor, ContextBuilder(), StepTrack()))
        assertTrue("no selectable destinations when tap lacks selector", seen2.isEmpty())
    }

    @Test fun divergedNonBlockedIncrementsOffTrackAtomically() = runTest {
        val wrongScreen = ScreenSnapshot("s2", "com.demo", listOf(el("@e1", "AccountPage"), el("@e2", "Email")), 1080, 2400)
        val screen = FlowScreen(listOf(
            ScreenSnapshot("s1", "com.demo", listOf(el("@e1", "Settings", "id/settings"), el("@e2", "Home")), 1080, 2400),
            wrongScreen,
        ))
        val tools = toolDispatcher(screen)
        val executor = ActionExecutor(tools, OperationGuards(20), null, gate = {}, recorder = ActionRecorder(RunSink.NONE))
        val graph = buildGraph(offTrack = 1)
        val settingsKey = graph.nodes.getValue("home").transitions.values.first { it.target == "Settings" }.key()
        val store = MemMapStore(mutableMapOf("com.demo" to graph))
        val (dec, _) = decisionPicking("settings")
        val nav = GraphNavigator(dec, store, tools, gate = {}, show = {}, emit = {})
        val track = StepTrack()

        nav.tryNavigate("com.demo", "Open settings", mutableListOf(), executor, ContextBuilder(), track)
        val updatedEdge = store.load("com.demo")!!.nodes.getValue("home").transitions.getValue(settingsKey)
        assertEquals("offTrack incremented from 1 to 2", 2, updatedEdge.offTrack)
        assertFalse("diverged graph nav marks recovery", track.ultrafastEligible())
    }
}
