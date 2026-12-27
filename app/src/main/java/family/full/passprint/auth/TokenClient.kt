package family.full.passprint.auth

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request

/** OAuth 2.0 token endpoint client for PKCE code exchange, refresh, and revocation. */
class TokenClient(
    private val httpClient: OkHttpClient,
    private val clockEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun exchangeAuthorizationCode(
        tokenEndpoint: String,
        clientId: String,
        redirectUri: String,
        code: String,
        codeVerifier: String,
    ): TokenSet {
        val body = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("client_id", clientId)
            .add("redirect_uri", redirectUri)
            .add("code", code)
            .add("code_verifier", codeVerifier)
            .build()
        return executeTokenRequest(tokenEndpoint, body, previousRefreshToken = null)
    }

    suspend fun refreshAccessToken(
        tokenEndpoint: String,
        clientId: String,
        refreshToken: String,
        previousRefreshExpiresAtEpochSec: Long? = null,
    ): TokenSet {
        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", clientId)
            .add("refresh_token", refreshToken)
            .build()
        return executeTokenRequest(
            tokenEndpoint = tokenEndpoint,
            formBody = body,
            previousRefreshToken = refreshToken,
            previousRefreshExpiresAtEpochSec = previousRefreshExpiresAtEpochSec,
        )
    }

    suspend fun revokeTokenBestEffort(
        revocationEndpoint: String?,
        clientId: String,
        token: String?,
    ) = withContext(Dispatchers.IO) {
        if (revocationEndpoint.isNullOrBlank() || token.isNullOrBlank()) return@withContext
        val body = FormBody.Builder()
            .add("client_id", clientId)
            .add("token", token)
            .build()
        val request = Request.Builder()
            .url(revocationEndpoint)
            .post(body)
            .build()
        runCatching {
            httpClient.newCall(request).execute().close()
        }
    }

    fun parseJwtClaims(jwt: String?): JwtIdentity? {
        if (jwt.isNullOrBlank()) return null
        val parts = jwt.split('.')
        if (parts.size < 2) return null
        val payloadBytes = runCatching {
            Base64.getUrlDecoder().decode(padBase64Url(parts[1]))
        }.getOrNull() ?: return null
        val payloadJson = String(payloadBytes, StandardCharsets.UTF_8)
        return runCatching {
            json.decodeFromString<JwtIdentity>(payloadJson)
        }.getOrNull()
    }

    //#region Helpers
    private suspend fun executeTokenRequest(
        tokenEndpoint: String,
        formBody: FormBody,
        previousRefreshToken: String?,
        previousRefreshExpiresAtEpochSec: Long? = null,
    ): TokenSet = withContext(Dispatchers.IO) {
        val now = clockEpochSeconds()
        val request = Request.Builder()
            .url(tokenEndpoint)
            .header("Accept", "application/json")
            .post(formBody)
            .build()

        httpClient.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val parsedErr = runCatching {
                    json.decodeFromString<OAuthErrorPayload>(rawBody)
                }.getOrNull()
                val errCode = parsedErr?.error ?: "http_${response.code}"
                val errDesc = parsedErr?.errorDescription ?: rawBody.take(200)
                throw OAuthTokenException(
                    errorCode = errCode,
                    description = errDesc,
                    httpStatus = response.code,
                )
            }
            val payload = try {
                json.decodeFromString<TokenResponsePayload>(rawBody)
            } catch (exc: Exception) {
                throw OAuthTokenException("invalid_response", "Malformed token JSON", cause = exc)
            }

            val idClaims = parseJwtClaims(payload.idToken) ?: parseJwtClaims(payload.accessToken)
            val accessClaims = parseJwtClaims(payload.accessToken)
            val expiresAt = when {
                payload.expiresIn != null -> now + payload.expiresIn
                accessClaims?.exp != null -> accessClaims.exp
                else -> now + 300L
            }

            val effectiveRefreshToken = payload.refreshToken ?: previousRefreshToken
            val refreshExpiresAt = resolveRefreshExpiresAt(
                nowEpochSec = now,
                issuedRefreshToken = payload.refreshToken,
                effectiveRefreshToken = effectiveRefreshToken,
                refreshExpiresIn = payload.refreshExpiresIn,
                refreshTokenExpiresIn = payload.refreshTokenExpiresIn,
                previousRefreshExpiresAtEpochSec = previousRefreshExpiresAtEpochSec,
            )

            TokenSet(
                accessToken = payload.accessToken,
                refreshToken = effectiveRefreshToken,
                idToken = payload.idToken,
                expiresAtEpochSec = expiresAt,
                obtainedAtEpochSec = now,
                refreshExpiresAtEpochSec = refreshExpiresAt,
                username = idClaims?.preferredUsername ?: accessClaims?.preferredUsername,
                email = idClaims?.email ?: accessClaims?.email,
                displayName = idClaims?.name ?: accessClaims?.name,
            )
        }
    }

    private fun resolveRefreshExpiresAt(
        nowEpochSec: Long,
        issuedRefreshToken: String?,
        effectiveRefreshToken: String?,
        refreshExpiresIn: Long?,
        refreshTokenExpiresIn: Long?,
        previousRefreshExpiresAtEpochSec: Long?,
    ): Long? {
        if (effectiveRefreshToken.isNullOrBlank()) return null
        val expiresInHint = refreshExpiresIn?.takeIf { it > 0L }
            ?: refreshTokenExpiresIn?.takeIf { it > 0L }
        if (expiresInHint != null) {
            return nowEpochSec + expiresInHint
        }
        if (issuedRefreshToken != null) {
            return parseJwtClaims(issuedRefreshToken)?.exp
        }
        return previousRefreshExpiresAtEpochSec ?: parseJwtClaims(effectiveRefreshToken)?.exp
    }

    private fun padBase64Url(segment: String): String {
        val remainder = segment.length % 4
        return if (remainder == 0) segment else segment + "=".repeat(4 - remainder)
    }
    //#endregion
}

@Serializable
data class TokenSet(
    val accessToken: String,
    val refreshToken: String? = null,
    val idToken: String? = null,
    val expiresAtEpochSec: Long,
    val obtainedAtEpochSec: Long = 0L,
    val refreshExpiresAtEpochSec: Long? = null,
    val username: String? = null,
    val email: String? = null,
    val displayName: String? = null,
)

@Serializable
data class JwtIdentity(
    @SerialName("preferred_username")
    val preferredUsername: String? = null,
    val email: String? = null,
    val name: String? = null,
    val exp: Long? = null,
)

@Serializable
private data class TokenResponsePayload(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("refresh_token")
    val refreshToken: String? = null,
    @SerialName("id_token")
    val idToken: String? = null,
    @SerialName("expires_in")
    val expiresIn: Long? = null,
    @SerialName("refresh_expires_in")
    val refreshExpiresIn: Long? = null,
    @SerialName("refresh_token_expires_in")
    val refreshTokenExpiresIn: Long? = null,
)

@Serializable
private data class OAuthErrorPayload(
    val error: String,
    @SerialName("error_description")
    val errorDescription: String? = null,
)

class OAuthTokenException(
    val errorCode: String,
    val description: String? = null,
    val httpStatus: Int? = null,
    cause: Throwable? = null,
) : IOException(
    buildString {
        append(errorCode)
        if (!description.isNullOrBlank()) {
            append(": ")
            append(description)
        }
    },
    cause,
) {
    val isInvalidGrant: Boolean
        get() = errorCode == "invalid_grant" || errorCode == "invalid_token"
}
