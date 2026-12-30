package fi.nikosavola.wearforankidroid.wear.server

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import fi.nikosavola.wearforankidroid.collection.SyncOutcome
import fi.nikosavola.wearforankidroid.wear.WearSurfaceUpdater
import fi.nikosavola.wearforankidroid.wear.serverDecks
import java.util.concurrent.TimeUnit

/** Syncs with the sync server in the background, once there is a network. */
class ServerSyncWorker(context: Context, params: WorkerParameters) :
  CoroutineWorker(context, params) {
  override suspend fun doWork(): Result {
    val outcome = applicationContext.serverDecks.sync()
    WearSurfaceUpdater.refresh(applicationContext)
    ServerCountsWorker.schedule(applicationContext)
    if (outcome is SyncOutcome.Synced) ServerPicturesWorker.start(applicationContext)
    val triesAgain =
      when ((outcome as? SyncOutcome.Failed)?.reason) {
        SyncOutcome.Reason.NETWORK,
        SyncOutcome.Reason.INTERRUPTED -> true
        // Such as a server that restarts behind a proxy. Anything else needs the user.
        SyncOutcome.Reason.OTHER -> runAttemptCount < TRIES
        SyncOutcome.Reason.SIGNED_OUT,
        null -> false
      }
    return if (triesAgain) Result.retry() else Result.success()
  }

  companion object {
    private const val NOW = "server-sync"
    private const val REGULAR = "server-sync-regular"
    private const val AFTER_GRADE_SECONDS = 60L
    private const val REGULAR_HOURS = 6L
    private const val TRIES = 5

    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** Syncs when the user pauses. Every grade restarts the wait. */
    fun afterGrade(context: Context) = enqueue(context, AFTER_GRADE_SECONDS)

    fun now(context: Context) = enqueue(context, 0)

    fun startRegular(context: Context) {
      WorkManager.getInstance(context)
        .enqueueUniquePeriodicWork(
          REGULAR,
          ExistingPeriodicWorkPolicy.KEEP,
          PeriodicWorkRequestBuilder<ServerSyncWorker>(REGULAR_HOURS, TimeUnit.HOURS)
            .setConstraints(online)
            .build(),
        )
    }

    fun stop(context: Context) {
      ServerCountsWorker.stop(context)
      ServerPicturesWorker.stop(context)
      WorkManager.getInstance(context).run {
        cancelUniqueWork(NOW)
        cancelUniqueWork(REGULAR)
      }
    }

    private fun enqueue(context: Context, delaySeconds: Long) {
      WorkManager.getInstance(context)
        .enqueueUniqueWork(
          NOW,
          ExistingWorkPolicy.REPLACE,
          OneTimeWorkRequestBuilder<ServerSyncWorker>()
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setConstraints(online)
            .build(),
        )
    }
  }
}
