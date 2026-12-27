package family.full.passprint.auth

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import family.full.passprint.appContainer
import family.full.passprint.ipp.IppAuthException
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Computes dynamic keepalive delays from refresh token expiry and executes keepalive refreshes.
 * Kept separate from CoroutineWorker so all scheduling and refresh paths are JVM unit-testable.
 */
class TokenKeepaliveRunner(
    private val authManager: AuthManager,
) {
    suspend fun run(): KeepaliveOutcome {
        val tokens = authManager.currentTokens()
        if (tokens == null || tokens.refreshToken.isNullOrBlank()) {
            return KeepaliveOutcome.SKIPPED_NOT_SIGNED_IN
        }

        return try {
            authManager.getValidAccessToken(forceRefresh = true)
            KeepaliveOutcome.REFRESHED
        } catch (_: IppAuthException) {
            KeepaliveOutcome.FAILED_AUTH_EXPIRED
        } catch (tokenErr: OAuthTokenException) {
            if (tokenErr.isInvalidGrant) {
                KeepaliveOutcome.FAILED_AUTH_EXPIRED
            } else {
                KeepaliveOutcome.RETRY_TRANSIENT
            }
        } catch (_: IOException) {
            KeepaliveOutcome.RETRY_TRANSIENT
        }
    }

    companion object {
        const val IMMEDIATE_THRESHOLD_SECONDS: Long = 5L * 60L
        const val MIN_DELAY_SECONDS: Long = 60L * 60L
        const val MAX_DELAY_SECONDS: Long = 14L * 86_400L
        const val FALLBACK_DELAY_SECONDS: Long = 7L * 86_400L

        /**
         * Returns the delay in seconds before the next keepalive run, or null if no refresh token.
         * Targets 50% of remaining refresh lifetime clamped to [1 hour, 14 days], with immediate
         * execution when <= 5 minutes remain (unless a refresh just completed) and a 7-day fallback
         * for opaque refresh tokens without an expiry hint.
         */
        fun computeNextDelaySeconds(
            tokens: TokenSet,
            nowEpochSec: Long,
            justRefreshed: Boolean = false,
        ): Long? {
            if (tokens.refreshToken.isNullOrBlank()) return null

            val refreshExp = tokens.refreshExpiresAtEpochSec
            if (refreshExp != null) {
                val remaining = refreshExp - nowEpochSec
                if (remaining <= IMMEDIATE_THRESHOLD_SECONDS) {
                    return if (justRefreshed) MIN_DELAY_SECONDS else 0L
                }
                return (remaining / 2L).coerceIn(MIN_DELAY_SECONDS, MAX_DELAY_SECONDS)
            }

            if (!justRefreshed && tokens.obtainedAtEpochSec > 0L) {
                val elapsed = (nowEpochSec - tokens.obtainedAtEpochSec).coerceAtLeast(0L)
                return (FALLBACK_DELAY_SECONDS - elapsed).coerceAtLeast(0L)
            }
            return FALLBACK_DELAY_SECONDS
        }
    }
}

enum class KeepaliveOutcome {
    SKIPPED_NOT_SIGNED_IN,
    REFRESHED,
    RETRY_TRANSIENT,
    FAILED_AUTH_EXPIRED,
}

/** Schedules and cancels the unique OneTimeWorkRequest token keepalive work. */
object TokenKeepaliveScheduler {
    const val WORK_NAME: String = "passprint_token_keepalive"

    fun schedule(
        context: Context,
        tokens: TokenSet,
        replaceExisting: Boolean,
        justRefreshed: Boolean = false,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    ) {
        val delaySec = TokenKeepaliveRunner.computeNextDelaySeconds(
            tokens = tokens,
            nowEpochSec = nowEpochSec,
            justRefreshed = justRefreshed,
        )
        if (delaySec == null) {
            cancel(context)
            return
        }

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = OneTimeWorkRequestBuilder<TokenKeepaliveWorker>()
            .setInitialDelay(delaySec, TimeUnit.SECONDS)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1L, TimeUnit.HOURS)
            .build()

        val policy = if (replaceExisting) {
            ExistingWorkPolicy.REPLACE
        } else {
            ExistingWorkPolicy.KEEP
        }
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, policy, request)
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }
}

/** One-shot WorkManager worker that refreshes OIDC tokens and relies on AuthManager to reschedule. */
class TokenKeepaliveWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val container = applicationContext.appContainer()
        val outcome = TokenKeepaliveRunner(container.authManager).run()
        Log.i(TAG, "Token keepalive outcome: $outcome")
        return when (outcome) {
            KeepaliveOutcome.REFRESHED -> Result.success()

            KeepaliveOutcome.SKIPPED_NOT_SIGNED_IN -> {
                TokenKeepaliveScheduler.cancel(applicationContext)
                Result.success()
            }

            KeepaliveOutcome.RETRY_TRANSIENT -> Result.retry()

            KeepaliveOutcome.FAILED_AUTH_EXPIRED -> {
                TokenKeepaliveScheduler.cancel(applicationContext)
                Result.failure()
            }
        }
    }

    companion object {
        private const val TAG = "TokenKeepaliveWorker"
    }
}
