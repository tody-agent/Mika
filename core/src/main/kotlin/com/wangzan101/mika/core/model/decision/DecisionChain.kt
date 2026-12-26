package com.wangzan101.mika.core.model.decision

import com.wangzan101.mika.core.model.ModelError
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import java.util.concurrent.ConcurrentHashMap

/**
 * Waterfall chain across ordered decision models sharing an endpoint/key.
 * Filters ineligible members (multimodal, free-trial logging, question count, cooldown),
 * fails over on transient errors or all-refusal replies, and fails fast on Auth/QuotaExceeded.
 */
class DecisionChain(
    val members: List<Member>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cooldownMs: Long = 60_000L,
) : DecisionModel {
    data class Member(
        val modelId: String,
        val spec: DecisionModelSpec,
        val client: DecisionModel,
    )

    private data class Health(
        val cooldownUntilMs: Long = 0L,
        val consecutiveTransientFailures: Int = 0,
    )

    private val health = ConcurrentHashMap<String, Health>()

    init {
        require(members.isNotEmpty()) { "DecisionChain requires at least one member" }
    }

    val primary: DecisionModel get() = members.first().client

    fun supports(multimodal: Boolean = false, disallowFreeTrialLogged: Boolean = false): Boolean =
        members.any { m ->
            (!multimodal || m.spec.supportsImages) &&
                (!disallowFreeTrialLogged || !m.spec.isFreeTrialLogged)
        }

    override suspend fun choose(
        state: JsonElement,
        instructions: String,
        options: Map<String, String>,
        applicability: String?,
    ): DecisionChoice {
        val needed = if (applicability != null) 2 else 1
        val eligible = eligibleMembers(multimodal = false, disallowFreeTrialLogged = false, questionCount = needed)
        var lastError: Exception? = null
        for (m in eligible) {
            try {
                val choice = m.client.choose(state, instructions, options, applicability)
                markSuccess(m.modelId)
                return choice
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelError.Auth) {
                throw e
            } catch (e: ModelError.QuotaExceeded) {
                throw e
            } catch (e: ModelError.ProactiveBudgetExceeded) {
                throw e
            } catch (e: Exception) {
                if (!shouldFallback(m.modelId, e)) throw e
                lastError = e
            }
        }
        throw lastError ?: DecisionError.NoEligibleModel()
    }

    override suspend fun evaluate(
        state: DecisionState,
        questions: Map<String, DecisionQuestion>,
        options: DecisionCallOptions,
    ): DecisionResult {
        val multimodal = state is DecisionState.Multimodal
        val eligible = eligibleMembers(multimodal, options.disallowFreeTrialLogged, questions.size)
        var lastError: Exception? = null
        var lastResult: DecisionResult? = null
        for ((index, m) in eligible.withIndex()) {
            try {
                val raw = m.client.evaluate(state, questions, options)
                val result = if (raw.modelUsed.isBlank()) raw.copy(modelUsed = m.modelId) else raw
                markSuccess(m.modelId)
                val allRefusal = result.answers.isNotEmpty() && result.answers.values.all { it is DecisionAnswer.Refusal }
                if (allRefusal && index < eligible.lastIndex) {
                    lastResult = result
                    continue
                }
                return result
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelError.Auth) {
                throw e
            } catch (e: ModelError.QuotaExceeded) {
                throw e
            } catch (e: ModelError.ProactiveBudgetExceeded) {
                throw e
            } catch (e: Exception) {
                if (!shouldFallback(m.modelId, e)) throw e
                lastError = e
            }
        }
        if (lastResult != null) return lastResult
        throw lastError ?: DecisionError.NoEligibleModel()
    }

    private fun eligibleMembers(
        multimodal: Boolean,
        disallowFreeTrialLogged: Boolean,
        questionCount: Int,
    ): List<Member> {
        val now = clock()
        val eligible = members.filter { m ->
            (!multimodal || m.spec.supportsImages) &&
                (!disallowFreeTrialLogged || !m.spec.isFreeTrialLogged) &&
                questionCount <= m.spec.maxQuestions &&
                now >= (health[m.modelId]?.cooldownUntilMs ?: 0L)
        }
        if (eligible.isEmpty()) throw DecisionError.NoEligibleModel()
        return eligible
    }

    private fun markSuccess(modelId: String) {
        health.remove(modelId)
    }

    private fun shouldFallback(modelId: String, error: Exception): Boolean = when {
        error is ModelError.RateLimited -> {
            health[modelId] = Health(cooldownUntilMs = clock() + cooldownMs, consecutiveTransientFailures = 0)
            true
        }
        error is ModelError.ModelNotAvailable -> true
        error is DecisionError.Network -> {
            recordTransient(modelId)
            true
        }
        error is DecisionError.Http && (error.status >= 500 || error.status == 404 || error.status == 400) -> {
            recordTransient(modelId)
            true
        }
        else -> false
    }

    private fun recordTransient(modelId: String) {
        health.compute(modelId) { _, prev ->
            val failures = (prev?.consecutiveTransientFailures ?: 0) + 1
            if (failures >= 2) Health(cooldownUntilMs = clock() + cooldownMs, consecutiveTransientFailures = 0)
            else Health(cooldownUntilMs = prev?.cooldownUntilMs ?: 0L, consecutiveTransientFailures = failures)
        }
    }
}
