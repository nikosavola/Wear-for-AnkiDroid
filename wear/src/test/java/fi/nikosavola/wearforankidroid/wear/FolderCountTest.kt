package fi.nikosavola.wearforankidroid.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FolderCountTest {
  private val decks =
    listOf(
      DeckEntry(1, "Japanese", null),
      DeckEntry(2, "Japanese::Vocab", 10),
      DeckEntry(3, "Japanese::Vocab::N5", 4),
      DeckEntry(4, "Japanese::Kanji", 6),
      DeckEntry(5, "Japanese 2", 100),
    )

  @Test
  fun `a subdeck's cards are not counted again next to its parent's`() {
    assertEquals(16, cardsReadyUnder(decks, "Japanese"))
  }

  @Test
  fun `a folder that is itself on the watch shows its own count`() {
    val pooledParent = decks.map { if (it.name == "Japanese") it.copy(dueNow = 12) else it }
    assertEquals(12, cardsReadyUnder(pooledParent, "Japanese"))
  }

  @Test
  fun `a folder with nothing on the watch has no count`() {
    assertNull(cardsReadyUnder(decks.map { it.copy(dueNow = null) }, "Japanese"))
  }
}
