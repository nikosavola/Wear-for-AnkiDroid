package fi.nikosavola.wearforankidroid.wear.server

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import fi.nikosavola.wearforankidroid.wear.serverDecks
import fi.nikosavola.wearforankidroid.wear.serverPictures

/** Gets the pictures of the next days' cards after a sync, so that they are there offline. */
class ServerPicturesWorker(context: Context, params: WorkerParameters) :
  CoroutineWorker(context, params) {
  override suspend fun doWork(): Result {
    val names = applicationContext.serverDecks.upcomingPictures(DAYS_AHEAD)
    return when {
      applicationContext.serverPictures.fetchUpcoming(names) -> Result.success()
      runAttemptCount < TRIES -> Result.retry()
      else -> Result.failure()
    }
  }

  companion object {
    private const val NAME = "server-pictures"
    private const val TRIES = 3
    private const val DAYS_AHEAD = 3

    fun start(context: Context) {
      val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
      WorkManager.getInstance(context)
        .enqueueUniqueWork(
          NAME,
          // What the replaced one got is kept.
          ExistingWorkPolicy.REPLACE,
          OneTimeWorkRequestBuilder<ServerPicturesWorker>().setConstraints(online).build(),
        )
    }

    fun stop(context: Context) {
      WorkManager.getInstance(context).cancelUniqueWork(NAME)
    }
  }
}
