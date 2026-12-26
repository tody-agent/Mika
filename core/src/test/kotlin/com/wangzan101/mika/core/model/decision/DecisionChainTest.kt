package com.wangzan101.mika.core.model.decision

import com.wangzan101.mika.core.model.ModelError
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DecisionChainTest {
    private val q = mapOf("ok" to DecisionQuestion.Noul("Is it ok?"))

    private fun member(
        id: String,
        handler: suspend (DecisionState, Map<String, DecisionQuestion>, DecisionCallOptions) -> DecisionResult,
    ) = DecisionChain.Member(
        modelId = id,
        spec = DecisionCatalog.specOf(id),
        client = object : DecisionModel {
            override suspend fun choose(
                state: kotlinx.serialization.json.JsonElement,
                instructions: String,
                options: Map<String, String>,
                applicability: String?,
            ): DecisionChoice = DecisionChoice(options.keys.first(), 0.9, 0.9)

            override suspend fun evaluate(
                state: DecisionState,
                questions: Map<String, DecisionQuestion>,
                options: DecisionCallOptions,
            ): DecisionResult = handler(state, questions, options)
        },
    )

    @Test fun filtersByMultimodalAndFreeTrialLoggedAndThrowsWhenNoneEligible() = runBlocking {
        val calls = mutableListOf<String>()
        val chain = DecisionChain(
            listOf(
                member(DecisionCatalog.NEMOTRON_FREE_OR) { _, _, _ ->
                    calls += "nemotron"
                    DecisionResult(mapOf("ok" to DecisionAnswer.Noul(0.9)), "nemotron")
                },
                member(DecisionCatalog.GEMINI_DECISION_2_OR) { _, _, _ ->
                    calls += "gemini"
                    DecisionResult(mapOf("ok" to DecisionAnswer.Noul(0.8)), "gemini")
                },
            ),
        )
        assertTrue(chain.supports(multimodal = true, disallowFreeTrialLogged = true))
        val imgRes = chain.evaluate(DecisionState.Multimodal("check", listOf(DecisionImage("AAAA"))), q)
        assertEquals("gemini", imgRes.modelUsed)
        assertEquals(listOf("gemini"), calls)

        val noticeRes = chain.evaluate(
            DecisionState.Json(JsonPrimitive("notice")),
            q,
            DecisionCallOptions(disallowFreeTrialLogged = true),
        )
        assertEquals("gemini", noticeRes.modelUsed)
        assertEquals(listOf("gemini", "gemini"), calls)

        val freeOnly = DecisionChain(listOf(member(DecisionCatalog.NEMOTRON_FREE_OR) { _, _, _ -> error("unreachable") }))
        assertFalse(freeOnly.supports(multimodal = true))
        assertFalse(freeOnly.supports(disallowFreeTrialLogged = true))
        try {
            freeOnly.evaluate(DecisionState.Json(JsonPrimitive("private")), q, DecisionCallOptions(disallowFreeTrialLogged = true))
            fail("Expected NoEligibleModel")
        } catch (_: DecisionError.NoEligibleModel) {
        }
    }

    @Test fun coolsDownAfterRateLimitOrTwoTransientFailuresAndRecoversAfterCooldown() = runBlocking {
        var now = 1_000L
        var m1Calls = 0
        var m1Behavior: () -> DecisionResult = { throw ModelError.RateLimited(null) }
        val chain = DecisionChain(
            listOf(
                member(DecisionCatalog.GEMINI_DECISION_2_OR) { _, _, _ -> m1Calls++; m1Behavior() },
                member(DecisionCatalog.GPT_6_LUNA_OR) { _, _, _ ->
                    DecisionResult(mapOf("ok" to DecisionAnswer.Noul(0.9)), DecisionCatalog.GPT_6_LUNA_OR)
                },
            ),
            clock = { now },
            cooldownMs = 60_000L,
        )

        val first = chain.evaluate(DecisionState.Json(JsonPrimitive("a")), q)
        assertEquals(DecisionCatalog.GPT_6_LUNA_OR, first.modelUsed)
        assertEquals(1, m1Calls)

        // Still cooling down: m1 is skipped
        val second = chain.evaluate(DecisionState.Json(JsonPrimitive("b")), q)
        assertEquals(DecisionCatalog.GPT_6_LUNA_OR, second.modelUsed)
        assertEquals(1, m1Calls)

        // Cooldown expired: m1 retried and recovers
        now += 60_000L
        m1Behavior = { DecisionResult(mapOf("ok" to DecisionAnswer.Noul(0.95)), DecisionCatalog.GEMINI_DECISION_2_OR) }
        val third = chain.evaluate(DecisionState.Json(JsonPrimitive("c")), q)
        assertEquals(DecisionCatalog.GEMINI_DECISION_2_OR, third.modelUsed)
        assertEquals(2, m1Calls)

        // Two consecutive 500s trigger cooldown; single 500 does not
        m1Behavior = { throw DecisionError.Http(500) }
        chain.evaluate(DecisionState.Json(JsonPrimitive("d")), q)
        assertEquals(3, m1Calls)
        chain.evaluate(DecisionState.Json(JsonPrimitive("e")), q)
        assertEquals(4, m1Calls)
        chain.evaluate(DecisionState.Json(JsonPrimitive("f")), q)
        assertEquals(4, m1Calls)
    }

    @Test fun fallsThroughOnAllRefusalAndFailsFastOnAuthOrQuota() = runBlocking {
        var calls = 0
        val refusalChain = DecisionChain(
            listOf(
                member(DecisionCatalog.GEMINI_DECISION_2_OR) { _, _, _ ->
                    calls++
                    DecisionResult(mapOf("ok" to DecisionAnswer.Refusal), "m1")
                },
                member(DecisionCatalog.GPT_6_LUNA_OR) { _, _, _ ->
                    calls++
                    DecisionResult(mapOf("ok" to DecisionAnswer.Noul(0.88)), "m2")
                },
            ),
        )
        assertEquals("m2", refusalChain.evaluate(DecisionState.Json(JsonPrimitive("x")), q).modelUsed)
        assertEquals(2, calls)

        for (fatal in listOf(ModelError.Auth(), ModelError.QuotaExceeded())) {
            var triedSecond = false
            val authChain = DecisionChain(
                listOf(
                    member(DecisionCatalog.GEMINI_DECISION_2_OR) { _, _, _ -> throw fatal },
                    member(DecisionCatalog.GPT_6_LUNA_OR) { _, _, _ ->
                        triedSecond = true
                        DecisionResult(mapOf("ok" to DecisionAnswer.Noul(0.9)), "m2")
                    },
                ),
            )
            try {
                authChain.evaluate(DecisionState.Json(JsonPrimitive("x")), q)
                fail("Expected fast failure for $fatal")
            } catch (e: ModelError) {
                assertEquals(fatal::class, e::class)
            }
            assertFalse(triedSecond)
        }
    }
}
