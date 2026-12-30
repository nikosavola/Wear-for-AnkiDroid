package fi.nikosavola.wearforankidroid.wear

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uniffi.wearos_core.WearosCard

@RunWith(RobolectricTestRunner::class)
class ParsedCardsTest {
  private val card =
    WearosCard(
      id = 1L,
      noteId = 1L,
      ord = 0,
      front = "teh dog",
      back = "el perro",
      buttonCount = 4,
      nextReviewTimes = emptyList(),
    )

  @Test
  fun `the question's recording isn't played again with an answer that repeats the question`() {
    val (question, answer) = listOf("q.mp3", "a.mp3").map(SoundMarks::mark)

    val repeating = card.copy(front = question, back = "$question<br>perro $answer")
    assertEquals(setOf("a.mp3"), ParsedCards.parsed(repeating).backSounds)

    // After the marker it is there on purpose.
    val marked = card.copy(front = question, back = "$question<hr id=answer>perro $question")
    assertEquals(setOf("q.mp3"), ParsedCards.parsed(marked).backSounds)
  }

  @Test
  fun `a side from the phone with only a recording says so`() {
    val parsed = ParsedCards.parsed(card.copy(front = "[sound:q.mp3]"))
    assertEquals("[sound]", parsed.displayFront)
    assertEquals(emptySet<String>(), parsed.frontSounds)
  }

  @Test
  fun `a card edited on the phone shows its new text`() {
    assertEquals("teh dog", ParsedCards.parsed(card).cleanFront)
    assertEquals("the dog", ParsedCards.parsed(card.copy(front = "the dog")).cleanFront)
  }
}
