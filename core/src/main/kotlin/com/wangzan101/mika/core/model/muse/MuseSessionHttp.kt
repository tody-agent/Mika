// Session bootstrap and VM leasing flow adapted from lichao199208/muse2api (MIT License, Copyright (c) 2026 MUSE2API Authors).
package com.wangzan101.mika.core.model.muse

import com.wangzan101.mika.core.model.HttpSupport
import com.wangzan101.mika.core.model.ModelError
import com.wangzan101.mika.core.model.takeWhole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID

class MuseAuthException(message: String) : Exception(message)
class MuseQuotaException(message: String, val isVideoBudget: Boolean = false) : Exception(message)
class MuseConfidentialVmException(message: String) : Exception(message)
class MuseProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

sealed interface MuseBootstrapResult {
    data class StandardVm(
        val vmId: String,
        val endpointUrl: String,
        val authToken: String,
        val notaryToken: String?,
        val cookies: Map<String, String>,
        val cookieExpires: Map<String, Long>,
        val accountLabel: String?,
        val vmType: String,
    ) : MuseBootstrapResult

    data class ConfidentialVm(
        val cookies: Map<String, String>,
        val cookieExpires: Map<String, Long>,
        val accountLabel: String?,
        val vmType: String,
        val reason: String,
    ) : MuseBootstrapResult
}

/**
 * Pure-HTTP session renewal, standard-VM leasing, VM wake, and Hatch token acquisition against muse.ai.
 */
class MuseSessionHttp(
    private val http: OkHttpClient,
    private val baseUrl: String = MuseCatalog.BASE_URL,
    private val clock: () -> Long = System::currentTimeMillis,
    private val wakePollAttempts: Int = 8,
    private val wakePollDelayMs: Long = 1_500L,
) {
    private val client: OkHttpClient = http.newBuilder().followRedirects(false).build()
    private val cleanBase: String = baseUrl.trimEnd('/')

    suspend fun bootstrap(
        cookies: Map<String, String>,
        cookieExpires: Map<String, Long> = emptyMap(),
        wakeVm: Boolean = true,
        acquireToken: Boolean = true,
    ): MuseBootstrapResult {
        val curCookies = LinkedHashMap(cookies.filterValues { it.isNotBlank() })
        val curExpires = LinkedHashMap(cookieExpires)
        if (curCookies["hatch_sess"].isNullOrBlank()) {
            throw MuseAuthException("Missing hatch_sess cookie")
        }

        var session = httpJson("GET", "$cleanBase/api/session?vm_state=live", null, curCookies, curExpires)
        var status = session.str("status")
        var vmId = session.str("vm_id")
        var vmState = session.str("vm_state").uppercase()
        var vmType = session.str("vm_type")
        var vmName = session.str("vm_name")
        var endpointUrl = session.str("endpoint_url").ifBlank { session.str("endpoint") }

        if (status != "assigned") {
            val leaseBody = buildJsonObject { put("vmType", "standard") }.toString()
            val leasedStatus = httpPostBestEffort("$cleanBase/api/hatch/lease-vm", leaseBody, curCookies, curExpires)
            if (leasedStatus == 200) {
                session = httpJson("GET", "$cleanBase/api/session?vm_state=live", null, curCookies, curExpires)
                status = session.str("status")
                vmId = session.str("vm_id")
                vmState = session.str("vm_state").uppercase()
                vmType = session.str("vm_type")
                vmName = session.str("vm_name")
                endpointUrl = session.str("endpoint_url").ifBlank { session.str("endpoint") }
            }
        }

        val earlyCvmReason = confidentialVmReason(session, vmType)
        if (earlyCvmReason != null) {
            return MuseBootstrapResult.ConfidentialVm(
                curCookies,
                curExpires,
                extractAccountLabel(session, vmId),
                vmType.ifBlank { "confidential" },
                earlyCvmReason,
            )
        }

        if (wakeVm && (status != "assigned" || endpointUrl.isBlank() || (vmState.isNotEmpty() && vmState != "RUNNING"))) {
            if (vmId.isNotBlank()) {
                val wakeBody = buildJsonObject {
                    put("vm_id", vmId)
                    put("retry_count", 0)
                    put("connect_attempt_id", UUID.randomUUID().toString())
                }.toString()
                httpPostBestEffort("$cleanBase/api/hatch/vm/wake", wakeBody, curCookies, curExpires)
            }
            for (attempt in 0 until wakePollAttempts) {
                session = httpJson("GET", "$cleanBase/api/session?vm_state=live", null, curCookies, curExpires)
                status = session.str("status")
                vmId = session.str("vm_id")
                vmState = session.str("vm_state").uppercase()
                vmType = session.str("vm_type")
                vmName = session.str("vm_name")
                endpointUrl = session.str("endpoint_url").ifBlank { session.str("endpoint") }
                if (status == "assigned" && endpointUrl.isNotBlank() && (vmState.isEmpty() || vmState == "RUNNING")) {
                    break
                }
                if (attempt + 1 < wakePollAttempts && wakePollDelayMs > 0L) {
                    delay(wakePollDelayMs)
                }
            }
        }

        val label = extractAccountLabel(session, vmId)
        val cvmReason = confidentialVmReason(session, vmType)
        if (!acquireToken) {
            return if (cvmReason != null) {
                MuseBootstrapResult.ConfidentialVm(curCookies, curExpires, label, vmType.ifBlank { "confidential" }, cvmReason)
            } else {
                MuseBootstrapResult.StandardVm(
                    vmId = vmId,
                    endpointUrl = endpointUrl,
                    authToken = "",
                    notaryToken = null,
                    cookies = curCookies,
                    cookieExpires = curExpires,
                    accountLabel = label,
                    vmType = vmType.ifBlank { "standard" },
                )
            }
        }

        if (cvmReason != null) {
            return MuseBootstrapResult.ConfidentialVm(curCookies, curExpires, label, vmType.ifBlank { "confidential" }, cvmReason)
        }
        if (status != "assigned") {
            throw MuseProtocolException("Muse workspace is not assigned (status=${status.ifBlank { "none" }})")
        }
        if (vmId.isBlank() || endpointUrl.isBlank()) {
            throw MuseProtocolException("Muse session lacks VM connection details")
        }
        if (vmState.isNotEmpty() && vmState != "RUNNING") {
            throw MuseProtocolException("Muse VM is not RUNNING (state=$vmState)")
        }

        val tokenBody = buildJsonObject {
            put("vmAddress", endpointUrl)
            if (vmName.isNotBlank()) put("vmName", vmName)
        }.toString()
        val tokenJson = httpJson("POST", "$cleanBase/api/hatch/token", tokenBody, curCookies, curExpires)
        val authToken = tokenJson.str("token")
        val notaryToken = tokenJson.str("notary_token").ifBlank { null }

        if (notaryToken?.startsWith("delegation.") == true) {
            return MuseBootstrapResult.ConfidentialVm(
                curCookies,
                curExpires,
                label,
                vmType.ifBlank { "confidential" },
                "Confidential VM delegation endorsement requires WebView fallback",
            )
        }
        if (authToken.isBlank()) {
            throw MuseProtocolException("Muse hatch/token returned an empty token")
        }

        return MuseBootstrapResult.StandardVm(
            vmId = vmId,
            endpointUrl = endpointUrl,
            authToken = authToken,
            notaryToken = notaryToken,
            cookies = curCookies,
            cookieExpires = curExpires,
            accountLabel = label,
            vmType = vmType.ifBlank { "standard" },
        )
    }

    private suspend fun httpJson(
        method: String,
        url: String,
        bodyJson: String?,
        cookies: MutableMap<String, String>,
        expires: MutableMap<String, Long>,
    ): JsonObject {
        val req = buildRequest(method, url, bodyJson, cookies)
        return try {
            withContext(Dispatchers.IO) {
                client.newCall(req).execute().use { resp ->
                    harvestCookies(resp.headers("Set-Cookie"), cookies, expires)
                    when (resp.code) {
                        401 -> throw MuseAuthException("Muse session expired (HTTP 401)")
                        407 -> throw MuseProtocolException("Proxy authentication failed (HTTP 407)")
                        in 200..299 -> {
                            val raw = resp.body?.string().orEmpty()
                            if (raw.isBlank()) return@use buildJsonObject {}
                            runCatching { json.parseToJsonElement(raw).jsonObject }.getOrElse {
                                throw MuseProtocolException("Muse returned non-JSON bootstrap response")
                            }
                        }
                        else -> throw MuseProtocolException("Muse HTTP ${resp.code} for ${url.substringBefore('?')}")
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: MuseAuthException) {
            throw e
        } catch (e: MuseProtocolException) {
            throw e
        } catch (e: IOException) {
            throw HttpSupport.networkError(client, req, e)
        }
    }

    private suspend fun httpPostBestEffort(
        url: String,
        bodyJson: String,
        cookies: MutableMap<String, String>,
        expires: MutableMap<String, Long>,
    ): Int {
        val req = buildRequest("POST", url, bodyJson, cookies)
        return try {
            withContext(Dispatchers.IO) {
                client.newCall(req).execute().use { resp ->
                    harvestCookies(resp.headers("Set-Cookie"), cookies, expires)
                    if (resp.code == 401) throw MuseAuthException("Muse session expired (HTTP 401)")
                    if (resp.code == 407) throw MuseProtocolException("Proxy authentication failed (HTTP 407)")
                    resp.code
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: MuseAuthException) {
            throw e
        } catch (e: MuseProtocolException) {
            throw e
        } catch (e: IOException) {
            throw HttpSupport.networkError(client, req, e)
        }
    }

    private fun buildRequest(method: String, url: String, bodyJson: String?, cookies: Map<String, String>): Request {
        val cookieHeader = cookies.entries.filter { it.value.isNotBlank() }.joinToString("; ") { "${it.key}=${it.value}" }
        val builder = Request.Builder()
            .url(url)
            .header("Cookie", cookieHeader)
            .header("Accept", "application/json")
            .header("User-Agent", MUSE_USER_AGENT)
            .header("Origin", cleanBase)
            .header("Referer", "$cleanBase/thread/new")
            .header("Sec-Fetch-Site", "same-origin")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Dest", "empty")
        if (method == "POST") {
            val payload = (bodyJson ?: "{}").toRequestBody(JSON_MEDIA_TYPE)
            builder.header("Content-Type", "application/json").post(payload)
        } else {
            builder.get()
        }
        return builder.build()
    }

    private fun harvestCookies(
        setCookieHeaders: List<String>,
        cookies: MutableMap<String, String>,
        expires: MutableMap<String, Long>,
    ) {
        val nowSec = clock() / 1_000L
        for (raw in setCookieHeaders) {
            val pair = raw.substringBefore(';').trim()
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val name = pair.substring(0, eq).trim()
            val value = pair.substring(eq + 1).trim()
            if (name.isEmpty() || value.isEmpty()) continue
            cookies[name] = value
            MAX_AGE_REGEX.find(raw)?.groupValues?.get(1)?.toLongOrNull()?.let { maxAge ->
                expires[name] = nowSec + maxAge
            }
        }
    }

    private fun confidentialVmReason(session: JsonObject, vmType: String): String? {
        val low = vmType.trim().lowercase()
        if ("confidential" in low || low == "cvm" || low.startsWith("cvm-") || low.startsWith("cvm_")) {
            return "VM type '$vmType' requires WebView attestation"
        }
        val cvmObj = runCatching { (session["cvm_eligibility"] ?: session["cvmEligibility"])?.jsonObject }.getOrNull()
        val state = cvmObj?.let { (it["state"] ?: it["status"])?.jsonPrimitive?.contentOrNull?.uppercase() }.orEmpty()
        if (state.isNotEmpty() && state !in INELIGIBLE_CVM_STATES) {
            if ("ELIGIB" in state || state in REQUIRED_CVM_STATES) {
                return "Confidential VM eligibility state '$state' requires WebView fallback"
            }
        }
        return null
    }

    private fun extractAccountLabel(session: JsonObject, vmId: String): String? {
        val direct = session.str("email").ifBlank { session.str("account_name") }.ifBlank { session.str("username") }
        if (direct.isNotBlank()) return direct
        val user = runCatching { session["user"]?.jsonObject }.getOrNull()
        if (user != null) {
            val nested = user.str("email").ifBlank { user.str("username") }.ifBlank { user.str("name") }
            if (nested.isNotBlank()) return nested
        }
        val accountId = session.str("account_id")
        if (accountId.isNotBlank()) return accountId.takeWhole(12)
        return vmId.takeIf { it.isNotBlank() }?.let { "VM ${it.takeWhole(8)}" }
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull.orEmpty()

    companion object {
        const val MUSE_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val MAX_AGE_REGEX = Regex("max-age=(\\d+)", RegexOption.IGNORE_CASE)
        private val INELIGIBLE_CVM_STATES = setOf("NOT_ELIGIBLE", "INELIGIBLE", "NONE", "DISABLED", "N/A")
        private val REQUIRED_CVM_STATES = setOf("REQUIRED", "ENROLLED", "ENABLED")
        private val json = Json { ignoreUnknownKeys = true }
    }
}
