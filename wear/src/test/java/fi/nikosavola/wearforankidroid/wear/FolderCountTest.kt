package fi.nikosavola.wearforankidroid.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uniffi.wearos_core.PoolDeckSummary

class FolderCountTest {
  private fun pooled(name: String, dueNow: Int) =
    PoolDeckSummary(name.hashCode().toLong(), name, dueNow, 0, null, dueNow)

  private val decks =
    listOf(
      pooled("Japanese::Vocab", 10),
      pooled("Japanese::Vocab::N5", 4),
      pooled("Japanese::Kanji", 6),
      pooled("Japanese 2", 100),
    )

  @Test
  fun `a subdeck's cards are not counted again next to its parent's`() {
    assertEquals(16, cardsReadyUnder(decks, "Japanese"))
  }

  @Test
  fun `a folder that is itself on the watch shows its own count`() {
    assertEquals(12, cardsReadyUnder(decks + pooled("Japanese", 12), "Japanese"))
  }

  @Test
  fun `a folder with nothing on the watch has no count`() {
    assertNull(cardsReadyUnder(decks, "Geography"))
  }
}
