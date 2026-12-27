package family.full.ippoidc

import android.app.Application
import android.content.Context
import family.full.ippoidc.auth.AuthManager
import family.full.ippoidc.auth.AuthNotifier
import family.full.ippoidc.auth.AuthSessionListener
import family.full.ippoidc.auth.KeystoreAuthStorage
import family.full.ippoidc.auth.OAuthDiscovery
import family.full.ippoidc.auth.TokenClient
import family.full.ippoidc.auth.TokenKeepaliveScheduler
import family.full.ippoidc.auth.TokenSet
import family.full.ippoidc.ipp.IppClient
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/** Application entrypoint holding the shared HTTP, auth, and IPP singletons. */
class IppOidcApplication : Application() {
    val container: AppContainer by lazy { AppContainer(applicationContext) }

    override fun onCreate() {
        super.onCreate()
        container.initialize()
    }
}

class AppContainer(private val context: Context) {
    // Standard Android/OkHttp TLS verification using the system CA truststore.
    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    val authNotifier: AuthNotifier = AuthNotifier(context)
    val authStorage: KeystoreAuthStorage = KeystoreAuthStorage(context)
    val oauthDiscovery: OAuthDiscovery = OAuthDiscovery(httpClient)
    val tokenClient: TokenClient = TokenClient(httpClient)

    private val sessionListener = object : AuthSessionListener {
        override fun onSignedIn(tokens: TokenSet) {
            authNotifier.cancelExpiredNotification()
            TokenKeepaliveScheduler.schedule(
                context = context,
                tokens = tokens,
                replaceExisting = true,
                justRefreshed = true,
            )
        }

        override fun onTokensRefreshed(tokens: TokenSet) {
            TokenKeepaliveScheduler.schedule(
                context = context,
                tokens = tokens,
                replaceExisting = true,
                justRefreshed = true,
            )
        }

        override fun onSessionExpired() {
            TokenKeepaliveScheduler.cancel(context)
            authNotifier.notifySessionExpired()
        }

        override fun onSignedOut() {
            authNotifier.cancelExpiredNotification()
            TokenKeepaliveScheduler.cancel(context)
        }
    }

    val authManager: AuthManager = AuthManager(
        storage = authStorage,
        discovery = oauthDiscovery,
        tokenClient = tokenClient,
        sessionListener = sessionListener,
    )
    val ippClient: IppClient = IppClient(
        httpClient = httpClient,
        tokenProvider = authManager,
    )

    fun initialize() {
        authNotifier.ensureChannel()
        val tokens = authManager.currentTokens()
        if (tokens != null && !tokens.refreshToken.isNullOrBlank()) {
            TokenKeepaliveScheduler.schedule(
                context = context,
                tokens = tokens,
                replaceExisting = false,
                justRefreshed = false,
            )
        }
    }
}

fun Context.appContainer(): AppContainer =
    (applicationContext as IppOidcApplication).container
