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
open class MuseProtocolException(message: String, cause: Throwable? = null) : Exception(message, cause)

enum class MuseUnavailableKind { GeoGated, OnboardingPending, CapacityUnavailable }

class MuseWorkspaceUnavailableException(
    val kind: MuseUnavailableKind,
    val sessionStatus: String,
    val leaseHttpCode: Int = 0,
    message: String,
) : MuseProtocolException(message)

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
 * Pure-HTTP session renewal, standard/CVM leasing, VM wake, and Hatch token acquisition against muse.ai.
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
        allowConfidentialLease: Boolean = true,
        onCookiesRotated: ((cookies: Map<String, String>, cookieExpires: Map<String, Long>, accountLabel: String?) -> Unit)? = null,
    ): MuseBootstrapResult {
        val curCookies = LinkedHashMap(cookies.filterValues { it.isNotBlank() })
        val curExpires = LinkedHashMap(cookieExpires)
        if (curCookies["hatch_sess"].isNullOrBlank()) {
            throw MuseAuthException("Missing hatch_sess cookie")
        }

        var lastLabel: String? = null
        fun notifyRotated() {
            if (curCookies != cookies || curExpires != cookieExpires) {
                onCookiesRotated?.invoke(LinkedHashMap(curCookies), LinkedHashMap(curExpires), lastLabel)
            }
        }

        try {
            var session = httpJson("GET", "$cleanBase/api/session?vm_state=live", null, curCookies, curExpires)
            var status = session.str("status")
            var vmId = session.str("vm_id")
            var vmState = session.str("vm_state").uppercase()
            var vmType = session.str("vm_type")
            var vmName = session.str("vm_name")
            var endpointUrl = session.str("endpoint_url").ifBlank { session.str("endpoint") }
            extractAccountLabel(session, vmId)?.takeIf { it.isNotBlank() }?.let { lastLabel = it }

            var leaseAttempt: LeaseAttempt? = null
            if (status != "assigned") {
                val standardBody = buildJsonObject { put("vmType", "standard") }.toString()
                val standardAttempt = httpPostJsonBestEffort("$cleanBase/api/hatch/lease-vm", standardBody, curCookies, curExpires)
                leaseAttempt = standardAttempt
                if (standardAttempt.code == 200) {
                    session = httpJson("GET", "$cleanBase/api/session?vm_state=live", null, curCookies, curExpires)
                    status = session.str("status")
                    vmId = session.str("vm_id")
                    vmState = session.str("vm_state").uppercase()
                    vmType = session.str("vm_type")
                    vmName = session.str("vm_name")
                    endpointUrl = session.str("endpoint_url").ifBlank { session.str("endpoint") }
                    extractAccountLabel(session, vmId)?.takeIf { it.isNotBlank() }?.let { lastLabel = it }
                }
                if (status != "assigned" && allowConfidentialLease && standardAttempt.code !in setOf(401, 403)) {
                    val cvmBody = buildJsonObject { put("vmType", "confidential") }.toString()
                    val cvmAttempt = httpPostJsonBestEffort("$cleanBase/api/hatch/lease-vm", cvmBody, curCookies, curExpires)
                    leaseAttempt = if (cvmAttempt.code == 200 || cvmAttempt.body.isNotEmpty() || cvmAttempt.code == 403) {
                        cvmAttempt
                    } else {
                        standardAttempt
                    }
                    if (cvmAttempt.code == 200) {
                        session = httpJson("GET", "$cleanBase/api/session?vm_state=live", null, curCookies, curExpires)
                        status = session.str("status")
                        vmId = session.str("vm_id")
                        vmState = session.str("vm_state").uppercase()
                        vmType = session.str("vm_type")
                        vmName = session.str("vm_name")
                        endpointUrl = session.str("endpoint_url").ifBlank { session.str("endpoint") }
                        extractAccountLabel(session, vmId)?.takeIf { it.isNotBlank() }?.let { lastLabel = it }
                    }
                }
            }

            if (status == "assigned") {
                val earlyCvmReason = confidentialVmReason(session, vmType)
                if (earlyCvmReason != null) {
                    return MuseBootstrapResult.ConfidentialVm(
                        curCookies,
                        curExpires,
                        lastLabel ?: extractAccountLabel(session, vmId),
                        vmType.ifBlank { "confidential" },
                        earlyCvmReason,
                    )
                }
            }

            if (wakeVm && vmId.isNotBlank() && vmState != "DISABLED" && (status != "assigned" || endpointUrl.isBlank() || (vmState.isNotEmpty() && vmState != "RUNNING"))) {
                val wakeBody = buildJsonObject {
                    put("vm_id", vmId)
                    put("retry_count", 0)
                    put("connect_attempt_id", UUID.randomUUID().toString())
                }.toString()
                httpPostJsonBestEffort("$cleanBase/api/hatch/vm/wake", wakeBody, curCookies, curExpires)
                for (attempt in 0 until wakePollAttempts) {
                    session = httpJson("GET", "$cleanBase/api/session?vm_state=live", null, curCookies, curExpires)
                    status = session.str("status")
                    vmId = session.str("vm_id")
                    vmState = session.str("vm_state").uppercase()
                    vmType = session.str("vm_type")
                    vmName = session.str("vm_name")
                    endpointUrl = session.str("endpoint_url").ifBlank { session.str("endpoint") }
                    extractAccountLabel(session, vmId)?.takeIf { it.isNotBlank() }?.let { lastLabel = it }
                    if (status == "assigned" && endpointUrl.isNotBlank() && (vmState.isEmpty() || vmState == "RUNNING")) {
                        break
                    }
                    if (attempt + 1 < wakePollAttempts && wakePollDelayMs > 0L) {
                        delay(wakePollDelayMs)
                    }
                }
            }

            val label = lastLabel ?: extractAccountLabel(session, vmId)
            if (status != "assigned") {
                throw buildUnavailableException(session, status, leaseAttempt, curCookies, curExpires)
            }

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
        } catch (e: CancellationException) {
            throw e
        } catch (e: MuseAuthException) {
            throw e
        } catch (e: Throwable) {
            notifyRotated()
            throw e
        }
    }

    private suspend fun buildUnavailableException(
        session: JsonObject,
        status: String,
        leaseAttempt: LeaseAttempt?,
        cookies: MutableMap<String, String>,
        expires: MutableMap<String, Long>,
    ): MuseWorkspaceUnavailableException {
        val leaseCode = leaseAttempt?.code ?: 0
        val leaseBody = leaseAttempt?.body ?: JsonObject(emptyMap())
        val accessHtml = httpTextBestEffort("$cleanBase/access", cookies, expires)
        val accessLow = accessHtml.orEmpty().lowercase()
        val errBlob = listOf(
            session.str("reason"),
            session.str("unavailable_reason"),
            session.str("error"),
            session.str("message"),
            leaseBody.str("reason"),
            leaseBody.str("error"),
            leaseBody.str("message"),
        ).joinToString(" ").lowercase()

        val kind = when {
            GEO_GATED_REGEX.containsMatchIn(accessLow) ||
                GEO_ERROR_HINTS.any { it in errBlob } -> MuseUnavailableKind.GeoGated
            leaseCode == 403 ||
                NO_HATCH_ACCESS_REGEX.containsMatchIn(accessLow) ||
                WAITLISTED_REGEX.containsMatchIn(accessLow) ||
                CCV_REQUIRED_REGEX.containsMatchIn(accessLow) ||
                INVITE_AVAILABLE_REGEX.containsMatchIn(accessLow) ||
                ONBOARDING_ERROR_HINTS.any { it in errBlob } -> MuseUnavailableKind.OnboardingPending
            else -> MuseUnavailableKind.CapacityUnavailable
        }

        val statusLabel = status.ifBlank { "none" }
        val prefix = "Muse workspace is not assigned (status=$statusLabel)"
        val detail = when (kind) {
            MuseUnavailableKind.GeoGated ->
                "$prefix — Meta Muse is unavailable in your current region/IP. Connect a VPN to US, Singapore, Japan, Canada, or Australia and retry."
            MuseUnavailableKind.OnboardingPending ->
                "$prefix — Finish first-time activation on muse.ai (/access → /thread/new) until the chat box opens (use a US, Singapore, Japan, Canada, or Australia VPN if geo-restricted)."
            MuseUnavailableKind.CapacityUnavailable ->
                "$prefix — No workspace VM is currently available. Wait a moment and retry, or open muse.ai/thread/new in a supported region (US, Singapore, Japan, Canada, or Australia)."
        }
        return MuseWorkspaceUnavailableException(
            kind = kind,
            sessionStatus = statusLabel,
            leaseHttpCode = leaseCode,
            message = detail,
        )
    }

    private data class LeaseAttempt(val code: Int, val body: JsonObject)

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

    private suspend fun httpPostJsonBestEffort(
        url: String,
        bodyJson: String,
        cookies: MutableMap<String, String>,
        expires: MutableMap<String, Long>,
    ): LeaseAttempt {
        val req = buildRequest("POST", url, bodyJson, cookies)
        return try {
            withContext(Dispatchers.IO) {
                client.newCall(req).execute().use { resp ->
                    harvestCookies(resp.headers("Set-Cookie"), cookies, expires)
                    if (resp.code == 401) throw MuseAuthException("Muse session expired (HTTP 401)")
                    if (resp.code == 407) throw MuseProtocolException("Proxy authentication failed (HTTP 407)")
                    val raw = resp.body?.string().orEmpty()
                    val obj = if (raw.isBlank()) {
                        JsonObject(emptyMap())
                    } else {
                        runCatching { json.parseToJsonElement(raw).jsonObject }.getOrDefault(JsonObject(emptyMap()))
                    }
                    LeaseAttempt(resp.code, obj)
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

    private suspend fun httpTextBestEffort(
        url: String,
        cookies: MutableMap<String, String>,
        expires: MutableMap<String, Long>,
    ): String? {
        val req = buildRequest("GET", url, null, cookies, accept = "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
        return try {
            withContext(Dispatchers.IO) {
                client.newCall(req).execute().use { resp ->
                    harvestCookies(resp.headers("Set-Cookie"), cookies, expires)
                    if (resp.code !in 200..299) return@use null
                    resp.body?.string()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        }
    }

    private fun buildRequest(
        method: String,
        url: String,
        bodyJson: String?,
        cookies: Map<String, String>,
        accept: String = "application/json",
    ): Request {
        val cookieHeader = cookies.entries.filter { it.value.isNotBlank() }.joinToString("; ") { "${it.key}=${it.value}" }
        val builder = Request.Builder()
            .url(url)
            .header("Cookie", cookieHeader)
            .header("Accept", accept)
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
            if (name.isEmpty()) continue
            val maxAge = MAX_AGE_REGEX.find(raw)?.groupValues?.get(1)?.toLongOrNull()
            if (value.isEmpty() || (maxAge != null && maxAge <= 0L)) {
                cookies.remove(name)
                expires.remove(name)
                continue
            }
            cookies[name] = value
            if (maxAge != null) {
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
        val direct = session.str("email")
            .ifBlank { session.str("account_email") }
            .ifBlank { session.str("account_name") }
            .ifBlank { session.str("username") }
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
        private val MAX_AGE_REGEX = Regex("max-age=(-?\\d+)", RegexOption.IGNORE_CASE)
        private val GEO_GATED_REGEX = Regex("\"isgeogated\"\\s*:\\s*true")
        private val NO_HATCH_ACCESS_REGEX = Regex("\"hashatchaccess\"\\s*:\\s*false")
        private val WAITLISTED_REGEX = Regex("\"waitliststatus\"\\s*:\\s*\"waitlisted\"")
        private val CCV_REQUIRED_REGEX = Regex("\"ccvstatus\"\\s*:\\s*\"required\"")
        private val INVITE_AVAILABLE_REGEX = Regex("\"invitecodeentryavailable\"\\s*:\\s*true")
        private val GEO_ERROR_HINTS = listOf("geo", "region", "country", "not available in your")
        private val ONBOARDING_ERROR_HINTS = listOf("waitlist", "tos", "terms", "onboard", "invite", "age verification")
        private val INELIGIBLE_CVM_STATES = setOf("NOT_ELIGIBLE", "INELIGIBLE", "NONE", "DISABLED", "N/A")
        private val REQUIRED_CVM_STATES = setOf("REQUIRED", "ENROLLED", "ENABLED")
        private val json = Json { ignoreUnknownKeys = true }
    }
}
