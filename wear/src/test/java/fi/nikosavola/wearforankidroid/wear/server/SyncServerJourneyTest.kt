package fi.nikosavola.wearforankidroid.wear.server

import android.Manifest
import android.content.Context
import android.graphics.Color
import android.os.Looper
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.sun.net.httpserver.HttpServer
import fi.nikosavola.wearforankidroid.collection.SyncOutcome
import fi.nikosavola.wearforankidroid.synctest.SyncServerRule
import fi.nikosavola.wearforankidroid.uitest.FakeWearable
import fi.nikosavola.wearforankidroid.uitest.Journey
import fi.nikosavola.wearforankidroid.wear.MainActivity
import fi.nikosavola.wearforankidroid.wear.PATH_ANSWERS
import fi.nikosavola.wearforankidroid.wear.R
import fi.nikosavola.wearforankidroid.wear.SideImage
import fi.nikosavola.wearforankidroid.wear.WatchScreen
import fi.nikosavola.wearforankidroid.wear.WatchSettings
import fi.nikosavola.wearforankidroid.wear.WearPaths
import fi.nikosavola.wearforankidroid.wear.appfunctions.WatchAppFunctionService
import fi.nikosavola.wearforankidroid.wear.deckSummariesNow
import fi.nikosavola.wearforankidroid.wear.dueSnapshotNow
import fi.nikosavola.wearforankidroid.wear.pictures
import fi.nikosavola.wearforankidroid.wear.pinchActions
import fi.nikosavola.wearforankidroid.wear.reviewedTodayNow
import fi.nikosavola.wearforankidroid.wear.serverDecks
import fi.nikosavola.wearforankidroid.wear.serverPictures
import fi.nikosavola.wearforankidroid.wear.sounds
import fi.nikosavola.wearforankidroid.wear.uploadBufferedAnswers
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.LocalTime
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.ShadowToast
import org.robolectric.shadows.util.DataSource
import uniffi.wearos_core.ReviewSession
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.getBufferedAnswers
import uniffi.wearos_core.poolStoreBatch
import uniffi.wearos_core.removeBufferedAnswers

/**
 * The watch app without a phone, by touch, against Anki's own sync server. The checks read what
 * another client gets from that server.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w227dp-h227dp-small-notlong-round-watch-xhdpi")
internal class SyncServerJourneyTest {
  @get:Rule(order = 0) val folder = TemporaryFolder()

  @get:Rule(order = 0) val link = FakeWearable()

  @get:Rule(order = 1) val server = SyncServerRule { folder.root }

  @get:Rule(order = 2)
  val workManager: ExternalResource =
    object : ExternalResource() {
      override fun before() =
        WorkManagerTestInitHelper.initializeTestWorkManager(
          ApplicationProvider.getApplicationContext<Context>(),
        )
    }

  @get:Rule(order = 3) val rule = createAndroidComposeRule<MainActivity>()

  private val journey by lazy { Journey(rule, File("build/journeys/sync-server")) }

  private val activity
    get() = rule.activity

  // Outlives the activity, and may be used from any thread.
  private val app: Context = ApplicationProvider.getApplicationContext()

  private val decks
    get() = app.serverDecks

  @Before
  fun allowNotifications() {
    shadowOf(activity).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
  }

  // Closes the collection, which outlives the activity.
  @After
  fun signOut() {
    runBlocking { decks.signOut() }
    WatchSettings(app).ttsEnabled = false
  }

  private fun type(field: Int, text: String) {
    rule.onAllNodes(hasSetTextAction())[field].performScrollTo().performTextReplacement(text)
  }

  private fun signInAs(password: String) {
    type(0, server.url.value)
    type(1, "user")
    type(2, password)
    journey.tap(Regex("^Sign in$"))
  }

  private fun signIn(seed: String = "seed") {
    server.client(seed)
    rule.runOnUiThread { activity.pushScreen(WatchScreen.SyncServer) }
    signInAs("pass")
    journey.await(Regex("Synced"))
    journey.back()
    journey.await(Regex("Science"))
  }

  private fun openLanguages() {
    journey.tap(Regex("Languages"))
    journey.tap(Regex("Japanese"))
    awaitQuestion()
  }

  private fun awaitQuestion() =
    rule.waitUntil(WAIT_MILLIS) {
      activity.backStack.lastOrNull() == WatchScreen.Review &&
        activity.reviewSession?.isRevealed() == false
    }

  private fun backToDecks() {
    repeat(activity.backStack.size - 1) { journey.back() }
  }

  private fun currentCard(): Long? = activity.reviewSession?.getCurrentCard()?.id

  private fun grade(label: String) {
    val before = activity.cardCompletedTrigger
    journey.tapCenter()
    journey.tap(Regex("\\b$label\\b"))
    rule.waitUntil(WAIT_MILLIS) { activity.cardCompletedTrigger > before }
  }

  private fun syncInBackground(attemptsBefore: Int = 0): Result = runBlocking {
    TestListenableWorkerBuilder<ServerSyncWorker>(activity, runAttemptCount = attemptsBefore)
      .build()
      .doWork()
  }

  private fun dueIn(deck: String): Int? =
    activity.deckSummariesNow().firstOrNull { it.name == deck }?.dueNow

  /** The buttons pressed, oldest first, as another client sees them. */
  private fun gradesOnServer(): List<Int> =
    server.dump().getJSONArray("reviews").let { rows ->
      List(rows.length()) { rows.getJSONArray(it).getInt(EASE) }
    }

  private fun JSONArray.ids(): List<Long> = List(length()) { getJSONArray(it).getLong(0) }

  @Test
  fun `sign in, review, undo and sync`() {
    server.client("seed")
    journey.tap(Regex("Sync server"))
    signInAs("wrong")
    journey.await(Regex("Wrong"))
    rule.runOnUiThread { activity.phoneFailure = null }
    assertFalse(decks.isActive)

    signInAs("pass")
    journey.await(Regex("Synced"))
    journey.back()
    openLanguages()
    grade("Easy")
    val second = currentCard()
    grade("Again")
    journey.tap(Regex("^Undo"))
    rule.waitUntil(WAIT_MILLIS) { currentCard() == second }
    grade("Good")

    assertEquals(2, activity.reviewedTodayNow())
    assertEquals(emptyList<Int>(), gradesOnServer())
    assertEquals(Result.success(), syncInBackground())
    assertEquals(listOf(4, 3), gradesOnServer())
    journey.finish("sign in and review")
  }

  @Test
  fun `cards added elsewhere arrive during a review, which goes on`() {
    signIn()
    openLanguages()
    journey.tapCenter()
    val card = currentCard()
    server.client("add")

    assertEquals(Result.success(), syncInBackground())
    assertEquals(ServerSyncState.Idle, decks.state.value)

    rule.waitUntil(WAIT_MILLIS) { dueIn("Languages::Japanese") == SEEDED + 1 }
    rule.waitForIdle()
    assertEquals(card, currentCard())
    assertTrue(activity.reviewSession?.isRevealed() == true)
    assertEquals(SEEDED + 2, server.dump().getJSONArray("cards").ids().distinct().size)
  }

  @Test
  fun `a review can't be undone once it is synced`() {
    signIn()
    openLanguages()
    grade("Easy")
    val undo = hasContentDescription("Undo")
    rule.waitUntil(WAIT_MILLIS) { rule.onAllNodes(undo).fetchSemanticsNodes().isNotEmpty() }

    syncInBackground()

    rule.waitUntil(WAIT_MILLIS) { rule.onAllNodes(undo).fetchSemanticsNodes().isEmpty() }
    assertEquals(listOf(4), gradesOnServer())
  }

  @Test
  fun `a finished deck tells when its next card comes due`() {
    // Before that Anki's day ends, at 4 am.
    assumeTrue(LocalTime.now().hour !in 2..3)
    signIn()
    server.client("hours")
    assertEquals(Result.success(), syncInBackground())
    journey.tap(Regex("Science"))
    awaitQuestion()

    grade("Again")

    journey.await(Regex("1 more at"))
    assertEquals(1, activity.dueSnapshotNow().learningLater)
  }

  @Test
  fun `the answer of an image occlusion card is covered until it is shown`() {
    signIn("occlusion")
    runBlocking { activity.serverPictures.fetchUpcoming(setOf("heart.png")) }

    fun share(color: Int): Float {
      val screen = rule.onRoot().captureToImage().asAndroidBitmap()
      val pixels = IntArray(screen.width * screen.height)
      screen.getPixels(pixels, 0, screen.width, 0, 0, screen.width, screen.height)
      return pixels.count { it == color }.toFloat() / pixels.size
    }

    journey.tap(Regex("Anatomy"))
    awaitQuestion()
    // Of this card's answer, and of the other one's.
    rule.waitUntil(WAIT_MILLIS) { share(ASKED_COLOR) > 0.05f && share(OTHER_COLOR) > 0.05f }
    journey.tapCenter()

    // Only an edge is left of the one, while the other stays covered.
    rule.waitUntil(WAIT_MILLIS) { share(ASKED_COLOR) in 0.0005f..0.01f }
    assertTrue(share(MAP_COLOR) > 0.1f && share(OTHER_COLOR) > 0.05f)
    journey.await(Regex("Chambers"))
    journey.finish("image occlusion")
  }

  @Test
  fun `pictures are there when the server is away`() {
    signIn("media")
    val names = runBlocking { decks.upcomingMedia(3, withSounds = false) }.pictures
    assertEquals(6, names.size)
    runBlocking { assertTrue(activity.serverPictures.fetchUpcoming(names)) }
    server.stop()
    runBlocking { assertFalse(activity.serverPictures.fetch(setOf("another.png"))) }

    journey.tap(Regex("Geography"))
    awaitQuestion()

    val shown = names.filter { activity.pictures.load(it) is SideImage.Ready }
    assertEquals(names - "gone.png", shown.toSet())
    assertFalse("asked for again", activity.pictures.lacks("gone.png"))
    rule.waitUntil(WAIT_MILLIS) {
      val screen = rule.onRoot().captureToImage().asAndroidBitmap()
      val middle = screen.height / 2
      (0 until screen.width).count { screen.getPixel(it, middle) == MAP_COLOR } > screen.width / 3
    }
    journey.finish("pictures offline")
  }

  @Test
  fun `recordings are played on their side of the card, offline too`() {
    val players = mutableListOf<ShadowMediaPlayer>()
    ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(60_000, 0) }
    ShadowMediaPlayer.setCreateListener { _, player -> players += player }

    fun awaitPlaying(name: String) {
      val file = requireNotNull(activity.sounds.find(name))
      val source = DataSource.toDataSource(file.path)
      rule.waitUntil(WAIT_MILLIS) {
        // The player gets ready on the main thread.
        shadowOf(Looper.getMainLooper()).idle()
        players.lastOrNull()?.let { it.dataSource == source && it.isReallyPlaying } == true
      }
    }
    signIn("media")
    journey.tap(Regex("Listening"))
    awaitQuestion()
    journey.await(Regex("\\[sound]"))
    assertEquals("quiet until it is turned on", emptyList<ShadowMediaPlayer>(), players)

    journey.tap(Regex("Read aloud"))
    rule.waitUntil(WAIT_MILLIS) { activity.sounds.find("cat & dog.wav") != null }
    awaitPlaying("cat & dog.wav")
    rule.waitUntil(WAIT_MILLIS) { activity.sounds.find("100%25.wav") != null }
    server.stop()
    val question = players.last()
    journey.tapCenter()
    awaitPlaying("100%25.wav")
    assertFalse("the question still plays", question.isReallyPlaying)

    journey.back()
    rule.waitUntil(WAIT_MILLIS) { !players.last().isReallyPlaying }
  }

  @Test
  fun `only the first card waits for a server that never answers`() {
    signIn("media")
    activity.settings.ttsEnabled = true
    server.stop()
    ServerSocket(server.port).use {
      fun read(name: String) = measureTime {
        runBlocking { activity.readSide("text", setOf(name)) }
      }

      assertTrue(read("1.wav") > 2.seconds)
      assertTrue(read("2.wav") < 1.seconds)
    }
  }

  @Test
  fun `a pass over the cards isn't repeated after every sync`() {
    signIn("media")

    fun passes() =
      WorkManager.getInstance(activity).getWorkInfosForUniqueWork("server-media").get().map {
        it.id
      }

    ServerMediaWorker.stop(activity)
    syncInBackground()
    val first = passes()
    runBlocking { TestListenableWorkerBuilder<ServerMediaWorker>(activity).build().doWork() }
    syncInBackground()
    assertEquals(first, passes())

    ServerMediaWorker.stop(activity)
    syncInBackground()
    assertNotEquals(first, passes())
  }

  @Test
  fun `a server that lacks the media isn't asked after every sync`() {
    signIn("media")

    fun passes() =
      WorkManager.getInstance(app).getWorkInfosForUniqueWork("server-media").get().map { it.id }

    fun fetchMedia(attemptsBefore: Int) = runBlocking {
      TestListenableWorkerBuilder<ServerMediaWorker>(app, runAttemptCount = attemptsBefore)
        .build()
        .doWork()
    }

    ServerMediaWorker.stop(app)
    syncInBackground()
    val waiting = passes()
    syncInBackground()
    assertEquals("the tries were counted from the start", waiting, passes())

    server.stop()
    assertEquals(Result.retry(), fetchMedia(attemptsBefore = 0))
    assertEquals(Result.failure(), fetchMedia(attemptsBefore = 3))
    server.start()
    WorkManager.getInstance(app).cancelUniqueWork("server-media").result.get()
    syncInBackground()
    assertEquals(waiting, passes())
  }

  @Test
  fun `the sounds of the next days are only fetched while cards are read aloud`() {
    signIn("media")

    fun fetchMedia() = runBlocking {
      TestListenableWorkerBuilder<ServerMediaWorker>(activity).build().doWork()
    }

    assertEquals(Result.success(), fetchMedia())
    assertNotNull(activity.pictures.find("map.png"))
    assertNull(activity.sounds.find("100%25.wav"))

    activity.settings.ttsEnabled = true
    assertEquals(Result.success(), fetchMedia())
    assertNotNull(activity.sounds.find("100%25.wav"))
  }

  @Test
  fun `the sync button on the deck list says that it syncs`() {
    signIn()
    val syncs = decks.syncs.value

    journey.tap(Regex("^Sync$"))

    assertEquals(activity.getString(R.string.syncing), ShadowToast.getTextOfLatestToast())
    rule.waitUntil(WAIT_MILLIS) { decks.syncs.value > syncs }
  }

  @Test
  fun `reviews wait while the server is away`() {
    signIn()
    openLanguages()
    server.stop()
    grade("Good")

    assertEquals(Result.retry(), syncInBackground())
    grade("Easy")

    server.start()
    assertEquals(Result.success(), syncInBackground())
    assertEquals(listOf(3, 4), gradesOnServer())
  }

  // What a proxy says while the server behind it restarts.
  @Test
  fun `a server that answers with an error is asked again`() {
    signIn()
    server.stop()
    val proxy = HttpServer.create(InetSocketAddress("127.0.0.1", server.port), 0)
    proxy.createContext("/") { exchange ->
      exchange.sendResponseHeaders(HttpURLConnection.HTTP_BAD_GATEWAY, -1)
      exchange.close()
    }
    proxy.start()
    try {
      assertEquals(Result.retry(), syncInBackground())
      assertEquals(Result.success(), syncInBackground(attemptsBefore = 5))
    } finally {
      proxy.stop(0)
    }
  }

  @Test
  fun `the server's copy is only taken when the user asks for it`() {
    signIn()
    openLanguages()
    grade("Easy")
    server.client("reset")
    syncInBackground()
    assertEquals(SEEDED - 1, dueIn("Languages::Japanese"))

    // Also after the process has ended in between.
    assertTrue(ServerDecks(activity).needsUser())
    assertTrue(ServerDecks(activity).state.value is ServerSyncState.Problem)
    backToDecks()
    journey.tap(Regex("Reviews aren't syncing"))
    journey.await(Regex("Can't merge"))
    journey.tap(Regex("Use server's copy"))
    journey.await(Regex("Unsynced reviews are lost"))
    assertEquals(emptyList<Any>(), rule.pinchActions())
    journey.tap(Regex("Use server's copy"))

    rule.waitUntil(WAIT_MILLIS) { dueIn("Languages::Japanese") == SEEDED }
    journey.await(Regex("Synced"))
    assertEquals(emptyList<Int>(), gradesOnServer())
    rule.waitUntil(WAIT_MILLIS) { !activity.vm.serverNeedsUser }
  }

  @Test
  fun `reviews survive a password that was changed on the server`() {
    signIn()
    openLanguages()
    grade("Easy")
    server.stop()
    server.password = "changed"
    server.start()
    assertEquals(Result.success(), syncInBackground())
    backToDecks()
    journey.tap(Regex("Reviews aren't syncing"))
    journey.tap(Regex("Sign in again"))

    // A sync in the background that gets no further leaves the form alone.
    server.stop()
    type(0, "half a pass")
    assertEquals(Result.retry(), syncInBackground())
    rule.waitForIdle()
    rule.onAllNodes(hasSetTextAction()).assertCountEquals(1)
    server.start()

    type(0, "pass")
    journey.tap(Regex("^Sign in$"))
    journey.await(Regex("Wrong"))
    rule.runOnUiThread { activity.serverFailure = null }
    type(0, "changed")
    journey.tap(Regex("^Sign in$"))

    journey.await(Regex("Synced"))
    rule.waitUntil(WAIT_MILLIS) { gradesOnServer() == listOf(4) }
    assertFalse(decks.needsUser())
    journey.finish("sign in again")
  }

  @Test
  fun `the server's refusal is over once the password is right`() {
    signIn()
    server.stop()
    server.password = "changed"
    server.start()
    syncInBackground()
    assertTrue(decks.needsUser())

    runBlocking { decks.signIn(server.url, "user", "changed") }

    assertFalse(decks.needsUser())
    assertEquals(ServerSyncState.Idle, decks.state.value)
  }

  /** As if the day had changed since the counts were written. */
  private fun forgetWhatIsDue() {
    val file = File(activity.noBackupFilesDir, "deck_counts.json")
    val counts = JSONObject(file.readText())
    val rows = counts.getJSONArray("decks")
    repeat(rows.length()) { rows.getJSONObject(it).put("due", 0) }
    file.writeText(counts.put("next_change", 1).toString())
    assertEquals(0, dueIn("Science"))
  }

  @Test
  fun `cards that came due are counted when the app opens, also without the server`() {
    signIn()
    server.stop()
    rule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
    forgetWhatIsDue()

    rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)

    rule.waitUntil(WAIT_MILLIS) { dueIn("Languages::Japanese") == SEEDED }
    rule.waitUntil(WAIT_MILLIS) { activity.vm.cachedDecks.any { it.dueNow == SEEDED } }
  }

  @Test
  fun `cards that came due are counted for the tile while the app is closed`() {
    signIn()
    forgetWhatIsDue()

    runBlocking { TestListenableWorkerBuilder<ServerCountsWorker>(activity).build().doWork() }

    assertEquals(SEEDED, dueIn("Languages::Japanese"))
    val next =
      WorkManager.getInstance(activity).getWorkInfosForUniqueWork("server-counts").get().single()
    assertEquals(decks.nextChangeMillis, next.nextScheduleTimeMillis, delta = 60_000)
  }

  @Test
  fun `the tile has overdue counts brought up to date`() {
    signIn()
    forgetWhatIsDue()

    // The new counts can already be in this one.
    activity.dueSnapshotNow()

    rule.waitUntil(WAIT_MILLIS) { dueIn("Languages::Japanese") == SEEDED }
    assertTrue(activity.dueSnapshotNow().dueNow > 0)
  }

  @Test
  fun `counts that can't be read aren't tried again at once`() {
    signIn()
    runBlocking { decks.signOut() }
    File(activity.noBackupFilesDir, "deck_counts.json").writeText("""{"next_change":1}""")

    runBlocking { TestListenableWorkerBuilder<ServerCountsWorker>(activity).build().doWork() }

    val next =
      WorkManager.getInstance(activity).getWorkInfosForUniqueWork("server-counts").get().single()
    assertEquals(
      System.currentTimeMillis() + 15 * 60_000,
      next.nextScheduleTimeMillis,
      delta = 60_000,
    )
  }

  private fun assertEquals(expected: Long, actual: Long, delta: Long) =
    assertTrue("$actual is not near $expected", actual in expected - delta..expected + delta)

  @Test
  fun `a grade doesn't wait long for a server that never answers`() {
    signIn()
    openLanguages()
    server.stop()
    ServerSocket(server.port).use {
      val sync = CoroutineScope(Dispatchers.IO).async { decks.sync() }
      rule.waitUntil(WAIT_MILLIS) { decks.state.value == ServerSyncState.Syncing }

      grade("Good")

      rule.waitUntil(WAIT_MILLIS) { sync.isCompleted }
      val outcome = runBlocking { sync.await() } as SyncOutcome.Failed
      assertEquals(SyncOutcome.Reason.INTERRUPTED, outcome.reason)
    }
    assertEquals(ServerSyncState.Idle, decks.state.value)

    server.start()
    assertEquals(Result.success(), syncInBackground())
    assertEquals(listOf(3), gradesOnServer())
  }

  @Test
  fun `reviews that found no server for a day are told of`() {
    signIn()
    openLanguages()
    server.stop()
    grade("Good")
    syncInBackground()
    val now = System.currentTimeMillis()

    assertFalse(decks.needsUser(now + HOUR_MILLIS))
    assertTrue(decks.needsUser(now + 25 * HOUR_MILLIS))

    server.start()
    syncInBackground()
    assertFalse(decks.needsUser(now + 25 * HOUR_MILLIS))
  }

  @Test
  fun `an assistant can open and refresh a deck from the server`() {
    signIn()
    val deck = activity.deckSummariesNow().first { it.name == "Science" }.deckId
    val service = Robolectric.buildService(WatchAppFunctionService::class.java).create().get()
    server.client("add")

    val intent = runBlocking { shadowOf(service.startReview(deck)).savedIntent }
    runBlocking { service.refreshDeck(deck) }

    assertEquals(deck, intent.getLongExtra(MainActivity.EXTRA_OPEN_DECK_ID, -1))
    val sync = WorkManager.getInstance(activity).getWorkInfosForUniqueWork("server-sync").get()
    assertEquals(WorkInfo.State.ENQUEUED, sync.single().state)
    assertEquals(emptyList<String>(), link.messages.map { it.path })
  }

  private fun phonesBatch() =
    WearosDueBatch(
      deckId = 42,
      deckName = "From the phone",
      cards =
        listOf(
          WearosCard(
            id = 1,
            noteId = 1,
            ord = 0,
            front = "Q",
            back = "A",
            buttonCount = 4,
            nextReviewTimes = listOf("1m", "6m", "10m", "4d"),
          ),
        ),
      fetchedAtMs = System.currentTimeMillis(),
    )

  @Test
  fun `signing out ends a sync that hangs, and is done although the app was closed`() {
    signIn("media")
    activity.sounds.save("a.mp3", ByteArray(1))
    val files = File(activity.noBackupFilesDir, "collection")
    server.stop()
    ServerSocket(server.port).use {
      val sync = CoroutineScope(Dispatchers.Default).async { decks.sync(replaceLocal = true) }
      rule.waitUntil(WAIT_MILLIS) { decks.state.value == ServerSyncState.Syncing }
      Thread.sleep(HANGING_MILLIS)
      rule.runOnUiThread { activity.pushScreen(WatchScreen.SyncServer) }
      journey.tap(Regex("^Sign out$"))
      journey.await(Regex("Unsynced reviews are lost"))
      val yes = rule.onNode(hasContentDescription("Sign out") and hasClickAction())
      val tap = yes.fetchSemanticsNode().config[SemanticsActions.OnClick].action
      rule.runOnUiThread {
        tap?.invoke()
        activity.vm.viewModelScope.cancel()
      }
      rule.activityRule.scenario.moveToState(Lifecycle.State.DESTROYED)

      val done = measureTime {
        runBlocking {
          withTimeout(WAIT_MILLIS) { while (files.exists()) delay(POLL_MILLIS) }
          sync.await()
          // Waits for the rest of it.
          decks.updateCounts()
        }
      }
      assertTrue("took $done", done < 5.seconds)
      assertNull(app.sounds.find("a.mp3"))
      assertNull(ServerAccountStore(app).load())
    }
  }

  private fun reviewPhonesCard() {
    poolStoreBatch(phonesBatch())
    ReviewSession.fromPool(phonesBatch().deckId, System.currentTimeMillis(), 0).use {
      it.revealAnswer()
      it.answerCard(3, 1_000)
    }
  }

  @Test
  fun `reviews that wait for a phone that is gone don't keep the user out`() {
    reviewPhonesCard()
    runBlocking { uploadBufferedAnswers(app) }
    assertTrue(PATH_ANSWERS in link.paths)
    server.client("seed")
    rule.runOnUiThread { activity.pushScreen(WatchScreen.SyncServer) }
    signInAs("pass")
    journey.await(Regex("Lose 1 review"))
    assertEquals(emptyList<Any>(), rule.pinchActions())
    journey.tap(Regex("^Not now"))
    assertFalse(decks.isActive)
    assertEquals(1, getBufferedAnswers().size)

    journey.tap(Regex("^Sign in$"))
    journey.tap(Regex("^Sign in anyway"))

    journey.await(Regex("Synced"))
    assertEquals(0, getBufferedAnswers().size)
    assertFalse("the phone would still get them", PATH_ANSWERS in link.paths)
    journey.finish("sign in with unsent reviews")
  }

  @Test
  fun `reviews for the phone during a slow login are asked about too`() {
    server.client("seed")
    val losses = mutableListOf<Boolean>()

    val outcome = runBlocking {
      decks.signIn(server.url, "user", "pass") {
        // The second time is after the login.
        if (losses.size == 1) reviewPhonesCard()
        getBufferedAnswers().isEmpty().also(losses::add)
      }
    }

    assertEquals(listOf(true, false), losses)
    assertNull(outcome)
    assertFalse(decks.isActive)
    assertEquals(1, getBufferedAnswers().size)
    removeBufferedAnswers(getBufferedAnswers().map { it.id })
  }

  @Test
  fun `reviews for the phone go after the app was killed while signing in`() {
    signIn()
    reviewPhonesCard()

    runBlocking { uploadBufferedAnswers(app) }
    assertFalse(PATH_ANSWERS in link.paths)
    rule.activityRule.scenario.recreate()

    rule.waitUntil(WAIT_MILLIS) { getBufferedAnswers().isEmpty() }
  }

  @Test
  fun `a grade counts although the watch has no room for the deck counts`() {
    signIn()
    openLanguages()
    val blocked = File(activity.noBackupFilesDir, "deck_counts.json.tmp").apply { mkdir() }
    val first = currentCard()

    grade("Good")

    assertNotEquals(first, currentCard())
    assertNotEquals("Couldn't save review, try again", ShadowToast.getTextOfLatestToast())
    blocked.delete()
    assertEquals(Result.success(), syncInBackground())
    assertEquals(listOf(3), gradesOnServer())
  }

  @Test
  fun `a review that comes after signing out brings nothing back`() {
    signIn()
    runBlocking { decks.signOut() }

    decks.reviewed()
    decks.refreshCounts()

    assertFalse(File(activity.noBackupFilesDir, "collection").exists())
    assertEquals(0L, ServerAccountStore(activity).unsyncedSinceMillis)
  }

  @Test
  fun `an account goes on syncing after the app was killed while signing in`() {
    signIn()
    val work = WorkManager.getInstance(activity)
    work.cancelUniqueWork("server-sync-regular").result.get()

    fun isScheduled() =
      work.getWorkInfosForUniqueWork("server-sync-regular").get().any { !it.state.isFinished }
    assertFalse(isScheduled())

    rule.activityRule.scenario.recreate()

    assertTrue(isScheduled())
  }

  @Test
  fun `signing out removes the decks and the password key`() {
    poolStoreBatch(phonesBatch())
    signIn()
    activity.sounds.save("a.mp3", ByteArray(1))
    rule.runOnUiThread { activity.pushScreen(WatchScreen.SyncServer) }
    journey.tap(Regex("^Sign out$"))
    journey.await(Regex("Unsynced reviews are lost"))
    assertEquals(emptyList<Any>(), rule.pinchActions())
    journey.tap(Regex("^Sign out$"))
    rule.waitUntil(WAIT_MILLIS) { !decks.isActive }
    rule.waitForIdle()

    assertEquals(emptyList<Any>(), activity.deckSummariesNow())
    rule.waitUntil(WAIT_MILLIS) {
      rule.waitForIdle()
      link.messages.any { it.path == WearPaths.REQUEST_DECKS }
    }
    assertFalse(File(activity.noBackupFilesDir, "collection").exists())
    assertNull(activity.sounds.find("a.mp3"))
    assertEquals(null, ServerAccountStore(activity).load())
    assertEquals(SEEDED + 1, server.dump().getJSONArray("cards").length())
  }

  private companion object {
    const val WAIT_MILLIS = 10_000L
    const val POLL_MILLIS = 20L

    // Until the engine waits for the server's answer.
    const val HANGING_MILLIS = 1_000L

    // Of map.png from scripts/anki-sync-client.py.
    val MAP_COLOR = Color.rgb(0x30, 0x90, 0xE0)
    // The masks of image occlusion.
    val ASKED_COLOR = Color.rgb(0xFF, 0x8E, 0x8E)
    val OTHER_COLOR = Color.rgb(0xFF, 0xEB, 0xA2)

    const val HOUR_MILLIS = 3_600_000L
    const val EASE = 2

    // Cards that scripts/anki-sync-client.py puts in Languages::Japanese. One more is in Science.
    const val SEEDED = 5
  }
}
