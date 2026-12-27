package com.wangzan101.mika.core.model.muse

import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.takeWhole
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

enum class MuseChannel { Chat, Image, Video }

@Serializable
data class MuseAccountEntry(
    val id: String,
    val label: String,
    val cookies: Map<String, String>,
    val cookieExpires: Map<String, Long> = emptyMap(),
    val vmType: String? = null,
    val disabled: Boolean = false,
    val needsReauth: Boolean = false,
    val textCooldownUntilMs: Long = 0L,
    val videoCooldownUntilMs: Long = 0L,
    val lastUsedAtMs: Long = 0L,
) {
    fun isHealthy(channel: MuseChannel, nowMs: Long): Boolean {
        if (disabled || needsReauth || cookies["hatch_sess"].isNullOrBlank()) return false
        return when (channel) {
            MuseChannel.Video -> nowMs >= videoCooldownUntilMs && nowMs >= textCooldownUntilMs
            MuseChannel.Chat, MuseChannel.Image -> nowMs >= textCooldownUntilMs
        }
    }
}

@Serializable
data class MuseAccountPoolData(
    val accounts: List<MuseAccountEntry> = emptyList(),
) {
    fun toJson(): String = json.encodeToString(this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

        fun fromJson(raw: String?): MuseAccountPoolData {
            if (raw.isNullOrBlank()) return MuseAccountPoolData()
            return runCatching { json.decodeFromString<MuseAccountPoolData>(raw) }.getOrDefault(MuseAccountPoolData())
        }
    }
}

/**
 * Parses muse.ai sessions from Cookie headers, JSON objects, EditThisCookie arrays, or multi-account JSON bundles.
 */
object MuseCookieParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun parseAccounts(raw: String): List<Map<String, String>> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        val parsed = if (text.startsWith("{") || text.startsWith("[")) {
            runCatching { parseJson(json.parseToJsonElement(text)) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val candidates = if (parsed.isNotEmpty()) parsed else parseLines(text)
        return candidates
            .map { map -> map.entries.filter { it.key.isNotBlank() && it.value.isNotBlank() }.associate { it.key.trim() to it.value.trim() } }
            .filter { !it["hatch_sess"].isNullOrBlank() }
    }

    fun fingerprint(cookies: Map<String, String>): String {
        val anchor = cookies["hatch_native_auth_device"]?.takeIf { it.isNotBlank() }
            ?: cookies["hatch_sess"].orEmpty()
        val digest = MessageDigest.getInstance("SHA-256").digest(anchor.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.takeWhole(16)
    }

    private fun parseJson(element: JsonElement): List<Map<String, String>> = when (element) {
        is JsonObject -> {
            val nestedAccounts = element["accounts"] as? JsonArray
            if (nestedAccounts != null) {
                nestedAccounts.flatMap { parseJson(it) }
            } else {
                val nestedCookies = element["cookies"]
                if (nestedCookies != null) parseJson(nestedCookies) else listOf(stringMap(element))
            }
        }
        is JsonArray -> {
            val items = element.filterIsInstance<JsonObject>()
            if (items.isEmpty()) {
                emptyList()
            } else if (items.all { it.containsKey("name") && it.containsKey("value") }) {
                val map = LinkedHashMap<String, String>()
                for (item in items) {
                    val domain = (item["domain"] as? JsonPrimitive)?.contentOrNull.orEmpty().lowercase()
                    if (domain.isNotEmpty() && "muse.ai" !in domain && "meta" !in domain) continue
                    val name = (item["name"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
                    val value = (item["value"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
                    if (name.isNotEmpty() && value.isNotEmpty()) map[name] = value
                }
                if (map.isEmpty()) emptyList() else listOf(map)
            } else {
                items.flatMap { parseJson(it) }
            }
        }
        else -> emptyList()
    }

    private fun stringMap(obj: JsonObject): Map<String, String> = buildMap {
        for ((k, v) in obj) {
            val value = (v as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            if (k.isNotBlank() && value.isNotEmpty()) put(k.trim(), value)
        }
    }

    private fun parseLines(text: String): List<Map<String, String>> = text
        .lines()
        .mapNotNull { line ->
            val cleaned = line.trim().removePrefix("Cookie:").removePrefix("cookie:").trim()
            if (cleaned.isEmpty() || '=' !in cleaned) return@mapNotNull null
            val map = LinkedHashMap<String, String>()
            for (part in cleaned.split(';')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val key = part.substring(0, eq).trim()
                val value = part.substring(eq + 1).trim()
                if (key.isNotEmpty() && value.isNotEmpty()) map[key] = value
            }
            map.takeIf { it.isNotEmpty() }
        }
}

/**
 * Multi-account 1B-token pool scheduler with warm-session affinity, LRU rotation,
 * 1-hour text quota cooldown, independent 7-day video budget cooldown, and 401 reauth marking.
 */
class MuseAccountScheduler(
    private val loadPool: () -> MuseAccountPoolData,
    private val savePool: (MuseAccountPoolData) -> Unit,
    private val onEvict: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val sessionAffinity = ConcurrentHashMap<String, String>()

    suspend fun <T> executeWithFailover(
        channel: MuseChannel,
        sessionKey: String? = null,
        block: suspend (MuseAccountEntry) -> T,
    ): T {
        val snapshot = loadPool()
        val now = clock()
        val enabled = snapshot.accounts.filter { !it.disabled && !it.cookies["hatch_sess"].isNullOrBlank() }
        if (enabled.isEmpty()) throw ModelError.SignInExpired(ACCOUNT_NAME)
        val nonExpired = enabled.filter { !it.needsReauth }
        if (nonExpired.isEmpty()) throw ModelError.SignInExpired(ACCOUNT_NAME)

        val healthy = nonExpired.filter { it.isHealthy(channel, now) }
            .sortedBy { it.lastUsedAtMs }
            .toMutableList()
        if (healthy.isEmpty()) throw ModelError.QuotaExceeded()

        val stickyId = sessionKey?.let { sessionAffinity[it] }
        if (stickyId != null) {
            val idx = healthy.indexOfFirst { it.id == stickyId }
            if (idx > 0) {
                val preferred = healthy.removeAt(idx)
                healthy.add(0, preferred)
            }
        }

        var lastAuthError: MuseAuthException? = null
        var lastQuotaError: MuseQuotaException? = null
        var lastModelError: ModelError? = null
        var lastUnavailableError: MuseWorkspaceUnavailableException? = null

        for (candidate in healthy) {
            try {
                val result = block(candidate)
                if (sessionKey != null) sessionAffinity[sessionKey] = candidate.id
                updateAccount(candidate.id) { entry ->
                    val ts = clock()
                    entry.copy(
                        lastUsedAtMs = ts,
                        needsReauth = false,
                        textCooldownUntilMs = if (ts >= entry.textCooldownUntilMs) 0L else entry.textCooldownUntilMs,
                        videoCooldownUntilMs = if (ts >= entry.videoCooldownUntilMs) 0L else entry.videoCooldownUntilMs,
                    )
                }
                return result
            } catch (e: CancellationException) {
                throw e
            } catch (e: MuseAuthException) {
                lastAuthError = e
                onEvict(candidate.id)
                updateAccount(candidate.id) { it.copy(needsReauth = true, lastUsedAtMs = clock()) }
            } catch (e: MuseWorkspaceUnavailableException) {
                lastUnavailableError = e
                updateAccount(candidate.id) { it.copy(lastUsedAtMs = clock()) }
            } catch (e: MuseQuotaException) {
                lastQuotaError = e
                val ts = clock()
                updateAccount(candidate.id) { entry ->
                    if (e.isVideoBudget) {
                        entry.copy(videoCooldownUntilMs = ts + VIDEO_COOLDOWN_MS, lastUsedAtMs = ts)
                    } else {
                        entry.copy(textCooldownUntilMs = ts + TEXT_COOLDOWN_MS, lastUsedAtMs = ts)
                    }
                }
            } catch (e: ModelError.QuotaExceeded) {
                lastModelError = e
                val ts = clock()
                updateAccount(candidate.id) { entry ->
                    if (channel == MuseChannel.Video) {
                        entry.copy(videoCooldownUntilMs = ts + VIDEO_COOLDOWN_MS, lastUsedAtMs = ts)
                    } else {
                        entry.copy(textCooldownUntilMs = ts + TEXT_COOLDOWN_MS, lastUsedAtMs = ts)
                    }
                }
            } catch (e: ModelError.RateLimited) {
                lastModelError = e
                val cooldown = e.retryAfterMs ?: TEXT_COOLDOWN_MS
                val ts = clock()
                updateAccount(candidate.id) { it.copy(textCooldownUntilMs = ts + cooldown, lastUsedAtMs = ts) }
            }
        }

        if (lastQuotaError != null) throw ModelError.QuotaExceeded()
        if (lastModelError != null) throw lastModelError
        if (lastUnavailableError != null) throw lastUnavailableError
        if (lastAuthError != null) throw ModelError.SignInExpired(ACCOUNT_NAME)
        throw ModelError.QuotaExceeded()
    }

    fun updateCookies(
        accountId: String,
        cookies: Map<String, String>,
        cookieExpires: Map<String, Long>,
        label: String? = null,
        vmType: String? = null,
    ) {
        updateAccount(accountId) { entry ->
            entry.copy(
                cookies = cookies,
                cookieExpires = cookieExpires,
                label = label?.takeIf { it.isNotBlank() } ?: entry.label,
                vmType = vmType?.takeIf { it.isNotBlank() } ?: entry.vmType,
            )
        }
    }

    @Synchronized
    private fun updateAccount(accountId: String, transform: (MuseAccountEntry) -> MuseAccountEntry) {
        val current = loadPool()
        val updated = current.accounts.map { if (it.id == accountId) transform(it) else it }
        if (updated != current.accounts) {
            savePool(current.copy(accounts = updated))
        }
    }

    companion object {
        const val ACCOUNT_NAME = "Meta Muse"
        const val TEXT_COOLDOWN_MS = 60 * 60_000L
        const val VIDEO_COOLDOWN_MS = 7L * 24 * 60 * 60_000L
    }
}
