package chat.matron.android.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import chat.matron.android.MatronApplication
import chat.matron.android.models.MatronDebug
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Periodic background journal catch-up + outbox flush — the Android analog of
 * iOS's BGAppRefresh task (`chat.matron.refresh`). Without it, a message
 * queued offline only leaves the phone the next time the user opens the app:
 * the sync engine lives in the UI process and dies with it.
 *
 * The worker restores the persisted session, delegates to
 * `AppDependencies.backgroundCatchUp` (bounded — WorkManager expects workers
 * to finish promptly), and never fails the chain: sync problems are the run
 * loop's business, not WorkManager backoff's.
 */
class OutboxCatchUpWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? MatronApplication ?: return Result.success()
        val deps = app.dependencies
        // Counted as the wake arrives, before anything can end it early (no
        // session to restore, a failed catch-up), and written at once:
        // Settings shows how often the system really wakes the app. A run
        // while the app is on screen is not a background wake.
        if (!isAppInForeground()) deps.syncStats.noteBackgroundWake()
        val session = runCatching { deps.auth.restoreSession() }.getOrNull() ?: return Result.success()
        runCatching { deps.backgroundCatchUp(session, isAppVisible = ::isAppInForeground) }
            .onFailure { MatronDebug.breadcrumb("OutboxCatchUpWorker: catch-up failed: $it") }
        runCatching { deps.drainItemOutbox(session) }
            .onFailure { MatronDebug.breadcrumb("OutboxCatchUpWorker: item outbox drain failed: $it") }
        // Store housekeeping rides the same periodic wake rather than a
        // second worker (apple #212's `JournalMaintenance` runs on an
        // in-process hourly timer, which never ticks for a phone whose
        // process is gone). It runs AFTER catch-up so the replay has the
        // disk to itself, is watermark-gated (an hour since the last pass,
        // so most wakes cost one `meta` read), skips the launch hold (a
        // worker-started process has no first paint to protect), and is
        // bounded: the sweeps commit per 500-row chunk and resume from
        // their watermark, so abandoning the wait loses nothing.
        runCatching {
            withTimeoutOrNull(MAINTENANCE_BUDGET_MS) {
                deps.journalMaintenance(session)?.runIfDue(ignoreLaunchHold = true)
            }
        }.onFailure { MatronDebug.breadcrumb("OutboxCatchUpWorker: maintenance failed: $it") }
        return Result.success()
    }

    /**
     * Whether the app currently has visible UI. If the user opened the app
     * mid-run, `backgroundCatchUp` must leave the engine running — tearing it
     * down would kill the socket under the live UI (its `sync.start()` call
     * was a no-op against the worker-started engine).
     */
    private fun isAppInForeground(): Boolean = isAppProcessInForeground(applicationContext)

    companion object {
        /** Mirrors the iOS BGTaskScheduler identifier for grep-ability. */
        private const val UNIQUE_NAME = "chat.matron.refresh"

        /** How long a worker run waits on a maintenance pass before returning. */
        private const val MAINTENANCE_BUDGET_MS = 60_000L

        /**
         * Enqueues (or keeps) the periodic catch-up. 15 minutes is
         * WorkManager's floor; the OS batches and defers under Doze, which is
         * fine — this is a catch-up, not a delivery SLA.
         */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<OutboxCatchUpWorker>(15, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }

        /**
         * One extra run as soon as there is a network, for a message queued
         * with no connection: the periodic run may be most of fifteen
         * minutes away. One already waiting is replaced by this one (the
         * same thing); one already running is followed by this one, so a
         * message queued as that run winds down still gets its own.
         */
        fun flushWhenOnline(context: Context) {
            val request = OneTimeWorkRequestBuilder<OutboxCatchUpWorker>()
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(FLUSH_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        private const val FLUSH_NAME = "chat.matron.outbox-flush"

        /** Sign-out hygiene: a signed-out app has nothing to catch up. */
        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(FLUSH_NAME)
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_NAME)
        }
    }
}
