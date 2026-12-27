package family.full.passprint.auth

import family.full.passprint.ipp.IppAuthException
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class OAuthAndAuthManagerTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun computesRfc7636AppendixBPkceS256Challenge() {
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expected = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertEquals(expected, Pkce.computeS256Challenge(verifier))
    }

    @Test
    fun parsesOAuthCallbackUriSuccessAndError() {
        val ok = Pkce.parseCallbackUri("passprint://oauth/callback?code=abc%20123&state=xyz")
        assertEquals(OAuthCallbackResult.Success(code = "abc 123", state = "xyz"), ok)

        val err = Pkce.parseCallbackUri(
            "passprint://oauth/callback?error=access_denied&error_description=User+cancelled",
        )
        assertEquals(
            OAuthCallbackResult.Error(error = "access_denied", description = "User cancelled"),
            err,
        )
    }

    @Test
    fun discoversRfc9728AndOidcCompletesPkceAndRefreshesExpiredToken() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val issuer = "$baseUrl/application/o/print-oidc/"
        var refreshRequests = 0
        var nowSec = 1_700_000_000L

        val initialJwt = fakeJwt("""{"preferred_username":"alice","email":"alice@example.com","exp":1700000300}""")
        val refreshedJwt = fakeJwt("""{"preferred_username":"alice","email":"alice@example.com","exp":1700003900}""")

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/.well-known/oauth-protected-resource" -> MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "resource": "$baseUrl",
                          "authorization_servers": ["$issuer"],
                          "scopes_supported": ["openid", "profile", "email", "offline_access"],
                          "bearer_methods_supported": ["header"],
                          "client_id": "print-oidc"
                        }
                        """.trimIndent(),
                    )

                "/application/o/print-oidc/.well-known/openid-configuration" -> MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "issuer": "$issuer",
                          "authorization_endpoint": "$baseUrl/application/o/authorize/",
                          "token_endpoint": "$baseUrl/application/o/token/",
                          "revocation_endpoint": "$baseUrl/application/o/revoke/"
                        }
                        """.trimIndent(),
                    )

                "/application/o/token/" -> {
                    val body = request.body.readUtf8()
                    if ("grant_type=authorization_code" in body) {
                        assertTrue("client_id=print-oidc" in body)
                        assertTrue("code_verifier=" in body)
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(
                                """
                                {
                                  "access_token": "$initialJwt",
                                  "refresh_token": "rt-long-lived",
                                  "id_token": "$initialJwt",
                                  "expires_in": 300
                                }
                                """.trimIndent(),
                            )
                    } else {
                        refreshRequests++
                        assertTrue("grant_type=refresh_token" in body)
                        assertTrue("refresh_token=rt-long-lived" in body)
                        // Simulate non-rotating refresh token (server omits refresh_token).
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(
                                """
                                {
                                  "access_token": "$refreshedJwt",
                                  "expires_in": 3600
                                }
                                """.trimIndent(),
                            )
                    }
                }

                else -> MockResponse().setResponseCode(404)
            }
        }

        val http = OkHttpClient()
        val storage = InMemoryAuthStorage()
        val events = mutableListOf<String>()
        val listener = object : AuthSessionListener {
            override fun onSignedIn(tokens: TokenSet) {
                events.add("signed_in:${!tokens.refreshToken.isNullOrBlank()}")
            }

            override fun onTokensRefreshed(tokens: TokenSet) {
                events.add("refreshed:${tokens.accessToken == refreshedJwt}")
            }

            override fun onSessionExpired() {
                events.add("expired")
            }

            override fun onSignedOut() {
                events.add("signed_out")
            }
        }
        val manager = AuthManager(
            storage = storage,
            discovery = OAuthDiscovery(http, allowInsecureHttp = true),
            tokenClient = TokenClient(http, clockEpochSeconds = { nowSec }),
            sessionListener = listener,
            clockEpochSeconds = { nowSec },
        )

        val authUrl = manager.beginSignIn(baseUrl)
        assertTrue(authUrl.startsWith("$baseUrl/application/o/authorize/?"))
        assertTrue("code_challenge_method=S256" in authUrl)
        val state = authUrl.substringAfter("state=").substringBefore('&')

        val tokens = manager.completeSignIn("passprint://oauth/callback?code=auth-code-1&state=$state")
        assertEquals("alice", tokens.username)
        assertEquals("alice@example.com", tokens.email)
        assertEquals("rt-long-lived", tokens.refreshToken)
        assertEquals(nowSec, tokens.obtainedAtEpochSec)
        assertEquals(listOf("signed_in:true"), events)
        assertTrue(manager.isSignedIn())

        // Still fresh -> returns initial access token without hitting token endpoint.
        assertEquals(initialJwt, manager.getValidAccessToken())
        assertEquals(0, refreshRequests)

        // Advance clock into refresh leeway window and run concurrent token fetches.
        nowSec += 260L
        val results = listOf(
            async { manager.getValidAccessToken() },
            async { manager.getValidAccessToken() },
            async { manager.getValidAccessToken() },
        ).awaitAll()

        assertEquals(listOf(refreshedJwt, refreshedJwt, refreshedJwt), results)
        assertEquals(1, refreshRequests)
        // Non-rotating refresh token must be preserved and obtainedAtEpochSec updated.
        assertEquals("rt-long-lived", storage.load()?.tokens?.refreshToken)
        assertEquals(nowSec, storage.load()?.tokens?.obtainedAtEpochSec)

        manager.signOut()
        assertEquals(listOf("signed_in:true", "refreshed:true", "signed_out"), events)
    }

    @Test
    fun clearsSessionOnInvalidGrantRefreshError() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":"invalid_grant","error_description":"Refresh token revoked"}"""),
        )

        val storage = InMemoryAuthStorage(
            StoredAuthState(
                serverUrl = baseUrl,
                clientId = "print-oidc",
                discovery = OAuthDiscoveryResult(
                    serverUrl = baseUrl,
                    resource = baseUrl,
                    issuer = "$baseUrl/issuer/",
                    authorizationEndpoint = "$baseUrl/auth",
                    tokenEndpoint = "$baseUrl/token",
                ),
                tokens = TokenSet(
                    accessToken = "expired",
                    refreshToken = "revoked-rt",
                    expiresAtEpochSec = 100L,
                ),
            ),
        )
        val http = OkHttpClient()
        var expiredNotified = 0
        val manager = AuthManager(
            storage = storage,
            discovery = OAuthDiscovery(http, allowInsecureHttp = true),
            tokenClient = TokenClient(http, clockEpochSeconds = { 500L }),
            sessionListener = object : AuthSessionListener {
                override fun onSessionExpired() {
                    expiredNotified++
                }
            },
            clockEpochSeconds = { 500L },
        )

        try {
            manager.getValidAccessToken()
            fail("Expected IppAuthException on invalid_grant")
        } catch (_: IppAuthException) {
            assertFalse(manager.isSignedIn())
            assertEquals(baseUrl, manager.currentServerUrl())
            assertEquals(1, expiredNotified)
        }
    }

    //#region Helpers
    private fun fakeJwt(payloadJson: String): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val header = enc.encodeToString("""{"alg":"RS256","typ":"JWT"}""".toByteArray(StandardCharsets.UTF_8))
        val payload = enc.encodeToString(payloadJson.toByteArray(StandardCharsets.UTF_8))
        return "$header.$payload.sig"
    }
    //#endregion
}
