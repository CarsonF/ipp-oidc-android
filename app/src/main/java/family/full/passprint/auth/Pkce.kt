package family.full.passprint.auth

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrl

/** RFC 7636 PKCE (S256) request builder and OAuth redirect callback parser. */
object Pkce {
    const val DEFAULT_REDIRECT_URI: String = "passprint://oauth/callback"

    private val random = SecureRandom()

    fun createAuthRequest(
        authorizationEndpoint: String,
        clientId: String,
        scopes: List<String>,
        redirectUri: String = DEFAULT_REDIRECT_URI,
    ): PkceAuthRequest {
        val codeVerifier = generateRandomBase64Url(32)
        val codeChallenge = computeS256Challenge(codeVerifier)
        val state = generateRandomBase64Url(24)
        val authorizationUrl = buildAuthorizationUrl(
            authorizationEndpoint = authorizationEndpoint,
            clientId = clientId,
            redirectUri = redirectUri,
            scopes = scopes,
            state = state,
            codeChallenge = codeChallenge,
        )
        return PkceAuthRequest(
            authorizationUrl = authorizationUrl,
            state = state,
            codeVerifier = codeVerifier,
            codeChallenge = codeChallenge,
            redirectUri = redirectUri,
        )
    }

    fun computeS256Challenge(codeVerifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(codeVerifier.toByteArray(StandardCharsets.US_ASCII))
        return base64UrlNoPad(digest)
    }

    fun buildAuthorizationUrl(
        authorizationEndpoint: String,
        clientId: String,
        redirectUri: String,
        scopes: List<String>,
        state: String,
        codeChallenge: String,
    ): String = authorizationEndpoint.toHttpUrl()
        .newBuilder()
        .addQueryParameter("response_type", "code")
        .addQueryParameter("client_id", clientId)
        .addQueryParameter("redirect_uri", redirectUri)
        .addQueryParameter("scope", scopes.joinToString(" "))
        .addQueryParameter("state", state)
        .addQueryParameter("code_challenge", codeChallenge)
        .addQueryParameter("code_challenge_method", "S256")
        .build()
        .toString()

    fun parseCallbackUri(uriString: String): OAuthCallbackResult {
        val query = uriString.substringAfter('?', missingDelimiterValue = "")
            .substringBefore('#')
        val params = parseQueryParams(query)
        val error = params["error"]
        if (!error.isNullOrBlank()) {
            return OAuthCallbackResult.Error(
                error = error,
                description = params["error_description"],
            )
        }
        val code = params["code"]
        val state = params["state"]
        if (code.isNullOrBlank() || state.isNullOrBlank()) {
            return OAuthCallbackResult.Error(
                error = "invalid_callback",
                description = "Missing code or state parameter in redirect URI",
            )
        }
        return OAuthCallbackResult.Success(code = code, state = state)
    }

    //#region Helpers
    private fun generateRandomBase64Url(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        return base64UrlNoPad(bytes)
    }

    private fun base64UrlNoPad(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isEmpty()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (pair in query.split('&')) {
            if (pair.isEmpty()) continue
            val eqIdx = pair.indexOf('=')
            val rawKey = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            val rawValue = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
            result[urlDecode(rawKey)] = urlDecode(rawValue)
        }
        return result
    }

    private fun urlDecode(encoded: String): String =
        java.net.URLDecoder.decode(encoded, StandardCharsets.UTF_8.name())
    //#endregion
}

data class PkceAuthRequest(
    val authorizationUrl: String,
    val state: String,
    val codeVerifier: String,
    val codeChallenge: String,
    val redirectUri: String,
)

sealed interface OAuthCallbackResult {
    data class Success(val code: String, val state: String) : OAuthCallbackResult
    data class Error(val error: String, val description: String?) : OAuthCallbackResult
}
