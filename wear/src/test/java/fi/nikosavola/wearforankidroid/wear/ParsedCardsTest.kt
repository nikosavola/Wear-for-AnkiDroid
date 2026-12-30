package fi.nikosavola.wearforankidroid.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
  fun `a recording in the sentence of a cloze card is played with the answer too`() {
    val recording = SoundMarks.mark("sentence.mp3")
    val cloze = card.copy(front = "Der [...] bellt $recording", back = "Der Hund bellt $recording")

    assertEquals(setOf("sentence.mp3"), ParsedCards.parsed(cloze).backSounds)
  }

  @Test
  fun `a side with only a spoken field is read out and not shown`() {
    val spoken = card.copy(front = "[anki:tts lang=en_US]a <b>dog</b>[/anki:tts]")
    assertEquals("[sound]", ParsedCards.parsed(spoken).displayFront)
    assertEquals("a dog", ParsedCards.parsed(spoken).cleanFront)

    // With a text that says the same, once is enough.
    val both = card.copy(front = "dog [anki:tts lang=en_US]dog[/anki:tts]")
    assertEquals("dog", ParsedCards.parsed(both).displayFront)
    assertEquals("dog", ParsedCards.parsed(both).cleanFront)
  }

  @Test
  fun `a hint is hidden on the question and there with the answer`() {
    val hint =
      "<a class=hint href=\"#\">Extra</a><div class=hint style=\"display: none\">a pet</div>"
    val parsed = ParsedCards.parsed(card.copy(front = "dog $hint", back = "dog<hr id=answer>Hund"))

    assertFalse("pet" in parsed.displayFront || "pet" in parsed.cleanFront)
    assertTrue("pet" in parsed.displayFrontOpen.orEmpty() && "pet" in parsed.cleanFrontOpen)
  }

  @Test
  fun `the question is above the answer unless the back has all of the card`() {
    val cloze = card.copy(front = "Der [...] bellt", back = "Der Hund bellt")

    assertNull(ParsedCards.parsed(cloze).displayFrontOpen)
    assertEquals(
      "dog",
      ParsedCards.parsed(card.copy(front = "dog", back = "dog<hr id=answer>Hund")).displayFrontOpen,
    )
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
