package com.wangzan101.mika.core.model.decision

import com.wangzan101.mika.core.net.LocalHosts
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Serializable
enum class DecisionProtocol { Google, SystemOne }

/** Static capability and privacy metadata for known Decision models. */
data class DecisionModelSpec(
    val id: String,
    val supportsImages: Boolean,
    val supportsLowDetail: Boolean,
    val isFreeTrialLogged: Boolean,
    val maxQuestions: Int,
    val maxOptions: Int = 255,
)

/** Known model capabilities used for filtering multimodal requests and `:free` trial logging endpoints. */
object DecisionCatalog {
    const val GEMINI_DECISION_2_OR = "google/gemini-decision-2"
    const val GPT_6_LUNA_OR = "openai/gpt-6-luna-decisions"
    const val NEMOTRON_FREE_OR = "nvidia/nemotron-3.5-decision-8b:free"
    const val LINGDT_FREE_OR = "antdigital/lingdt-decision-fast-1.0:free"
    const val JEV_OR = "typesafe/jev-1.14"

    val OPEN_ROUTER_MODELS: List<String> = listOf(
        GEMINI_DECISION_2_OR,
        GPT_6_LUNA_OR,
        NEMOTRON_FREE_OR,
        LINGDT_FREE_OR,
        JEV_OR,
    )

    private val KNOWN: Map<String, DecisionModelSpec> = mapOf(
        GEMINI_DECISION_2_OR to DecisionModelSpec(
            id = GEMINI_DECISION_2_OR,
            supportsImages = true,
            supportsLowDetail = true,
            isFreeTrialLogged = false,
            maxQuestions = 255,
            maxOptions = 255,
        ),
        GPT_6_LUNA_OR to DecisionModelSpec(
            id = GPT_6_LUNA_OR,
            supportsImages = true,
            supportsLowDetail = false,
            isFreeTrialLogged = false,
            maxQuestions = 200,
            maxOptions = 255,
        ),
        NEMOTRON_FREE_OR to DecisionModelSpec(
            id = NEMOTRON_FREE_OR,
            supportsImages = false,
            supportsLowDetail = false,
            isFreeTrialLogged = true,
            maxQuestions = 255,
            maxOptions = 255,
        ),
        LINGDT_FREE_OR to DecisionModelSpec(
            id = LINGDT_FREE_OR,
            supportsImages = false,
            supportsLowDetail = false,
            isFreeTrialLogged = true,
            maxQuestions = 255,
            maxOptions = 255,
        ),
        JEV_OR to DecisionModelSpec(
            id = JEV_OR,
            supportsImages = true,
            supportsLowDetail = false,
            isFreeTrialLogged = false,
            maxQuestions = 255,
            maxOptions = 255,
        ),
        DecisionConfig.TYPE_SAFE_MODEL to DecisionModelSpec(
            id = DecisionConfig.TYPE_SAFE_MODEL,
            supportsImages = true,
            supportsLowDetail = false,
            isFreeTrialLogged = false,
            maxQuestions = 255,
            maxOptions = 255,
        ),
        DecisionConfig.GOOGLE_MODEL to DecisionModelSpec(
            id = DecisionConfig.GOOGLE_MODEL,
            supportsImages = false,
            supportsLowDetail = false,
            isFreeTrialLogged = false,
            maxQuestions = 1_000,
            maxOptions = 255,
        ),
        DecisionConfig.LEGACY_GOOGLE_MODEL to DecisionModelSpec(
            id = DecisionConfig.LEGACY_GOOGLE_MODEL,
            supportsImages = false,
            supportsLowDetail = false,
            isFreeTrialLogged = false,
            maxQuestions = 1_000,
            maxOptions = 255,
        ),
    )

    fun specOf(model: String): DecisionModelSpec {
        val trimmed = model.trim()
        KNOWN[trimmed]?.let { return it }
        return DecisionModelSpec(
            id = trimmed,
            supportsImages = false,
            supportsLowDetail = false,
            isFreeTrialLogged = trimmed.endsWith(":free", ignoreCase = true),
            maxQuestions = 200,
            maxOptions = 255,
        )
    }
}

/** Public settings without credentials. The app persists these with the key in an encrypted record. */
@Serializable
data class DecisionConfig(
    val enabled: Boolean = false,
    val endpoint: String = GOOGLE_ENDPOINT,
    val model: String = GOOGLE_MODEL,
    val protocol: DecisionProtocol = inferredProtocol(endpoint, model),
    val fallbacks: List<String> = emptyList(),
    val ultrafastSteps: Boolean = true,
    val allowFreeOnNotices: Boolean = false,
    val fastFrontDesk: Boolean = true,
) {
    companion object {
        const val GOOGLE_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/decisions"
        const val GOOGLE_MODEL = "gemini-decision-2"
        const val LEGACY_GOOGLE_MODEL = "gemini-decision-1"
        const val TYPE_SAFE_ENDPOINT = "https://api.typesafe.ai/v1/systemone"
        const val OPEN_ROUTER_ENDPOINT = "https://openrouter.ai/api/v1/decisions"
        const val LEGACY_OPEN_ROUTER_ENDPOINT = "https://openrouter.ai/api/v1/systemone"
        const val ALIYUN_TOKEN_PLAN_ENDPOINT = "https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1/systemone"
        const val NVIDIA_ENDPOINT = "https://integrate.api.nvidia.com/v1/systemone"
        const val NVIDIA_DECISIONS_ENDPOINT = "https://integrate.api.nvidia.com/v1/decisions"
        const val TYPE_SAFE_MODEL = "jev-1.14.0"
        const val OPEN_ROUTER_MODEL = "google/gemini-decision-2"
        const val ALIYUN_TOKEN_PLAN_MODEL = "decision-model"
        const val NVIDIA_MODEL = "nvidia/nemotron-3.5-decision-8b"
        const val NVIDIA_PPLX_DECIDER_MODEL = "perplexity-ai/pplx-decider-v1.3"
        val NVIDIA_DEFAULT_MODELS: List<String> = listOf(NVIDIA_MODEL, NVIDIA_PPLX_DECIDER_MODEL)

        /** Accept a complete endpoint, with cleartext HTTP limited to local services. */
        fun isValidEndpoint(endpoint: String): Boolean = endpointUrl(endpoint) != null

        fun isAiPlatformEndpoint(endpoint: String): Boolean {
            val host = endpoint.trim().toHttpUrlOrNull()?.host ?: return false
            return host.endsWith("aiplatform.googleapis.com")
        }

        fun isOpenRouterEndpoint(endpoint: String): Boolean =
            endpointUrl(endpoint)?.host?.equals("openrouter.ai", ignoreCase = true) == true

        fun isNvidiaEndpoint(endpoint: String): Boolean {
            val host = (endpointUrl(endpoint) ?: endpoint.trim().toHttpUrlOrNull())?.host ?: return false
            return host.equals("integrate.api.nvidia.com", ignoreCase = true)
        }

        fun isGoogleEndpoint(endpoint: String): Boolean {
            val url = endpointUrl(endpoint) ?: return false
            if (isAiPlatformEndpoint(endpoint)) return false
            if (isNvidiaEndpoint(endpoint)) return false
            return url.host == "generativelanguage.googleapis.com" ||
                url.encodedPath.trimEnd('/').endsWith("/v1beta/decisions")
        }

        fun inferredProtocol(endpoint: String, model: String): DecisionProtocol {
            val m = model.trim()
            return if (m == GOOGLE_MODEL || m == LEGACY_GOOGLE_MODEL || isGoogleEndpoint(endpoint)) {
                DecisionProtocol.Google
            } else {
                DecisionProtocol.SystemOne
            }
        }

        internal fun endpointUrl(endpoint: String): HttpUrl? {
            val text = endpoint.trim()
            if (text.any { it.isWhitespace() || it.isISOControl() }) return null
            return text.toHttpUrlOrNull()?.takeIf {
                it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null &&
                    (it.isHttps || LocalHosts.isLocal(it.host))
            }
        }
    }
}
