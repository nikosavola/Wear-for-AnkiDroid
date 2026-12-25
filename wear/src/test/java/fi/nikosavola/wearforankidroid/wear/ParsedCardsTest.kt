package fi.nikosavola.wearforankidroid.wear

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uniffi.wearos_core.WearosCard

@RunWith(RobolectricTestRunner::class)
class ParsedCardsTest {
  @Test
  fun `a card edited on the phone shows its new text`() {
    val card =
      WearosCard(
        id = 1L,
        noteId = 1L,
        ord = 0,
        front = "teh dog",
        back = "el perro",
        buttonCount = 4,
        nextReviewTimes = emptyList(),
      )
    assertEquals("teh dog", ParsedCards.parsed(card).cleanFront)
    assertEquals("the dog", ParsedCards.parsed(card.copy(front = "the dog")).cleanFront)
  }
}
