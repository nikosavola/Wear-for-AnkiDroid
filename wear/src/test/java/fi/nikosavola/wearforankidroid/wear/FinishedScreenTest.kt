package fi.nikosavola.wearforankidroid.wear

import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.wear.compose.material3.MaterialTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import uniffi.wearos_core.PoolDeckSummary
import uniffi.wearos_core.SessionSummary

/**
 * Render tests for FinishedScreenContent, extracted out of MainActivity so it can be driven here.
 * Covers the recap (reviews/ease-split/streak), the empty-session case, the outstanding count, and
 * that the edge button invokes the sync-and-back callback the Activity wires up.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FinishedScreenTest {
  @get:Rule val composeRule = createComposeRule()

  private fun summary(total: Int, again: Int, hard: Int, good: Int, easy: Int) =
    SessionSummary(
      total = total,
      again = again,
      hard = hard,
      good = good,
      easy = easy,
      totalTimeMs = 12_000L,
    )

  private fun show(
    summary: SessionSummary = summary(total = 5, again = 1, hard = 0, good = 3, easy = 1),
    outstandingCount: Int = 0,
    laterLine: String? = null,
    next: PoolDeckSummary? = null,
    onStartNext: (Long) -> Unit = {},
    onUndo: (() -> Unit)? = null,
    onBackToDecks: () -> Unit = {},
  ) = composeRule.setContent {
    MaterialTheme {
      FinishedScreenContent(
        summary = summary,
        reviewedToday = summary.total,
        outstandingCount = outstandingCount,
        transformSpec = rememberEdgeMorphSpec(),
        onBackToDecks = onBackToDecks,
        laterLine = laterLine,
        next = next,
        onStartNext = onStartNext,
        onUndo = onUndo,
      )
    }
  }

  @Test
  fun `the recap is information, not a button`() {
    show(outstandingCount = 2)
    composeRule.onNodeWithText("Nice Job! 🎉").assertIsDisplayed()
    composeRule.onNodeWithText("Done for now").assertIsDisplayed()
    composeRule.onNodeWithText("5").assertIsDisplayed()
    composeRule.onNodeWithText("Again 1 · Hard 0\nGood 3 · Easy 1").assertIsDisplayed()
    composeRule.onNodeWithText("REVIEWS").assertHasNoClickAction()
    composeRule.onNodeWithText("Today: 5 🔥").assertIsDisplayed()
    composeRule.onNodeWithText("2 reviews to sync").assertIsDisplayed()
  }

  @Test
  fun `the next deck, undo and the way back all work`() {
    val done = mutableListOf<String>()
    show(
      next = PoolDeckSummary(4, "Languages::Spanish", 24, 0, null, totalCards = 50),
      onStartNext = { done += "start $it" },
      onUndo = { done += "undo" },
      onBackToDecks = { done += "decks" },
    )
    composeRule.onNodeWithText("Next: Spanish").performClick()
    composeRule.onNodeWithContentDescription("Undo last grade").performClick()
    composeRule.onNodeWithText("Decks").performClick()
    assertEquals(listOf("start 4", "undo", "decks"), done)
  }

  @Test
  fun `cards still to come today replace the all clear`() {
    show(laterLine = "2 more at 14:35")
    composeRule.onNodeWithText("2 more at 14:35").assertIsDisplayed()
    composeRule.onNodeWithText("Done for now").assertDoesNotExist()
  }

  @Test
  fun `a deck with nothing due gets no praise and no recap`() {
    show(summary = summary(total = 0, again = 0, hard = 0, good = 0, easy = 0))
    composeRule.onNodeWithText("All caught up").assertIsDisplayed()
    composeRule.onNodeWithText("Nice Job! 🎉").assertDoesNotExist()
    composeRule.onNodeWithText("REVIEWS").assertDoesNotExist()
    composeRule.onNodeWithContentDescription("Undo last grade").assertDoesNotExist()
  }
}
