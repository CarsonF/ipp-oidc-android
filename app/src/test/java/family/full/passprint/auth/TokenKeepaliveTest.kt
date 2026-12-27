package family.full.passprint.auth

import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TokenKeepaliveTest {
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
    fun extractsRefreshExpiryFromResponseFieldsJwtExpAndOpaqueTokens() = runTest {
        val nowSec = 1_700_000_000L
        val tokenUrl = server.url("/token").toString()
        val client = TokenClient(OkHttpClient(), clockEpochSeconds = { nowSec })

        // 1. refresh_expires_in
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"a1","refresh_token":"opaque-1","expires_in":300,"refresh_expires_in":86400}""",
            ),
        )
        val fromRefreshExpiresIn = client.exchangeAuthorizationCode(tokenUrl, "c", "r", "code", "v")
        assertEquals(nowSec + 86_400L, fromRefreshExpiresIn.refreshExpiresAtEpochSec)

        // 2. refresh_token_expires_in
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"a2","refresh_token":"opaque-2","expires_in":300,"refresh_token_expires_in":604800}""",
            ),
        )
        val fromRefreshTokenExpiresIn = client.exchangeAuthorizationCode(tokenUrl, "c", "r", "code", "v")
        assertEquals(nowSec + 604_800L, fromRefreshTokenExpiresIn.refreshExpiresAtEpochSec)

        // 3. JWT refresh_token exp claim (authentik style)
        val jwtRefreshExp = nowSec + (30L * 86_400L)
        val jwtRefresh = fakeJwt("""{"exp":$jwtRefreshExp}""")
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"a3","refresh_token":"$jwtRefresh","expires_in":300}""",
            ),
        )
        val fromJwt = client.exchangeAuthorizationCode(tokenUrl, "c", "r", "code", "v")
        assertEquals(jwtRefreshExp, fromJwt.refreshExpiresAtEpochSec)

        // 4. Opaque refresh_token with no expiry hints -> null
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"a4","refresh_token":"opaque-no-exp","expires_in":300}""",
            ),
        )
        val fromOpaque = client.exchangeAuthorizationCode(tokenUrl, "c", "r", "code", "v")
        assertNull(fromOpaque.refreshExpiresAtEpochSec)

        // 5. Refresh without rotating refresh_token carries forward previous refresh expiry
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"a5","expires_in":300}""",
            ),
        )
        val carried = client.refreshAccessToken(
            tokenEndpoint = tokenUrl,
            clientId = "c",
            refreshToken = "opaque-1",
            previousRefreshExpiresAtEpochSec = nowSec + 86_400L,
        )
        assertEquals("opaque-1", carried.refreshToken)
        assertEquals(nowSec + 86_400L, carried.refreshExpiresAtEpochSec)

        // 6. Refresh issuing a new opaque refresh_token without expiry clears stale expiry
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"access_token":"a6","refresh_token":"new-opaque","expires_in":300}""",
            ),
        )
        val rotatedOpaque = client.refreshAccessToken(
            tokenEndpoint = tokenUrl,
            clientId = "c",
            refreshToken = "opaque-1",
            previousRefreshExpiresAtEpochSec = nowSec + 86_400L,
        )
        assertEquals("new-opaque", rotatedOpaque.refreshToken)
        assertNull(rotatedOpaque.refreshExpiresAtEpochSec)
    }

    @Test
    fun computesDynamicDelayWithHalfLifetimeClampingImmediateAndOpaqueFallback() {
        val now = 1_700_000_000L

        // No refresh token -> null
        assertNull(
            TokenKeepaliveRunner.computeNextDelaySeconds(
                TokenSet(accessToken = "a", refreshToken = null, expiresAtEpochSec = now + 300L),
                nowEpochSec = now,
            ),
        )

        // 10 days remaining -> 5 days (50%)
        val tenDays = TokenSet(
            accessToken = "a",
            refreshToken = "rt",
            expiresAtEpochSec = now + 300L,
            refreshExpiresAtEpochSec = now + (10L * 86_400L),
        )
        assertEquals(5L * 86_400L, TokenKeepaliveRunner.computeNextDelaySeconds(tenDays, now))

        // 30 days remaining -> clamped to 14 days MAX_DELAY_SECONDS
        val thirtyDays = tenDays.copy(refreshExpiresAtEpochSec = now + (30L * 86_400L))
        assertEquals(
            TokenKeepaliveRunner.MAX_DELAY_SECONDS,
            TokenKeepaliveRunner.computeNextDelaySeconds(thirtyDays, now),
        )

        // 40 minutes remaining (> 5m, half < 1h) -> clamped to 1 hour MIN_DELAY_SECONDS
        val fortyMinutes = tenDays.copy(refreshExpiresAtEpochSec = now + (40L * 60L))
        assertEquals(
            TokenKeepaliveRunner.MIN_DELAY_SECONDS,
            TokenKeepaliveRunner.computeNextDelaySeconds(fortyMinutes, now),
        )

        // 5 minutes or already expired -> immediate (0s) when not just refreshed
        val fiveMinutes = tenDays.copy(refreshExpiresAtEpochSec = now + (5L * 60L))
        assertEquals(0L, TokenKeepaliveRunner.computeNextDelaySeconds(fiveMinutes, now))
        val expired = tenDays.copy(refreshExpiresAtEpochSec = now - 60L)
        assertEquals(0L, TokenKeepaliveRunner.computeNextDelaySeconds(expired, now))
        // Immediately after a refresh succeeded, avoid a 0s busy loop
        assertEquals(
            TokenKeepaliveRunner.MIN_DELAY_SECONDS,
            TokenKeepaliveRunner.computeNextDelaySeconds(fiveMinutes, now, justRefreshed = true),
        )

        // Opaque token (no refreshExpiresAtEpochSec) -> 7-day fallback
        val opaqueFresh = TokenSet(
            accessToken = "a",
            refreshToken = "opaque",
            expiresAtEpochSec = now + 300L,
            obtainedAtEpochSec = now,
            refreshExpiresAtEpochSec = null,
        )
        assertEquals(
            TokenKeepaliveRunner.FALLBACK_DELAY_SECONDS,
            TokenKeepaliveRunner.computeNextDelaySeconds(opaqueFresh, now, justRefreshed = true),
        )
        // On app startup 3 days after obtaining an opaque token -> 4 days remaining
        assertEquals(
            4L * 86_400L,
            TokenKeepaliveRunner.computeNextDelaySeconds(
                opaqueFresh,
                nowEpochSec = now + (3L * 86_400L),
                justRefreshed = false,
            ),
        )
    }

    @Test
    fun skipsWhenSignedOutOrMissingRefreshToken() = runTest {
        val http = OkHttpClient()
        val emptyManager = AuthManager(
            storage = InMemoryAuthStorage(),
            discovery = OAuthDiscovery(http, allowInsecureHttp = true),
            tokenClient = TokenClient(http),
        )
        assertEquals(
            KeepaliveOutcome.SKIPPED_NOT_SIGNED_IN,
            TokenKeepaliveRunner(emptyManager).run(),
        )

        val baseUrl = server.url("").toString().trimEnd('/')
        val noRefreshStorage = InMemoryAuthStorage(
            storedState(
                baseUrl = baseUrl,
                refreshToken = null,
                obtainedAtEpochSec = 1_000L,
            ),
        )
        val noRefreshManager = AuthManager(
            storage = noRefreshStorage,
            discovery = OAuthDiscovery(http, allowInsecureHttp = true),
            tokenClient = TokenClient(http),
        )
        assertEquals(
            KeepaliveOutcome.SKIPPED_NOT_SIGNED_IN,
            TokenKeepaliveRunner(noRefreshManager).run(),
        )
        assertEquals(0, server.requestCount)
    }

    @Test
    fun refreshesAndTriggersRescheduleCallbackWithRotatedRefreshExpiry() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val nowSec = 1_700_000_000L
        val rotatedExp = nowSec + (20L * 86_400L)
        val rotatedJwtRefresh = fakeJwt("""{"exp":$rotatedExp}""")

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "access_token": "rotated-access",
                      "refresh_token": "$rotatedJwtRefresh",
                      "expires_in": 3600
                    }
                    """.trimIndent(),
                ),
        )

        val http = OkHttpClient()
        val storage = InMemoryAuthStorage(
            storedState(
                baseUrl = baseUrl,
                refreshToken = "initial-refresh",
                obtainedAtEpochSec = nowSec - (5L * 86_400L),
                refreshExpiresAtEpochSec = nowSec + (5L * 86_400L),
            ),
        )
        val rescheduledTokens = mutableListOf<TokenSet>()
        val manager = AuthManager(
            storage = storage,
            discovery = OAuthDiscovery(http, allowInsecureHttp = true),
            tokenClient = TokenClient(http, clockEpochSeconds = { nowSec }),
            sessionListener = object : AuthSessionListener {
                override fun onTokensRefreshed(tokens: TokenSet) {
                    rescheduledTokens.add(tokens)
                }
            },
            clockEpochSeconds = { nowSec },
        )

        assertEquals(KeepaliveOutcome.REFRESHED, TokenKeepaliveRunner(manager).run())
        assertEquals(1, server.requestCount)
        assertEquals(1, rescheduledTokens.size)
        assertEquals(rotatedExp, rescheduledTokens.single().refreshExpiresAtEpochSec)
        assertEquals(
            10L * 86_400L,
            TokenKeepaliveRunner.computeNextDelaySeconds(
                rescheduledTokens.single(),
                nowEpochSec = nowSec,
                justRefreshed = true,
            ),
        )
    }

    @Test
    fun notifiesAndClearsSessionOnInvalidGrant() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val nowSec = 1_700_000_000L

        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":"invalid_grant","error_description":"Token expired"}"""),
        )

        val http = OkHttpClient()
        val storage = InMemoryAuthStorage(
            storedState(
                baseUrl = baseUrl,
                refreshToken = "expired-refresh",
                obtainedAtEpochSec = nowSec - 86_400L,
            ),
        )
        var expiredCalls = 0
        val manager = AuthManager(
            storage = storage,
            discovery = OAuthDiscovery(http, allowInsecureHttp = true),
            tokenClient = TokenClient(http, clockEpochSeconds = { nowSec }),
            sessionListener = object : AuthSessionListener {
                override fun onSessionExpired() {
                    expiredCalls++
                }
            },
            clockEpochSeconds = { nowSec },
        )

        val outcome = TokenKeepaliveRunner(manager).run()

        assertEquals(KeepaliveOutcome.FAILED_AUTH_EXPIRED, outcome)
        assertEquals(1, expiredCalls)
        assertFalse(manager.isSignedIn())
        assertEquals(baseUrl, manager.currentServerUrl())
    }

    @Test
    fun retriesOnTransientServerAndNetworkErrorsWithoutClearingSession() = runTest {
        val baseUrl = server.url("").toString().trimEnd('/')
        val nowSec = 1_700_000_000L

        server.enqueue(MockResponse().setResponseCode(503).setBody("Service Unavailable"))
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))

        val http = OkHttpClient()
        val storage = InMemoryAuthStorage(
            storedState(
                baseUrl = baseUrl,
                refreshToken = "still-valid-refresh",
                obtainedAtEpochSec = nowSec - 86_400L,
            ),
        )
        var expiredCalls = 0
        val manager = AuthManager(
            storage = storage,
            discovery = OAuthDiscovery(http, allowInsecureHttp = true),
            tokenClient = TokenClient(http, clockEpochSeconds = { nowSec }),
            sessionListener = object : AuthSessionListener {
                override fun onSessionExpired() {
                    expiredCalls++
                }
            },
            clockEpochSeconds = { nowSec },
        )
        val runner = TokenKeepaliveRunner(manager)

        assertEquals(KeepaliveOutcome.RETRY_TRANSIENT, runner.run())
        assertEquals(KeepaliveOutcome.RETRY_TRANSIENT, runner.run())
        assertEquals(0, expiredCalls)
        assertTrue(manager.isSignedIn())
    }

    //#region Helpers
    private fun storedState(
        baseUrl: String,
        refreshToken: String?,
        obtainedAtEpochSec: Long,
        refreshExpiresAtEpochSec: Long? = null,
    ): StoredAuthState = StoredAuthState(
        serverUrl = baseUrl,
        clientId = "print-oidc",
        discovery = OAuthDiscoveryResult(
            serverUrl = baseUrl,
            resource = baseUrl,
            issuer = "$baseUrl/issuer/",
            authorizationEndpoint = "$baseUrl/authorize",
            tokenEndpoint = "$baseUrl/token",
        ),
        tokens = TokenSet(
            accessToken = "current-access",
            refreshToken = refreshToken,
            expiresAtEpochSec = obtainedAtEpochSec + 3600L,
            obtainedAtEpochSec = obtainedAtEpochSec,
            refreshExpiresAtEpochSec = refreshExpiresAtEpochSec,
        ),
    )

    private fun fakeJwt(payloadJson: String): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val header = enc.encodeToString(
            """{"alg":"RS256","typ":"JWT"}""".toByteArray(StandardCharsets.UTF_8),
        )
        val payload = enc.encodeToString(payloadJson.toByteArray(StandardCharsets.UTF_8))
        return "$header.$payload.sig"
    }
    //#endregion
}
