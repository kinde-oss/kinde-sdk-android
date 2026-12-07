package au.kinde.sdk

import android.app.Activity
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import au.kinde.sdk.model.TokenType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KindeClientTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun resetSingleton() {
        KindeClient.resetInstance()
    }

    @Test
    fun `getInstance returns the same instance on every call`() {
        installKindeMetaData(context)

        val first = KindeClient.getInstance(context)
        val second = KindeClient.getInstance(context)

        assertSame(first, second)
    }

    @Test
    fun `construction fails fast when domain meta-data is missing`() {
        installKindeMetaData(context, domain = null)

        assertThrows(IllegalStateException::class.java) {
            KindeClient.getInstance(context)
        }
    }

    @Test
    fun `construction fails fast when clientId meta-data is missing`() {
        installKindeMetaData(context, clientId = null)

        assertThrows(IllegalStateException::class.java) {
            KindeClient.getInstance(context)
        }
    }

    @Test
    fun `config domain is read and trimmed from meta-data`() {
        installKindeMetaData(context, domain = "  $TEST_DOMAIN  ")

        val client = KindeClient.getInstance(context)

        assertEquals(TEST_DOMAIN, client.configDomain)
    }

    @Test
    fun `getToken and isAuthenticated report signed-out state with empty store`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)

        assertNull(client.getToken(TokenType.ACCESS_TOKEN))
        assertNull(client.getToken(TokenType.ID_TOKEN))
        assertNull(client.getRefreshToken())
        assertFalse(client.isAuthenticated())
    }

    @Test
    fun `initial state replay fires onLogout for empty store`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        val listener = RecordingListener()

        client.notifyInitialState(listener)

        assertEquals(1, listener.logoutCount)
        assertTrue(listener.tokens.isEmpty())
    }

    @Test
    fun `events broadcast to all attached listeners`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        val listenerA = RecordingListener()
        val listenerB = RecordingListener()
        client.attachListener(listenerA)
        client.attachListener(listenerB)

        // RESULT_OK on the end-session launcher is a completed logout.
        client.onEndSessionResult(Activity.RESULT_OK, null)

        assertEquals(1, listenerA.logoutCount)
        assertEquals(1, listenerB.logoutCount)
    }

    @Test
    fun `detached listener stops receiving events`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        val listenerA = RecordingListener()
        val listenerB = RecordingListener()
        client.attachListener(listenerA)
        client.attachListener(listenerB)

        client.detachListener(listenerB)
        client.onEndSessionResult(Activity.RESULT_OK, null)

        assertEquals(1, listenerA.logoutCount)
        assertEquals(0, listenerB.logoutCount)
    }

    @Test
    fun `logout with no attached launcher clears the session locally`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        val listener = RecordingListener()
        client.attachListener(listener)

        client.logout()

        assertTrue(
            "expected local logout to complete and notify onLogout",
            awaitCondition { listener.logoutCount == 1 }
        )
        assertFalse(client.isAuthenticated())
        // A second logout must work: the isLoggingOut flag has to be reset.
        client.logout()
        assertTrue(
            "expected a second logout to complete (isLoggingOut was reset)",
            awaitCondition { listener.logoutCount == 2 }
        )
    }

    @Test
    fun `back navigation keeps an earlier facade's end-session launcher available`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        val launcherA = object : KindeClient.EndSessionLauncher {
            override fun launchEndSession(intent: android.content.Intent) = Unit
        }
        val launcherB = object : KindeClient.EndSessionLauncher {
            override fun launchEndSession(intent: android.content.Intent) = Unit
        }

        // Activity A attaches, activity B attaches on top, then B is destroyed
        // (back navigation). A's launcher must remain the active fallback.
        client.attachEndSessionLauncher(launcherA, "test.scheme://logout-a")
        client.attachEndSessionLauncher(launcherB, "test.scheme://logout-b")
        client.detachEndSessionLauncher(launcherB)

        assertSame(launcherA, client.activeEndSessionLauncher())
    }

    @Test
    fun `cancelled invitation flow can be retried`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        client.invitationState.startHandling("invite-1")

        client.onAuthorizationResult(Activity.RESULT_CANCELED, null)

        assertFalse(client.invitationState.isHandling)
        assertFalse(client.invitationState.isProcessed("invite-1"))
    }

    @Test
    fun `cancelled login notifies only the initiating listener`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        val initiator = RecordingListener()
        val bystander = RecordingListener()
        client.attachListener(initiator)
        client.attachListener(bystander)

        client.onAuthorizationResult(Activity.RESULT_CANCELED, null, initiator)

        assertEquals(1, initiator.logoutCount)
        assertEquals(0, bystander.logoutCount)
    }

    @Test
    fun `logout completes locally when the browser launch fails`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        val listener = RecordingListener()
        client.attachListener(listener)
        // Robolectric has no browser installed, so building the end-session
        // intent throws inside AppAuth — the launch must fail, and logout must
        // still complete instead of staying pending forever.
        val launcher = object : KindeClient.EndSessionLauncher {
            override fun launchEndSession(intent: android.content.Intent) = Unit
        }
        client.attachEndSessionLauncher(launcher, "test.scheme://logout")

        client.logout()

        assertTrue(
            "expected logout to fall back to local completion",
            awaitCondition { listener.logoutCount == 1 }
        )
        assertFalse(client.isLogoutInProgress())
    }

    @Test
    fun `logout stuck on a lost end-session result can be retried`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        val listener = RecordingListener()
        client.attachListener(listener)
        // Simulate a logout whose browser result was lost long ago.
        client.markLoggingOutForTest(startedAtMs = 0L)

        client.logout()

        assertTrue(
            "expected retried logout to complete after the stale one",
            awaitCondition { listener.logoutCount == 1 }
        )
        assertFalse(client.isLogoutInProgress())
    }

    @Test
    fun `recent pending logout is not restarted`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        val listener = RecordingListener()
        client.attachListener(listener)
        client.markLoggingOutForTest(startedAtMs = System.currentTimeMillis())

        client.logout()

        // The first logout is still within its result window; the second call
        // must not tear the session down underneath it.
        awaitCondition(timeoutMs = 250) { false }
        assertEquals(0, listener.logoutCount)
        assertTrue(client.isLogoutInProgress())
    }

    @Test
    fun `attaching a facade clears stale logout state`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        client.markLoggingOutForTest(startedAtMs = 0L)

        client.notifyInitialState(RecordingListener())

        assertFalse(client.isLogoutInProgress())
    }

    @Test
    fun `refresh is skipped only when another refresh rotated the token mid-wait`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)

        // A concurrent refresh rotated the token: replaying the old one would be
        // treated as reuse, so the stale request must be skipped.
        assertTrue(client.shouldSkipStaleRefresh("old-token", "rotated-token"))
        // Same token means the earlier refresh failed or didn't rotate: retrying
        // with it is the correct behavior.
        assertFalse(client.shouldSkipStaleRefresh("same-token", "same-token"))
        // Missing either side (fresh login, cleared session): proceed and let the
        // normal error handling decide.
        assertFalse(client.shouldSkipStaleRefresh(null, "rotated-token"))
        assertFalse(client.shouldSkipStaleRefresh("old-token", null))
    }

    @Test
    fun `cancelled end-session resets logging-out flag so logout can be retried`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        val listener = RecordingListener()
        client.attachListener(listener)
        // A logout must actually be pending for the cancellation to have state to
        // clear; a recent timestamp keeps the stale-recovery path out of play.
        client.markLoggingOutForTest(startedAtMs = System.currentTimeMillis())

        // Simulate the browser round-trip being cancelled by the user.
        client.onEndSessionResult(Activity.RESULT_CANCELED, null)

        assertFalse(client.isLogoutInProgress())

        // Session must remain usable and a fresh logout must still be possible.
        // This only works if the cancellation cleared the flag: the pending logout
        // was recent, so the stale-recovery path would not let a retry through.
        client.logout()
        assertTrue(
            "expected logout after a cancelled end-session to complete",
            awaitCondition { listener.logoutCount == 1 }
        )
    }

    private fun accessToken(vararg claims: Pair<String, Any?>): String {
        val now = System.currentTimeMillis() / 1000
        val base = mutableMapOf<String, Any?>("iss" to "https://$TEST_DOMAIN", "exp" to now + 3600, "aud" to org.json.JSONArray())
        claims.forEach { (k, v) -> if (v == null) base.remove(k) else base[k] = v }
        val enc = java.util.Base64.getUrlEncoder().withoutPadding()
        return enc.encodeToString("""{"alg":"RS256"}""".toByteArray()) + "." +
            enc.encodeToString(org.json.JSONObject(base).toString().toByteArray()) + ".sig"
    }

    private fun problem(token: String, canRefresh: Boolean = false, audience: String? = null) =
        KindeClient.getInstance(context).accessTokenProblem(token, "https://$TEST_DOMAIN/", audience, canRefresh, System.currentTimeMillis())

    @Test
    fun `an unexpired token from this domain backs a session`() {
        installKindeMetaData(context)

        assertNull(problem(accessToken()))
    }

    @Test
    fun `an expired token without a refresh token does not`() {
        installKindeMetaData(context)
        val now = System.currentTimeMillis() / 1000

        assertTrue(problem(accessToken("exp" to now - 3600))!!.contains("expired"))
        assertTrue("missing exp counts as expired", problem(accessToken("exp" to null))!!.contains("expired"))
    }

    @Test
    fun `an expired token with a refresh token still does, since the SDK renews it`() {
        installKindeMetaData(context)
        val now = System.currentTimeMillis() / 1000

        assertNull(problem(accessToken("exp" to now - 3600), canRefresh = true))
    }

    @Test
    fun `a token from another issuer does not`() {
        installKindeMetaData(context)

        assertTrue(problem(accessToken("iss" to "https://evil.example.com"), canRefresh = true)!!.contains("issuer"))
    }

    @Test
    fun `with an audience configured, the token must be for it`() {
        installKindeMetaData(context)

        assertTrue(problem(accessToken(), audience = "https://api.example.com")!!.contains("audience"))
        assertNull(problem(accessToken("aud" to org.json.JSONArray(listOf("https://api.example.com"))), audience = "https://api.example.com"))
    }

    @Test
    fun `with several audiences configured, the token must be for each of them`() {
        installKindeMetaData(context)
        val both = "https://api.example.com https://billing.example.com"

        assertNull(problem(accessToken("aud" to org.json.JSONArray(listOf("https://api.example.com", "https://billing.example.com"))), audience = both))
        assertTrue(problem(accessToken("aud" to org.json.JSONArray(listOf("https://api.example.com"))), audience = both)!!.contains("https://billing.example.com"))
        assertTrue(problem(accessToken("aud" to "https://api.example.com"), audience = both)!!.contains("audience"))
    }

    @Test
    fun `clock drift of up to a minute is tolerated`() {
        installKindeMetaData(context)
        val now = System.currentTimeMillis() / 1000

        assertNull(problem(accessToken("exp" to now - 30)))
    }

    @Test
    fun `a null or non-numeric exp counts as expired instead of throwing`() {
        installKindeMetaData(context)

        assertTrue(problem(accessToken("exp" to org.json.JSONObject.NULL))!!.contains("expired"))
        assertTrue(problem(accessToken("exp" to "tomorrow"))!!.contains("expired"))
        assertNull("still renewable", problem(accessToken("exp" to "tomorrow"), canRefresh = true))
    }

    // -- isAuthenticated() end to end: real signature, stored session ----------------------

    private val signingKey: java.security.KeyPair by lazy {
        java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    }

    private fun signed(vararg claims: Pair<String, Any?>, issuerDomain: String = TEST_DOMAIN): String {
        val now = System.currentTimeMillis() / 1000
        val base = mutableMapOf<String, Any?>("iss" to "https://$issuerDomain", "exp" to now + 3600, "aud" to org.json.JSONArray())
        claims.forEach { (k, v) -> if (v == null) base.remove(k) else base[k] = v }
        val enc = java.util.Base64.getUrlEncoder().withoutPadding()
        val input = enc.encodeToString("""{"alg":"RS256","kid":"k1"}""".toByteArray()) + "." +
            enc.encodeToString(org.json.JSONObject(base).toString().toByteArray())
        val sig = java.security.Signature.getInstance("SHA256withRSA").apply { initSign(signingKey.private); update(input.toByteArray()) }.sign()
        return input + "." + enc.encodeToString(sig)
    }

    /** Stores a session and the JWKS that verifies it, the way the SDK persists them, for [domain]. */
    private fun storeSession(accessToken: String, refreshToken: String?, domain: String = TEST_DOMAIN) {
        val enc = java.util.Base64.getUrlEncoder().withoutPadding()
        fun b64(i: java.math.BigInteger) = enc.encodeToString(i.toByteArray().let { if (it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it })
        val pub = signingKey.public as java.security.interfaces.RSAPublicKey
        val keys = """{"keys":[{"e":"${b64(pub.publicExponent)}","n":"${b64(pub.modulus)}","alg":"RS256","kid":"k1","kty":"RSA"}]}"""
        val config = net.openid.appauth.AuthorizationServiceConfiguration(
            android.net.Uri.parse("https://$domain/oauth2/auth"), android.net.Uri.parse("https://$domain/oauth2/token")
        )
        val request = net.openid.appauth.AuthorizationRequest.Builder(config, TEST_CLIENT_ID, "code", android.net.Uri.parse("test.scheme://callback")).build()
        val response = net.openid.appauth.AuthorizationResponse.Builder(request).setAuthorizationCode("c").setState(request.state).build()
        val state = net.openid.appauth.AuthState(response, null)
        state.update(
            net.openid.appauth.TokenResponse.Builder(response.createTokenExchangeRequest())
                .setTokenType("Bearer").setAccessToken(accessToken).setRefreshToken(refreshToken).build(),
            null
        )
        val store = au.kinde.sdk.store.Store(context, domain)
        store.saveKeys(keys)
        store.saveState(state.jsonSerializeString())
    }

    @Test
    fun `isAuthenticated accepts a valid signed session`() {
        installKindeMetaData(context)
        storeSession(signed(), refreshToken = null)

        assertTrue(KindeClient.getInstance(context).isAuthenticated())
    }

    @Test
    fun `isAuthenticated rejects an expired session that can't be renewed, and keeps a renewable one`() {
        installKindeMetaData(context)
        val now = System.currentTimeMillis() / 1000
        val expired = signed("exp" to now - 3600)

        storeSession(expired, refreshToken = null)
        assertFalse(KindeClient.getInstance(context).isAuthenticated())

        storeSession(expired, refreshToken = "rt_1")
        assertTrue(KindeClient.getInstance(context).isAuthenticated())
    }

    @Test
    fun `isAuthenticated rejects a validly signed token from another issuer`() {
        installKindeMetaData(context)
        storeSession(signed(issuerDomain = "evil.example.com"), refreshToken = "rt_1")

        assertFalse(KindeClient.getInstance(context).isAuthenticated())
    }

    @Test
    fun `isAuthenticated checks the issuer against a per-login domain override`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        // A login with a domain override switches the client to that domain (and its
        // store) before the browser opens; Robolectric has no browser, so it stops there.
        runCatching {
            client.login(null, null, null, TEST_DOMAIN_US, null, null, null, "test.scheme://callback", listOf("openid")) {}
        }

        storeSession(signed(issuerDomain = TEST_DOMAIN_US), refreshToken = null, domain = TEST_DOMAIN_US)
        assertTrue("issued by the override domain", client.isAuthenticated())

        storeSession(signed(issuerDomain = TEST_DOMAIN), refreshToken = null, domain = TEST_DOMAIN_US)
        assertFalse("issued by the configured domain, not the one in use", client.isAuthenticated())
    }

    @Test
    fun `key caches from older minified builds are cleared so keys are fetched again`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        val store = au.kinde.sdk.store.Store(context, "cache-test.kinde.com")

        // Field names an older build obfuscated: Gson can't map them to Keys/Key.
        store.saveKeys("""{"a":[{"a":"AQAB","b":"mod","c":"RS256","d":"k1","e":"RSA"}]}""")
        assertFalse(client.hasUsableKeys(store))
        assertNull(store.getKeys())

        store.saveKeys("""{"keys":[{"e":"AQAB","n":"mod","alg":"RS256","kid":"k1","kty":"RSA"}]}""")
        assertTrue(client.hasUsableKeys(store))
    }

    @Test
    fun `the six-field UserProfileV2 constructor still works`() {
        val profile = au.kinde.sdk.api.model.UserProfileV2("id", "pid", "Ann Lee", "Ann", "Lee", "2026-01-01")
        assertEquals("Ann", profile.givenName)
        assertNull(profile.email)
    }

    @Test
    fun `Management API calls are deprecated with the reason`() {
        val methods = (KindeClient::class.java.methods + KindeSDK::class.java.methods)
            .filter { it.name == "getUsers" || it.name == "createUser" }

        assertTrue(methods.size >= 4)
        methods.forEach { m ->
            val deprecated = m.getAnnotation(Deprecated::class.java)
            assertTrue("${m.declaringClass.simpleName}.${m.name} is deprecated", deprecated != null)
            assertTrue(deprecated!!.message.contains("machine-to-machine"))
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun `calling a Management API method logs why once and still behaves as before`() {
        installKindeMetaData(context)
        val client = KindeClient.getInstance(context)
        org.robolectric.shadows.ShadowLog.clear()

        // Signed out, off the main thread: unchanged behaviour is a null result.
        var users: Any? = "unset"
        Thread { users = client.getUsers(); client.getUsers(); client.createUser() }.apply { start(); join() }

        assertNull(users)
        val warnings = org.robolectric.shadows.ShadowLog.getLogsForTag("KindeSDK").map { it.msg }.filter { it.contains("is deprecated") }
        assertEquals("one warning per method", 2, warnings.size)
        assertTrue(warnings.any { it.startsWith("getUsers()") && it.contains("backend") })
        assertTrue(warnings.any { it.startsWith("createUser()") })
    }
}
