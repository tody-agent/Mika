package com.wangzan101.mika.core.learn.replay

import com.wangzan101.mika.core.action.ActionExecutor
import com.wangzan101.mika.core.action.ActionRecorder
import com.wangzan101.mika.core.agent.ContextBuilder
import com.wangzan101.mika.core.agent.FakeModel
import com.wangzan101.mika.core.agent.LearnGate
import com.wangzan101.mika.core.agent.RouteReplay
import com.wangzan101.mika.core.agent.RunOutcome
import com.wangzan101.mika.core.agent.StepTrack
import com.wangzan101.mika.core.agent.TaskState
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.decision.DecisionAnswer
import com.wangzan101.mika.core.model.decision.DecisionCallOptions
import com.wangzan101.mika.core.model.decision.DecisionModel
import com.wangzan101.mika.core.model.decision.DecisionQuestion
import com.wangzan101.mika.core.model.decision.DecisionResult
import com.wangzan101.mika.core.model.decision.DecisionState
import com.wangzan101.mika.core.run.record.RunSink
import com.wangzan101.mika.core.safety.guard.OperationGuards
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteMatcherPrefixTest {
    private val homeA = Anchors("com.shop", listOf("Home", "Search"))
    private val searchA = Anchors("com.shop", listOf("Query", "Go"))
    private val shopSteps = listOf(
        RouteStep("phone_launch_app", """{"package":"com.shop"}""", null, Anchors(null, emptyList()), homeA),
        RouteStep("phone_tap", "{}", Selector("button", "Search", "id/search", listOf(0, 0, 100, 100), 0, true), homeA, searchA),
        RouteStep("phone_type_text", """{"text":"{1}"}""", Selector("edit", "", "id/query", listOf(0, 100, 900, 200), 0, true), searchA, searchA),
        RouteStep("phone_tap", "{}", Selector("button", "Sort", "id/sort", listOf(0, 200, 200, 260), 0, true), searchA, searchA),
    )
    private val shopRoute = Route("r_shop", "在商城搜索{1}并排序", 1, listOf("com.shop"), emptyMap(), shopSteps, lastUsedMs = 0)

    private fun prefixDecision(pick: String = "prefix_0", prob: Double = 0.94, app: Double = 0.95): Pair<DecisionModel, MutableList<DecisionState>> {
        val seen = mutableListOf<DecisionState>()
        val dec = object : DecisionModel {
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
                seen += state
                return DecisionResult(
                    mapOf(
                        "prefix" to DecisionAnswer.Choice(pick, mapOf(pick to prob)),
                        "applicable" to DecisionAnswer.Noul(app),
                    ),
                    "google/gemini-decision-2",
                )
            }
        }
        return dec to seen
    }

    private val shopKnowledge = com.wangzan101.mika.core.learn.knowledge.KnowledgeStore(
        listOf(
            com.wangzan101.mika.core.learn.knowledge.KnowledgeEntry(
                "shop", "shop", com.wangzan101.mika.core.learn.knowledge.Surface.Android,
                listOf("com.shop"), emptyList(), listOf("商城"), null, "", "",
            ),
            com.wangzan101.mika.core.learn.knowledge.KnowledgeEntry(
                "notes", "notes", com.wangzan101.mika.core.learn.knowledge.Surface.Android,
                listOf("com.notes"), emptyList(), listOf("备忘录"), null, "", "",
            ),
        ),
    )

    @Test fun extractsSearchVerbAndQuotedPrefixBeforeChatFallback() = runTest {
        val m = FakeModel()
        val (dec, seen) = prefixDecision()
        val events = mutableListOf<String>()
        val choice = RouteMatcher(m, MemRoutes(shopRoute), shopKnowledge, dec, events::add)
            .choose("打开商城搜索 matcha tea 然后看看最便宜的")
        assertNotNull(choice)
        assertTrue(choice!!.isPartialPrefix)
        assertEquals(3, choice.route.steps.size)
        assertEquals(listOf("matcha tea"), choice.slots)
        assertTrue("chat model must not be called", m.requests.isEmpty())
        assertEquals(listOf("prefix_selected"), events)
        val stateJson = (seen.single() as DecisionState.Json).value.jsonObject
        val bound = stateJson["prefixes"]!!.jsonObject["prefix_0"]!!.jsonObject["boundQuery"]!!.jsonPrimitive.content
        assertEquals("matcha tea", bound)

        val (decQuoted, _) = prefixDecision()
        val quotedChoice = RouteMatcher(FakeModel(), MemRoutes(shopRoute), shopKnowledge, decQuoted)
            .choose("""打开商城搜索「usb-c hub」并对比""")
        assertEquals(listOf("usb-c hub"), quotedChoice!!.slots)
        assertTrue(quotedChoice.isPartialPrefix)
    }

    @Test fun truncatesBeforeIrreversibleTapInPrefix() = runTest {
        val unsafeSteps = listOf(
            RouteStep("phone_launch_app", """{"package":"com.shop"}""", null, Anchors(null, emptyList()), homeA),
            RouteStep("phone_tap", "{}", Selector("button", "Delete all", "id/del", listOf(0, 0, 100, 100), 0, true), homeA, searchA),
        )
        val unsafeRoute = shopRoute.copy(id = "r_unsafe", steps = unsafeSteps)
        val (dec, seen) = prefixDecision()
        val choice = RouteMatcher(FakeModel(), MemRoutes(unsafeRoute), shopKnowledge, dec)
            .choose("在商城搜索 matcha tea 然后看看")
        assertNull(choice)
        assertTrue("decision must not even be called when <2 safe steps remain", seen.isEmpty())
    }

    @Test fun partialPrefixReplayNeverMutatesParentRouteAndSkipsRecoveryOnComplete() = runTest {
        val full = Notes.route()
        val tools = toolDispatcher(Notes.screen()).also { it.captureTargets = true }
        val executor = ActionExecutor(tools, OperationGuards(), null, gate = {}, recorder = ActionRecorder(RunSink.NONE))
        val routeStoreWithPrefix = MemRoutes(full)
        val prefixMatcher = RouteMatcher(
            FakeModel(),
            routeStoreWithPrefix,
            shopKnowledge,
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
                ): DecisionResult = DecisionResult(
                    mapOf(
                        "prefix" to DecisionAnswer.Choice("prefix_0", mapOf("prefix_0" to 0.95)),
                        "applicable" to DecisionAnswer.Noul(0.95),
                    ),
                    "google/gemini-decision-2",
                )
            },
        )
        val track = StepTrack()
        val prefixReplay = RouteReplay(prefixMatcher, tools, gate = {}, show = {}, emit = {}, clock = { 100L })
        val place = prefixReplay.run("在备忘录里写今天天气不错然后加个标签", mutableListOf(), executor, ContextBuilder(), track)
        assertNotNull(place)
        assertTrue("partial prefix completed should keep ultrafast eligible", track.ultrafastEligible())
        assertEquals(setOf("com.notes"), prefixReplay.lastPackages)
        prefixReplay.noteResult(TaskState.Succeeded("ok"), RunOutcome.Done)
        val after = routeStoreWithPrefix.all().single()
        assertEquals("parent successes untouched", 0, after.successes)
        assertEquals("parent misses untouched", 0, after.consecutiveMisses)
        assertEquals("parent disabled untouched", false, after.disabled)

        // Diverged partial prefix also leaves parent stats untouched and marks recovery.
        val brokenScreen = Notes.screen().apply { links.clear() }
        val brokenTools = toolDispatcher(brokenScreen).also { it.captureTargets = true }
        val brokenExec = ActionExecutor(brokenTools, OperationGuards(), null, gate = {}, recorder = ActionRecorder(RunSink.NONE))
        val trackDiverged = StepTrack()
        val brokenReplay = RouteReplay(prefixMatcher, brokenTools, gate = {}, show = {}, emit = {}, clock = { 100L })
        brokenReplay.run("在备忘录里写今天天气不错然后加个标签", mutableListOf(), brokenExec, ContextBuilder(), trackDiverged)
        val afterDiverged = routeStoreWithPrefix.all().single()
        assertEquals("parent misses untouched on diverged prefix", 0, afterDiverged.consecutiveMisses)
        assertEquals("parent disabled untouched on diverged prefix", false, afterDiverged.disabled)
        assertTrue("diverged prefix marks recovery", !trackDiverged.ultrafastEligible())
    }
}
