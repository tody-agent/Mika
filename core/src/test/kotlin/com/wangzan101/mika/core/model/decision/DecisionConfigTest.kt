package com.wangzan101.mika.core.model.decision

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DecisionConfigTest {
    @Test fun defaultsAreOptInAndContainNoCredentials() {
        val config = DecisionConfig()
        assertFalse(config.enabled)
        assertEquals(DecisionProtocol.Google, config.protocol)
        assertEquals(DecisionConfig.GOOGLE_ENDPOINT, config.endpoint)
        assertEquals(DecisionConfig.GOOGLE_MODEL, config.model)
        assertTrue(DecisionConfig.isValidEndpoint(config.endpoint))
        assertTrue(DecisionConfig.isValidEndpoint(DecisionConfig.TYPE_SAFE_ENDPOINT))
        assertTrue(DecisionConfig.isValidEndpoint(DecisionConfig.OPEN_ROUTER_ENDPOINT))
        assertTrue(DecisionConfig.isValidEndpoint(DecisionConfig.ALIYUN_TOKEN_PLAN_ENDPOINT))
        assertFalse(Json.encodeToString(config).contains("apiKey", ignoreCase = true))
    }

    @Test fun endpointsAllowHttpsAndLocalServicesButNotEmbeddedCredentials() {
        listOf(
            "https://decision.example/v1/systemone",
            "http://localhost:8080/v1/systemone",
            "http://127.0.0.1:8080/v1/systemone",
            "http://[::1]:8080/v1/systemone",
            "http://192.168.1.5:8080/decide",
        ).forEach { assertTrue(it, DecisionConfig.isValidEndpoint(it)) }
        listOf(
            "", "not a url", "file:///tmp/model", "http://api.typesafe.ai/v1/systemone",
            "https://user:secret@decision.example/v1/systemone",
            "https://decision.example/v1/systemone?key=secret",
            "https://decision.example/v1/systemone#secret",
            "https://decision.example/v1/\nsystemone",
        ).forEach { assertFalse(it, DecisionConfig.isValidEndpoint(it)) }
    }

    @Test fun protocolInferenceDistinguishesGoogleAndSystemOne() {
        assertEquals(DecisionProtocol.Google, DecisionConfig().protocol)
        assertEquals(
            DecisionProtocol.SystemOne,
            DecisionConfig(endpoint = DecisionConfig.TYPE_SAFE_ENDPOINT, model = DecisionConfig.TYPE_SAFE_MODEL).protocol,
        )
        assertEquals(
            DecisionProtocol.SystemOne,
            DecisionConfig(endpoint = DecisionConfig.OPEN_ROUTER_ENDPOINT, model = DecisionConfig.OPEN_ROUTER_MODEL).protocol,
        )
        assertEquals(
            DecisionProtocol.SystemOne,
            DecisionConfig(endpoint = DecisionConfig.ALIYUN_TOKEN_PLAN_ENDPOINT, model = DecisionConfig.ALIYUN_TOKEN_PLAN_MODEL).protocol,
        )
        assertFalse(DecisionConfig.isGoogleEndpoint(DecisionConfig.ALIYUN_TOKEN_PLAN_ENDPOINT))
        assertEquals(
            DecisionProtocol.Google,
            DecisionConfig.inferredProtocol("http://127.0.0.1:8080/v1beta/decisions", "custom-model"),
        )
        assertEquals(
            DecisionProtocol.Google,
            DecisionConfig.inferredProtocol("https://generativelanguage.googleapis.com/v1beta/custom", "other-model"),
        )
        assertEquals(
            DecisionProtocol.Google,
            DecisionConfig.inferredProtocol("https://proxy.example/decide", DecisionConfig.GOOGLE_MODEL),
        )
        assertEquals(
            DecisionProtocol.Google,
            DecisionConfig.inferredProtocol("https://proxy.example/decide", DecisionConfig.LEGACY_GOOGLE_MODEL),
        )
        assertFalse(DecisionConfig.isGoogleEndpoint("https://openrouter.ai/api/v1/decisions"))
        assertTrue(DecisionConfig.isOpenRouterEndpoint("https://openrouter.ai/api/v1/decisions"))
        assertTrue(DecisionConfig.isOpenRouterEndpoint("https://openrouter.ai/api/v1/systemone"))
        assertFalse(DecisionConfig.isOpenRouterEndpoint(DecisionConfig.GOOGLE_ENDPOINT))
        assertEquals("https://openrouter.ai/api/v1/decisions", DecisionConfig.OPEN_ROUTER_ENDPOINT)
        assertEquals("google/gemini-decision-2", DecisionConfig.OPEN_ROUTER_MODEL)
        assertEquals("gemini-decision-2", DecisionConfig.GOOGLE_MODEL)
        assertEquals("gemini-decision-1", DecisionConfig.LEGACY_GOOGLE_MODEL)
        val decodedLegacy = Json.decodeFromString<DecisionConfig>(
            """{"enabled":true,"endpoint":"https://api.typesafe.ai/v1/systemone","model":"jev-1.14.0"}""",
        )
        assertEquals(DecisionProtocol.SystemOne, decodedLegacy.protocol)
        assertEquals(emptyList<String>(), decodedLegacy.fallbacks)
        assertTrue(decodedLegacy.ultrafastSteps)
        assertFalse(decodedLegacy.allowFreeOnNotices)
        assertTrue(decodedLegacy.fastFrontDesk)
        assertEquals(DecisionProtocol.Google, Json.decodeFromString<DecisionConfig>("{}").protocol)
    }

    @Test fun catalogSpecsReflectCapabilitiesAndFreeTrialLogging() {
        val geminiOr = DecisionCatalog.specOf(DecisionCatalog.GEMINI_DECISION_2_OR)
        assertTrue(geminiOr.supportsImages)
        assertTrue(geminiOr.supportsLowDetail)
        assertFalse(geminiOr.isFreeTrialLogged)
        assertEquals(255, geminiOr.maxQuestions)

        val luna = DecisionCatalog.specOf(DecisionCatalog.GPT_6_LUNA_OR)
        assertTrue(luna.supportsImages)
        assertFalse(luna.supportsLowDetail)
        assertFalse(luna.isFreeTrialLogged)
        assertEquals(200, luna.maxQuestions)

        val nemotron = DecisionCatalog.specOf(DecisionCatalog.NEMOTRON_FREE_OR)
        assertFalse(nemotron.supportsImages)
        assertTrue(nemotron.isFreeTrialLogged)

        val lingdt = DecisionCatalog.specOf(DecisionCatalog.LINGDT_FREE_OR)
        assertFalse(lingdt.supportsImages)
        assertTrue(lingdt.isFreeTrialLogged)

        val customFree = DecisionCatalog.specOf("vendor/custom-model:free")
        assertFalse(customFree.supportsImages)
        assertTrue(customFree.isFreeTrialLogged)
        assertEquals(200, customFree.maxQuestions)

        val geminiDirect = DecisionCatalog.specOf(DecisionConfig.GOOGLE_MODEL)
        assertFalse(geminiDirect.supportsImages)
        assertFalse(geminiDirect.isFreeTrialLogged)
        assertEquals(1000, geminiDirect.maxQuestions)

        assertEquals(
            listOf(
                DecisionCatalog.GEMINI_DECISION_2_OR,
                DecisionCatalog.GPT_6_LUNA_OR,
                DecisionCatalog.NEMOTRON_FREE_OR,
                DecisionCatalog.LINGDT_FREE_OR,
                DecisionCatalog.JEV_OR,
            ),
            DecisionCatalog.OPEN_ROUTER_MODELS,
        )
    }

    @Test fun aliyunTokenPlanPresetConstantsAreStable() {
        assertEquals(
            "https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1/systemone",
            DecisionConfig.ALIYUN_TOKEN_PLAN_ENDPOINT,
        )
        assertEquals("decision-model", DecisionConfig.ALIYUN_TOKEN_PLAN_MODEL)
    }

    @Test fun aiPlatformEndpointsAreNotAllowedForGoogleDecisionsApi() {
        assertTrue(DecisionConfig.isGoogleEndpoint(DecisionConfig.GOOGLE_ENDPOINT))
        assertFalse(DecisionConfig.isAiPlatformEndpoint(DecisionConfig.GOOGLE_ENDPOINT))
        listOf(
            "https://aiplatform.googleapis.com/v1/decisions",
            "https://us-central1-aiplatform.googleapis.com/v1/projects/p/locations/us-central1/publishers/google/models/gemini-decision-1:decide",
            "https://europe-west4-aiplatform.googleapis.com/v1beta/decisions",
        ).forEach { endpoint ->
            assertTrue(endpoint, DecisionConfig.isAiPlatformEndpoint(endpoint))
            assertFalse(endpoint, DecisionConfig.isGoogleEndpoint(endpoint))
        }
    }

    @Test fun nvidiaEndpointsValidateAndInferSystemOneProtocol() {
        assertTrue(DecisionConfig.isValidEndpoint(DecisionConfig.NVIDIA_ENDPOINT))
        assertTrue(DecisionConfig.isValidEndpoint(DecisionConfig.NVIDIA_DECISIONS_ENDPOINT))
        assertTrue(DecisionConfig.isNvidiaEndpoint(DecisionConfig.NVIDIA_ENDPOINT))
        assertTrue(DecisionConfig.isNvidiaEndpoint(DecisionConfig.NVIDIA_DECISIONS_ENDPOINT))
        assertFalse(DecisionConfig.isGoogleEndpoint(DecisionConfig.NVIDIA_ENDPOINT))
        assertFalse(DecisionConfig.isGoogleEndpoint(DecisionConfig.NVIDIA_DECISIONS_ENDPOINT))
        assertEquals(
            DecisionProtocol.SystemOne,
            DecisionConfig.inferredProtocol(DecisionConfig.NVIDIA_ENDPOINT, DecisionConfig.NVIDIA_MODEL),
        )
        assertEquals(
            DecisionProtocol.SystemOne,
            DecisionConfig.inferredProtocol(DecisionConfig.NVIDIA_DECISIONS_ENDPOINT, DecisionConfig.NVIDIA_PPLX_DECIDER_MODEL),
        )
    }
}
