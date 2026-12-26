package com.wangzan101.mika.core.model.decision

import kotlinx.serialization.json.JsonElement

/** Base64-encoded JPEG image supplied in a multimodal decision state. */
data class DecisionImage(val base64Jpeg: String, val lowDetail: Boolean = false)

/** State input passed to a unified [DecisionModel.evaluate] call. */
sealed interface DecisionState {
    data class Json(val value: JsonElement) : DecisionState
    data class Multimodal(val text: String, val images: List<DecisionImage>) : DecisionState
}

/** Typed question specification shared across Google and OpenRouter/SystemOne Decisions APIs. */
sealed interface DecisionQuestion {
    val instructions: String

    data class Noul(
        override val instructions: String,
        val trueCriteria: String? = null,
        val falseCriteria: String? = null,
    ) : DecisionQuestion

    data class Choice(
        override val instructions: String,
        val criteria: Map<String, String>,
    ) : DecisionQuestion

    data class Score(
        override val instructions: String,
        val levels: List<String>,
    ) : DecisionQuestion
}

/** Calibrated answer returned by a Decisions API endpoint. */
sealed interface DecisionAnswer {
    val confidence: Double?

    data class Noul(
        val noul: Double,
        override val confidence: Double? = null,
    ) : DecisionAnswer

    data class Choice(
        val choice: String,
        val probabilities: Map<String, Double>,
        override val confidence: Double? = null,
    ) : DecisionAnswer

    data class Score(
        val score: String,
        val probabilities: Map<String, Double>,
        override val confidence: Double? = null,
    ) : DecisionAnswer

    data object Refusal : DecisionAnswer {
        override val confidence: Double? = null
    }
}

/** Evaluated answer map together with the model identifier that answered. */
data class DecisionResult(
    val answers: Map<String, DecisionAnswer>,
    val modelUsed: String = "",
)

/** Per-call privacy/capability flags enforced by adapters and [DecisionChain]. */
data class DecisionCallOptions(
    val disallowFreeTrialLogged: Boolean = false,
)

/** A bounded judgment over options supplied by the caller; it never generates or executes actions. */
fun interface DecisionModel {
    suspend fun choose(
        state: JsonElement,
        instructions: String,
        options: Map<String, String>,
        applicability: String?,
    ): DecisionChoice

    suspend fun evaluate(
        state: DecisionState,
        questions: Map<String, DecisionQuestion>,
        options: DecisionCallOptions = DecisionCallOptions(),
    ): DecisionResult = throw DecisionError.InvalidRequest()
}

/** [probability] is the chosen option's probability, not the distribution's confidence statistic. */
data class DecisionChoice(val choice: String, val probability: Double, val applicable: Double? = null)

object DecisionPolicy {
    const val MIN_PROBABILITY = 0.85
    const val MIN_APPLICABLE = 0.85
}

/** Fixed messages only: provider replies and transport exceptions can contain request content or keys. */
sealed class DecisionError(message: String) : Exception(message) {
    class InvalidRequest : DecisionError("决策请求配置无效")
    class InvalidResponse : DecisionError("决策模型返回了无效的选择或概率")
    class Network : DecisionError("决策模型网络连接失败或请求超时")
    class Http(val status: Int) : DecisionError("决策模型请求失败(HTTP $status)")
    class NoEligibleModel : DecisionError("没有满足当前请求能力的决策模型")
}
