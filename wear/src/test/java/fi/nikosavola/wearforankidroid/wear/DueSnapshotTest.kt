package fi.nikosavola.wearforankidroid.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import uniffi.wearos_core.PoolDeckSummary

class DueSnapshotTest {
  private fun deck(
    id: Long,
    name: String,
    due: Int,
    later: Int = 0,
    nextSecs: Long? = null,
  ) = PoolDeckSummary(id, name, due, later, nextSecs, totalCards = 50)

  @Test
  fun `sums due and keeps the busiest decks first`() {
    val snapshot =
      dueSnapshot(
        listOf(
          deck(1, "Spanish", 4),
          deck(2, "Japanese::Kanji", 9),
          deck(3, "Empty", 0, later = 2, nextSecs = 2_000),
          deck(4, "biology", 4),
          deck(5, "Chemistry", 1, later = 1, nextSecs = 1_500),
        ),
      )

    assertEquals(18, snapshot.dueNow)
    assertEquals(3, snapshot.learningLater)
    assertEquals(1_500_000L, snapshot.nextLearningDueMs)
    // Ties broken by name, case-insensitive; capped at three; leaf names only.
    assertEquals(listOf("Kanji", "biology", "Spanish"), snapshot.topDecks.map { it.name })
    assertEquals(listOf(2L, 4L, 1L), snapshot.topDecks.map { it.id })
  }

  @Test
  fun `cards of nested decks count once`() {
    val decks =
      listOf(
        deck(1, "Japanese", 9, later = 2),
        deck(2, "Japanese::Kanji", 5, later = 2),
        deck(3, "Japanese::Kanji::N5", 5),
        deck(4, "Japanese 2", 3),
        deck(5, "Spanish::Verbs", 1),
      )
    assertEquals(13, dueSnapshot(decks).dueNow)
    assertEquals(2, dueSnapshot(decks).learningLater)
  }

  @Test
  fun `decks with nothing due are not listed`() {
    val snapshot = dueSnapshot(listOf(deck(1, "A", 0)))
    assertEquals(0, snapshot.dueNow)
    assertEquals(emptyList<DueDeck>(), snapshot.topDecks)
    assertEquals("All caught up", emptyTitle(snapshot))
    assertNull(laterLine(snapshot) { "x" })
  }

  @Test
  fun `no decks asks for a sync`() {
    val snapshot = dueSnapshot(emptyList())
    assertFalse(snapshot.hasDecks)
    assertEquals(DueSnapshot.NoDecks, snapshot)
    assertEquals("Sync from phone", laterLine(snapshot) { "x" })
    assertEquals("Open to sync", laterLine(snapshot.copy(usesServer = true)) { "x" })
  }

  @Test
  fun `later line uses the formatted next due time`() {
    val snapshot = dueSnapshot(listOf(deck(1, "A", 0, later = 3, nextSecs = 60)))
    assertEquals("3 more at t60000", laterLine(snapshot) { "t$it" })
    val noTime = snapshot.copy(nextLearningDueMs = null)
    assertEquals("3 more later today", laterLine(noTime) { "x" })
  }

  @Test
  fun `due label pluralises`() {
    assertEquals("card due", dueLabel(1))
    assertEquals("cards due", dueLabel(2))
  }

  @Test
  fun `leaf name falls back to the full name`() {
    assertEquals("Kanji", deckLeafName("Japanese::Kanji"))
    assertEquals("Japanese::", deckLeafName("Japanese::"))
    assertEquals("Plain", deckLeafName("Plain"))
  }
}
