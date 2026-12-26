package com.wangzan101.mika.settings.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.core.model.ModelCatalog
import com.wangzan101.mika.core.model.ModelListResult
import com.wangzan101.mika.core.model.decision.DecisionAnswer
import com.wangzan101.mika.core.model.decision.DecisionCatalog
import com.wangzan101.mika.core.model.decision.DecisionConfig
import com.wangzan101.mika.core.model.decision.DecisionError
import com.wangzan101.mika.core.model.decision.DecisionModel
import com.wangzan101.mika.core.model.decision.DecisionProtocol
import com.wangzan101.mika.core.model.decision.DecisionQuestion
import com.wangzan101.mika.core.model.decision.DecisionState
import com.wangzan101.mika.core.net.NetProxy
import com.wangzan101.mika.settings.DecisionSettings
import com.wangzan101.mika.settings.ui.models.KeyPoolSection
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.DetailNote
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.InputRow
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.SelectChip
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

enum class JevPreset(val endpoint: String?, val model: String?, val protocol: DecisionProtocol?) {
    Google(DecisionConfig.GOOGLE_ENDPOINT, DecisionConfig.GOOGLE_MODEL, DecisionProtocol.Google),
    TypeSafe(DecisionConfig.TYPE_SAFE_ENDPOINT, DecisionConfig.TYPE_SAFE_MODEL, DecisionProtocol.SystemOne),
    OpenRouter(DecisionConfig.OPEN_ROUTER_ENDPOINT, DecisionConfig.OPEN_ROUTER_MODEL, DecisionProtocol.SystemOne),
    AliyunTokenPlan(DecisionConfig.ALIYUN_TOKEN_PLAN_ENDPOINT, DecisionConfig.ALIYUN_TOKEN_PLAN_MODEL, DecisionProtocol.SystemOne),
    Nvidia(DecisionConfig.NVIDIA_ENDPOINT, DecisionConfig.NVIDIA_MODEL, DecisionProtocol.SystemOne),
    Custom(null, null, null);

    companion object {
        fun of(config: DecisionConfig): JevPreset = when {
            config.endpoint == DecisionConfig.GOOGLE_ENDPOINT &&
                (config.model == DecisionConfig.GOOGLE_MODEL || config.model == DecisionConfig.LEGACY_GOOGLE_MODEL) -> Google
            (config.endpoint == DecisionConfig.OPEN_ROUTER_ENDPOINT && config.model in DecisionCatalog.OPEN_ROUTER_MODELS) ||
                (config.endpoint == DecisionConfig.LEGACY_OPEN_ROUTER_ENDPOINT && config.model == DecisionCatalog.JEV_OR) -> OpenRouter
            config.endpoint == DecisionConfig.TYPE_SAFE_ENDPOINT && config.model == DecisionConfig.TYPE_SAFE_MODEL -> TypeSafe
            config.endpoint == DecisionConfig.ALIYUN_TOKEN_PLAN_ENDPOINT && config.model == DecisionConfig.ALIYUN_TOKEN_PLAN_MODEL -> AliyunTokenPlan
            (config.endpoint == DecisionConfig.NVIDIA_ENDPOINT || config.endpoint == DecisionConfig.NVIDIA_DECISIONS_ENDPOINT) &&
                config.model.isNotBlank() -> Nvidia
            else -> Custom
        }
    }
}

internal data class DecisionProbeOutcome(
    val ok: Boolean,
    val modelUsed: String = "",
    val usedFallback: Boolean = false,
)

/** This probe only sends this fixed synthetic message; no conversation, screen or saved memory is consulted. */
internal suspend fun testDecisionConnection(model: DecisionModel): Boolean {
    val result = model.choose(
        JsonPrimitive("Hello!"),
        "Classify this synthetic test message.",
        linkedMapOf("greeting" to "A greeting", "other" to "Anything else"),
        null,
    )
    return result.choice == "greeting"
}

/** Uses [DecisionModel.evaluate] so fallback rescue can be surfaced, falling back to [choose] for simple mocks. */
internal suspend fun probeDecisionConnection(model: DecisionModel, primaryModel: String): DecisionProbeOutcome {
    val options = linkedMapOf("greeting" to "A greeting", "other" to "Anything else")
    return try {
        val result = model.evaluate(
            DecisionState.Json(JsonPrimitive("Hello!")),
            mapOf("choice" to DecisionQuestion.Choice("Classify this synthetic test message.", options)),
        )
        val choice = result.answers["choice"] as? DecisionAnswer.Choice
        val used = result.modelUsed.trim()
        DecisionProbeOutcome(
            ok = choice?.choice == "greeting",
            modelUsed = used,
            usedFallback = used.isNotEmpty() && used != primaryModel.trim(),
        )
    } catch (_: DecisionError.InvalidRequest) {
        DecisionProbeOutcome(ok = testDecisionConnection(model))
    }
}

internal fun initialDecisionDraft(settings: DecisionSettings): DecisionConfig {
    val current = settings.state.value
    if (!settings.hasSavedRecord() && settings.storedGeminiApiKey().isBlank()) {
        if (settings.storedOpenRouterApiKey().isNotBlank()) {
            return current.copy(
                endpoint = DecisionConfig.OPEN_ROUTER_ENDPOINT,
                model = DecisionConfig.OPEN_ROUTER_MODEL,
                protocol = DecisionProtocol.SystemOne,
            )
        }
        if (settings.storedNvidiaApiKey().isNotBlank()) {
            return current.copy(
                endpoint = DecisionConfig.NVIDIA_ENDPOINT,
                model = DecisionConfig.NVIDIA_MODEL,
                protocol = DecisionProtocol.SystemOne,
            )
        }
    }
    return current
}

@Composable
fun JevSettingsScreen(settings: DecisionSettings, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var config by remember(settings) { mutableStateOf(initialDecisionDraft(settings)) }
    // 输入框里显示的是「从 Gemini / OpenRouter / NVIDIA NIM 服务商借用的 Key」还是「用户手填的显式 Key」(见 [JevKeyInput])。
    // 借用态下点保存/测试传空串,真正走「持久化空显式 Key + 运行时按对应服务商密钥池轮换」。
    // Secrets deliberately stay out of rememberSaveable and the saved-state bundle.
    var keyInput by remember(settings) { mutableStateOf(JevKeyInput.atStart(settings, config)) }
    val key = keyInput.text
    var preset by remember(settings) { mutableStateOf(JevPreset.of(config)) }
    var fallbacksText by remember(settings) { mutableStateOf(config.fallbacks.joinToString(", ")) }
    val isNvidia = DecisionConfig.isNvidiaEndpoint(config.endpoint)
    var nvidiaModels by remember(settings, isNvidia) {
        mutableStateOf((settings.cachedNvidiaDecisionModels() + DecisionConfig.NVIDIA_DEFAULT_MODELS).distinct())
    }
    var refreshTick by remember { mutableIntStateOf(0) }
    // 存着的自己填的几把 Key 和其中被拒绝的,与服务商详情同一套状态(见 [DecisionSettings.rejectedKeys])
    var savedKeys by remember(settings) { mutableStateOf(settings.explicitKeys()) }
    val rejectedKeys by settings.rejectedKeys.collectAsState(emptySet())
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<Int?>(null) }
    BackHandler(onBack = onBack)

    LaunchedEffect(isNvidia, refreshTick) {
        if (!isNvidia) return@LaunchedEffect
        val endpoint = config.endpoint
        val requestKey = key.trim().ifEmpty { null }
        val result = withContext(Dispatchers.IO) {
            runCatching { ModelCatalog(NetProxy.shared.client()).decisionModels(endpoint, requestKey) }.getOrNull()
        }
        if (result is ModelListResult.Ok && result.models.isNotEmpty()) {
            nvidiaModels = (result.models.map { it.id } + DecisionConfig.NVIDIA_DEFAULT_MODELS).distinct()
        }
    }

    fun edit(next: DecisionConfig) {
        if (!busy) {
            val endpointChanged = next.endpoint != config.endpoint
            val modelChanged = next.model != config.model
            val fallbacksChanged = next.fallbacks != config.fallbacks
            if (endpointChanged) {
                keyInput = when {
                    DecisionConfig.isOpenRouterEndpoint(next.endpoint) ->
                        JevKeyInput.onBorrowedPreset(keyInput, settings.storedOpenRouterApiKey(), endpointChanged = true)
                    DecisionConfig.isNvidiaEndpoint(next.endpoint) ->
                        JevKeyInput.onNvidiaPreset(keyInput, settings.storedNvidiaApiKey(), endpointChanged = true)
                    DecisionConfig.isGoogleEndpoint(next.endpoint) ->
                        JevKeyInput.onBorrowedPreset(keyInput, settings.storedGeminiApiKey(), endpointChanged = true)
                    else -> keyInput.endpointChanged()
                }
            }
            if (endpointChanged || modelChanged) preset = JevPreset.of(next)
            config = if (endpointChanged || modelChanged) {
                next.copy(protocol = DecisionConfig.inferredProtocol(next.endpoint, next.model))
            } else {
                next
            }
            if (fallbacksChanged) {
                fallbacksText = next.fallbacks.joinToString(", ")
            }
            notice = null
        }
    }
    val aiPlatformUnsupported = DecisionConfig.isAiPlatformEndpoint(config.endpoint)
    val canSave = settings.canSave(config, keyInput.explicit) && !aiPlatformUnsupported
    val canTest = settings.canTest(config, keyInput.explicit) && !aiPlatformUnsupported
    JevSettingsContent(
        config = config,
        apiKey = key,
        fallbacksText = fallbacksText,
        preset = preset,
        busy = busy,
        notice = notice,
        canSave = canSave,
        canTest = canTest,
        aiPlatformUnsupported = aiPlatformUnsupported,
        onConfig = ::edit,
        onFallbacksText = { raw ->
            if (!busy) {
                fallbacksText = raw
                val parsed = raw.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                config = config.copy(fallbacks = parsed)
                notice = null
            }
        },
        onQuickWaterfall = { primaryModel, fallbacks ->
            if (!busy) {
                fallbacksText = fallbacks.joinToString(", ")
                config = config.copy(model = primaryModel, fallbacks = fallbacks)
                preset = JevPreset.of(config)
                notice = null
            }
        },
        onKey = { if (!busy) { keyInput = keyInput.typed(it); notice = null } },
        onPreset = { p ->
            if (!busy) {
                val endpointChanged = p.endpoint != null && p.endpoint != config.endpoint
                keyInput = when (p) {
                    JevPreset.Google -> JevKeyInput.onBorrowedPreset(keyInput, settings.storedGeminiApiKey(), endpointChanged)
                    JevPreset.OpenRouter -> JevKeyInput.onBorrowedPreset(keyInput, settings.storedOpenRouterApiKey(), endpointChanged)
                    JevPreset.Nvidia -> JevKeyInput.onNvidiaPreset(keyInput, settings.storedNvidiaApiKey(), endpointChanged)
                    else -> JevKeyInput.onOtherPreset(keyInput, endpointChanged)
                }
                preset = p
                val nextEndpoint = p.endpoint ?: config.endpoint
                val nextModel = p.model ?: config.model
                config = config.copy(
                    endpoint = nextEndpoint,
                    model = nextModel,
                    protocol = p.protocol ?: DecisionConfig.inferredProtocol(nextEndpoint, nextModel),
                )
                notice = null
            }
        },
        onSave = {
            if (!busy) {
                busy = true
                notice = null
                val next = config
                val apiKey = keyInput.explicit
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { settings.save(next, apiKey) }
                        config = settings.state.value
                        fallbacksText = config.fallbacks.joinToString(", ")
                        savedKeys = settings.explicitKeys()
                        val borrowedKey = settings.borrowedApiKeyFor(config).takeIf { JevKeyInput.canBorrow(config) }
                        keyInput = JevKeyInput.afterSaveBorrowed(apiKey, borrowedKey)
                        notice = R.string.jev_saved
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { notice = R.string.jev_save_failed }
                    finally { busy = false }
                }
            }
        },
        onTest = {
            if (!busy) {
                busy = true
                notice = null
                val next = config
                val apiKey = keyInput.explicit
                scope.launch {
                    try {
                        val outcome = withContext(Dispatchers.IO) {
                            probeDecisionConnection(settings.testModel(next, apiKey), next.model)
                        }
                        notice = when {
                            !outcome.ok -> R.string.jev_test_failed
                            outcome.usedFallback -> R.string.jev_test_fallback_success
                            else -> R.string.jev_test_success
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { notice = R.string.jev_test_failed }
                    finally { busy = false }
                }
            }
        },
        onBack = onBack,
        keys = savedKeys,
        rejectedKeys = rejectedKeys intersect savedKeys.toSet(),
        onReactivate = settings::reactivateKeys,
        nvidiaModels = if (isNvidia) nvidiaModels else emptyList(),
        onRefreshNvidiaModels = { if (!busy) refreshTick++ },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun JevSettingsContent(
    config: DecisionConfig,
    apiKey: String,
    fallbacksText: String = config.fallbacks.joinToString(", "),
    preset: JevPreset,
    busy: Boolean,
    notice: Int?,
    canSave: Boolean = DecisionSettings.valid(config, apiKey) && !DecisionConfig.isAiPlatformEndpoint(config.endpoint),
    canTest: Boolean = DecisionSettings.valid(config.copy(enabled = true), apiKey) && !DecisionConfig.isAiPlatformEndpoint(config.endpoint),
    aiPlatformUnsupported: Boolean = DecisionConfig.isAiPlatformEndpoint(config.endpoint),
    onConfig: (DecisionConfig) -> Unit,
    onFallbacksText: (String) -> Unit = {},
    onQuickWaterfall: (String, List<String>) -> Unit = { _, _ -> },
    onKey: (String) -> Unit,
    onPreset: (JevPreset) -> Unit,
    onSave: () -> Unit,
    onTest: () -> Unit,
    onBack: () -> Unit,
    /** 存着的自己填的 Key;有就列出每把的状态(可用/被拒绝),和服务商详情的密钥区同一个组件。 */
    keys: List<String> = emptyList(),
    rejectedKeys: Set<String> = emptySet(),
    onReactivate: () -> Unit = {},
    nvidiaModels: List<String> = emptyList(),
    onRefreshNvidiaModels: () -> Unit = {},
) {
    var showKey by remember { mutableStateOf(false) }
    val isOpenRouter = DecisionConfig.isOpenRouterEndpoint(config.endpoint)
    PageScaffold(stringResource(R.string.jev_title), onBack, Modifier.imePadding()) {
        GroupCard(note = stringResource(R.string.jev_privacy)) {
            ListRow(MikaIcons.Route, stringResource(R.string.jev_enabled), first = true) {
                MikaSwitch(config.enabled, { onConfig(config.copy(enabled = it)) }, Modifier.testTag("jev-enabled"), enabled = !busy)
            }
        }
        GroupLabel(stringResource(R.string.jev_provider))
        FlowRow(
            Modifier.fillMaxWidth().padding(bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            JevPreset.entries.forEach { p ->
                val label = when (p) {
                    JevPreset.Google -> "Google"
                    JevPreset.TypeSafe -> "TypeSafe"
                    JevPreset.OpenRouter -> "OpenRouter"
                    JevPreset.AliyunTokenPlan -> "阿里云百炼 Token Plan"
                    JevPreset.Nvidia -> "NVIDIA NIM"
                    JevPreset.Custom -> stringResource(R.string.preset_custom)
                }
                SelectChip(label, preset == p, { if (!busy) onPreset(p) }, Modifier.testTag("jev-preset-${p.name}"))
            }
        }
        if (isOpenRouter) {
            FlowRow(
                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DecisionCatalog.OPEN_ROUTER_MODELS.forEach { modelId ->
                    val short = modelId.substringAfter('/')
                    SelectChip(
                        short,
                        config.model.trim() == modelId,
                        { if (!busy) onConfig(config.copy(model = modelId)) },
                        Modifier.testTag("jev-or-model-$short"),
                    )
                }
            }
            GroupLabel(stringResource(R.string.jev_waterfall_label))
            FlowRow(
                Modifier.fillMaxWidth().padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val speedPrimary = DecisionCatalog.GEMINI_DECISION_2_OR
                val speedFallbacks = listOf(DecisionCatalog.GPT_6_LUNA_OR)
                val freePrimary = DecisionCatalog.NEMOTRON_FREE_OR
                val freeFallbacks = listOf(DecisionCatalog.LINGDT_FREE_OR, DecisionCatalog.GEMINI_DECISION_2_OR)
                SelectChip(
                    stringResource(R.string.jev_waterfall_speed),
                    config.model.trim() == speedPrimary && config.fallbacks == speedFallbacks,
                    { if (!busy) onQuickWaterfall(speedPrimary, speedFallbacks) },
                    Modifier.testTag("jev-waterfall-speed"),
                )
                SelectChip(
                    stringResource(R.string.jev_waterfall_free),
                    config.model.trim() == freePrimary && config.fallbacks == freeFallbacks,
                    { if (!busy) onQuickWaterfall(freePrimary, freeFallbacks) },
                    Modifier.testTag("jev-waterfall-free"),
                )
            }
        }
        val endpointNote = when {
            config.protocol == DecisionProtocol.Google -> R.string.jev_google_endpoint_note
            isOpenRouter -> R.string.jev_openrouter_endpoint_note
            else -> R.string.jev_endpoint_note
        }
        GroupCard(note = stringResource(endpointNote)) {
            InputRow(
                stringResource(R.string.jev_endpoint), config.endpoint,
                { if (!busy) onConfig(config.copy(endpoint = it)) },
                DecisionConfig.GOOGLE_ENDPOINT, first = true, keyboard = KeyboardType.Uri,
                modifier = Modifier.testTag("jev-endpoint"),
            )
            InputRow(
                stringResource(R.string.jev_model), config.model,
                { if (!busy) onConfig(config.copy(model = it)) },
                DecisionConfig.GOOGLE_MODEL,
                modifier = Modifier.testTag("jev-model"),
            )
            InputRow(
                stringResource(R.string.jev_fallbacks), fallbacksText,
                onFallbacksText,
                DecisionCatalog.GPT_6_LUNA_OR,
                modifier = Modifier.testTag("jev-fallbacks"),
            )
            InputRow(
                "API Key", apiKey, { if (!busy) onKey(it) },
                stringResource(R.string.model_key_hint),
                keyboard = KeyboardType.Password, secret = !showKey,
                modifier = Modifier.testTag("jev-key"),
            ) {
                TextButton({ showKey = !showKey }) { Text(stringResource(if (showKey) R.string.hide else R.string.show)) }
            }
        }
        if (DecisionConfig.isNvidiaEndpoint(config.endpoint) && nvidiaModels.isNotEmpty()) {
            FlowRow(
                Modifier.fillMaxWidth().padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                nvidiaModels.forEach { modelId ->
                    SelectChip(
                        modelId.substringAfterLast('/'),
                        config.model.trim() == modelId,
                        { if (!busy) onConfig(config.copy(model = modelId)) },
                        Modifier.testTag("jev-model-chip-$modelId"),
                    )
                }
                SelectChip(
                    stringResource(R.string.refresh),
                    false,
                    { if (!busy) onRefreshNvidiaModels() },
                    Modifier.testTag("jev-refresh-models"),
                )
            }
        }
        GroupCard(note = stringResource(R.string.jev_free_notices_note)) {
            ListRow(MikaIcons.Route, stringResource(R.string.jev_ultrafast_steps), first = true) {
                MikaSwitch(
                    config.ultrafastSteps,
                    { onConfig(config.copy(ultrafastSteps = it)) },
                    Modifier.testTag("jev-ultrafast"),
                    enabled = !busy,
                )
            }
            ListRow(MikaIcons.Route, stringResource(R.string.jev_fast_front_desk)) {
                MikaSwitch(
                    config.fastFrontDesk,
                    { onConfig(config.copy(fastFrontDesk = it)) },
                    Modifier.testTag("jev-fast-front-desk"),
                    enabled = !busy,
                )
            }
            ListRow(MikaIcons.Route, stringResource(R.string.jev_allow_free_notices)) {
                MikaSwitch(
                    config.allowFreeOnNotices,
                    { onConfig(config.copy(allowFreeOnNotices = it)) },
                    Modifier.testTag("jev-allow-free-notices"),
                    enabled = !busy,
                )
            }
        }
        DetailNote("", stringResource(R.string.jev_details), Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp))
        if (!canSave) {
            FooterNote(
                stringResource(if (aiPlatformUnsupported) R.string.jev_aiplatform_unsupported else R.string.jev_invalid),
                Modifier.testTag("jev-invalid"),
                color = MikaTheme.colors.warn,
            )
        }
        if (keys.isNotEmpty()) {
            KeyPoolSection(keys, showKey, onToggleShow = { showKey = !showKey }, onRemove = null, onAdd = null,
                rejected = rejectedKeys, onReactivate = onReactivate)
        }
        FooterNote(stringResource(R.string.jev_apply_note))
        MikaButton(stringResource(R.string.save), onSave, Modifier.fillMaxWidth().testTag("jev-save"), enabled = canSave && !busy)
        Spacer(Modifier.height(10.dp))
        MikaButton(
            stringResource(R.string.jev_test), onTest,
            Modifier.fillMaxWidth().testTag("jev-test"), kind = ButtonKind.Secondary, enabled = canTest && !busy,
        )
        Spacer(Modifier.height(10.dp))
        FooterNote(stringResource(R.string.jev_test_note))
        notice?.let {
            FooterNote(
                stringResource(it),
                Modifier.testTag("jev-result"),
                color = if (it == R.string.jev_test_failed || it == R.string.jev_save_failed) MikaTheme.colors.warn else MikaTheme.colors.ok,
            )
        }
    }
}
