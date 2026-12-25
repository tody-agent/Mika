package com.wangzan101.mika.core.agent

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.model.ToolSpec
import com.wangzan101.mika.core.model.decision.DecisionAnswer
import com.wangzan101.mika.core.model.decision.DecisionCallOptions
import com.wangzan101.mika.core.model.decision.DecisionModel
import com.wangzan101.mika.core.model.decision.DecisionQuestion
import com.wangzan101.mika.core.model.decision.DecisionResult
import com.wangzan101.mika.core.model.decision.DecisionState
import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import com.wangzan101.mika.core.screen.uistate.ScreenSnapshot
import com.wangzan101.mika.core.screen.uistate.UiElement
import com.wangzan101.mika.core.testing.answerReply
import com.wangzan101.mika.core.tool.Verb
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UltrafastStepperTest {
    private class StubScreen(
        var snap: ScreenSnapshot,
        var revisions: ArrayDeque<Long?> = ArrayDeque(),
    ) : ScreenPort {
        override suspend fun snapshot(): ScreenSnapshot = snap
        override suspend fun peek(): ScreenSnapshot = snap
        override suspend fun screenshotPng(): ByteArray? = null
        override suspend fun isProtected(): Boolean = snap.protected
        override suspend fun tapRef(ref: String, snapshotId: String) = ActionResult.Ok(changed = true)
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
        override suspend fun uiRevision(): Long? = if (revisions.size > 1) revisions.removeFirst() else revisions.firstOrNull()
    }

    private fun el(
        i: Int,
        name: String,
        role: String = "button",
        clickable: Boolean = true,
        editable: Boolean = false,
        scrollable: Boolean = false,
        secret: Boolean = false,
        focused: Boolean = false,
        searchField: Boolean = false,
        placeholder: String? = null,
    ) = UiElement(
        ref = "@e$i", role = role, name = name,
        centerX = 200, centerY = i * 80,
        bounds = listOf(10, (i * 40) % 900, 900, ((i * 40) % 900) + 50),
        resourceId = null, clickable = clickable, editable = editable, scrollable = scrollable,
        secret = secret, focused = focused, searchField = searchField, placeholder = placeholder,
    )

    private fun adequateSnap(extra: List<UiElement> = emptyList()) = ScreenSnapshot(
        "s1", "com.demo",
        listOf(
            el(1, "Home"), el(2, "Search", editable = true, role = "searchbox", searchField = true),
            el(3, "Settings"), el(4, "Profile"), el(5, "Help"), el(6, "Feed", scrollable = true),
        ) + extra,
        1080, 2400,
    )

    private fun decisionReturning(answers: Map<String, DecisionAnswer>, modelUsed: String = "google/gemini-decision-2") =
        object : DecisionModel {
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
            ): DecisionResult = DecisionResult(answers, modelUsed)
        }

    private val phoneSpecs = listOf(
        ToolSpec("phone_tap", "tap", "{}"),
        ToolSpec("phone_type_text", "type", "{}"),
        ToolSpec("phone_scroll", "scroll", "{}"),
        ToolSpec("phone_back", "back", "{}"),
        ToolSpec("phone_wait", "wait", "{}"),
    )

    @Test fun tapAndWaitSchemasMatchAndStep1IsSkipped() = runTest {
        val screen = StubScreen(adequateSnap(), ArrayDeque(listOf(10L, 10L)))
        val tools = toolDispatcher(screen)
        tools.executeRead(Part.ToolCall("o1", "phone_observe", "{}"), 0)

        val dec = decisionReturning(mapOf(
            "operation" to DecisionAnswer.Choice("TAP", mapOf("TAP" to 0.94, "HANDOFF_MAIN" to 0.06)),
            "tap_target" to DecisionAnswer.Choice("3", mapOf("1" to 0.02, "2" to 0.02, "3" to 0.92, "4" to 0.02, "5" to 0.01, "6" to 0.01)),
        ))
        val stepper = UltrafastStepper(dec, FakeModel())
        val track = StepTrack()

        // Step 1 always stays on main
        assertTrue(stepper.tryStep("Open settings", 1, false, track, tools, phoneSpecs) is UltrafastOutcome.Skipped)

        val out = stepper.tryStep("Open settings", 2, false, track, tools, phoneSpecs) as UltrafastOutcome.Act
        val call = out.reply.parts.single() as Part.ToolCall
        assertEquals("phone_tap", call.name)
        val args = Json.parseToJsonElement(call.argsJson).jsonObject
        assertEquals("@e3", args["ref"]!!.jsonPrimitive.content)
        assertEquals("s1", args["snapshotId"]!!.jsonPrimitive.content)

        // WAIT uses phone_wait schema (condition=stable, timeoutMs=2000)
        val waitDec = decisionReturning(mapOf(
            "operation" to DecisionAnswer.Choice("WAIT", mapOf("WAIT" to 0.93, "HANDOFF_MAIN" to 0.07)),
        ))
        val waitOut = UltrafastStepper(waitDec, FakeModel()).tryStep("Wait", 2, false, track, tools, phoneSpecs) as UltrafastOutcome.Act
        val waitCall = waitOut.reply.parts.single() as Part.ToolCall
        assertEquals("phone_wait", waitCall.name)
        val waitArgs = Json.parseToJsonElement(waitCall.argsJson).jsonObject
        assertEquals("stable", waitArgs["condition"]!!.jsonPrimitive.content)
        assertEquals("2000", waitArgs["timeoutMs"]!!.jsonPrimitive.content)
    }

    @Test fun sensitiveTapIsBlockedAndTypeCachesPendingTextAcrossRevisionChange() = runTest {
        // Payment page skips UltrafastStepper entirely before calling DecisionModel
        val payScreen = StubScreen(adequateSnap(listOf(el(7, "Pay now"))), ArrayDeque(listOf(1L, 1L)))
        val payTools = toolDispatcher(payScreen)
        payTools.executeRead(Part.ToolCall("o1", "phone_observe", "{}"), 0)
        val payDec = decisionReturning(mapOf(
            "operation" to DecisionAnswer.Choice("TAP", mapOf("TAP" to 0.95, "HANDOFF_MAIN" to 0.05)),
            "tap_target" to DecisionAnswer.Choice("7", mapOf("7" to 0.95, "1" to 0.05)),
        ))
        val payOut = UltrafastStepper(payDec, FakeModel()).tryStep("Pay order", 2, false, StepTrack(), payTools, phoneSpecs)
        assertTrue("payment page must skip ultrafast: $payOut", payOut is UltrafastOutcome.Skipped)

        // Non-payment irreversible tap ("Delete account") is rejected even when autonomous callers would allow main to decide
        val delScreen = StubScreen(adequateSnap(listOf(el(7, "Delete account"))), ArrayDeque(listOf(1L, 1L)))
        val delTools = toolDispatcher(delScreen)
        delTools.executeRead(Part.ToolCall("o1", "phone_observe", "{}"), 0)
        val delDec = decisionReturning(mapOf(
            "operation" to DecisionAnswer.Choice("TAP", mapOf("TAP" to 0.95, "HANDOFF_MAIN" to 0.05)),
            "tap_target" to DecisionAnswer.Choice("7", mapOf("7" to 0.95, "1" to 0.05)),
        ))
        val delOut = UltrafastStepper(delDec, FakeModel()).tryStep("Delete account", 2, false, StepTrack(), delTools, phoneSpecs)
        assertTrue("sensitive tap must be rejected: $delOut", delOut is UltrafastOutcome.Rejected)
        assertTrue((delOut as UltrafastOutcome.Rejected).reason.startsWith("sensitive:"))

        // TYPE caches pending text when uiRevision changes between before/after (el(2) = "Search")
        val typeScreen = StubScreen(adequateSnap(), ArrayDeque(listOf(1L, 2L, 3L, 3L)))
        val typeTools = toolDispatcher(typeScreen)
        typeTools.executeRead(Part.ToolCall("o1", "phone_observe", "{}"), 0)
        val helper = FakeModel(answerReply("""{"text":"coffee","pressEnter":true}"""))
        val typeDec = decisionReturning(mapOf(
            "operation" to DecisionAnswer.Choice("TYPE", mapOf("TYPE" to 0.95, "HANDOFF_MAIN" to 0.05)),
            "type_target" to DecisionAnswer.Choice("2", mapOf("2" to 0.95)),
        ))
        val stepper = UltrafastStepper(typeDec, helper)
        val rejected = stepper.tryStep("Search coffee", 2, false, StepTrack(), typeTools, phoneSpecs)
        assertTrue(rejected is UltrafastOutcome.Rejected)
        assertEquals("revision_changed", (rejected as UltrafastOutcome.Rejected).reason)
        assertEquals(1, helper.requests.size)

        // Second attempt with stable revision reuses cached text without calling helper again
        val act = stepper.tryStep("Search coffee", 3, false, StepTrack(), typeTools, phoneSpecs) as UltrafastOutcome.Act
        assertEquals(1, helper.requests.size)
        val call = act.reply.parts.single() as Part.ToolCall
        assertEquals("phone_type_text", call.name)
        val args = Json.parseToJsonElement(call.argsJson).jsonObject
        assertEquals("coffee", args["text"]!!.jsonPrimitive.content)
        assertEquals("true", args["pressEnter"]!!.jsonPrimitive.content)
    }

    @Test fun secretFocusedFieldAndTroubleTrackForceMainFallback() = runTest {
        val secretSnap = adequateSnap(listOf(el(8, "Password", editable = true, secret = true, focused = true)))
        val tools = toolDispatcher(StubScreen(secretSnap))
        tools.executeRead(Part.ToolCall("o1", "phone_observe", "{}"), 0)
        val dec = decisionReturning(mapOf("operation" to DecisionAnswer.Choice("BACK", mapOf("BACK" to 0.99))))
        assertTrue(UltrafastStepper(dec, FakeModel()).tryStep("Enter password", 2, false, StepTrack(), tools, phoneSpecs) is UltrafastOutcome.Skipped)

        val track = StepTrack()
        track.after(Verb.Tap, ok = true, guard = false, changed = false, recovery = false, app = "com.demo")
        assertTrue(track.inTrouble)
        assertFalse(track.ultrafastEligible())
        track.consumeForcedMain()
        assertTrue("trouble lasts 2 main steps", track.inTrouble)
        track.consumeForcedMain()
        assertFalse(track.inTrouble)
    }
}
