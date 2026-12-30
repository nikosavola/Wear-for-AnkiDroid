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
    val decks = applicationContext.serverDecks
    decks.updateCounts()
    // Showing counts that are still old would only ask for them again.
    if (!decks.countsAreOld) WearSurfaceUpdater.refresh(applicationContext)
    // Replaces this work, so it has to come last.
    schedule(applicationContext)
    return Result.success()
  }

  companion object {
    private const val NAME = "server-counts"
    private const val CATCH_UP = "server-counts-now"
    private val RETRY_MILLIS = TimeUnit.MINUTES.toMillis(15)

    /** Counts now if it is overdue. The system can run a delayed work half an hour late. */
    fun catchUp(context: Context) {
      if (!context.serverDecks.countsAreOld) return
      WorkManager.getInstance(context)
        .enqueueUniqueWork(
          CATCH_UP,
          ExistingWorkPolicy.KEEP,
          OneTimeWorkRequestBuilder<ServerCountsWorker>().build(),
        )
    }

    fun schedule(context: Context) {
      val change = context.serverDecks.nextChangeMillis
      if (change == 0L) return
      // It stays in the past when the collection couldn't be read.
      val delay = (change - System.currentTimeMillis()).takeIf { it > 0 } ?: RETRY_MILLIS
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
      WorkManager.getInstance(context).run {
        cancelUniqueWork(NAME)
        cancelUniqueWork(CATCH_UP)
      }
    }
  }
}
