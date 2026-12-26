package com.wangzan101.mika.core.frontdesk

import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.model.decision.DecisionAnswer
import com.wangzan101.mika.core.model.decision.DecisionCallOptions
import com.wangzan101.mika.core.model.decision.DecisionModel
import com.wangzan101.mika.core.model.decision.DecisionQuestion
import com.wangzan101.mika.core.model.decision.DecisionResult
import com.wangzan101.mika.core.model.decision.DecisionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DeskFastDispatchTest {
    private class FakePort : DeskTaskPort {
        val dispatched = mutableListOf<String>()
        override fun dispatch(words: String, note: String, parentConversation: String, resultOf: String?): DispatchOutcome {
            dispatched += words
            return DispatchOutcome.Started("t${dispatched.size}")
        }
        override suspend fun dispatchWithFiles(parentConversation: String, prepare: suspend (child: String) -> String?) =
            DispatchOutcome.Failed("unused")
        override fun state(taskId: String): StateFlow<TaskState>? = MutableStateFlow(TaskState.Idle)
        override fun queuePosition(taskId: String): Int? = null
        override fun steer(taskId: String, words: String) = false
        override fun answer(taskId: String, words: String) = false
        override fun cancel(taskId: String) = false
        override fun documents(taskId: String): List<DeskDocument> = emptyList()
    }

    private fun wordsOf(text: String) = object : DeskWords {
        override fun said(fragment: String) = text.takeIf { DeskWords.matches(it, fragment) }
        override fun saidNow(fragment: String) = text.takeIf { DeskWords.matches(it, fragment) }
    }

    private fun executor(port: FakePort, text: String) = DeskToolExecutor(port, DeskLedger(), wordsOf(text), { 100L }, "c1")

    private fun decisionReturning(noul: Double?, failWith: Exception? = null): Pair<DecisionModel, MutableList<DecisionState>> {
        val states = mutableListOf<DecisionState>()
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
                states += state
                if (failWith != null) throw failWith
                return DecisionResult(
                    mapOf("standalone_task" to DecisionAnswer.Noul(noul ?: 0.0)),
                    "google/gemini-decision-2",
                )
            }
        }
        return model to states
    }

    private fun view(id: String, title: String, phase: DeskTaskPhase) = DeskTaskView(
        taskId = id, title = title, state = phase, line = null, position = null,
    )

    @Test fun dispatchesVerbatimWhenStandaloneAndOnlyFinishedTasksExist() = runTest {
        val msg = "Open settings and turn off bluetooth"
        val port = FakePort()
        val (dec, states) = decisionReturning(0.92)
        val views = listOf(
            view("old1", "Check weather", DeskTaskPhase.Done),
            view("old2", "Send email", DeskTaskPhase.Failed),
            view("old3", "Timer", DeskTaskPhase.Cancelled),
        )
        val prior = listOf(Turn("Hi", "Hello, how can I help?", "desk"))
        val taskId = DeskFastDispatch(dec).tryDispatch(msg, prior, views, executor(port, msg))
        assertEquals("t1", taskId)
        assertEquals(listOf(msg), port.dispatched)
        val stateJson = (states.single() as DecisionState.Json).value.jsonObject
        assertEquals("Hello, how can I help?", stateJson["lastAssistantReply"]!!.jsonPrimitive.content)
        assertEquals(3, stateJson["recentFinishedTasks"]!!.jsonArray.size)
    }

    @Test fun skipsWhenUnfinishedTaskExistsOrViaExternalOrAttachedContext() = runTest {
        val msg = "Open calculator"
        val (dec, states) = decisionReturning(0.99)
        for (phase in listOf(DeskTaskPhase.Running, DeskTaskPhase.Queued, DeskTaskPhase.NeedsYou)) {
            val port = FakePort()
            assertNull(DeskFastDispatch(dec).tryDispatch(msg, emptyList(), listOf(view("a", "Busy", phase)), executor(port, msg)))
            assertTrue(port.dispatched.isEmpty())
        }
        assertNull(DeskFastDispatch(dec).tryDispatch(msg, emptyList(), emptyList(), executor(FakePort(), msg), via = "mcp"))
        val quoted = com.wangzan101.mika.core.agent.QuoteMessage.compose(
            com.wangzan101.mika.core.agent.QuoteMessage.Quote(com.wangzan101.mika.core.agent.QuoteMessage.From.Mika, "some quoted line"),
            msg,
        )
        assertNull(DeskFastDispatch(dec).tryDispatch(quoted, emptyList(), emptyList(), executor(FakePort(), msg)))
        assertTrue("decision must not be called on guarded paths", states.isEmpty())
    }

    @Test fun returnsNullBelowThresholdOrOnErrorAndPropagatesCancellation() = runTest {
        val msg = "What is the capital of Vietnam?"
        val port = FakePort()
        val (lowDec, _) = decisionReturning(0.87)
        assertNull(DeskFastDispatch(lowDec).tryDispatch(msg, emptyList(), emptyList(), executor(port, msg)))
        assertTrue(port.dispatched.isEmpty())

        val (errDec, _) = decisionReturning(null, IllegalStateException("network"))
        assertNull(DeskFastDispatch(errDec).tryDispatch(msg, emptyList(), emptyList(), executor(port, msg)))

        val (cancelDec, _) = decisionReturning(null, CancellationException("stop"))
        try {
            DeskFastDispatch(cancelDec).tryDispatch(msg, emptyList(), emptyList(), executor(port, msg))
            fail("CancellationException must propagate")
        } catch (_: CancellationException) {
            assertNotNull(msg)
        }
    }
}
