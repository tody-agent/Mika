package com.wangzan101.mika.ui

import com.wangzan101.mika.core.model.decision.DecisionAnswer
import com.wangzan101.mika.core.model.decision.DecisionCallOptions
import com.wangzan101.mika.core.model.decision.DecisionCatalog
import com.wangzan101.mika.core.model.decision.DecisionChoice
import com.wangzan101.mika.core.model.decision.DecisionConfig
import com.wangzan101.mika.core.model.decision.DecisionModel
import com.wangzan101.mika.core.model.decision.DecisionProtocol
import com.wangzan101.mika.core.model.decision.DecisionQuestion
import com.wangzan101.mika.core.model.decision.DecisionResult
import com.wangzan101.mika.core.model.decision.DecisionState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import com.wangzan101.mika.settings.AesGcmKeyCipher
import com.wangzan101.mika.settings.DecisionSettings
import com.wangzan101.mika.settings.ProviderKeyRotation
import com.wangzan101.mika.settings.ui.JevKeyInput
import com.wangzan101.mika.settings.ui.JevPreset
import com.wangzan101.mika.settings.ui.initialDecisionDraft
import com.wangzan101.mika.settings.ui.models.ModelsCopy
import com.wangzan101.mika.settings.ui.probeDecisionConnection
import com.wangzan101.mika.settings.ui.testDecisionConnection

class JevSettingsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val aes = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test fun connectionProbeOnlySendsTheFixedSyntheticInputAndChecksItsAnswer() = runTest {
        var called = false
        val model = DecisionModel { state, instructions, options, applicability ->
            called = true
            assertEquals(JsonPrimitive("Hello!"), state)
            assertEquals("Classify this synthetic test message.", instructions)
            assertEquals(mapOf("greeting" to "A greeting", "other" to "Anything else"), options)
            assertNull(applicability)
            DecisionChoice("greeting", 0.9)
        }
        assertTrue(testDecisionConnection(model))
        assertTrue(called)
        assertFalse(testDecisionConnection(DecisionModel { _, _, _, _ -> DecisionChoice("other", 0.9) }))

        val fallbackModel = object : DecisionModel {
            override suspend fun choose(
                state: kotlinx.serialization.json.JsonElement,
                instructions: String,
                options: Map<String, String>,
                applicability: String?,
            ) = DecisionChoice("greeting", 0.9)

            override suspend fun evaluate(
                state: DecisionState,
                questions: Map<String, DecisionQuestion>,
                options: DecisionCallOptions,
            ) = DecisionResult(
                mapOf("choice" to DecisionAnswer.Choice("greeting", mapOf("greeting" to 0.95, "other" to 0.05))),
                modelUsed = DecisionCatalog.GPT_6_LUNA_OR,
            )
        }
        val outcome = probeDecisionConnection(fallbackModel, DecisionCatalog.GEMINI_DECISION_2_OR)
        assertTrue(outcome.ok)
        assertTrue(outcome.usedFallback)
        assertEquals(DecisionCatalog.GPT_6_LUNA_OR, outcome.modelUsed)
    }

    @Test fun presetsKeepExactProviderModelIdentifiersAndRecognizeCustomConfiguration() {
        assertEquals(JevPreset.Google, JevPreset.entries.first())
        assertEquals(JevPreset.Google, JevPreset.of(DecisionConfig()))
        assertEquals(JevPreset.Google, JevPreset.of(DecisionConfig(model = DecisionConfig.LEGACY_GOOGLE_MODEL)))
        assertEquals(JevPreset.TypeSafe, JevPreset.of(DecisionConfig(endpoint = DecisionConfig.TYPE_SAFE_ENDPOINT,
            model = DecisionConfig.TYPE_SAFE_MODEL)))
        assertEquals(JevPreset.OpenRouter, JevPreset.of(DecisionConfig(endpoint = DecisionConfig.OPEN_ROUTER_ENDPOINT,
            model = DecisionConfig.OPEN_ROUTER_MODEL)))
        DecisionCatalog.OPEN_ROUTER_MODELS.forEach { orModel ->
            assertEquals(orModel, JevPreset.OpenRouter, JevPreset.of(DecisionConfig(
                endpoint = DecisionConfig.OPEN_ROUTER_ENDPOINT,
                model = orModel,
            )))
        }
        assertEquals(JevPreset.OpenRouter, JevPreset.of(DecisionConfig(
            endpoint = DecisionConfig.LEGACY_OPEN_ROUTER_ENDPOINT,
            model = DecisionCatalog.JEV_OR,
        )))
        // 双字段都匹配 → 命中新预设
        assertEquals(JevPreset.AliyunTokenPlan, JevPreset.of(DecisionConfig(
            endpoint = DecisionConfig.ALIYUN_TOKEN_PLAN_ENDPOINT,
            model = DecisionConfig.ALIYUN_TOKEN_PLAN_MODEL)))
        // 只换端点（模型仍为默认 Google 模型）→ 回落 Custom
        assertEquals(JevPreset.Custom, JevPreset.of(DecisionConfig(
            endpoint = DecisionConfig.ALIYUN_TOKEN_PLAN_ENDPOINT)))
        // 只换模型（端点仍为默认 Google 端点）→ 回落 Custom
        assertEquals(JevPreset.Custom, JevPreset.of(DecisionConfig(
            model = DecisionConfig.ALIYUN_TOKEN_PLAN_MODEL)))
        assertEquals(JevPreset.Custom, JevPreset.of(DecisionConfig(endpoint = "https://example.com/v1/systemone")))
        assertEquals(JevPreset.Custom, JevPreset.of(DecisionConfig(model = "custom-model")))
    }

    @Test fun aliyunTokenPlanSitsBeforeCustomAndHasValidEndpoint() {
        assertEquals(
            listOf(JevPreset.Google, JevPreset.TypeSafe, JevPreset.OpenRouter, JevPreset.AliyunTokenPlan, JevPreset.Nvidia, JevPreset.Custom),
            JevPreset.entries,
        )
        assertTrue(DecisionConfig.isValidEndpoint(DecisionConfig.ALIYUN_TOKEN_PLAN_ENDPOINT))
        assertTrue(DecisionConfig.isValidEndpoint(DecisionConfig.NVIDIA_ENDPOINT))
    }

    @Test fun nvidiaPresetBorrowsKeyAndKeepsItAcrossModelSwitches() {
        val s = DecisionSettings(
            tmp.root, AesGcmKeyCipher { aes },
            nvidiaKeyProvider = { " nvapi-borrowed-1 " },
            nvidiaCachedModels = { listOf(DecisionConfig.NVIDIA_PPLX_DECIDER_MODEL) },
        )
        val nim = DecisionConfig(enabled = true, endpoint = DecisionConfig.NVIDIA_ENDPOINT, model = DecisionConfig.NVIDIA_MODEL)
        assertEquals(JevPreset.Nvidia, JevPreset.of(nim))
        assertEquals("nvapi-borrowed-1", s.storedNvidiaApiKey())
        assertEquals("nvapi-borrowed-1", s.borrowedApiKeyFor(nim))
        assertEquals(listOf(DecisionConfig.NVIDIA_PPLX_DECIDER_MODEL), s.cachedNvidiaDecisionModels())
        assertTrue(s.canSave(nim, ""))
        assertTrue(s.canTest(nim, ""))

        s.save(nim, "")
        val start = JevKeyInput.atStart(s)
        assertTrue(start.borrowed)
        assertEquals("nvapi-borrowed-1", start.text)
        assertEquals("", start.explicit)

        val switched = JevKeyInput.onNvidiaPreset(start, "nvapi-borrowed-1", endpointChanged = false)
        assertTrue(switched.borrowed)
        assertEquals("nvapi-borrowed-1", switched.text)

        val pplx = nim.copy(model = DecisionConfig.NVIDIA_PPLX_DECIDER_MODEL)
        assertTrue(JevKeyInput.canBorrow(pplx))
        assertEquals("nvapi-borrowed-1", s.borrowedApiKeyFor(pplx))
        assertTrue(JevKeyInput.afterSave("", savedIsGoogle = JevKeyInput.canBorrow(pplx), storedGemini = s.borrowedApiKeyFor(pplx)).borrowed)
    }

    /**
     * Google 预设下没存显式 Key:框里展示的是从 Gemini 服务商借来的 Key,但点保存/测试交出去的是空串,
     * 这样存的才是「空显式 Key + 运行时按密钥池轮换」;用户一改输入框就变成显式 Key。
     */
    @Test fun borrowedGeminiKeyIsShownButOnlyAnExplicitKeyIsSubmitted() {
        // storedGeminiApiKey 给的是服务商存的那一把(和服务商池里现取的同一把)
        val s = DecisionSettings(tmp.root, AesGcmKeyCipher { aes }) { " AIza-1 " }
        val start = JevKeyInput.atStart(s)
        assertTrue(start.borrowed)
        assertEquals("AIza-1", start.text)
        assertEquals("", start.explicit)

        // 借用态下 canTest / canSave 都允许(空显式 Key 由服务商的 Key 兜底)
        val google = DecisionConfig(enabled = true)
        assertTrue(s.canTest(google, start.explicit))
        assertTrue(s.canSave(google, start.explicit))

        // 用户手填就转成显式 Key
        val typed = start.typed("AIza-explicit")
        assertFalse(typed.borrowed)
        assertEquals("AIza-explicit", typed.explicit)

        // 切走再切回 Google:清空过就重新借用
        assertEquals("", start.endpointChanged().explicit)
        val back = JevKeyInput.onGooglePreset(start.endpointChanged(), "AIza-1", endpointChanged = true)
        assertTrue(back.borrowed)
        assertEquals("AIza-1", back.text)

        // 换别的预设清空
        val other = JevKeyInput.onOtherPreset(start, endpointChanged = true)
        assertEquals("", other.text)
        assertFalse(other.borrowed)

        // 存完后:存的是空显式 Key 的 Google 预设 → 仍借用
        assertTrue(JevKeyInput.afterSave("", savedIsGoogle = true, storedGemini = "AIza-1").borrowed)
        assertFalse(JevKeyInput.afterSave("AIza-explicit", savedIsGoogle = true, storedGemini = "x").borrowed)
    }

    @Test fun borrowedOpenRouterKeyIsShownOnStartAndPresetSwitch() {
        val s = DecisionSettings(tmp.root, AesGcmKeyCipher { aes }, openRouterKeyProvider = { " sk-or-1 " })
        s.save(DecisionConfig(endpoint = DecisionConfig.OPEN_ROUTER_ENDPOINT, model = DecisionConfig.OPEN_ROUTER_MODEL), "")
        val start = JevKeyInput.atStart(s)
        assertTrue(start.borrowed)
        assertEquals("sk-or-1", start.text)
        assertEquals("", start.explicit)

        val switched = JevKeyInput.onBorrowedPreset(JevKeyInput("", borrowed = false), "sk-or-1", endpointChanged = true)
        assertTrue(switched.borrowed)
        assertEquals("sk-or-1", switched.text)
        assertTrue(JevKeyInput.afterSaveBorrowed("", borrowedKey = "sk-or-1").borrowed)
        assertFalse(JevKeyInput.afterSaveBorrowed("sk-explicit", borrowedKey = "sk-or-1").borrowed)
    }

    /**
     * 借用态下点保存存的是空显式 Key:重新载入后仍能从服务商的多个 Key 轮换,
     * 建出来的模型按池里每次现取一把,不会把连起来的整串当成一把。
     */
    @Test fun borrowedGeminiSaveRoundTripsToARotatingKeyPool() = runBlocking {
        MockWebServer().use { server ->
            val s = DecisionSettings(
                tmp.root, AesGcmKeyCipher { aes },
                geminiKeyProvider = { "AIza-1" },
            )
            val start = JevKeyInput.atStart(s)
            val cfg = DecisionConfig(
                enabled = true,
                endpoint = server.url("/v1beta/decisions").toString(),
                model = DecisionConfig.GOOGLE_MODEL,
            )
            assertTrue(JevKeyInput.atStart(s).borrowed)

            // 页面存的是空显式 Key
            s.save(cfg, start.explicit)
            assertEquals("", s.apiKey())
            assertTrue(s.canSave(cfg.copy(enabled = false), ""))

            // 运行时按池轮换:两个请求各用池里不同的一把
            val keys = ArrayDeque(listOf("AIza-1", "AIza-2"))
            val rotation = ProviderKeyRotation(nextKey = { keys.removeFirstOrNull() }, keyLedger = { _, _, _ -> })
            val runtime = DecisionSettings(
                tmp.root, AesGcmKeyCipher { aes },
                geminiKeyRotation = { rotation },
                geminiKeyProvider = { "AIza-1" },
            )
            repeat(2) {
                server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                    """{"answers":{"choice":{"type":"choice","choice":"greeting","probabilities":{"greeting":0.9,"other":0.1}}}}""",
                ))
                runtime.testModel(cfg, "").choose(
                    JsonPrimitive("Hello!"), "Classify", mapOf("greeting" to "g", "other" to "o"), null,
                )
            }
            val sent = (1..2).map { server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("x-goog-api-key") }
            assertEquals(listOf("AIza-1", "AIza-2"), sent)
        }
    }

    /**
     * 自己填的几把 Key(两种协议都一样)按池轮换,和服务商的池同一套状态:被拒的那把报给设置页,
     * 「重新启用」放回;用成功的那把不算被拒绝。
     */
    @Test fun explicitKeysShareThePoolStateAndCanBeEnabledAgain() = runBlocking {
        MockWebServer().use { server ->
            val s = DecisionSettings(tmp.root, AesGcmKeyCipher { aes })
            val cfg = DecisionConfig(enabled = true, endpoint = server.url("/v1/systemone").toString(), model = "jev-1.14.0")
            s.save(cfg, "jev-bad,jev-good")
            assertEquals(listOf("jev-bad", "jev-good"), s.explicitKeys())

            server.enqueue(MockResponse().setResponseCode(401).setBody("{}"))
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "application/json").setBody(
                """{"answers":{"choice":{"type":"choice","choice":"greeting","probabilities":{"greeting":0.9,"other":0.1}}}}""",
            ))
            val choice = s.createModel()!!.choose(JsonPrimitive("Hello!"), "Classify", mapOf("greeting" to "g", "other" to "o"), null)
            assertEquals("greeting", choice.choice)
            assertEquals(listOf("Bearer jev-bad", "Bearer jev-good"), (1..2).map {
                server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Authorization")
            })
            assertEquals(setOf("jev-bad"), s.rejectedKeys.first())

            s.reactivateKeys()
            assertEquals(emptySet<String>(), s.rejectedKeys.first())
        }
    }

    @Test fun decisionLineFormatsDisabledAndEnabledStates() {
        val prev = com.wangzan101.mika.i18n.UiText.source
        com.wangzan101.mika.i18n.UiText.source = com.wangzan101.mika.i18n.ResFileTexts.english
        try {
            val disabled = ModelsCopy.decisionLine(DecisionConfig(enabled = false))
            assertFalse(disabled.isModel)
            assertTrue(disabled.unset)
            assertEquals("Off", disabled.title)

            val orWithFallback = ModelsCopy.decisionLine(
                DecisionConfig(
                    enabled = true,
                    endpoint = DecisionConfig.OPEN_ROUTER_ENDPOINT,
                    model = DecisionConfig.OPEN_ROUTER_MODEL,
                    protocol = DecisionProtocol.SystemOne,
                    fallbacks = listOf(DecisionCatalog.GPT_6_LUNA_OR),
                ),
            )
            assertTrue(orWithFallback.isModel)
            assertEquals("google/gemini-decision-2", orWithFallback.title)
            assertEquals("OpenRouter (+1)", orWithFallback.subtitle)

            val nvidia = ModelsCopy.decisionLine(
                DecisionConfig(
                    enabled = true,
                    endpoint = DecisionConfig.NVIDIA_ENDPOINT,
                    model = DecisionConfig.NVIDIA_MODEL,
                    protocol = DecisionProtocol.SystemOne,
                ),
            )
            assertTrue(nvidia.isModel)
            assertEquals("nvidia/nemotron-3.5-decision-8b", nvidia.title)
            assertEquals("NVIDIA NIM", nvidia.subtitle)

            val google = ModelsCopy.decisionLine(
                DecisionConfig(
                    enabled = true,
                    endpoint = DecisionConfig.GOOGLE_ENDPOINT,
                    model = DecisionConfig.GOOGLE_MODEL,
                    protocol = DecisionProtocol.Google,
                ),
            )
            assertTrue(google.isModel)
            assertEquals("gemini-decision-2", google.title)
            assertEquals("Google", google.subtitle)
        } finally {
            com.wangzan101.mika.i18n.UiText.source = prev
        }
    }

    @Test fun initialDecisionDraftPrefersOpenRouterOrNvidiaWhenNoRecordOrGeminiKey() {
        val onlyOr = DecisionSettings(
            tmp.newFolder(), AesGcmKeyCipher { aes },
            openRouterKeyProvider = { "sk-or-only" },
            nvidiaKeyProvider = { "" },
            geminiKeyProvider = { "" },
        )
        val orDraft = initialDecisionDraft(onlyOr)
        assertEquals(DecisionConfig.OPEN_ROUTER_ENDPOINT, orDraft.endpoint)
        assertEquals(DecisionConfig.OPEN_ROUTER_MODEL, orDraft.model)
        assertEquals(DecisionProtocol.SystemOne, orDraft.protocol)
        val orKeyInput = JevKeyInput.atStart(onlyOr, orDraft)
        assertTrue(orKeyInput.borrowed)
        assertEquals("sk-or-only", orKeyInput.text)
        assertEquals("", orKeyInput.explicit)

        val onlyNvidia = DecisionSettings(
            tmp.newFolder(), AesGcmKeyCipher { aes },
            openRouterKeyProvider = { "" },
            nvidiaKeyProvider = { "nvapi-only" },
            geminiKeyProvider = { "" },
        )
        val nvDraft = initialDecisionDraft(onlyNvidia)
        assertEquals(DecisionConfig.NVIDIA_ENDPOINT, nvDraft.endpoint)
        assertEquals(DecisionConfig.NVIDIA_MODEL, nvDraft.model)
        assertEquals(DecisionProtocol.SystemOne, nvDraft.protocol)
        val nvKeyInput = JevKeyInput.atStart(onlyNvidia, nvDraft)
        assertTrue(nvKeyInput.borrowed)
        assertEquals("nvapi-only", nvKeyInput.text)
        assertEquals("", nvKeyInput.explicit)

        val geminiAndOr = DecisionSettings(
            tmp.newFolder(), AesGcmKeyCipher { aes },
            openRouterKeyProvider = { "sk-or-1" },
            nvidiaKeyProvider = { "nvapi-1" },
            geminiKeyProvider = { "AIza-1" },
        )
        val bothDraft = initialDecisionDraft(geminiAndOr)
        assertEquals(DecisionConfig.GOOGLE_ENDPOINT, bothDraft.endpoint)
        assertEquals(DecisionConfig.GOOGLE_MODEL, bothDraft.model)

        val saved = DecisionSettings(
            tmp.newFolder(), AesGcmKeyCipher { aes },
            openRouterKeyProvider = { "sk-or-only" },
            nvidiaKeyProvider = { "nvapi-only" },
            geminiKeyProvider = { "" },
        )
        saved.save(
            DecisionConfig(
                enabled = false,
                endpoint = DecisionConfig.GOOGLE_ENDPOINT,
                model = DecisionConfig.GOOGLE_MODEL,
                protocol = DecisionProtocol.Google,
            ),
            "AIza-saved",
        )
        val afterSave = initialDecisionDraft(saved)
        assertEquals(DecisionConfig.GOOGLE_ENDPOINT, afterSave.endpoint)
        assertEquals(DecisionConfig.GOOGLE_MODEL, afterSave.model)
    }
}
