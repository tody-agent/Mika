package com.wangzan101.mika.settings

import com.wangzan101.mika.core.model.muse.MuseAccountEntry
import com.wangzan101.mika.core.model.muse.MuseAccountPoolData
import com.wangzan101.mika.core.model.muse.MuseAccountScheduler
import com.wangzan101.mika.core.model.muse.MuseBootstrapResult
import com.wangzan101.mika.core.model.muse.MuseCatalog
import com.wangzan101.mika.core.model.muse.MuseConnectionPool
import com.wangzan101.mika.core.model.muse.MuseCookieParser
import com.wangzan101.mika.core.model.muse.MuseFallbackTransport
import com.wangzan101.mika.core.model.muse.MuseRuntimeClient
import com.wangzan101.mika.core.model.muse.MuseSessionHttp
import java.util.concurrent.ConcurrentHashMap

/** Returns the Meta Muse provider if connected (at most one pooled provider). */
fun ProviderStore.museProvider(): Provider? = _providers.value.firstOrNull { it.kind == ProviderConfig.Kind.Muse }

/** Reads the encrypted multi-account Meta Muse pool for [providerId]. */
fun ProviderStore.musePool(providerId: String): MuseAccountPoolData =
    MuseAccountPoolData.fromJson(providerKey(providerId))

/** Writes the encrypted Meta Muse pool for [providerId]. */
fun ProviderStore.saveMusePool(providerId: String, pool: MuseAccountPoolData) {
    synchronized(this) {
        if (provider(providerId) == null) return
        setKey(providerId, if (pool.accounts.isEmpty()) "" else pool.toJson())
    }
}

/**
 * Adds or updates one or more 1B-token Meta Muse accounts in the encrypted pool.
 * Accounts are matched by [MuseCookieParser.fingerprint] so cookie rotations update in place.
 */
fun ProviderStore.connectMuseAccounts(incoming: List<MuseAccountEntry>): Provider = synchronized(this) {
    val existingProvider = museProvider()
    val p = existingProvider ?: connect(
        name = ProviderStore.MUSE_NAME,
        kind = ProviderConfig.Kind.Muse,
        baseUrl = MuseCatalog.BASE_URL,
        apiKey = null,
        models = MuseCatalog.listedModels(),
    )
    val merged = musePool(p.id).accounts.toMutableList()
    for (entry in incoming) {
        val fp = MuseCookieParser.fingerprint(entry.cookies)
        val idx = merged.indexOfFirst {
            it.id == entry.id ||
                MuseCookieParser.fingerprint(it.cookies) == fp ||
                (entry.label.isNotBlank() && !entry.label.startsWith("Muse ") && it.label.equals(entry.label, ignoreCase = true))
        }
        if (idx >= 0) {
            val prev = merged[idx]
            museRuntimes.evict(p.id, prev.id)
            merged[idx] = prev.copy(
                label = entry.label.ifBlank { prev.label },
                cookies = entry.cookies,
                cookieExpires = entry.cookieExpires.ifEmpty { prev.cookieExpires },
                vmType = entry.vmType ?: prev.vmType,
                disabled = false,
                needsReauth = false,
                textCooldownUntilMs = 0L,
                videoCooldownUntilMs = 0L,
            )
        } else {
            merged += entry.copy(
                id = entry.id.ifBlank { fp },
                label = entry.label.ifBlank { "Muse ${merged.size + 1}" },
            )
        }
    }
    saveMusePool(p.id, MuseAccountPoolData(merged))
    if (p.models != MuseCatalog.listedModels()) {
        rememberModels(p.id, MuseCatalog.listedModels())
    }
    provider(p.id) ?: p
}

fun ProviderStore.removeMuseAccount(providerId: String, accountId: String) {
    synchronized(this) {
        val remaining = musePool(providerId).accounts.filterNot { it.id == accountId }
        museRuntimes.evict(providerId, accountId)
        saveMusePool(providerId, MuseAccountPoolData(remaining))
    }
}

fun ProviderStore.reactivateMuseAccounts(providerId: String) {
    synchronized(this) {
        val reset = musePool(providerId).accounts.map {
            it.copy(needsReauth = false, textCooldownUntilMs = 0L, videoCooldownUntilMs = 0L)
        }
        saveMusePool(providerId, MuseAccountPoolData(reset))
    }
}

fun ProviderStore.signOutMuse(providerId: String) {
    synchronized(this) {
        museRuntimes.close(providerId)
        saveMusePool(providerId, MuseAccountPoolData())
    }
}

/** Manages warm Muse Hatch sessions and cookie/pool validation per provider ID. */
class MuseProviderRuntime(
    private val store: ProviderStore,
    private val fallback: MuseFallbackTransport? = null,
) {
    private val clients = ConcurrentHashMap<String, MuseRuntimeClient>()

    fun runtimeFor(providerId: String, baseUrlOverride: String? = null): MuseRuntimeClient {
        val effectivePid = providerId.ifBlank { store.museProvider()?.id.orEmpty() }
        val effectiveBase = baseUrlOverride?.takeIf { it.isNotBlank() }
            ?: store.provider(effectivePid)?.baseUrl?.takeIf { it.isNotBlank() }
            ?: MuseCatalog.BASE_URL
        val key = "$effectivePid|$effectiveBase"
        return clients.getOrPut(key) {
            val scheduler = MuseAccountScheduler(
                loadPool = { store.musePool(effectivePid) },
                savePool = { data -> store.saveMusePool(effectivePid, data) },
                onEvict = { accId -> evict(effectivePid, accId) },
            )
            val pool = MuseConnectionPool(
                http = ProviderStore.http,
                sessionHttp = MuseSessionHttp(ProviderStore.http, effectiveBase),
                fallbackTransport = fallback,
                onCookiesUpdated = { accId, cookies, expires, label, vmType ->
                    scheduler.updateCookies(accId, cookies, expires, label, vmType)
                },
            )
            MuseRuntimeClient(scheduler, pool)
        }
    }

    fun evict(providerId: String, accountId: String) {
        val prefix = "$providerId|"
        clients.entries.forEach { (key, client) ->
            if (key.startsWith(prefix)) client.evict(accountId)
        }
    }

    fun close(providerId: String) {
        val prefix = "$providerId|"
        clients.keys.filter { it.startsWith(prefix) }.forEach { key ->
            clients.remove(key)?.closeAll()
        }
    }

    suspend fun importRawCookies(
        raw: String,
        onCookiesRotated: ((Map<String, String>) -> Unit)? = null,
    ): List<MuseAccountEntry> {
        val parsed = MuseCookieParser.parseAccounts(raw)
        require(parsed.isNotEmpty()) { "No valid hatch_sess cookie found" }
        val sessionHttp = MuseSessionHttp(ProviderStore.shortHttp, MuseCatalog.BASE_URL)
        val verified = ArrayList<MuseAccountEntry>(parsed.size)
        for ((index, cookies) in parsed.withIndex()) {
            val boot = sessionHttp.bootstrap(
                cookies,
                wakeVm = true,
                acquireToken = false,
                allowConfidentialLease = fallback != null,
                onCookiesRotated = onCookiesRotated?.let { cb ->
                    { rotated, _, _ -> cb(rotated) }
                },
            )
            val fp = MuseCookieParser.fingerprint(cookies)
            verified += when (boot) {
                is MuseBootstrapResult.StandardVm -> MuseAccountEntry(
                    id = fp,
                    label = boot.accountLabel ?: "Muse ${index + 1}",
                    cookies = boot.cookies,
                    cookieExpires = boot.cookieExpires,
                    vmType = boot.vmType,
                )
                is MuseBootstrapResult.ConfidentialVm -> MuseAccountEntry(
                    id = fp,
                    label = boot.accountLabel ?: "Muse ${index + 1}",
                    cookies = boot.cookies,
                    cookieExpires = boot.cookieExpires,
                    vmType = boot.vmType,
                )
            }
        }
        return verified
    }
}
