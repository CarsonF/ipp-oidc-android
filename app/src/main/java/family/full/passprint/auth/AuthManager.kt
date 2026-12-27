package family.full.passprint.auth

import family.full.passprint.ipp.AuthTokenProvider
import family.full.passprint.ipp.IppAuthException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Coordinates OIDC discovery, PKCE sign-in, encrypted token storage, and serialized refreshes. */
class AuthManager(
    private val storage: AuthStorage,
    private val discovery: OAuthDiscovery,
    private val tokenClient: TokenClient,
    private val sessionListener: AuthSessionListener = NoOpAuthSessionListener,
    private val clockEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
    private val refreshLeewaySeconds: Long = 60L,
) : AuthTokenProvider {
    private val refreshMutex = Mutex()
    private val _session = MutableStateFlow(buildSessionState(storage.load()))
    val session: StateFlow<AuthSessionState> = _session.asStateFlow()

    fun currentServerUrl(): String? = storage.load()?.serverUrl?.takeIf { it.isNotBlank() }

    fun currentUsername(): String? = storage.load()?.tokens?.username

    fun currentTokens(): TokenSet? = storage.load()?.tokens

    fun isSignedIn(): Boolean = storage.load()?.tokens != null

    suspend fun beginSignIn(
        rawServerUrl: String,
        manualClientId: String? = null,
        redirectUri: String = Pkce.DEFAULT_REDIRECT_URI,
    ): String {
        val result = discovery.discover(rawServerUrl)
        val clientId = result.clientId
            ?: manualClientId?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw OAuthDiscoveryException(
                "Server metadata did not include client_id; enter one under Advanced",
            )
        val pkce = Pkce.createAuthRequest(
            authorizationEndpoint = result.authorizationEndpoint,
            clientId = clientId,
            scopes = result.scopes,
            redirectUri = redirectUri,
        )
        val existing = storage.load()
        val updated = StoredAuthState(
            serverUrl = result.serverUrl,
            clientId = clientId,
            discovery = existing?.discovery,
            tokens = existing?.tokens,
            pendingAuth = PendingPkceState(
                state = pkce.state,
                codeVerifier = pkce.codeVerifier,
                redirectUri = pkce.redirectUri,
                clientId = clientId,
                discovery = result,
            ),
        )
        storage.save(updated)
        _session.value = buildSessionState(updated)
        return pkce.authorizationUrl
    }

    suspend fun completeSignIn(callbackUri: String): TokenSet {
        val stored = storage.load()
        val pending = stored?.pendingAuth
            ?: throw OAuthTokenException("no_pending_auth", "No sign-in flow is in progress")

        when (val parsed = Pkce.parseCallbackUri(callbackUri)) {
            is OAuthCallbackResult.Error -> {
                clearPendingAuth(stored)
                throw OAuthTokenException(parsed.error, parsed.description)
            }

            is OAuthCallbackResult.Success -> {
                if (parsed.state != pending.state) {
                    clearPendingAuth(stored)
                    throw OAuthTokenException("state_mismatch", "OAuth state parameter did not match")
                }
                val tokens = tokenClient.exchangeAuthorizationCode(
                    tokenEndpoint = pending.discovery.tokenEndpoint,
                    clientId = pending.clientId,
                    redirectUri = pending.redirectUri,
                    code = parsed.code,
                    codeVerifier = pending.codeVerifier,
                )
                val next = StoredAuthState(
                    serverUrl = pending.discovery.serverUrl,
                    clientId = pending.clientId,
                    discovery = pending.discovery,
                    tokens = tokens,
                    pendingAuth = null,
                )
                storage.save(next)
                _session.value = buildSessionState(next)
                sessionListener.onSignedIn(tokens)
                return tokens
            }
        }
    }

    override suspend fun getValidAccessToken(forceRefresh: Boolean): String = refreshMutex.withLock {
        val stored = storage.load()
        val tokens = stored?.tokens
            ?: throw IppAuthException("Not signed in. Open PassPrint to sign in.")
        val discoveryMeta = stored.discovery
            ?: throw IppAuthException("Missing OIDC configuration. Sign in again.")

        val now = clockEpochSeconds()
        val stillFresh = !forceRefresh && (tokens.expiresAtEpochSec - now) > refreshLeewaySeconds
        if (stillFresh) {
            return@withLock tokens.accessToken
        }

        val refreshToken = tokens.refreshToken
        if (refreshToken.isNullOrBlank()) {
            expireStoredSession(stored)
            throw IppAuthException("Session expired and no refresh token is available. Sign in again.")
        }

        try {
            val refreshed = tokenClient.refreshAccessToken(
                tokenEndpoint = discoveryMeta.tokenEndpoint,
                clientId = stored.clientId,
                refreshToken = refreshToken,
                previousRefreshExpiresAtEpochSec = tokens.refreshExpiresAtEpochSec,
            )
            val next = stored.copy(tokens = refreshed)
            storage.save(next)
            _session.value = buildSessionState(next)
            sessionListener.onTokensRefreshed(refreshed)
            return@withLock refreshed.accessToken
        } catch (exc: OAuthTokenException) {
            if (exc.isInvalidGrant) {
                expireStoredSession(stored)
                throw IppAuthException("Sign-in expired. Open PassPrint to sign in again.", exc)
            }
            throw exc
        }
    }

    suspend fun signOut() = refreshMutex.withLock {
        val stored = storage.load()
        val revocationEndpoint = stored?.discovery?.revocationEndpoint
        val clientId = stored?.clientId
        if (!revocationEndpoint.isNullOrBlank() && !clientId.isNullOrBlank()) {
            tokenClient.revokeTokenBestEffort(
                revocationEndpoint = revocationEndpoint,
                clientId = clientId,
                token = stored.tokens?.refreshToken ?: stored.tokens?.accessToken,
            )
        }
        val keptServer = stored?.serverUrl.orEmpty()
        if (keptServer.isNotBlank()) {
            val next = StoredAuthState(serverUrl = keptServer)
            storage.save(next)
            _session.value = buildSessionState(next)
        } else {
            storage.clear()
            _session.value = AuthSessionState()
        }
        sessionListener.onSignedOut()
    }

    //#region Helpers
    private fun expireStoredSession(stored: StoredAuthState) {
        val cleared = stored.copy(tokens = null)
        storage.save(cleared)
        _session.value = buildSessionState(cleared)
        sessionListener.onSessionExpired()
    }

    private fun clearPendingAuth(stored: StoredAuthState) {
        val next = stored.copy(pendingAuth = null)
        storage.save(next)
        _session.value = buildSessionState(next)
    }

    private fun buildSessionState(stored: StoredAuthState?): AuthSessionState {
        if (stored == null) return AuthSessionState()
        return AuthSessionState(
            serverUrl = stored.serverUrl,
            clientId = stored.clientId,
            issuer = stored.discovery?.issuer,
            isSignedIn = stored.tokens != null,
            hasRefreshToken = !stored.tokens?.refreshToken.isNullOrBlank(),
            username = stored.tokens?.username,
            email = stored.tokens?.email,
            displayName = stored.tokens?.displayName,
            accessTokenExpiresAtEpochSec = stored.tokens?.expiresAtEpochSec,
            lastTokenRefreshEpochSec = stored.tokens?.obtainedAtEpochSec?.takeIf { it > 0L },
        )
    }
    //#endregion
}

interface AuthSessionListener {
    fun onSignedIn(tokens: TokenSet) {}
    fun onTokensRefreshed(tokens: TokenSet) {}
    fun onSessionExpired() {}
    fun onSignedOut() {}
}

private object NoOpAuthSessionListener : AuthSessionListener

data class AuthSessionState(
    val serverUrl: String = "",
    val clientId: String = "",
    val issuer: String? = null,
    val isSignedIn: Boolean = false,
    val hasRefreshToken: Boolean = false,
    val username: String? = null,
    val email: String? = null,
    val displayName: String? = null,
    val accessTokenExpiresAtEpochSec: Long? = null,
    val lastTokenRefreshEpochSec: Long? = null,
)
