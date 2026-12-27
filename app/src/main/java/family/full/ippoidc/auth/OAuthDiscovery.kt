package family.full.ippoidc.auth

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/** RFC 9728 OAuth Protected Resource + OIDC / RFC 8414 authorization server discovery. */
class OAuthDiscovery(
    private val httpClient: OkHttpClient,
    private val allowInsecureHttp: Boolean = false,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun discover(rawServerUrl: String): OAuthDiscoveryResult = withContext(Dispatchers.IO) {
        val serverUrl = normalizeServerUrl(rawServerUrl, allowInsecureHttp)
        val resourceMeta = fetchProtectedResourceMetadata(serverUrl)

        val issuer = resourceMeta.authorizationServers.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: throw OAuthDiscoveryException(
                "Protected resource metadata for $serverUrl has no authorization_servers",
            )

        val oidcConfig = fetchOidcConfiguration(issuer)
        val scopes = selectScopes(resourceMeta.scopesSupported)

        OAuthDiscoveryResult(
            serverUrl = serverUrl,
            resource = resourceMeta.resource ?: serverUrl,
            issuer = oidcConfig.issuer,
            authorizationEndpoint = oidcConfig.authorizationEndpoint,
            tokenEndpoint = oidcConfig.tokenEndpoint,
            revocationEndpoint = oidcConfig.revocationEndpoint,
            clientId = resourceMeta.clientId?.takeIf { it.isNotBlank() },
            scopes = scopes,
        )
    }

    //#region Helpers
    private fun fetchProtectedResourceMetadata(serverUrl: String): ProtectedResourceMetadata {
        val parsed = serverUrl.toHttpUrlOrNull()
            ?: throw OAuthDiscoveryException("Invalid server URL: $serverUrl")
        val origin = buildString {
            append(parsed.scheme)
            append("://")
            append(parsed.host)
            if (parsed.port != okhttp3.HttpUrl.defaultPort(parsed.scheme)) {
                append(':')
                append(parsed.port)
            }
        }
        val path = parsed.encodedPath.trimEnd('/')
        val rootUrl = "$origin/.well-known/oauth-protected-resource"
        if (path.isEmpty()) {
            return fetchJson(rootUrl)
        }
        val pathScopedUrl = "$origin/.well-known/oauth-protected-resource$path"
        return try {
            fetchJson(pathScopedUrl)
        } catch (_: IOException) {
            fetchJson(rootUrl)
        }
    }

    private fun fetchOidcConfiguration(issuer: String): OidcConfiguration {
        val normalizedIssuer = issuer.trimEnd('/')
        val oidcUrl = "$normalizedIssuer/.well-known/openid-configuration"
        return try {
            fetchJson<OidcConfiguration>(oidcUrl)
        } catch (oidcError: IOException) {
            val rfc8414Url = "$normalizedIssuer/.well-known/oauth-authorization-server"
            try {
                fetchJson<OidcConfiguration>(rfc8414Url)
            } catch (_: IOException) {
                throw OAuthDiscoveryException(
                    "Failed to fetch OIDC discovery from $oidcUrl: ${oidcError.message}",
                    oidcError,
                )
            }
        }
    }

    private inline fun <reified T> fetchJson(url: String): T {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .get()
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw OAuthDiscoveryException("HTTP ${response.code} fetching $url")
            }
            val body = response.body?.string()
                ?: throw OAuthDiscoveryException("Empty response body from $url")
            return try {
                json.decodeFromString<T>(body)
            } catch (exc: Exception) {
                throw OAuthDiscoveryException("Invalid JSON from $url: ${exc.message}", exc)
            }
        }
    }

    private fun selectScopes(supported: List<String>): List<String> {
        if (supported.isEmpty()) return DEFAULT_SCOPES
        val wanted = DEFAULT_SCOPES.filter { it in supported }
        return wanted.ifEmpty { supported }
    }

    companion object {
        val DEFAULT_SCOPES = listOf("openid", "profile", "email", "offline_access")

        fun normalizeServerUrl(raw: String, allowInsecureHttp: Boolean = false): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                throw OAuthDiscoveryException("Server URL is required")
            }
            val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
            val parsed = withScheme.toHttpUrlOrNull()
                ?: throw OAuthDiscoveryException("Invalid server URL: $raw")
            if (!allowInsecureHttp && parsed.scheme != "https") {
                throw OAuthDiscoveryException("Server URL must use https://")
            }
            return parsed.newBuilder()
                .query(null)
                .fragment(null)
                .build()
                .toString()
                .trimEnd('/')
        }
    }
    //#endregion
}

@Serializable
data class OAuthDiscoveryResult(
    val serverUrl: String,
    val resource: String,
    val issuer: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val revocationEndpoint: String? = null,
    val clientId: String? = null,
    val scopes: List<String> = OAuthDiscovery.DEFAULT_SCOPES,
)

@Serializable
private data class ProtectedResourceMetadata(
    val resource: String? = null,
    @SerialName("authorization_servers")
    val authorizationServers: List<String> = emptyList(),
    @SerialName("scopes_supported")
    val scopesSupported: List<String> = emptyList(),
    @SerialName("bearer_methods_supported")
    val bearerMethodsSupported: List<String> = emptyList(),
    @SerialName("client_id")
    val clientId: String? = null,
)

@Serializable
private data class OidcConfiguration(
    val issuer: String,
    @SerialName("authorization_endpoint")
    val authorizationEndpoint: String,
    @SerialName("token_endpoint")
    val tokenEndpoint: String,
    @SerialName("revocation_endpoint")
    val revocationEndpoint: String? = null,
)

class OAuthDiscoveryException(message: String, cause: Throwable? = null) : IOException(message, cause)
