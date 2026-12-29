package fi.nikosavola.wearforankidroid.wear.server

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import fi.nikosavola.wearforankidroid.wear.WearSurfaceUpdater
import fi.nikosavola.wearforankidroid.wear.serverDecks
import java.util.concurrent.TimeUnit

/** Counts the due cards again when some have come due without a review or a sync. */
class ServerCountsWorker(context: Context, params: WorkerParameters) :
  CoroutineWorker(context, params) {
  override suspend fun doWork(): Result {
    applicationContext.serverDecks.updateCounts()
    WearSurfaceUpdater.refresh(applicationContext)
    // Replaces this work, so it has to come last.
    schedule(applicationContext)
    return Result.success()
  }

  companion object {
    private const val NAME = "server-counts"

    fun schedule(context: Context) {
      val change = context.serverDecks.nextChangeMillis
      if (change == 0L) return
      val delay = (change - System.currentTimeMillis()).coerceAtLeast(0)
      WorkManager.getInstance(context)
        .enqueueUniqueWork(
          NAME,
          ExistingWorkPolicy.REPLACE,
          OneTimeWorkRequestBuilder<ServerCountsWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .build(),
        )
    }

    fun stop(context: Context) {
      WorkManager.getInstance(context).cancelUniqueWork(NAME)
    }
  }
}
