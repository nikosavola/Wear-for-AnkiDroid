package fi.nikosavola.wearforankidroid.wear.server

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import fi.nikosavola.wearforankidroid.wear.WatchSettings
import fi.nikosavola.wearforankidroid.wear.serverDecks
import fi.nikosavola.wearforankidroid.wear.serverPictures
import fi.nikosavola.wearforankidroid.wear.serverSounds

/**
 * Gets the pictures of the next days' cards after a sync, so that they are there offline. Their
 * sounds come too while cards are read aloud.
 */
class ServerMediaWorker(context: Context, params: WorkerParameters) :
  CoroutineWorker(context, params) {
  override suspend fun doWork(): Result {
    val withSounds = WatchSettings(applicationContext).ttsEnabled
    val media = applicationContext.serverDecks.upcomingMedia(DAYS_AHEAD, withSounds)
    val gotPictures = applicationContext.serverPictures.fetchUpcoming(media.pictures)
    val gotSounds = !withSounds || applicationContext.serverSounds.fetchUpcoming(media.sounds)
    return when {
      gotPictures && gotSounds -> Result.success()
      runAttemptCount < TRIES -> Result.retry()
      else -> Result.failure()
    }
  }

  companion object {
    private const val NAME = "server-media"
    private const val TRIES = 3
    private const val DAYS_AHEAD = 3

    fun start(context: Context) {
      val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
      WorkManager.getInstance(context)
        .enqueueUniqueWork(
          NAME,
          // What the replaced one got is kept.
          ExistingWorkPolicy.REPLACE,
          OneTimeWorkRequestBuilder<ServerMediaWorker>().setConstraints(online).build(),
        )
    }

    fun stop(context: Context) {
      WorkManager.getInstance(context).cancelUniqueWork(NAME)
    }
  }
}
