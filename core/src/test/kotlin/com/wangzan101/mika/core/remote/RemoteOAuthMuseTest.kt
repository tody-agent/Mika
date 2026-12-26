package com.wangzan101.mika.core.remote

import com.wangzan101.mika.core.mcp.McpEndpoint
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64

class RemoteOAuthMuseTest {
    private val base = "https://mika.tailnet.ts.net"
    private var now = 1_000_000L
    private var stored: String? = null

    private fun server() = RemoteOAuth({ base }, McpEndpoint.path, { stored }, { stored = it }, { now })

    private fun req(
        method: String,
        path: String,
        body: String = "",
        query: String = "",
        headers: Map<String, String> = emptyMap(),
    ) = HttpRequest(
        method,
        path,
        headers,
        body.toByteArray(Charsets.UTF_8),
        InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0)),
        query = query,
        source = "tailscale|100.64.0.1",
    )

    private fun json(r: HttpResponse) = Json.parseToJsonElement(r.body.toString(Charsets.UTF_8)) as JsonObject
    private fun form(vararg p: Pair<String, String>) =
        p.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, Charsets.UTF_8)}" }

    private fun query(location: String) = URI(location).rawQuery.split('&').associate {
        it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
    }

    private fun authorizeCode(oauth: RemoteOAuth, redirect: String, verifier: String): String {
        val page = oauth.handle(
            req(
                "GET",
                RemoteOAuth.AUTHORIZE,
                query = form(
                    "client_id" to RemoteOAuth.MUSE_CLIENT_ID,
                    "redirect_uri" to redirect,
                    "response_type" to "code",
                    "code_challenge" to RemoteOAuth.s256(verifier),
                    "code_challenge_method" to "S256",
                ),
            ),
        )!!
        assertEquals(200, page.status)
        val ok = oauth.handle(
            req(
                "POST",
                RemoteOAuth.AUTHORIZE,
                body = form(
                    "client_id" to RemoteOAuth.MUSE_CLIENT_ID,
                    "redirect_uri" to redirect,
                    "response_type" to "code",
                    "code_challenge" to RemoteOAuth.s256(verifier),
                    "code_challenge_method" to "S256",
                    "state" to "s1",
                    "code" to oauth.code.value,
                    "action" to "allow",
                ),
            ),
        )!!
        assertEquals(302, ok.status)
        return query(ok.headers.getValue("Location")).getValue("code")
    }

    @Test
    fun metadataAdvertisesBasicPostAndNoneAuthMethods() {
        val oauth = server()
        val meta = json(oauth.handle(req("GET", RemoteOAuth.SERVER_METADATA))!!)
        val methods = (meta["token_endpoint_auth_methods_supported"] as JsonArray).map { it.jsonPrimitive.content }
        assertTrue("none" in methods)
        assertTrue("client_secret_basic" in methods)
        assertTrue("client_secret_post" in methods)
    }

    @Test
    fun preRegisteredMuseClientSupportsBothCallbacksPostAndBasicAuthAndSurvivesPruning() {
        val oauth = server()
        val verifier = "m".repeat(50)

        // Callback 1: muse.ai with client_secret_post style (client_id in body)
        val code1 = authorizeCode(oauth, RemoteOAuth.MUSE_REDIRECT_URIS[0], verifier)
        val token1Resp = oauth.handle(
            req(
                "POST",
                RemoteOAuth.TOKEN,
                body = form(
                    "grant_type" to "authorization_code",
                    "client_id" to RemoteOAuth.MUSE_CLIENT_ID,
                    "client_secret" to "unused",
                    "code" to code1,
                    "redirect_uri" to RemoteOAuth.MUSE_REDIRECT_URIS[0],
                    "code_verifier" to verifier,
                ),
            ),
        )!!
        assertEquals(200, token1Resp.status)
        val access1 = json(token1Resp)["access_token"]!!.jsonPrimitive.content
        assertTrue(oauth.accepts(access1))

        // Callback 2: agent.meta.ai with Authorization: Basic
        val code2 = authorizeCode(oauth, RemoteOAuth.MUSE_REDIRECT_URIS[1], verifier)
        val basic = Base64.getEncoder().encodeToString("${RemoteOAuth.MUSE_CLIENT_ID}:any-secret".toByteArray(Charsets.UTF_8))
        val token2Resp = oauth.handle(
            req(
                "POST",
                RemoteOAuth.TOKEN,
                body = form(
                    "grant_type" to "authorization_code",
                    "code" to code2,
                    "redirect_uri" to RemoteOAuth.MUSE_REDIRECT_URIS[1],
                    "code_verifier" to verifier,
                ),
                headers = mapOf("authorization" to "Basic $basic"),
            ),
        )!!
        assertEquals(200, token2Resp.status)
        val access2 = json(token2Resp)["access_token"]!!.jsonPrimitive.content
        assertTrue(oauth.accepts(access2))

        // Mismatched client_id between Basic header and form body is rejected.
        val mismatchCode = authorizeCode(oauth, RemoteOAuth.MUSE_REDIRECT_URIS[0], verifier)
        val mismatch = oauth.handle(
            req(
                "POST",
                RemoteOAuth.TOKEN,
                body = form(
                    "grant_type" to "authorization_code",
                    "client_id" to "other-client",
                    "code" to mismatchCode,
                    "redirect_uri" to RemoteOAuth.MUSE_REDIRECT_URIS[0],
                    "code_verifier" to verifier,
                ),
                headers = mapOf("authorization" to "Basic $basic"),
            ),
        )!!
        assertEquals(400, mismatch.status)

        // Dynamic registration spam pruning must NOT evict mika-muse.
        repeat(60) { i ->
            val reg = oauth.handle(
                req("POST", RemoteOAuth.REGISTER, """{"client_name":"Dyn$i","redirect_uris":["https://example.com/cb"]}"""),
            )
            assertNotNull(reg)
        }
        val codeAfterPrune = authorizeCode(oauth, RemoteOAuth.MUSE_REDIRECT_URIS[0], verifier)
        assertTrue(codeAfterPrune.isNotEmpty())

        // revokeAll clears tokens but keeps mika-muse pre-registered.
        oauth.revokeAll()
        assertFalse(oauth.accepts(access1))
        assertFalse(oauth.accepts(access2))
        val codeAfterRevoke = authorizeCode(oauth, RemoteOAuth.MUSE_REDIRECT_URIS[1], verifier)
        assertTrue(codeAfterRevoke.isNotEmpty())
    }
}
