package au.kinde.sdk

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Base64.URL_SAFE
import android.util.Base64.decode
import androidx.core.net.toUri
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import au.kinde.sdk.api.ApiOptions
import au.kinde.sdk.api.FeatureFlagsApi
import au.kinde.sdk.api.OAuthApi
import au.kinde.sdk.api.PermissionsApi
import au.kinde.sdk.api.RolesApi
import au.kinde.sdk.api.UsersApi
import au.kinde.sdk.api.model.entitlements.EntitlementResponse
import au.kinde.sdk.api.model.entitlements.EntitlementsResponse
import au.kinde.sdk.api.model.CreateUser200Response
import au.kinde.sdk.api.model.CreateUserRequest
import au.kinde.sdk.api.model.User
import au.kinde.sdk.api.model.UserProfile
import au.kinde.sdk.api.model.UserProfileV2
import au.kinde.sdk.infrastructure.ApiClient
import au.kinde.sdk.keys.Keys
import au.kinde.sdk.keys.KeysApi
import au.kinde.sdk.model.ClaimData
import au.kinde.sdk.model.Flag
import au.kinde.sdk.model.TokenType
import au.kinde.sdk.store.Store
import au.kinde.sdk.token.TokenApi
import au.kinde.sdk.token.TokenRepository
import au.kinde.sdk.utils.ClaimApi
import au.kinde.sdk.utils.ClaimDelegate
import au.kinde.sdk.utils.TokenProvider
import au.kinde.sdk.utils.callApi
import com.google.gson.Gson
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.CodeVerifierUtil
import net.openid.appauth.EndSessionRequest
import org.json.JSONArray
import org.json.JSONObject
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenRequest
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import java.math.BigInteger
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Application-scoped core of the Kinde SDK.
 *
 * Owns everything that must outlive any single activity: the persisted auth state,
 * the in-memory [AuthState], the token refresh schedule, and the API clients.
 * There is exactly one instance per process, obtained via [getInstance], so every
 * [KindeSDK] facade (one per activity) shares the same token state and the same
 * refresh loop.
 *
 * Use this class directly wherever tokens are needed without an activity — for
 * example an OkHttp interceptor or a background worker:
 *
 * ```
 * val token = KindeClient.getInstance(context).getToken(TokenType.ACCESS_TOKEN)
 * ```
 *
 * Login, registration and logout open a browser tab and therefore still require
 * an activity-bound [KindeSDK].
 */
class KindeClient private constructor(
    private val appContext: Context,
    initialConfig: KindeConfig?
) : TokenProvider, ClaimApi by ClaimDelegate {

    /**
     * Bridge to an activity-bound facade capable of launching the end-session
     * browser tab. Registered by [KindeSDK] while its activity is alive.
     */
    internal interface EndSessionLauncher {
        fun launchEndSession(intent: Intent)
    }

    private val gson = Gson()
    private val serviceConfiguration: AuthorizationServiceConfiguration

    @Volatile
    private lateinit var state: AuthState

    // Created lazily: consumers that only read tokens (interceptors, workers)
    // never need the browser service binding this creates.
    private val authService by lazy { AuthorizationService(appContext) }

    internal val configDomain: String
    private val configClientId: String
    internal val audience: String?

    // What this instance was configured with: the programmatic config (audience
    // normalized by getInstance), or the resolved manifest values. getInstance
    // compares later non-null configs against this to reject conflicting
    // re-configuration.
    internal val activeConfig: KindeConfig

    // Runtime overrides for domain and clientId (cleared on logout)
    @Volatile
    private var runtimeDomain: String? = null

    @Volatile
    private var runtimeClientId: String? = null
    private var store: Store
    private lateinit var tokenRepository: TokenRepository
    private val apiClient: ApiClient
    private lateinit var keysApi: KeysApi
    private lateinit var oAuthApi: OAuthApi
    @Suppress("DEPRECATION")
    private lateinit var usersApi: UsersApi
    private lateinit var permissionsApi: PermissionsApi
    private lateinit var rolesApi: RolesApi
    private lateinit var featureFlagsApi: FeatureFlagsApi
    private val tokenRefreshHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var tokenRefreshRunnable: Runnable? = null

    @Volatile
    private var isPaused = false
    private var lastTokenUpdateTime = 0L
    private val stateLock = Object()
    private val refreshLock = Object()

    // Pending revocations: every change to a store's list happens under
    // revocationLock (never during a network call), and one worker sends them.
    private val revocationLock = Any()
    private val revocationJobs = LinkedHashSet<Store>()
    private var revocationWorkerRunning = false
    // Domains with pending revocations, kept in storage that startup always reads, so
    // a logout from a runtime domain is retried on the next launch even when the app
    // doesn't select that domain again. Domain names only, no tokens.
    private val revocationDomainPrefs by lazy {
        appContext.getSharedPreferences(REVOCATION_DOMAINS_PREFS, Context.MODE_PRIVATE)
    }

    private val domainSwitchLock = Object()

    @Volatile
    private var isRefreshing = false

    @Volatile
    private var isLoggingOut = false

    // When the in-flight logout claimed the flag. The end-session browser result
    // can be lost (initiating activity destroyed with the tab open), and with a
    // process-wide client a lost result must not block logout/refresh forever.
    @Volatile
    private var logoutStartedAt = 0L

    // How long to wait for the end-session result before treating the logout as
    // abandoned and allowing recovery.
    @androidx.annotation.VisibleForTesting
    internal var logoutResultTimeoutMs = 60_000L

    @Volatile
    private var activeBackgroundOperations = 0

    // Listeners from all currently alive facades. A list (not a set) so two
    // facades sharing one listener instance count as two attachments and the
    // first facade's destroy cannot silence the second; broadcasts dedupe by
    // instance. Broadcasts must never happen while a lock is held (see the
    // snapshot-then-notify pattern in getToken).
    private val listeners = CopyOnWriteArrayList<SDKListener>()

    // Every alive facade's end-session launcher with its paired logout
    // redirect. Background-triggered logouts fall back to the most recently
    // attached route, so back-navigation destroying a newer activity does not
    // strand logout without a browser launcher.
    private data class EndSessionRoute(
        val launcher: EndSessionLauncher,
        val logoutRedirect: String
    )

    private val endSessionRoutes = CopyOnWriteArrayList<EndSessionRoute>()

    // Centralized invitation state management
    internal val invitationState = InvitationState()

    // Cache infrastructure for API responses
    private data class CacheEntry<T>(
        val data: T,
        val timestamp: Long
    )

    @Volatile
    private var permissionsCache: CacheEntry<ClaimData.Permissions>? = null

    @Volatile
    private var rolesCache: CacheEntry<ClaimData.Roles>? = null

    @Volatile
    private var flagsCache: CacheEntry<Map<String, Flag>>? = null

    init {
        if (initialConfig != null) {
            // Programmatic configuration is authoritative for all three values:
            // the manifest is not consulted at all, so a null audience means
            // "no audience" rather than "fall back to meta-data". Domain and
            // clientId were already validated in getInstance.
            configDomain = initialConfig.domain
            configClientId = initialConfig.clientId
            audience = initialConfig.audience?.trim()?.takeIf { it.isNotBlank() }
        } else {
            @Suppress("DEPRECATION")
            val appInfo = appContext.packageManager.getApplicationInfo(
                appContext.packageName,
                PackageManager.GET_META_DATA
            )
            // Required configuration: fail fast so the SDK is never constructed in an
            // invalid state. A missing value here is a developer/configuration error,
            // not a runtime auth error, so it is thrown rather than routed through onException.
            val metaData = appInfo.metaData
                ?: throw IllegalStateException("No meta-data found in AndroidManifest; $DOMAIN_KEY and $CLIENT_ID_KEY are required")
            configDomain = metaData.getString(DOMAIN_KEY)?.trim()?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("$DOMAIN_KEY is not present at meta-data")
            configClientId = metaData.getString(CLIENT_ID_KEY)?.trim()?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("$CLIENT_ID_KEY is not present at meta-data")
            // Prefer the namespaced key; fall back to the legacy non-namespaced "audience"
            // key for backwards compatibility with apps configured before the rename.
            // Blank/whitespace-only values are treated as missing so a blank namespaced
            // key does not shadow a valid legacy value.
            audience = metaData.getString(AUDIENCE_KEY)?.trim()?.takeIf { it.isNotBlank() }
                ?: metaData.getString(AUDIENCE_KEY_LEGACY)?.trim()?.takeIf { it.isNotBlank() }
        }
        activeConfig = initialConfig ?: KindeConfig(configDomain, configClientId, audience)
        serviceConfiguration = getServiceConfiguration(configDomain)

        store = Store(appContext, configDomain)

        val stateJson = store.getState()
        state = if (!stateJson.isNullOrEmpty()) {
            AuthState.jsonDeserialize(stateJson)
        } else {
            AuthState(serviceConfiguration)
        }

        apiClient = ApiClient(HTTPS.format(configDomain), authNames = arrayOf(BEARER_AUTH))

        createServices()

        ClaimDelegate.tokenProvider = this

        initializeStoreData()
        recoverPendingRevocations()

        // The refresh schedule follows the whole app's foreground state rather than
        // any single activity's, so navigation and recreation no longer cancel it.
        runOnMainThread {
            // Seed from the current state: if the client is first created while the
            // process is already backgrounded (worker, interceptor), no onStop will
            // fire to pause the schedule.
            isPaused = !ProcessLifecycleOwner.get().lifecycle.currentState
                .isAtLeast(Lifecycle.State.STARTED)
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    isPaused = false
                    refreshState()
                    if (isAuthenticated()) {
                        scheduleTokenRefresh()
                    }
                }

                override fun onStop(owner: LifecycleOwner) {
                    // Cancel scheduled refresh when app goes to background to save battery
                    isPaused = true
                    cancelTokenRefresh()
                }
            })
        }
    }

    private fun runOnMainThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            tokenRefreshHandler.post(block)
        }
    }

    internal fun attachListener(listener: SDKListener) {
        listeners.add(listener)
    }

    internal fun detachListener(listener: SDKListener) {
        // Removes one attachment only: a listener instance shared by several
        // facades stays subscribed until its last facade is destroyed.
        listeners.remove(listener)
    }

    internal fun attachEndSessionLauncher(launcher: EndSessionLauncher, logoutRedirect: String) {
        endSessionRoutes.add(EndSessionRoute(launcher, logoutRedirect))
    }

    internal fun detachEndSessionLauncher(launcher: EndSessionLauncher) {
        endSessionRoutes.removeAll { it.launcher === launcher }
    }

    @androidx.annotation.VisibleForTesting
    internal fun activeEndSessionLauncher(): EndSessionLauncher? =
        endSessionRoutes.lastOrNull()?.launcher

    private fun notifyNewToken(token: String) {
        LinkedHashSet(listeners).forEach { it.onNewToken(token) }
    }

    private fun notifyLogout() {
        LinkedHashSet(listeners).forEach { it.onLogout() }
    }

    private fun notifyException(exception: Exception) {
        val snapshot = LinkedHashSet(listeners)
        if (snapshot.isEmpty()) {
            // Nothing attached (e.g. client warmed up from Application.onCreate);
            // surface the failure somewhere rather than dropping it silently.
            android.util.Log.w("KindeSDK", "No SDKListener attached; dropping exception", exception)
            return
        }
        snapshot.forEach { it.onException(exception) }
    }

    // Flow-level events (a cancelled or failed browser round-trip) go to the
    // facade that initiated the flow when known, matching the pre-refactor
    // per-activity behavior; session-level events still broadcast.
    private fun notifyNewTokenTo(target: SDKListener?, token: String) {
        target?.onNewToken(token) ?: notifyNewToken(token)
    }

    private fun notifyLogoutTo(target: SDKListener?) {
        target?.onLogout() ?: notifyLogout()
    }

    private fun notifyExceptionTo(target: SDKListener?, exception: Exception) {
        target?.onException(exception) ?: notifyException(exception)
    }

    /**
     * Replays the current auth state to a newly attached listener, mirroring the
     * events a freshly constructed [KindeSDK] has always emitted: a token for a
     * restored session, or a logout signal when no session exists.
     */
    internal fun notifyInitialState(listener: SDKListener) {
        // Pre-refactor, a recreated activity started with a fresh instance, which
        // implicitly recovered from a logout whose browser result was lost. With a
        // shared client, recover explicitly when a new facade attaches.
        recoverStaleLogout()

        // Pre-refactor, every activity construction re-ran the keys fetch, so a
        // transient failure self-healed on the next screen. Preserve that: retry
        // whenever a facade attaches and keys are still missing.
        if (store.getKeys().isNullOrEmpty()) {
            initializeStoreData()
        }

        val stateJson = store.getState()
        if (!stateJson.isNullOrEmpty()) {
            if (isAuthenticated()) {
                val accessToken = synchronized(stateLock) { state.accessToken }
                accessToken?.let {
                    apiClient.setBearerToken(it)
                    listener.onNewToken(it)
                    scheduleTokenRefresh()
                }
            }
        } else {
            listener.onLogout()
        }
    }

    /**
     * Clears runtime overrides and resets to default configuration if needed
     */
    private fun clearRuntimeOverrides() {
        val hadRuntimeDomain = runtimeDomain != null
        runtimeDomain = null
        runtimeClientId = null

        if (hadRuntimeDomain) {
            // Reset API client to default domain
            apiClient.setBaseUrl(HTTPS.format(configDomain))
            store = Store(appContext, configDomain)
            synchronized(stateLock) {
                val defaultConfig = getServiceConfiguration(configDomain)
                state = AuthState(defaultConfig)
            }
            createServices()
        }
    }

    override fun getToken(tokenType: TokenType): String? = synchronized(stateLock) {
        if (tokenType == TokenType.ACCESS_TOKEN) state.accessToken else state.idToken
    }

    fun getRefreshToken(): String? = synchronized(stateLock) { state.refreshToken }

    internal fun login(
        type: GrantType?,
        orgCode: String?,
        loginHint: String?,
        domain: String?,
        clientId: String?,
        invitationCode: String?,
        connectionId: String?,
        loginRedirect: String,
        scopes: List<String>,
        launch: (Intent) -> Unit
    ) {
        if (!invitationCode.isNullOrBlank()) {
            handleInvitation(invitationCode, type, orgCode, loginRedirect, scopes, launch)
        } else {
            val params = mutableMapOf<String, String>()
            authorize(type, orgCode, loginHint, params, domain, clientId, connectionId, loginRedirect, scopes, launch)
        }
    }

    internal fun register(
        type: GrantType?,
        orgCode: String?,
        loginHint: String?,
        pricingTableKey: String?,
        planInterest: String?,
        domain: String?,
        clientId: String?,
        invitationCode: String?,
        connectionId: String?,
        loginRedirect: String,
        scopes: List<String>,
        launch: (Intent) -> Unit
    ) {
        val params = mutableMapOf<String, String>(
            REGISTRATION_PAGE_PARAM_NAME to REGISTRATION_PAGE_PARAM_VALUE
        )
        if (!pricingTableKey.isNullOrBlank()) {
            params[PRICING_TABLE_KEY_PARAM_NAME] = pricingTableKey
        }
        if (!planInterest.isNullOrBlank()) {
            params[PLAN_INTEREST_PARAM_NAME] = planInterest
        }
        if (!invitationCode.isNullOrBlank()) {
            handleInvitation(invitationCode, type, orgCode, loginRedirect, scopes, launch)
        } else {
            authorize(type, orgCode, loginHint, params, domain, clientId, connectionId, loginRedirect, scopes, launch)
        }
    }

    internal fun createOrg(
        type: GrantType?,
        orgName: String,
        pricingTableKey: String?,
        planInterest: String?,
        domain: String?,
        clientId: String?,
        connectionId: String?,
        loginRedirect: String,
        scopes: List<String>,
        launch: (Intent) -> Unit
    ) {
        require(orgName.isNotBlank()) { "orgName cannot be blank" }
        val params = mutableMapOf<String, String>(
            REGISTRATION_PAGE_PARAM_NAME to REGISTRATION_PAGE_PARAM_VALUE,
            CREATE_ORG_PARAM_NAME to true.toString(),
            ORG_NAME_PARAM_NAME to orgName
        )
        if (!pricingTableKey.isNullOrBlank()) {
            params[PRICING_TABLE_KEY_PARAM_NAME] = pricingTableKey
        }
        if (!planInterest.isNullOrBlank()) {
            params[PLAN_INTEREST_PARAM_NAME] = planInterest
        }
        authorize(type, null, null, params, domain, clientId, connectionId, loginRedirect, scopes, launch)
    }

    internal fun handleInvitation(
        invitationCode: String,
        type: GrantType?,
        orgCode: String?,
        loginRedirect: String,
        scopes: List<String>,
        launch: (Intent) -> Unit
    ) {
        if (invitationState.isProcessed(invitationCode)) {
            // Already processed this invitation code
            return
        }

        invitationState.startHandling(invitationCode)

        val params = mutableMapOf(
            REGISTRATION_PAGE_PARAM_NAME to REGISTRATION_PAGE_PARAM_VALUE,
            INVITATION_CODE_PARAM_NAME to invitationCode,
            IS_INVITATION_PARAM_NAME to "true"
        )
        authorize(type, orgCode, null, params, null, null, null, loginRedirect, scopes, launch)
    }

    internal fun logout(
        logoutRedirect: String? = null,
        launch: ((Intent) -> Unit)? = null
    ) {
        synchronized(stateLock) {
            if (isLoggingOut) {
                val stale = System.currentTimeMillis() - logoutStartedAt >= logoutResultTimeoutMs
                if (!stale) return
                android.util.Log.w("KindeSDK", "Previous logout never received its end-session result; restarting logout")
            }
            isLoggingOut = true
            logoutStartedAt = System.currentTimeMillis()
        }

        clearCache()
        invitationState.reset()
        cancelTokenRefresh()

        val effectiveDomain = runtimeDomain ?: configDomain
        val logoutServiceConfig = getServiceConfiguration(effectiveDomain)

        thread {
            synchronized(stateLock) {
                val deadline = System.currentTimeMillis() + 5000
                while (activeBackgroundOperations > 0) {
                    val remainingMillis = deadline - System.currentTimeMillis()
                    if (remainingMillis <= 0) {
                        android.util.Log.w("KindeSDK", "Logout timeout waiting for $activeBackgroundOperations background operations")
                        break
                    }
                    try {
                        stateLock.wait(remainingMillis)
                    } catch (ie: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
            }
            tokenRefreshHandler.post {
                fun endSessionIntent(redirect: String): Intent {
                    val endSessionRequest = EndSessionRequest.Builder(logoutServiceConfig)
                        .setPostLogoutRedirectUri(redirect.toUri())
                        .setAdditionalParameters(mapOf(REDIRECT_PARAM_NAME to redirect))
                        .setState(null)
                        .build()
                    return authService.getEndSessionRequestIntent(endSessionRequest)
                }

                val fallbackRoute = endSessionRoutes.lastOrNull()
                val launched = try {
                    when {
                        // The initiating facade supplied its own launcher: use it with
                        // its own redirect, exactly like the login flows do.
                        launch != null && logoutRedirect != null -> {
                            launch(endSessionIntent(logoutRedirect))
                            true
                        }
                        // Background-triggered logout: route through any alive facade,
                        // with the redirect that facade was configured with.
                        fallbackRoute != null -> {
                            fallbackRoute.launcher.launchEndSession(endSessionIntent(fallbackRoute.logoutRedirect))
                            true
                        }
                        else -> false
                    }
                } catch (e: Exception) {
                    // Launcher or browser unavailable (activity destroyed mid-logout,
                    // no browser installed): no result will ever arrive, so don't
                    // leave the logout pending forever.
                    android.util.Log.w("KindeSDK", "End-session launch failed; completing logout locally", e)
                    false
                }
                if (!launched) {
                    // No end-session browser round-trip is possible; clear the
                    // local session directly.
                    completeLogoutLocally()
                }
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun shouldSkipStaleRefresh(
        requestRefreshToken: String?,
        currentRefreshToken: String?
    ): Boolean =
        requestRefreshToken != null &&
            currentRefreshToken != null &&
            requestRefreshToken != currentRefreshToken

    private fun recoverStaleLogout() {
        synchronized(stateLock) {
            if (isLoggingOut && System.currentTimeMillis() - logoutStartedAt >= logoutResultTimeoutMs) {
                android.util.Log.w("KindeSDK", "End-session result never arrived; clearing stale logout state")
                isLoggingOut = false
            }
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun markLoggingOutForTest(startedAtMs: Long) {
        synchronized(stateLock) {
            isLoggingOut = true
            logoutStartedAt = startedAtMs
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun isLogoutInProgress(): Boolean = synchronized(stateLock) { isLoggingOut }

    /** Clears the local session; the terminal step of a successful logout. */
    private fun completeLogoutLocally() {
        val storeToClean = store
        // Captured before the overrides are cleared: the token belongs to the
        // domain and client that issued it. The issuing client id is saved with the
        // session, so it is still known after a process restart.
        val (refreshToken, clientId) = synchronized(stateLock) {
            state.refreshToken to (state.lastAuthorizationResponse?.request?.clientId
                ?: runtimeClientId ?: configClientId)
        }
        // Recorded before the session is deleted, so a revocation cut short by the
        // process ending is retried on the next launch.
        val recorded = !refreshToken.isNullOrEmpty() && try {
            addPendingRevocation(storeToClean, refreshToken, clientId)
            true
        } catch (e: Exception) {
            // Storage that can't be written (or read) must not stop the logout.
            android.util.Log.e("KindeSDK", "Couldn't record the refresh token revocation; sending it once without a retry", e)
            false
        }
        clearRuntimeOverrides()

        synchronized(stateLock) {
            apiClient.setBearerToken("")
            storeToClean.clearState()
            state = AuthState(getServiceConfiguration(configDomain))
            isLoggingOut = false
        }

        // The end-session page ends the browser session only; revoke the refresh
        // token too so a copy of it can't mint new tokens after logout.
        if (recorded) {
            revokePending(storeToClean)
        } else if (!refreshToken.isNullOrEmpty()) {
            thread { revocationRepository(storeToClean).revokeRefreshToken(refreshToken, clientId) }
        }

        notifyLogout()
    }

    internal fun onAuthorizationResult(
        resultCode: Int,
        data: Intent?,
        originListener: SDKListener? = null
    ) {
        if (resultCode == Activity.RESULT_CANCELED) {
            val wasHandlingInvitation = invitationState.isHandling
            if (wasHandlingInvitation) {
                // Fully forget an abandoned invitation so tapping the same
                // invitation link (or retrying manually) can start the flow again;
                // dedupe is only meant to prevent re-processing after success.
                invitationState.reset()
            } else {
                invitationState.completeHandling()
            }

            if (data != null) {
                val ex = AuthorizationException.fromIntent(data)
                ex?.let { notifyExceptionTo(originListener, AuthException("${ex.error} ${ex.errorDescription}")) }
                clearRuntimeOverrides()
            }

            refreshState()

            if (wasHandlingInvitation) {
                return
            }

            if (isAuthenticated()) {
                synchronized(stateLock) { state.accessToken }?.let { notifyNewTokenTo(originListener, it) }
            } else {
                notifyLogoutTo(originListener)
            }
        }

        if (resultCode == Activity.RESULT_OK && data != null) {
            val resp = AuthorizationResponse.fromIntent(data)
            val ex = AuthorizationException.fromIntent(data)
            synchronized(stateLock) {
                if (isLoggingOut) return
                state.update(resp, ex)
                store.saveState(state.jsonSerializeString())
            }
            resp?.let {
                thread {
                    synchronized(stateLock) {
                        if (isLoggingOut) return@thread
                        activeBackgroundOperations++
                    }
                    try {
                        getToken(resp.createTokenExchangeRequest())
                    } finally {
                        synchronized(stateLock) {
                            activeBackgroundOperations--
                            stateLock.notifyAll()
                        }
                    }
                }
            }
            ex?.let {
                notifyExceptionTo(originListener, AuthException("${ex.error} ${ex.errorDescription}"))
                if (invitationState.isHandling) {
                    // A failed invitation flow must stay retryable (see the
                    // RESULT_CANCELED branch).
                    invitationState.reset()
                } else {
                    invitationState.completeHandling()
                }
                refreshState()
                if (!isAuthenticated()) {
                    notifyLogoutTo(originListener)
                }
                clearRuntimeOverrides()
            }
        }
    }

    internal fun onEndSessionResult(resultCode: Int, data: Intent?) {
        when (resultCode) {
            Activity.RESULT_CANCELED -> {
                data?.let {
                    val ex = AuthorizationException.fromIntent(it)
                    ex?.let { notifyException(LogoutException("${ex.error} ${ex.errorDescription}")) }
                }

                synchronized(stateLock) {
                    isLoggingOut = false
                }
                scheduleTokenRefresh()
            }
            Activity.RESULT_OK -> {
                completeLogoutLocally()

                data?.let {
                    val ex = AuthorizationException.fromIntent(it)
                    ex?.let { notifyException(LogoutException("${ex.error} ${ex.errorDescription}")) }
                }
            }
            else -> {
                data?.let {
                    val ex = AuthorizationException.fromIntent(it)
                    ex?.let { notifyException(LogoutException("${ex.error} ${ex.errorDescription}")) }
                }

                synchronized(stateLock) {
                    isLoggingOut = false
                }
                scheduleTokenRefresh()
            }
        }
    }

    /**
     * Refreshes the authentication state from persistent storage.
     * Call this method when you need to sync the in-memory state with storage.
     */
    fun refreshState() {
        synchronized(stateLock) {
            val stateJson = store.getState()
            if (!stateJson.isNullOrBlank()) {
                state = AuthState.jsonDeserialize(stateJson)
            }
        }
    }

    /**
     * Checks if the user has a usable session: the stored access token is signed by
     * Kinde, was issued by this domain (and for the configured audience, if any),
     * and is either unexpired or renewable with a refresh token. An expired token
     * with a refresh token still counts: the SDK renews it, for example when the
     * app returns to the foreground.
     *
     * This method relies on shared preferences rather than in-memory state.
     */
    fun isAuthenticated(): Boolean {
        synchronized(stateLock) {
            val stateJson = store.getState()
            if (stateJson.isNullOrBlank()) return false
            // Temporarily deserialize to check auth status without mutating instance state
            val currentState = AuthState.jsonDeserialize(stateJson)
            if (!currentState.isAuthorized || !checkTokenWithState(currentState)) return false
            val problem = accessTokenProblem(
                accessToken = currentState.accessToken.orEmpty(),
                expectedIssuer = HTTPS.format(runtimeDomain ?: configDomain),
                expectedAudience = audience,
                canRefresh = !currentState.refreshToken.isNullOrBlank(),
                nowMillis = System.currentTimeMillis()
            )
            if (problem != null) {
                android.util.Log.w("KindeSDK", "Session is not usable: $problem")
                return false
            }
            return true
        }
    }

    /**
     * Why the access token can't back a session, or null when it can. The
     * signature is checked separately (checkTokenWithState).
     */
    @androidx.annotation.VisibleForTesting
    internal fun accessTokenProblem(
        accessToken: String,
        expectedIssuer: String,
        expectedAudience: String?,
        canRefresh: Boolean,
        nowMillis: Long
    ): String? {
        val claims = try {
            org.json.JSONObject(
                String(decode(accessToken.split('.')[1], URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP), Charsets.UTF_8)
            )
        } catch (e: Exception) {
            return "access token payload is not readable"
        }
        val issuer = claims.optString("iss")
        if (issuer.trimEnd('/') != expectedIssuer.trimEnd('/')) {
            return "access token issuer '$issuer' does not match '${expectedIssuer.trimEnd('/')}'"
        }
        if (expectedAudience != null) {
            val audiences = when (val aud = claims.opt("aud")) {
                is String -> listOf(aud)
                is org.json.JSONArray -> (0 until aud.length()).map { aud.optString(it) }
                else -> emptyList()
            }
            // Several audiences can be requested as one space-separated value; the token must carry each.
            val missing = expectedAudience.split(' ').filter { it.isNotBlank() && it !in audiences }
            if (missing.isNotEmpty()) return "access token is not for audience '${missing.joinToString(" ")}'"
        }
        // A missing, null or non-numeric exp can't prove the token is current.
        val exp = (claims.opt("exp") as? Number)?.toLong()
        val expired = exp == null || nowMillis / 1000 > exp + EXPIRY_SKEW_SECONDS
        if (expired && !canRefresh) return "access token has expired and there is no refresh token"
        return null
    }

    /**
     * Clears all cached API responses (permissions, roles, and feature flags).
     * Call this when you need to force fresh data on the next API call, or when switching contexts
     * (e.g., changing organizations).
     */
    fun clearCache() {
        permissionsCache = null
        rolesCache = null
        flagsCache = null
    }

    /**
     * Check if the SDK is currently handling an invitation code.
     * This can be used to show appropriate loading UI while the invitation flow is in progress.
     *
     * @return true if an invitation code was detected and is being processed
     */
    fun isHandlingInvitation() = invitationState.isHandling

    fun getUser(): UserProfile? = callApi(oAuthApi.getUser())

    fun getUserProfileV2(): UserProfileV2? = callApi(oAuthApi.getUserProfileV2())

    fun getEntitlement(key: String): EntitlementResponse? = callApi(oAuthApi.getEntitlement(key))

    fun getEntitlements(): EntitlementsResponse? = callApi(oAuthApi.getEntitlements())

    /**
     * Creates a user through the Kinde Management API.
     *
     * Kinde's Management API only accepts machine-to-machine tokens, so this call is
     * refused with a signed-in user's token, and the M2M client secret must never be
     * shipped in an app. Create users from your backend; for sign-up use [KindeSDK.register].
     */
    @Deprecated(
        "Calls the Kinde Management API, which only accepts machine-to-machine tokens. Their client " +
            "secret must never ship in an app, so call the Management API from your backend instead. " +
            "Will be removed in the next major version."
    )
    fun createUser(createUserRequest: CreateUserRequest? = null): CreateUser200Response? {
        warnManagementApi("createUser")
        @Suppress("DEPRECATION")
        return callApi(usersApi.createUser(createUserRequest))
    }

    /**
     * Lists every user in the business through the Kinde Management API.
     *
     * Kinde's Management API only accepts machine-to-machine tokens, so this call is
     * refused with a signed-in user's token, and the M2M client secret must never be
     * shipped in an app. List users from your backend; for the signed-in user use
     * [getUserDetails], [getUser] or [getUserProfileV2].
     */
    @Deprecated(
        "Calls the Kinde Management API, which only accepts machine-to-machine tokens. Their client " +
            "secret must never ship in an app, so call the Management API from your backend instead. " +
            "Will be removed in the next major version."
    )
    fun getUsers(
        sort: kotlin.String? = null,
        pageSize: kotlin.Int? = null,
        userId: kotlin.Int? = null,
        nextToken: kotlin.String? = null
    ): kotlin.collections.List<User>? {
        warnManagementApi("getUsers")
        @Suppress("DEPRECATION")
        return callApi(usersApi.getUsers(sort, pageSize, userId, nextToken))
    }

    private val warnedManagementCalls = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** Logs once per method and process, so the reason reaches developers who miss the IDE warning. */
    private fun warnManagementApi(method: String) {
        if (warnedManagementCalls.add(method)) {
            android.util.Log.w(
                "KindeSDK",
                "$method() is deprecated: it calls the Kinde Management API, which only accepts " +
                    "machine-to-machine tokens, so Kinde refuses it with a signed-in user's token. Call the " +
                    "Management API from your backend instead. It will be removed in the next major version."
            )
        }
    }

    /**
     * Get all permissions for the authenticated user
     *
     * @param options Optional API options. Use ApiOptions(forceApi = true) to fetch fresh data from API.
     *                Set useCache = false to bypass cache and force a fresh API call.
     * @return ClaimData.Permissions containing org code and list of permission keys
     */
    // Permissions with forceApi support
    fun getPermissions(options: ApiOptions? = null): ClaimData.Permissions {
        return if (options?.forceApi == true) {
            // Check cache first if caching is enabled
            if (options.useCache) {
                val cached = permissionsCache
                if (cached != null && System.currentTimeMillis() - cached.timestamp < CACHE_TTL_MS) {
                    return cached.data
                }
            }

            // Fetch from API
            val response = callApi(permissionsApi.getPermissions())
                ?: throw Exception("Failed to fetch permissions from API - check network and authentication")
            if (!response.success) {
                throw Exception("Permissions API returned success: false")
            }

            val permissions = ClaimData.Permissions(
                orgCode = response.data?.orgCode ?: "",
                permissions = response.getPermissionKeys()
            )

            // Cache the result if caching is enabled
            if (options.useCache) {
                permissionsCache = CacheEntry(permissions, System.currentTimeMillis())
            }

            permissions
        } else {
            ClaimDelegate.getPermissions()
        }
    }

    /**
     * Check if user has a specific permission
     *
     * Note: When using forceApi=true, this fetches ALL permissions from the API, but results are
     * cached for 60 seconds by default. Subsequent calls within the cache window will use cached data.
     * To force a fresh API call, use ApiOptions(forceApi = true, useCache = false).
     *
     * @param permission The permission key to check
     * @param options Optional API options. Use ApiOptions(forceApi = true) to fetch fresh data from API
     * @return ClaimData.Permission with orgCode and isGranted status
     */
    fun getPermission(permission: String, options: ApiOptions? = null): ClaimData.Permission {
        return if (options?.forceApi == true) {
            val perms = getPermissions(options)
            ClaimData.Permission(
                orgCode = perms.orgCode,
                isGranted = perms.permissions.contains(permission)
            )
        } else {
            ClaimDelegate.getPermission(permission)
        }
    }

    /**
     * Get all roles for the authenticated user
     *
     * @param options Optional API options. Use ApiOptions(forceApi = true) to fetch fresh data from API.
     *                Set useCache = false to bypass cache and force a fresh API call.
     * @return ClaimData.Roles containing org code and list of role keys
     */
    // Roles with forceApi support
    fun getRoles(options: ApiOptions? = null): ClaimData.Roles {
        return if (options?.forceApi == true) {
            // Check cache first if caching is enabled
            if (options.useCache) {
                val cached = rolesCache
                if (cached != null && System.currentTimeMillis() - cached.timestamp < CACHE_TTL_MS) {
                    return cached.data
                }
            }

            // Fetch from API
            val response = callApi(rolesApi.getRoles())
                ?: throw Exception("Failed to fetch roles from API - check network and authentication")
            if (!response.success) {
                throw Exception("Roles API returned success: false")
            }

            val roles = ClaimData.Roles(
                orgCode = response.data?.orgCode ?: "",
                roles = response.getRoleKeys()
            )

            // Cache the result if caching is enabled
            if (options.useCache) {
                rolesCache = CacheEntry(roles, System.currentTimeMillis())
            }

            roles
        } else {
            ClaimDelegate.getRoles()
        }
    }

    /**
     * Check if user has a specific role
     *
     * Note: When using forceApi=true, this fetches ALL roles from the API, but results are
     * cached for 60 seconds by default. Subsequent calls within the cache window will use cached data.
     * To force a fresh API call, use ApiOptions(forceApi = true, useCache = false).
     *
     * @param role The role key to check
     * @param options Optional API options. Use ApiOptions(forceApi = true) to fetch fresh data from API
     * @return ClaimData.Role with orgCode and isGranted status
     */
    fun getRole(role: String, options: ApiOptions? = null): ClaimData.Role {
        return if (options?.forceApi == true) {
            val roles = getRoles(options)
            ClaimData.Role(
                orgCode = roles.orgCode,
                isGranted = roles.roles.contains(role)
            )
        } else {
            ClaimDelegate.getRole(role)
        }
    }

    /**
     * Get a boolean feature flag value
     *
     * Note: When using forceApi=true, this fetches ALL feature flags from the API, but results are
     * cached for 60 seconds by default. Subsequent calls within the cache window will use cached data.
     * To force a fresh API call, use ApiOptions(forceApi = true, useCache = false).
     *
     * @param code The flag code/key
     * @param defaultValue Default value if flag doesn't exist
     * @param options Optional API options. Use ApiOptions(forceApi = true) to fetch fresh data from API
     * @return The boolean flag value or defaultValue if not found
     */
    // Feature flags with forceApi support
    fun getBooleanFlag(code: String, defaultValue: Boolean? = null, options: ApiOptions? = null): Boolean? {
        return if (options?.forceApi == true) {
            val flags = fetchFlagsWithCache(options)
            val flag = flags[code]
            when {
                flag == null -> defaultValue
                flag.value is Boolean -> flag.value
                else -> {
                    android.util.Log.w("KindeSDK", "Flag '$code' type mismatch: expected Boolean, got ${flag.type}")
                    defaultValue
                }
            }
        } else {
            ClaimDelegate.getBooleanFlag(code, defaultValue)
        }
    }

    /**
     * Get a string feature flag value
     *
     * Note: When using forceApi=true, this fetches ALL feature flags from the API, but results are
     * cached for 60 seconds by default. Subsequent calls within the cache window will use cached data.
     * To force a fresh API call, use ApiOptions(forceApi = true, useCache = false).
     *
     * @param code The flag code/key
     * @param defaultValue Default value if flag doesn't exist
     * @param options Optional API options. Use ApiOptions(forceApi = true) to fetch fresh data from API
     * @return The string flag value or defaultValue if not found
     */
    fun getStringFlag(code: String, defaultValue: String? = null, options: ApiOptions? = null): String? {
        return if (options?.forceApi == true) {
            val flags = fetchFlagsWithCache(options)
            val flag = flags[code]
            when {
                flag == null -> defaultValue
                flag.value is String -> flag.value
                else -> {
                    android.util.Log.w("KindeSDK", "Flag '$code' type mismatch: expected String, got ${flag.type}")
                    defaultValue
                }
            }
        } else {
            ClaimDelegate.getStringFlag(code, defaultValue)
        }
    }

    /**
     * Get an integer feature flag value
     *
     * Note: When using forceApi=true, this fetches ALL feature flags from the API, but results are
     * cached for 60 seconds by default. Subsequent calls within the cache window will use cached data.
     * To force a fresh API call, use ApiOptions(forceApi = true, useCache = false).
     *
     * @param code The flag code/key
     * @param defaultValue Default value if flag doesn't exist
     * @param options Optional API options. Use ApiOptions(forceApi = true) to fetch fresh data from API
     * @return The integer flag value or defaultValue if not found
     */
    fun getIntegerFlag(code: String, defaultValue: Int? = null, options: ApiOptions? = null): Int? {
        return if (options?.forceApi == true) {
            val flags = fetchFlagsWithCache(options)
            val flag = flags[code]
            when {
                flag == null -> defaultValue
                flag.value is Number -> flag.value.toInt()
                else -> {
                    android.util.Log.w("KindeSDK", "Flag '$code' type mismatch: expected Integer, got ${flag.type}")
                    defaultValue
                }
            }
        } else {
            ClaimDelegate.getIntegerFlag(code, defaultValue)
        }
    }

    /**
     * Get all feature flags for the authenticated user
     *
     * @param options Optional API options. Use ApiOptions(forceApi = true) to fetch fresh data from API.
     *                Set useCache = false to bypass cache and force a fresh API call.
     * @return Map of flag codes to Flag objects
     */
    fun getAllFlags(options: ApiOptions? = null): Map<String, Flag> {
        return if (options?.forceApi == true) {
            fetchFlagsWithCache(options)
        } else {
            ClaimDelegate.getAllFlags()
        }
    }

    /**
     * Helper method to fetch feature flags from API with caching support
     */
    private fun fetchFlagsWithCache(options: ApiOptions): Map<String, Flag> {
        // Check cache first if caching is enabled
        if (options.useCache) {
            val cached = flagsCache
            if (cached != null && System.currentTimeMillis() - cached.timestamp < CACHE_TTL_MS) {
                return cached.data
            }
        }

        // Fetch from API
        val response = callApi(featureFlagsApi.getFeatureFlags())
            ?: throw Exception("Failed to fetch feature flags from API - check network and authentication")
        if (!response.success) {
            throw Exception("Feature flags API returned success: false")
        }

        val flags = response.toFlagMap()

        // Cache the result if caching is enabled
        if (options.useCache) {
            flagsCache = CacheEntry(flags, System.currentTimeMillis())
        }

        return flags
    }

    private fun authorize(
        type: GrantType?,
        orgCode: String?,
        loginHint: String?,
        additionalParams: Map<String, String>,
        customDomain: String?,
        customClientId: String?,
        connectionId: String?,
        loginRedirect: String,
        scopes: List<String>,
        launch: (Intent) -> Unit
    ) {
        // Validate and store runtime overrides if provided
        customDomain?.let {
            if (!isValidDomain(it)) {
                notifyException(
                    IllegalArgumentException(
                        "Invalid domain: '$it'. Domain must be a valid hostname without scheme, path, or special characters."
                    )
                )
                return
            }
            runtimeDomain = it
        }
        customClientId?.let {
            if (!isValidClientId(it)) {
                notifyException(
                    IllegalArgumentException(
                        "Invalid client ID: '$it'. Client ID must be non-blank and contain no whitespace or control characters."
                    )
                )
                return
            }
            runtimeClientId = it
        }

        // Use runtime values if set, otherwise fall back to config
        val effectiveDomain = runtimeDomain ?: configDomain
        val effectiveClientId = runtimeClientId ?: configClientId

        // Reconfigure API client if domain changed
        reconfigureApiClientIfNeeded(effectiveDomain)

        // Create service configuration with effective domain
        val loginServiceConfig = getServiceConfiguration(effectiveDomain)

        val verifier =
            if (type == GrantType.PKCE) CodeVerifierUtil.generateRandomCodeVerifier() else null
        val authRequestBuilder = AuthorizationRequest.Builder(
            loginServiceConfig, // the authorization service configuration
            effectiveClientId, // the client ID (config or runtime override)
            ResponseTypeValues.CODE, // the response_type value: we want a code
            loginRedirect.toUri()
        )
            .setCodeVerifier(verifier)
            .setAdditionalParameters(
                buildMap {
                    putAll(additionalParams)
                    audience?.let {
                        put(AUDIENCE_PARAM_NAME, audience)
                    }
                    orgCode?.let {
                        put(ORG_CODE_PARAM_NAME, orgCode)
                    }
                    connectionId?.let {
                        put(CONNECTION_ID_PARAM_NAME, connectionId)
                    }
                }
            )

        // Extract and set login_hint if it's provided in additionalParams and is not empty.
        loginHint?.takeIf { it.isNotEmpty() }?.let {
            authRequestBuilder.setLoginHint(it)
        }

        val authRequest = authRequestBuilder
            .setNonce(null)
            .setScopes(scopes)
            .build()
        launch(authService.getAuthorizationRequestIntent(authRequest))
    }

    private fun getToken(tokenRequest: TokenRequest, notifyListener: Boolean = true): Boolean {
        // Check if logout is in progress
        synchronized(stateLock) {
            if (isLoggingOut) return false
        }

        val grantType = tokenRequest.grantType

        // For refresh token requests, use synchronized block to prevent concurrent refreshes
        if (grantType == "refresh_token") {
            synchronized(refreshLock) {
                while (isRefreshing) {
                    try {
                        refreshLock.wait()
                    } catch (ie: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                }
                // Double-check logout flag after waiting
                synchronized(stateLock) {
                    if (isLoggingOut) return false
                }
                isRefreshing = true
            }

            // The request was built before any wait above. If another refresh
            // completed in the meantime and rotated the refresh token, replaying
            // the old token would be treated as reuse and could revoke the whole
            // session — the state is already fresh, so report success instead.
            val currentRefreshToken = synchronized(stateLock) { state.refreshToken }
            if (shouldSkipStaleRefresh(tokenRequest.refreshToken, currentRefreshToken)) {
                synchronized(refreshLock) {
                    isRefreshing = false
                    refreshLock.notifyAll()
                }
                return true
            }
        }

        val (resp, ex) = tokenRepository.getToken(
            authState = state,
            tokenRequest = tokenRequest
        )

        if (resp != null) {
            // Check logout flag first, then clear isRefreshing if needed (avoid nested locks)
            val wasLoggingOut = synchronized(stateLock) { isLoggingOut }
            if (wasLoggingOut) {
                if (grantType == "refresh_token") {
                    synchronized(refreshLock) {
                        isRefreshing = false
                        refreshLock.notifyAll()
                    }
                }
                return false
            }

            var shouldNotify = false
            var snapshotToken = ""
            synchronized(stateLock) {
                if (!isLoggingOut) {
                    state.update(resp, ex)
                    apiClient.setBearerToken(state.accessToken.orEmpty())
                    store.saveState(state.jsonSerializeString())
                    lastTokenUpdateTime = System.currentTimeMillis()

                    if (notifyListener && !state.accessToken.isNullOrEmpty()) {
                        shouldNotify = true
                        snapshotToken = state.accessToken.orEmpty()
                    }
                }
            }
            if (shouldNotify) {
                notifyNewToken(snapshotToken)
            }

            if (grantType != "refresh_token") {
                // Reset invitation handling flag after successful interactive authentication
                invitationState.completeHandling()
            }

            if (grantType == "refresh_token") {
                synchronized(refreshLock) {
                    // Clear isRefreshing outside of stateLock to avoid nested lock
                    isRefreshing = false
                    refreshLock.notifyAll()
                }
            }

            // Check if logout happened during state update
            val logoutHappened = synchronized(stateLock) { isLoggingOut }
            if (logoutHappened) {
                return false
            }

            scheduleTokenRefresh()
        } else {
            // Check if this is a 401/invalid_grant error (invalid refresh token)
            val isInvalidRefreshToken = ex?.let { exception ->
                val is401 = exception.message?.contains("401") == true
                val isInvalidGrant = exception.error == "invalid_grant"
                is401 || isInvalidGrant
            } ?: false

            ex?.let { notifyException(TokenException("${ex.error} ${ex.errorDescription}")) }

            // Always logout on invalid refresh token (401/invalid_grant)
            // For other errors, only logout if notifyListener is true (manual refresh)
            try {
                if (isInvalidRefreshToken || notifyListener) {
                    logout()
                }
            } finally {
                if (grantType == "refresh_token") {
                    synchronized(refreshLock) {
                        isRefreshing = false
                        refreshLock.notifyAll()
                    }
                }
            }
        }
        return resp != null
    }

    /*
    * checkToken should only verify token signature, not trigger refresh
    * Token refresh is handled automatically by scheduleTokenRefresh()
    */
    private fun checkToken() = checkTokenWithState(state)

    private fun checkTokenWithState(authState: AuthState): Boolean {
        if (authState.isAuthorized) {
            store.getKeys()?.let { keysString ->
                try {
                    gson.fromJson(keysString, Keys::class.java)?.let { keys ->
                        keys.keys.firstOrNull()?.let { key ->
                            val jwt = authState.accessToken.orEmpty()

                            val exponentB: ByteArray = decode(key.exponent, URL_SAFE)
                            val modulusB: ByteArray = decode(key.modulus, URL_SAFE)
                            val bigExponent = BigInteger(1, exponentB)
                            val bigModulus = BigInteger(1, modulusB)
                            val publicKey = KeyFactory.getInstance(key.keyType)
                                .generatePublic(RSAPublicKeySpec(bigModulus, bigExponent))
                            val signedData: String = jwt.substring(0, jwt.lastIndexOf("."))
                            val signatureB64u: String =
                                jwt.substring(jwt.lastIndexOf(".") + 1, jwt.length)
                            val signature: ByteArray = decode(signatureB64u, URL_SAFE)
                            val sig: Signature = Signature.getInstance("SHA256withRSA")
                            sig.initVerify(publicKey)
                            sig.update(signedData.toByteArray())
                            return sig.verify(signature)
                        }
                    }
                } catch (ex: Exception) {
                    notifyException(ex)
                }
            }
        }
        return false
    }

    private fun <T> callApi(call: Call<T>, refreshed: Boolean = false): T? {
        val (data, exception) = call.callApi(state, refreshed = refreshed)
        if (data != null) {
            return data
        }
        if (exception != null) {
            if (exception is TokenExpiredException) {
                // Use notifyListener=false to prevent logout on API call token refresh
                if (getToken(state.createTokenRefreshRequest(), notifyListener = false)) {
                    return callApi(call.clone(), refreshed = true)
                }
            } else {
                notifyException(exception)
            }
        }
        return null
    }

    private fun getExpireEpochSeconds(tokenType: TokenType): Long? {
        val expClaim = getClaim("exp", tokenType)
        return when (val value = expClaim.value) {
            is Long -> value
            is String -> value.toLongOrNull()
            is Number -> value.toLong()
            else -> null
        }
    }

    internal fun scheduleTokenRefresh() {
        cancelTokenRefresh()

        if (isPaused) {
            return
        }

        val expireEpochSeconds = getExpireEpochSeconds(TokenType.ACCESS_TOKEN) ?: return

        val expireEpochMillis = expireEpochSeconds * 1000
        val refreshTimeMillis = expireEpochMillis - TOKEN_REFRESH_BUFFER_MS
        val currentTimeMillis = System.currentTimeMillis()
        val delayMillis = refreshTimeMillis - currentTimeMillis

        val retryDelayMs = 10_000L

        if (delayMillis > 0) {
            postTokenRefresh(delayMillis, retryDelayMs)
        } else {
            // Already inside the buffer window — refresh right away
            postTokenRefresh(0L, retryDelayMs)
        }
    }

    private fun postTokenRefresh(delayMillis: Long, retryDelayMs: Long) {
        tokenRefreshRunnable = createTokenRefreshRunnable(retryDelayMs)
        tokenRefreshHandler.postDelayed(tokenRefreshRunnable!!, delayMillis)
    }

    private fun createTokenRefreshRunnable(retryDelayMs: Long = 10_000L): Runnable {
        return Runnable {
            thread {
                synchronized(stateLock) {
                    if (isLoggingOut) return@thread
                    activeBackgroundOperations++
                }
                try {
                    val tokenRequest = try {
                        state.createTokenRefreshRequest()
                    } catch (e: IllegalStateException) {
                        // Expected when a concurrent logout cleared the state — stop
                        // quietly. For a live session it means the refresh loop is
                        // ending (e.g. no refresh token was granted), which the app
                        // should hear about rather than discovering via an expired
                        // token.
                        android.util.Log.w("KindeSDK", "Token refresh stopped: cannot create refresh request", e)
                        if (isAuthenticated()) {
                            notifyException(TokenException("Token refresh stopped: ${e.message}"))
                        }
                        return@thread
                    }
                    val success = getToken(tokenRequest, notifyListener = false)
                    if (!success && !isLoggingOut) {
                        postTokenRefresh(retryDelayMs, retryDelayMs)
                    }
                } finally {
                    synchronized(stateLock) {
                        activeBackgroundOperations--
                        stateLock.notifyAll()
                    }
                }
            }
        }
    }

    private fun cancelTokenRefresh() {
        tokenRefreshRunnable?.let { tokenRefreshHandler.removeCallbacks(it) }
        tokenRefreshRunnable = null
    }

    /**
     * Reconfigures the API clients if the domain has changed from the originally configured domain.
     * This ensures API calls go to the correct endpoint when using runtime domain overrides.
     */
    private fun reconfigureApiClientIfNeeded(effectiveDomain: String) {
        synchronized(domainSwitchLock) {
            val currentBaseUrl = apiClient.getBaseUrl()
            val expectedBaseUrl = HTTPS.format(effectiveDomain)

            if (currentBaseUrl != expectedBaseUrl) {
                // Clear cached data from the previous domain to prevent stale data issues
                clearCache()

                // Cancel any scheduled token refresh to prevent sending old tokens to new domain
                cancelTokenRefresh()

                // Clear bearer token before switching domain to prevent token leakage
                apiClient.setBearerToken("")

                apiClient.setBaseUrl(expectedBaseUrl)

                // Recreate Store with new domain for domain-specific SharedPreferences
                store = Store(appContext, effectiveDomain)

                // Update the state's serviceConfiguration to use the new domain
                val newServiceConfig = getServiceConfiguration(effectiveDomain)
                synchronized(stateLock) {
                    // Load any existing state from new domain's store
                    val stateJson = store.getState()
                    if (!stateJson.isNullOrEmpty()) {
                        state = AuthState.jsonDeserialize(stateJson)
                    } else {
                        // Create new state with the new service configuration
                        // This will be used for the token exchange after login
                        state = AuthState(newServiceConfig)
                    }
                }

                createServices()

                // Initialize data for the new domain-specific store
                initializeStoreData()
            }
        }
    }

    private fun createServices() {
        // Recreate all service instances to use the updated Retrofit client
        tokenRepository = TokenRepository(apiClient.createService(TokenApi::class.java), BuildConfig.SDK_VERSION)
        keysApi = apiClient.createService(KeysApi::class.java)
        oAuthApi = apiClient.createService(OAuthApi::class.java)
        @Suppress("DEPRECATION")
        usersApi = apiClient.createService(UsersApi::class.java)
        permissionsApi = apiClient.createService(PermissionsApi::class.java)
        rolesApi = apiClient.createService(RolesApi::class.java)
        featureFlagsApi = apiClient.createService(FeatureFlagsApi::class.java)
    }

    private fun getServiceConfiguration(effectiveDomain: String): AuthorizationServiceConfiguration {
        return AuthorizationServiceConfiguration(
            AUTH_URL.format(effectiveDomain).toUri(),
            TOKEN_URL.format(effectiveDomain).toUri(),
            null,
            LOGOUT_URL.format(effectiveDomain).toUri()
        )
    }

    /**
     * The revocations a logout recorded in [store], or null when the record can't be
     * decrypted or parsed (for example after the encryption key was lost). A failure is
     * logged; reading never changes what is stored.
     */
    private fun readPendingRevocations(store: Store): MutableList<JSONObject>? {
        return try {
            val raw = store.getPendingRevocations()?.trim() ?: return mutableListOf()
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { array.optJSONObject(it) }.toMutableList()
        } catch (e: Exception) {
            android.util.Log.e("KindeSDK", "Pending refresh token revocations for ${store.domain} are unreadable", e)
            null
        }
    }

    /** The readable revocations in [store]; an unreadable record counts as none to send. */
    private fun pendingRevocations(store: Store): MutableList<JSONObject> =
        readPendingRevocations(store) ?: mutableListOf()

    /**
     * Whether [store] has revocations waiting: true or false, or null when the record
     * can't be read. Startup treats null as nothing to send but keeps the record and the
     * domain's place in the startup index, in case the failure is temporary.
     */
    private fun hasPendingRevocations(store: Store): Boolean? = try {
        store.getPendingRevocations() != null
    } catch (e: Exception) {
        android.util.Log.e("KindeSDK", "Pending refresh token revocations for ${store.domain} are unreadable; keeping them", e)
        null
    }

    /**
     * Saves [records] and keeps the startup list in step. False when a write didn't reach
     * storage. The domain is listed before its record is written, and unlisted only after
     * the record is cleared: if the process ends in between, startup finds a listed domain
     * without a record (and cleans it up), never a record it doesn't know to look for.
     */
    private fun savePendingRevocations(store: Store, records: List<JSONObject>): Boolean =
        if (records.isEmpty()) {
            store.savePendingRevocations(null) && setRevocationDomain(store.domain, pending = false)
        } else {
            setRevocationDomain(store.domain, pending = true) &&
                store.savePendingRevocations(JSONArray(records).toString())
        }

    private fun setRevocationDomain(domain: String, pending: Boolean): Boolean {
        val domains = revocationDomainPrefs.getStringSet(REVOCATION_DOMAINS_KEY, emptySet()).orEmpty().toMutableSet()
        val changed = if (pending) domains.add(domain) else domains.remove(domain)
        // A domain already listed is still written: after a failed write it stays in memory
        // but isn't on disk, so the list in memory doesn't show that startup will find it.
        if (!changed && !pending) return true
        return revocationDomainPrefs.edit().putStringSet(REVOCATION_DOMAINS_KEY, domains).commit()
    }

    /**
     * Retries revocations left in other domains' stores (runtime-domain logouts) at
     * startup. Each one is sent to the domain that issued its token.
     */
    private fun recoverPendingRevocations() {
        val domains = synchronized(revocationLock) {
            revocationDomainPrefs.getStringSet(REVOCATION_DOMAINS_KEY, emptySet()).orEmpty().toSet()
        }
        for (domain in domains) {
            if (domain == store.domain) continue // initializeStoreData handles the current store
            // One domain's storage failing must not stop startup or the other domains.
            try {
                val domainStore = Store(appContext, domain)
                when (hasPendingRevocations(domainStore)) {
                    true -> Unit
                    false -> {
                        // Confirmed empty: this domain no longer needs checking at startup.
                        synchronized(revocationLock) { setRevocationDomain(domain, pending = false) }
                        continue
                    }
                    null -> continue // unreadable: keep the record and its index entry
                }
                revokePending(domainStore)
            } catch (e: Exception) {
                android.util.Log.e("KindeSDK", "Couldn't retry refresh token revocations for $domain", e)
            }
        }
    }

    /** Throws when the revocation can't be recorded, so the caller doesn't count on a retry. */
    private fun addPendingRevocation(store: Store, token: String, clientId: String) {
        synchronized(revocationLock) {
            // A record that can't be read holds nothing that can still be sent, so it is
            // replaced: keeping it would leave this logout's token without a retry.
            val records = readPendingRevocations(store) ?: mutableListOf<JSONObject>().also {
                android.util.Log.w("KindeSDK", "Replacing unreadable pending revocations for ${store.domain}")
            }
            if (records.none { it.optString(REVOKE_TOKEN) == token }) {
                records += JSONObject().put(REVOKE_TOKEN, token).put(REVOKE_CLIENT_ID, clientId)
                if (!savePendingRevocations(store, records)) {
                    throw java.io.IOException("The pending revocation didn't reach storage")
                }
            }
        }
    }

    private fun removePendingRevocation(store: Store, token: String) {
        synchronized(revocationLock) {
            // A failed read or write only means the token is revoked again on the next launch.
            // An unreadable record is kept: it may hold other tokens still waiting.
            val records = readPendingRevocations(store)
            if (records == null || !savePendingRevocations(store, records.filter { it.optString(REVOKE_TOKEN) != token })) {
                android.util.Log.w("KindeSDK", "Couldn't clear a sent revocation for ${store.domain}; it will be sent again")
            }
        }
    }

    /**
     * Sends the revocations recorded by logout. One worker at a time: a request made
     * while it runs is picked up when it finishes, so a record added meanwhile is
     * never skipped. A record is removed only once Kinde has answered for its token;
     * network failures and server errors keep it for the next launch.
     */
    private fun revokePending(store: Store) {
        synchronized(revocationLock) {
            revocationJobs += store
            if (revocationWorkerRunning) return
            revocationWorkerRunning = true
        }
        thread {
            // Set once this worker hands the flag back with an empty queue. After that a
            // new worker may own the flag, so the cleanup below must not clear it.
            var released = false
            try {
                while (true) {
                    val jobStore = synchronized(revocationLock) {
                        val next = revocationJobs.firstOrNull()
                        if (next == null) {
                            revocationWorkerRunning = false
                            released = true
                            return@thread
                        }
                        revocationJobs.remove(next)
                        next
                    }
                    // Store reads and writes decrypt and encrypt, which can throw. One
                    // store failing must not stop the others or take the app down.
                    try {
                        revokeAll(jobStore, revocationRepository(jobStore))
                    } catch (e: Exception) {
                        android.util.Log.e("KindeSDK", "Refresh token revocation for ${jobStore.domain} failed; retrying on the next launch", e)
                    }
                }
            } finally {
                // Only an abnormal exit gets here still owning the flag.
                if (!released) synchronized(revocationLock) { revocationWorkerRunning = false }
            }
        }
    }

    /**
     * Talks to the domain that issued [store]'s tokens, without a bearer token. The shared
     * client adds whichever access token is set when a request goes out, so a revocation
     * that had to wait could send the next login's token to the previous domain.
     */
    private fun revocationRepository(store: Store) = TokenRepository(
        ApiClient(HTTPS.format(store.domain)).createService(TokenApi::class.java),
        BuildConfig.SDK_VERSION
    )

    private fun revokeAll(jobStore: Store, jobRepository: TokenRepository) {
        val records = synchronized(revocationLock) { pendingRevocations(jobStore) }
        for (record in records) {
            val token = record.optString(REVOKE_TOKEN)
            val clientId = record.optString(REVOKE_CLIENT_ID)
            if (token.isEmpty() || clientId.isEmpty()) {
                removePendingRevocation(jobStore, token)
                continue
            }
            when (jobRepository.revokeRefreshToken(token, clientId)) {
                TokenRepository.Revocation.REVOKED -> removePendingRevocation(jobStore, token)
                TokenRepository.Revocation.REJECTED -> {
                    android.util.Log.w("KindeSDK", "Kinde refused to revoke a logged-out refresh token")
                    removePendingRevocation(jobStore, token)
                }
                TokenRepository.Revocation.FAILED ->
                    android.util.Log.w("KindeSDK", "Refresh token revocation failed; retrying on the next launch")
            }
        }
    }

    private fun initializeStoreData() {
        // Capture store reference to prevent race condition if domain switches during async request
        val storeForRequest = store

        // A logout whose revocation didn't get through: try again.
        if (hasPendingRevocations(storeForRequest) == true) {
            revokePending(storeForRequest)
        }

        // Fetch and store keys for the domain if not already present
        if (storeForRequest.getKeys().isNullOrEmpty()) {
            keysApi.getKeys().enqueue(object : Callback<Keys> {
                override fun onResponse(call: Call<Keys>, response: Response<Keys>) {
                    response.body()?.let { keys ->
                        // Use captured store reference to ensure keys are saved to correct store
                        storeForRequest.saveKeys(gson.toJson(keys))
                        // Only set up auth state if this store is still the current one
                        if (store == storeForRequest) {
                            setupAuthState()
                        }
                    }
                }

                override fun onFailure(call: Call<Keys>, t: Throwable) {
                    notifyException(Exception(t))
                    // Don't proceed with auth setup if keys fetch failed
                }
            })
        } else {
            // Keys already exist, set up auth state immediately
            // Only set up if store hasn't changed
            if (store == storeForRequest) {
                setupAuthState()
            }
        }
    }

    /**
     * Sets up authentication state after keys are confirmed to be available.
     * This ensures signature verification can succeed.
     */
    private fun setupAuthState() {
        // Load and setup authentication state from domain-specific store
        val stateJson = store.getState()
        if (!stateJson.isNullOrEmpty()) {
            refreshState()
            if (isAuthenticated()) {
                val accessToken = synchronized(stateLock) { state.accessToken }
                accessToken?.let {
                    apiClient.setBearerToken(it)
                    notifyNewToken(it)
                    scheduleTokenRefresh()
                }
            }
        }
        // Note: We don't call onLogout() when state is missing because
        // missing state doesn't mean the user logged out - it could be
        // first-time initialization or a domain switch during login.
        // onLogout() is only called in the actual logout flow.
    }

    companion object {
        @Volatile
        private var instance: KindeClient? = null

        /**
         * Returns the process-wide [KindeClient], creating it on first use from
         * the AndroidManifest meta-data configuration (or returning the instance
         * a previous [getInstance] call created, however it was configured).
         * Only the application context is retained, so any context is safe to pass.
         */
        @JvmStatic
        fun getInstance(context: Context): KindeClient = getOrCreate(context, null)

        /**
         * Returns the process-wide [KindeClient], creating it on first use from
         * [config] instead of the AndroidManifest meta-data (which is not read
         * at all — the meta-data keys may be omitted). Call in
         * `Application.onCreate`, before any other SDK use.
         *
         * @throws IllegalArgumentException if [config] holds an invalid domain
         * or client ID.
         * @throws IllegalStateException if the client already exists with a
         * different configuration — the configuration is fixed for the life of
         * the process.
         */
        @JvmStatic
        fun getInstance(context: Context, config: KindeConfig): KindeClient =
            getOrCreate(context, config)

        private fun getOrCreate(context: Context, config: KindeConfig?): KindeClient {
            val normalized = config?.let {
                require(isValidDomain(it.domain)) {
                    "Invalid domain: '${it.domain}'. Domain must be a valid hostname without scheme, path, or special characters."
                }
                require(isValidClientId(it.clientId)) {
                    "Invalid client ID: '${it.clientId}'. Client ID must be non-blank and contain no whitespace or control characters."
                }
                // Canonicalize audience the way the client resolves it (trim,
                // blank -> null) so the conflict check compares effective
                // configurations, not raw strings. Domain and clientId need no
                // normalization: validation rejects any whitespace in them.
                it.copy(audience = it.audience?.trim()?.takeIf { a -> a.isNotBlank() })
            }
            val client = instance ?: synchronized(this) {
                instance ?: KindeClient(context.applicationContext, normalized).also { instance = it }
            }
            // Also covers a creation race: a thread that lost the synchronized
            // re-check must not silently proceed against the winner's config.
            check(normalized == null || normalized == client.activeConfig) {
                "KindeClient is already initialized with a different configuration " +
                    "(active domain: ${client.activeConfig.domain}). Pass the config to " +
                    "getInstance in Application.onCreate before any other SDK use " +
                    "(note: ContentProviders initialize before Application.onCreate)."
            }
            return client
        }

        /**
         * Validates a domain string to ensure it's a valid hostname
         * without scheme, path, whitespace, or special characters.
         *
         * Enforces RFC 1035 constraints:
         * - Total length ≤ 255 characters
         * - Each label (part between dots) ≤ 63 characters
         * - Labels must start/end with alphanumeric, hyphens only in middle
         *
         * @param domain The domain to validate
         * @return true if valid, false otherwise
         */
        private fun isValidDomain(domain: String): Boolean {
            if (domain.isBlank()) return false

            // Check for invalid characters and patterns
            if (domain.contains("://") ||  // no scheme
                domain.contains("/") ||    // no path
                domain.contains("@") ||     // no credentials
                domain.contains(" ") ||     // no whitespace
                domain.contains("\t") ||    // no tabs
                domain.contains("\n") ||    // no newlines
                domain.contains("\r")
            ) {    // no carriage returns
                return false
            }

            // RFC 1035 compliant hostname validation with length constraints
            // - Max 255 chars total
            // - Each label max 63 chars
            // - Labels start/end with alphanumeric, hyphens only in middle
            val hostnameRegex =
                "^(?!.{256,})[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(\\.[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*$".toRegex()
            return hostnameRegex.matches(domain)
        }

        /**
         * Validates a client ID string to ensure it's non-blank
         * and contains no whitespace or control characters.
         *
         * @param clientId The client ID to validate
         * @return true if valid, false otherwise
         */
        private fun isValidClientId(clientId: String): Boolean {
            if (clientId.isBlank()) return false
            return clientId.none { it.isWhitespace() || it.isISOControl() }
        }

        /** Test-only: drops the singleton so each test starts from a clean state. */
        @androidx.annotation.VisibleForTesting
        internal fun resetInstance() {
            instance = null
        }

        internal const val DOMAIN_KEY = "au.kinde.domain"
        internal const val CLIENT_ID_KEY = "au.kinde.clientId"
        internal const val AUDIENCE_KEY = "au.kinde.audience"
        internal const val AUDIENCE_KEY_LEGACY = "audience"

        private const val AUTH_URL = "https://%s/oauth2/auth"
        private const val TOKEN_URL = "https://%s/oauth2/token"
        private const val LOGOUT_URL = "https://%s/logout"
        private const val REVOKE_TOKEN = "token"
        private const val REVOKE_CLIENT_ID = "client_id"
        private const val REVOCATION_DOMAINS_PREFS = "kinde_pending_revocation_domains"
        private const val REVOCATION_DOMAINS_KEY = "domains"

        private const val REGISTRATION_PAGE_PARAM_NAME = "start_page"
        private const val REGISTRATION_PAGE_PARAM_VALUE = "registration"
        private const val AUDIENCE_PARAM_NAME = "audience"
        private const val CREATE_ORG_PARAM_NAME = "is_create_org"
        private const val ORG_NAME_PARAM_NAME = "org_name"
        private const val ORG_CODE_PARAM_NAME = "org_code"
        private const val PRICING_TABLE_KEY_PARAM_NAME = "pricing_table_key"
        private const val PLAN_INTEREST_PARAM_NAME = "plan_interest"
        private const val CONNECTION_ID_PARAM_NAME = "connection_id"
        private const val REDIRECT_PARAM_NAME = "redirect"
        internal const val INVITATION_CODE_PARAM_NAME = "invitation_code"
        private const val IS_INVITATION_PARAM_NAME = "is_invitation"

        private const val HTTPS = "https://%s/"
        private const val BEARER_AUTH = "kindeBearerAuth"

        // Cache configuration
        private const val CACHE_TTL_MS = 60_000L // 60 seconds
        private const val TOKEN_REFRESH_BUFFER_MS = 10_000L // 10 seconds
        private const val EXPIRY_SKEW_SECONDS = 60L // allowance for device clock drift
    }
}
