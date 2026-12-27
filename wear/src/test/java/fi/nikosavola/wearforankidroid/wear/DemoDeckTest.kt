package fi.nikosavola.wearforankidroid.wear

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uniffi.wearos_core.WearosAnswer
import uniffi.wearos_core.getBufferedAnswers
import uniffi.wearos_core.initDatabase
import uniffi.wearos_core.poolHasDeck
import uniffi.wearos_core.saveAnswer

@RunWith(RobolectricTestRunner::class)
class DemoDeckTest {
  @get:Rule val tempFolder = TemporaryFolder()

  private lateinit var dir: File

  @Before
  fun setUp() {
    dir = tempFolder.newFolder("files")
    initDatabase(File(dir, BUFFER_DB_NAME).absolutePath)
  }

  @Test
  fun `the demo deck is listed and pooled`() {
    installDemoDeck(dir)

    assertTrue(poolHasDeck(DEMO_DECK_ID))
    assertEquals(listOf(DEMO_DECK_ID), loadKnownDecks(dir).map { it.first })
    assertEquals(1, poolSummariesNow().size)
  }

  @Test
  fun `demo grades are discarded and never uploaded`() {
    saveAnswer(
      WearosAnswer(
        id = "demo",
        noteId = -1,
        ord = 0,
        ease = 3,
        timeTakenMs = 900,
        deckId = DEMO_DECK_ID,
      ),
    )

    // It would fail here if it reached for the Data Layer, which this suite has not set up.
    runBlocking { uploadBufferedAnswers(org.robolectric.RuntimeEnvironment.getApplication()) }

    assertTrue(getBufferedAnswers().isEmpty())
  }
}
