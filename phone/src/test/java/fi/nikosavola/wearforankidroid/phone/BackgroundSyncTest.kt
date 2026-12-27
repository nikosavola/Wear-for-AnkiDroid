package fi.nikosavola.wearforankidroid.phone

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import fi.nikosavola.wearforankidroid.uitest.FakeWearable
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** The syncs that run without the app on screen: the recurring one and the one the user starts. */
@RunWith(RobolectricTestRunner::class)
class BackgroundSyncTest {
  @get:Rule val link = FakeWearable()

  private val context = ApplicationProvider.getApplicationContext<Context>()

  @Before fun setUp() = WorkManagerTestInitHelper.initializeTestWorkManager(context)

  @After fun tearDown() = forgetSync()

  private fun ankiDroid() =
    Robolectric.setupContentProvider(FakeAnkiDroid::class.java, "com.ichi2.anki.flashcards").apply {
      decks = listOf(FakeDeck(1, "Japani", "{}"))
      cards = listOf(FakeCard(11, deckId = 1))
      queue = listOf(FakeQueued(11))
    }

  private fun scheduled(): WorkInfo? =
    WorkManager.getInstance(context)
      .getWorkInfosForUniqueWork(AutoSync.WORK_NAME)
      .get()
      .singleOrNull { it.state != WorkInfo.State.CANCELLED }

  private fun hours(work: WorkInfo?) =
    TimeUnit.MILLISECONDS.toHours(requireNotNull(work?.periodicityInfo).repeatIntervalMillis)

  @Test
  fun `decks sync by themselves unless turned off`() {
    AutoSync.applyFromSettings(context)
    assertEquals(AutoSync.DEFAULT_INTERVAL_HOURS.toLong(), hours(scheduled()))

    AutoSync.apply(context, enabled = false, intervalHours = 6)
    assertEquals(null, scheduled())

    AutoSync.applyFromSettings(context)
    assertEquals("stays off at the next launch", null, scheduled())
  }

  @Test
  fun `a new interval replaces the old one, and opening the app keeps the schedule`() {
    AutoSync.apply(context, enabled = true, intervalHours = 2)
    val first = scheduled()
    assertEquals(2, hours(first))
    assertTrue(requireNotNull(first).constraints.requiresBatteryNotLow())

    AutoSync.applyFromSettings(context)
    assertEquals(first.id, scheduled()?.id)

    AutoSync.apply(context, enabled = true, intervalHours = 100)
    assertEquals(AutoSync.MAX_INTERVAL_HOURS.toLong(), hours(scheduled()))
  }

  @Test
  fun `the recurring sync tries again later when the link is down`() = runBlocking {
    ankiDroid()
    val worker = TestListenableWorkerBuilder<AutoSyncWorker>(context).build()

    link.acceptsItems = false
    assertEquals(Result.retry(), worker.doWork())

    link.acceptsItems = true
    assertEquals(Result.success(), worker.doWork())
    assertTrue("/due_batch/1" in link.paths)
  }

  @Test
  fun `a sync the user starts ends with a result they can dismiss`() {
    ankiDroid()

    val result = runService()

    assertEquals("Done: 1 deck, 1 card.", result.extras.getString(Notification.EXTRA_TEXT))
    assertFalse(result.flags and Notification.FLAG_ONGOING_EVENT != 0)
    assertEquals(SyncState.Done("Done: 1 deck, 1 card."), SyncService.state.value)
  }

  @Test
  fun `a sync without a watch in reach says that the cards wait for it`() {
    ankiDroid()
    link.nodes = emptyList()

    val text = runService().extras.getString(Notification.EXTRA_TEXT)

    assertEquals("Ready for the watch: 1 deck, 1 card. It gets them once it's in reach.", text)
  }

  @Test
  fun `a sync that fails says so`() {
    ankiDroid()
    link.acceptsItems = false

    val result = runService()

    val said = result.extras.getString(Notification.EXTRA_TEXT).orEmpty()
    assertTrue(said, said.startsWith("Sync failed."))
    assertEquals(SyncState.Failed(said), SyncService.state.value)
  }

  @Test
  fun `without AnkiDroid the sync fails and says what to do`() {
    val text = runService().extras.getString(Notification.EXTRA_TEXT).orEmpty()

    assertEquals(SyncState.Failed(text), SyncService.state.value)
    assertTrue(text, "Open it once" in text)
  }

  /** Runs the service to its end and returns the notification it leaves. */
  private fun runService(): Notification {
    val service =
      Robolectric.buildService(SyncService::class.java).create().startCommand(0, 1).get()
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (!shadowOf(service).isStoppedBySelf && System.nanoTime() < deadline) {
      shadowOf(android.os.Looper.getMainLooper()).idle()
      Thread.sleep(10)
    }
    assertTrue("the service stops", shadowOf(service).isStoppedBySelf)
    val manager = context.getSystemService(NotificationManager::class.java)
    return shadowOf(manager).allNotifications.single()
  }
}

internal fun forgetSync() {
  (SyncService.state.value as? SyncState.Ended)?.let(SyncService::dismissResult)
}
