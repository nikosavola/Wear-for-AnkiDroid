package fi.nikosavola.wearforankidroid.wear.server

import android.content.Context
import android.os.SystemClock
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
import fi.nikosavola.wearforankidroid.wear.sounds
import java.util.concurrent.TimeUnit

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
    if (!withSounds) applicationContext.sounds.clear()
    val gotSounds = !withSounds || applicationContext.serverSounds.fetchUpcoming(media.sounds)
    val gotAll = gotPictures && gotSounds
    if (!gotAll && runAttemptCount < TRIES) return Result.retry()
    lastPassMillis = SystemClock.elapsedRealtime()
    return if (gotAll) Result.success() else Result.failure()
  }

  companion object {
    private const val NAME = "server-media"
    private const val TRIES = 3
    private const val DAYS_AHEAD = 3
    private val SPACING_MILLIS = TimeUnit.HOURS.toMillis(1)

    // Gone with the process, which only means one more pass.
    @Volatile private var lastPassMillis: Long? = null

    /**
     * After a sync, of which there is one for every pause in a review. A pass reads hundreds of
     * cards, and a review gets what its next cards lack in any case.
     */
    fun startIfDue(context: Context) {
      val last = lastPassMillis
      if (last == null || SystemClock.elapsedRealtime() - last > SPACING_MILLIS) {
        // One that waits to try again keeps its count of tries.
        enqueue(context, ExistingWorkPolicy.KEEP)
      }
    }

    /** What a pass that is replaced got is kept. */
    fun start(context: Context) = enqueue(context, ExistingWorkPolicy.REPLACE)

    private fun enqueue(context: Context, policy: ExistingWorkPolicy) {
      val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
      WorkManager.getInstance(context)
        .enqueueUniqueWork(
          NAME,
          policy,
          OneTimeWorkRequestBuilder<ServerMediaWorker>().setConstraints(online).build(),
        )
    }

    fun stop(context: Context) {
      lastPassMillis = null
      WorkManager.getInstance(context).cancelUniqueWork(NAME)
    }
  }
}
