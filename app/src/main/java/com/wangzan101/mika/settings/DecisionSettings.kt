package com.wangzan101.mika.settings

import android.content.Context
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.miniapp.PageValues
import com.wangzan101.mika.core.model.KeyPoolManager
import com.wangzan101.mika.core.model.decision.DecisionCatalog
import com.wangzan101.mika.core.model.decision.DecisionChain
import com.wangzan101.mika.core.model.decision.DecisionConfig
import com.wangzan101.mika.core.model.decision.DecisionModel
import com.wangzan101.mika.core.model.decision.DecisionProtocol
import com.wangzan101.mika.core.model.decision.GoogleDecisionModel
import com.wangzan101.mika.core.model.decision.SystemOneDecisionModel
import com.wangzan101.mika.core.model.usage.UsagePurpose
import com.wangzan101.mika.core.model.usage.UsageSink
import com.wangzan101.mika.core.model.usage.UsageSource
import com.wangzan101.mika.core.proactive.TriageTarget
import com.wangzan101.mika.core.workspace.AtomicFiles
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File

/** Independent, opt-in decision service. Its key never enters the public state or the provider store. */
class DecisionSettings(
    private val dir: File,
    private val cipher: KeyCipher,
    private val usage: UsageSink = UsageSink { _, _ -> },
    /** 借用 Gemini 服务商密钥池时:现取一把、被拒记账换下一把;没接池的(自己填的 Key)为 null。 */
    private val geminiKeyRotation: () -> ProviderKeyRotation? = { null },
    /** 借用 OpenRouter 服务商密钥池时:现取一把、被拒记账换下一把。 */
    private val openRouterKeyRotation: () -> ProviderKeyRotation? = { null },
    private val openRouterKeyProvider: () -> String? = { null },
    /** 借用 NVIDIA NIM 服务商密钥池时:现取一把、被拒记账换下一把;没接池的为 null。 */
    private val nvidiaKeyRotation: () -> ProviderKeyRotation? = { null },
    private val nvidiaKeyProvider: () -> String? = { null },
    private val nvidiaCachedModels: () -> List<String> = { emptyList() },
    private val geminiKeyProvider: () -> String? = { null },
) {
    private val file = File(dir, "decision-model.bin")
    private val mutable = MutableStateFlow(runCatching { read()?.first }.getOrNull() ?: DecisionConfig())
    val state: StateFlow<DecisionConfig> = mutable.asStateFlow()

    fun hasSavedConfig(): Boolean = file.isFile

    /**
     * When no config file has been saved yet, preselect a provider preset whose API key can be
     * borrowed directly (Gemini by default, else OpenRouter, else NVIDIA NIM).
     */
    fun initialConfig(): DecisionConfig {
        val current = state.value
        if (hasSavedConfig() || storedGeminiApiKey().isNotEmpty()) return current
        return when {
            storedOpenRouterApiKey().isNotEmpty() -> current.copy(
                endpoint = DecisionConfig.OPEN_ROUTER_ENDPOINT,
                model = DecisionConfig.OPEN_ROUTER_MODEL,
                protocol = DecisionProtocol.SystemOne,
            )
            storedNvidiaApiKey().isNotEmpty() -> current.copy(
                endpoint = DecisionConfig.NVIDIA_ENDPOINT,
                model = DecisionConfig.NVIDIA_MODEL,
                protocol = DecisionProtocol.SystemOne,
            )
            else -> current
        }
    }

    @Synchronized fun apiKey(): String = runCatching {
        read()?.takeIf { it.first == state.value }?.second.orEmpty()
    }.getOrDefault("")

    fun storedGeminiApiKey(): String = runCatching { geminiKeyProvider()?.trim().orEmpty() }.getOrDefault("")

    fun storedOpenRouterApiKey(): String = runCatching { openRouterKeyProvider()?.trim().orEmpty() }.getOrDefault("")

    fun storedNvidiaApiKey(): String = runCatching { nvidiaKeyProvider()?.trim().orEmpty() }.getOrDefault("")

    fun cachedNvidiaDecisionModels(): List<String> = runCatching { nvidiaCachedModels() }.getOrDefault(emptyList())

    fun borrowedApiKeyFor(config: DecisionConfig): String = when {
        config.protocol == DecisionProtocol.Google -> storedGeminiApiKey()
        DecisionConfig.isOpenRouterEndpoint(config.endpoint) -> storedOpenRouterApiKey()
        DecisionConfig.isNvidiaEndpoint(config.endpoint) -> storedNvidiaApiKey()
        else -> ""
    }

    fun borrowedApiKey(config: DecisionConfig): String = borrowedApiKeyFor(config)

    private fun effectiveApiKey(config: DecisionConfig, explicitKey: String): String {
        val trimmed = explicitKey.trim()
        if (trimmed.isNotEmpty()) return trimmed
        return borrowedApiKeyFor(config)
    }

    fun canSave(config: DecisionConfig, apiKey: String): Boolean = valid(config, effectiveApiKey(config, apiKey))

    fun canTest(config: DecisionConfig, apiKey: String): Boolean =
        valid(config.copy(enabled = true), effectiveApiKey(config, apiKey))

    /** Write the complete encrypted record before publishing it to new tasks. No network request is made. */
    @Synchronized fun save(config: DecisionConfig, apiKey: String) {
        val primaryModel = config.model.trim()
        val next = config.copy(
            endpoint = config.endpoint.trim(),
            model = primaryModel,
            fallbacks = cleanFallbacks(primaryModel, config.fallbacks),
        )
        val key = apiKey.trim()
        require(canSave(next, key)) { "Invalid decision model configuration" }
        val bytes = buildJsonObject {
            put("enabled", next.enabled)
            put("endpoint", next.endpoint)
            put("model", next.model)
            put("protocol", next.protocol.name)
            putJsonArray("fallbacks") { next.fallbacks.forEach { add(JsonPrimitive(it)) } }
            put("ultrafastSteps", next.ultrafastSteps)
            put("allowFreeOnNotices", next.allowFreeOnNotices)
            put("fastFrontDesk", next.fastFrontDesk)
            put("apiKey", key)
        }.toString().toByteArray(Charsets.UTF_8)
        dir.mkdirs()
        val tmp = File(dir, file.name + ".tmp")
        try {
            AtomicFiles.write(file, cipher.encrypt(bytes), durable = false, temp = tmp)
            mutable.value = next
            // 和服务商重新保存 Key 一样:换掉的 Key 不再挂着状态,新添的从可用开始
            KeyPoolManager.shared.register(EXPLICIT_KEY_POOL, KeyPoolManager.shared.parseKeys(key))
        } finally { bytes.fill(0); tmp.delete() }
    }

    /** Disabled, corrupt, unreadable or incomplete settings fall back to the existing models. */
    @Synchronized fun createModel(): DecisionModel? {
        val config = state.value
        if (!config.enabled) return null
        val key = apiKey()
        if (!canSave(config, key)) return null
        return runCatching { testModel(config, key) }.getOrNull()
    }

    /**
     * Build a proactive-metered decision model (`UsagePurpose.Proactive`) that runs [beforeCall]
     * before each HTTP request. Returns null if disabled, invalid, or no member passes the
     * `:free` trial-logging policy when `allowFreeOnNotices` is false.
     */
    @Synchronized fun createProactiveModel(beforeCall: () -> Unit = {}): DecisionModel? {
        val config = state.value
        if (!config.enabled) return null
        val key = apiKey()
        if (!canSave(config, key)) return null
        val chain = runCatching {
            adapter(config, key, purpose = UsagePurpose.Proactive, beforeCall = beforeCall)
        }.getOrNull() as? DecisionChain ?: return null
        if (!chain.supports(disallowFreeTrialLogged = !config.allowFreeOnNotices)) return null
        return PageValues.rendering(chain)
    }

    /** Active target exposed to proactive triage UI/status when a decision model can triage notices. */
    @Synchronized fun activeProactiveTarget(): TriageTarget? {
        val config = state.value
        if (!config.enabled) return null
        val key = apiKey()
        if (!canSave(config, key)) return null
        val models = listOf(config.model.trim()) + cleanFallbacks(config.model.trim(), config.fallbacks)
        val eligible = models.firstOrNull { config.allowFreeOnNotices || !DecisionCatalog.specOf(it).isFreeTrialLogged }
            ?: return null
        val (providerId, providerName) = sourceIdentity(config.protocol, config.endpoint)
        return TriageTarget(providerId, providerName, eligible)
    }

    /**
     * Unsaved synthetic probes use the same client and accounting, without enabling the service.
     * 两种决策模型都在这里建,外面套 [PageValues.rendering]:小应用页面填进目标的值发出去前包成不可信数据,和 [createModel] 一样。
     */
    internal fun testModel(config: DecisionConfig, apiKey: String): DecisionModel =
        PageValues.rendering(adapter(config, apiKey))

    private fun sourceIdentity(protocol: DecisionProtocol, endpoint: String): Pair<String, String> = when {
        protocol == DecisionProtocol.Google -> "google-decision" to "Google"
        DecisionConfig.isOpenRouterEndpoint(endpoint) -> "openrouter-decision" to "OpenRouter"
        DecisionConfig.isNvidiaEndpoint(endpoint) -> "nvidia-decision" to "NVIDIA NIM"
        else -> "jev-decision" to "Jev"
    }

    private fun adapter(
        config: DecisionConfig,
        apiKey: String,
        purpose: UsagePurpose = UsagePurpose.Other,
        beforeCall: (() -> Unit)? = null,
    ): DecisionModel {
        val resolvedKey = effectiveApiKey(config, apiKey)
        val protocol = if (config.protocol == DecisionProtocol.Google) {
            DecisionProtocol.Google
        } else {
            DecisionConfig.inferredProtocol(config.endpoint, config.model)
        }
        val normalized = config.copy(enabled = true, protocol = protocol)
        require(valid(normalized, resolvedKey)) { "Invalid decision model configuration" }
        val endpoint = normalized.endpoint.trim()
        val primaryModel = normalized.model.trim()
        val modelIds = listOf(primaryModel) + cleanFallbacks(primaryModel, normalized.fallbacks)
        // 自己填的 Key 也可能是逗号/分号连起来的几把:只发其中一把,按池轮换,两种协议一样;
        // 这个池和服务商的池同一套记账(被拒标出来、用成功恢复、可在设置页重新启用)。Google / OpenRouter / NVIDIA 没自己填就借对应服务商的密钥池
        val explicitKeys = KeyPoolManager.shared.parseKeys(apiKey)
        val key = explicitKeys.firstOrNull() ?: resolvedKey
        val pool = when {
            explicitKeys.isNotEmpty() -> explicitKeyRotation(explicitKeys)
            protocol == DecisionProtocol.Google -> geminiKeyRotation()
            DecisionConfig.isOpenRouterEndpoint(endpoint) -> openRouterKeyRotation()
            DecisionConfig.isNvidiaEndpoint(endpoint) -> nvidiaKeyRotation()
            else -> null
        }
        val (providerId, providerName) = sourceIdentity(protocol, endpoint)
        val members = modelIds.mapIndexed { idx, modelId ->
            val timeoutMs = if (idx < modelIds.lastIndex) FIRST_STAGE_TIMEOUT_MS else FINAL_STAGE_TIMEOUT_MS
            val source = UsageSource(providerId, providerName, modelId, purpose)
            val client = when (protocol) {
                DecisionProtocol.Google -> GoogleDecisionModel(
                    endpoint, key, modelId,
                    onUsage = { tokens, attempts -> usage.record(source, tokens, attempts) },
                    keySupplier = pool?.nextKey, keyLedger = pool?.keyLedger,
                    timeoutMs = timeoutMs, beforeCall = beforeCall,
                )
                DecisionProtocol.SystemOne -> SystemOneDecisionModel(
                    endpoint, key, modelId,
                    keySupplier = pool?.nextKey, keyLedger = pool?.keyLedger,
                    timeoutMs = timeoutMs, beforeCall = beforeCall,
                    onUsage = { tokens, attempts -> usage.record(source, tokens, attempts) },
                )
            }
            DecisionChain.Member(modelId, DecisionCatalog.specOf(modelId), client)
        }
        return DecisionChain(members)
    }

    /**
     * 自己填的 Key 单独成一个池,和服务商的池同一套记账:现取一把,被拒(429 冷却、401/403 耗尽)换下一把,用成功了恢复可用;
     * 池里没有可用的就落回第一把如实报错。
     */
    private fun explicitKeyRotation(keys: List<String>): ProviderKeyRotation {
        KeyPoolManager.shared.register(EXPLICIT_KEY_POOL, keys)
        return ProviderKeyRotation(
            nextKey = { KeyPoolManager.shared.getActiveKey(EXPLICIT_KEY_POOL) ?: keys.first() },
            keyLedger = KeyPoolManager.shared.ledger(EXPLICIT_KEY_POOL),
        )
    }

    /** 存着的自己填的 Key(几把时逐把列出);借用 Gemini / OpenRouter / NVIDIA 服务商密钥时为空。 */
    fun explicitKeys(): List<String> = KeyPoolManager.shared.parseKeys(apiKey())

    /**
     * 自己填的 Key 里被上游拒绝过(401/403)、这次运行里不再参与轮换的那几把,和服务商详情同一个来源([KeyPoolManager.rejected]);
     * 借用服务商密钥时被拒的标在那家服务商详情里。
     */
    val rejectedKeys: Flow<Set<String>> = KeyPoolManager.shared.rejected.map { it[EXPLICIT_KEY_POOL].orEmpty() }

    /** 让自己填的 Key 里被拒绝过的重新参与轮换,和服务商详情的「重新启用」一样。 */
    fun reactivateKeys() = KeyPoolManager.shared.reactivate(EXPLICIT_KEY_POOL)

    private fun read(): Pair<DecisionConfig, String>? {
        if (!file.isFile) return null
        val bytes = cipher.decrypt(file.readBytes())
        try {
            val o = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as JsonObject
            fun string(name: String) = (o.getValue(name) as JsonPrimitive).content
            fun boolOr(name: String, default: Boolean) = (o[name] as? JsonPrimitive)?.booleanOrNull ?: default
            val enabled = (o.getValue("enabled") as JsonPrimitive).booleanOrNull ?: error("Invalid enabled state")
            val endpoint = string("endpoint")
            val model = string("model")
            val protocol = (o["protocol"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { raw ->
                DecisionProtocol.entries.firstOrNull { it.name == raw }
            } ?: DecisionConfig.inferredProtocol(endpoint, model)
            val rawFallbacks = (o["fallbacks"] as? JsonArray)?.mapNotNull {
                (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
            }.orEmpty()
            val config = DecisionConfig(
                enabled = enabled,
                endpoint = endpoint,
                model = model,
                protocol = protocol,
                fallbacks = cleanFallbacks(model, rawFallbacks),
                ultrafastSteps = boolOr("ultrafastSteps", true),
                allowFreeOnNotices = boolOr("allowFreeOnNotices", false),
                fastFrontDesk = boolOr("fastFrontDesk", true),
            )
            val key = string("apiKey")
            check(canSave(config, key)) { "Invalid decision model configuration" }
            return config to key
        } finally { bytes.fill(0) }
    }

    companion object {
        @Volatile private var instance: DecisionSettings? = null
        private const val EXPLICIT_KEY_POOL = "decision-explicit-keys"
        private const val FIRST_STAGE_TIMEOUT_MS = 4_000L
        private const val FINAL_STAGE_TIMEOUT_MS = 8_000L

        internal fun cleanFallbacks(primaryModel: String, fallbacks: List<String>): List<String> {
            val primary = primaryModel.trim()
            return fallbacks.map { it.trim() }
                .filter { it.isNotEmpty() && it != primary && it.none(Char::isISOControl) }
                .distinct()
        }

        fun get(context: Context): DecisionSettings = instance ?: synchronized(this) {
            val app = context.applicationContext
            instance ?: DecisionSettings(
                File(app.filesDir, "settings"),
                KeystoreKeyCipher("mika-decision-key"),
                (app as? MikaApp)?.usage ?: UsageSink { _, _ -> },
                geminiKeyRotation = { ProviderStore.get(app).geminiDeveloperKeyRotation() },
                nvidiaKeyRotation = { ProviderStore.get(app).nvidiaNimKeyRotation() },
                nvidiaKeyProvider = { ProviderStore.get(app).nvidiaNimApiKey() },
                nvidiaCachedModels = { ProviderStore.get(app).cachedNvidiaDecisionModels() },
                geminiKeyProvider = { ProviderStore.get(app).geminiDeveloperApiKey() },
                openRouterKeyRotation = { ProviderStore.get(app).openRouterKeyRotation() },
                openRouterKeyProvider = { ProviderStore.get(app).openRouterApiKey() },
            ).also { instance = it }
        }

        fun valid(config: DecisionConfig, apiKey: String): Boolean =
            DecisionConfig.isValidEndpoint(config.endpoint.trim()) &&
                !(config.protocol == DecisionProtocol.Google && DecisionConfig.isAiPlatformEndpoint(config.endpoint)) &&
                config.model.isNotBlank() &&
                config.model.none(Char::isISOControl) &&
                config.fallbacks.all { it.isBlank() || it.none(Char::isISOControl) } &&
                apiKey.trim().all { it.code in 33..126 } &&
                (!config.enabled || apiKey.isNotBlank())
    }
}
