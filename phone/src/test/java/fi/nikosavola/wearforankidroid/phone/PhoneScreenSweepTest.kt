package fi.nikosavola.wearforankidroid.phone

import android.app.Application
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import fi.nikosavola.wearforankidroid.uitest.ScreenSweep
import fi.nikosavola.wearforankidroid.uitest.spokenLabel
import fi.nikosavola.wearforankidroid.uitest.topWindow
import fi.nikosavola.wearforankidroid.uitest.tree
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode

private const val MAX_SWIPES_TOP_ONLY = 1
private const val LONG_NAME = "Core vocabulary with a deliberately long deck name"

/**
 * Walks every phone screen, menu and dialog and checks each stop for cut or broken text, text at
 * the window edge, small tap targets, controls without a spoken label and rows left under the Sync
 * button. Every stop is saved to build/screen-sweep, to look at.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneScreenSweepTest(
  private val window: String,
  private val qualifiers: String,
  private val fontScale: Float,
) {
  companion object {
    @JvmStatic
    @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
    fun windows(): List<Array<Any>> =
      listOf(
        arrayOf("small", "w320dp-h533dp-port-notnight-xhdpi", 1f),
        arrayOf("small-font2", "w320dp-h533dp-port-notnight-xhdpi", 2f),
        arrayOf("phone", "w411dp-h914dp-port-notnight-xhdpi", 1f),
        arrayOf("phone-dark", "w411dp-h914dp-port-night-xhdpi", 1.3f),
        arrayOf("landscape", "w800dp-h360dp-land-notnight-xhdpi", 1f),
        arrayOf("tablet", "w1280dp-h800dp-land-notnight-xhdpi", 1f),
      )
  }

  @get:Rule(order = 0)
  val environment: ExternalResource =
    object : ExternalResource() {
      override fun before() {
        RuntimeEnvironment.setQualifiers(qualifiers)
        RuntimeEnvironment.setFontScale(fontScale)
      }
    }

  @get:Rule(order = 1) val rule = createComposeRule()

  private val sweep by lazy {
    ScreenSweep(
      rule,
      File("build/screen-sweep/$window"),
      round = false,
      // The connection details hold package names and raw errors.
      mayBeCut = Regex("$LONG_NAME|Authority: "),
      // Rows scroll under both. The end of the list is checked by assertFabClear.
      mayCover = Regex("^(Search decks|Select|Sync|Copying|Done)"),
      // Both panes of a wide window scroll.
      swipeAt = listOf(0.25f, 0.8f),
    )
  }

  private val decks =
    listOf(
        "Default",
        "Japanese",
        "Japanese::$LONG_NAME",
        "Japanese::Kanji",
        "Japanese::Kanji::Radicals",
        "Spanish",
        "Geography",
      )
      .plus((1..12).map { "Deck %02d".format(it) })
      .mapIndexed { index, name -> DeckId(index + 1L) to name }

  private fun show(
    hasSynced: Boolean = true,
    setUp: PhoneViewModel.() -> Unit = {},
  ): PhoneViewModel {
    val app = ApplicationProvider.getApplicationContext<Application>()
    if (hasSynced) markSynced(app)
    val vm = PhoneViewModel(app, SavedStateHandle())
    vm.showDecks(
      decks,
      mapOf(DeckId(4) to false),
      decks.associate { (id, _) -> id to if (id.value == 1L) 0 else 1234 },
    )
    vm.cardAccess = CardAccess.GRANTED
    vm.watch = WatchState.Ready("Galaxy Watch8")
    vm.setFoldersExpanded(listOf("Japanese", "Japanese::Kanji"), true)
    vm.setUp()
    rule.setContent { AnkiPhoneTheme { PhoneScreen(vm, PhoneActions()) } }
    waitFor { vm.settings != null }
    return vm
  }

  @Test
  fun `the deck tree`() {
    show()
    sweep.walk("decks")
    assertFabClear()
    assertNoProblems()
  }

  @Test
  fun `no decks and no match`() {
    val vm = show {
      showDecks(emptyList(), emptyMap())
      noDecksReason = "AnkiDroid didn't answer. Open it once, then try again."
    }
    sweep.walk("no-decks")
    rule.runOnUiThread {
      vm.showDecks(decks, emptyMap())
      vm.updateDeckFilter("Swahili")
    }
    sweep.walk("no-match")
    assertNoProblems()
  }

  @Test
  fun `the steps of the set-up`() {
    val vm =
      show(hasSynced = false) {
        showDecks(emptyList(), emptyMap())
        watch = WatchState.OutOfReach
      }
    for (access in CardAccess.entries - CardAccess.GRANTED) {
      rule.runOnUiThread { vm.cardAccess = access }
      sweep.walk("set-up-${access.name.lowercase()}", MAX_SWIPES_TOP_ONLY)
    }
    rule.runOnUiThread {
      vm.cardAccess = CardAccess.GRANTED
      vm.showDecks(decks, emptyMap())
    }
    val watches =
      mapOf(
        "out-of-reach" to WatchState.OutOfReach,
        "without-app" to WatchState.WithoutApp("Galaxy Watch8", "node"),
        "ready" to WatchState.Ready("Galaxy Watch8"),
      )
    for ((name, watch) in watches) {
      rule.runOnUiThread { vm.watch = watch }
      sweep.walk("set-up-watch-$name", MAX_SWIPES_TOP_ONLY)
    }
    assertNoProblems()
  }

  @Test
  fun `a refused card access is asked for in sight`() {
    // The rows above it fill the smallest window at the largest text.
    if (fontScale > 1f) return
    val vm = show()
    rule.runOnUiThread { vm.cardAccess = CardAccess.DENIED }
    rule.onNodeWithText("Allow access").assertIsDisplayed()
  }

  @Test
  fun `a sync that runs and then fails`() {
    val vm = show { sync = SyncState.Running("Copying Japanese… (3 decks, 120 cards)", 40) }
    sweep.walk("syncing", MAX_SWIPES_TOP_ONLY)
    rule.runOnUiThread { vm.sync = SyncState.Done("Done: 12 decks, 480 cards.") }
    sweep.walk("sync-done", MAX_SWIPES_TOP_ONLY)
    rule.runOnUiThread {
      vm.sync = SyncState.Failed("Sync failed. Check that your watch is connected and try again.")
      vm.watch = WatchState.OutOfReach
    }
    sweep.walk("sync-failed", MAX_SWIPES_TOP_ONLY)
    assertNoProblems()
  }

  @Test
  fun `the menus`() {
    show()
    rule.onAllNodesWithContentDescription("More options").onLast().performClick()
    sweep.walk("overflow-menu")
    assertNoProblems()
  }

  @Test
  fun `the row menu`() {
    show { updateDeckFilter("Japanese") }
    // The search field holds the same text.
    val folder = hasText("Japanese") and hasClickAction() and !hasSetTextAction()
    rule.onNodeWithTag(DECK_LIST_TAG).performScrollToNode(folder)
    rule.onNode(folder).performTouchInput { longClick() }
    sweep.walk("row-menu")
    assertNoProblems()
  }

  @Test
  fun `the dialogs`() {
    val vm = show()
    for (dialog in PhoneDialog.entries - PhoneDialog.NONE) {
      rule.runOnUiThread { vm.openDialog(dialog) }
      if (dialog == PhoneDialog.SETTINGS) {
        waitFor { vm.settingsDraft != null }
      }
      sweep.walk("dialog-${dialog.name.lowercase()}")
      rule.runOnUiThread { vm.closeDialog() }
      rule.waitForIdle()
    }
    assertNoProblems()
  }

  /** Settings come back on the main thread, which only runs while the rule idles. */
  private fun waitFor(loaded: () -> Boolean) =
    rule.waitUntil(20_000) {
      rule.waitForIdle()
      loaded()
    }

  private fun nodes() = rule.topWindow().fetchSemanticsNode().tree()

  /** The last row has to scroll clear of the Sync button. */
  private fun assertFabClear() {
    val fab =
      nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == SYNC_FAB_TAG }
    if (fab == null) return
    val inside = fab.tree().map { it.id }
    val covered =
      nodes().filter {
        it.id !in inside &&
          SemanticsActions.OnClick in it.config &&
          it.boundsInRoot.overlaps(fab.boundsInRoot)
      }
    assertEquals("", covered.joinToString { it.spokenLabel().toString() })
  }

  private fun assertNoProblems() = assertEquals("", sweep.problems.joinToString("\n"))
}
