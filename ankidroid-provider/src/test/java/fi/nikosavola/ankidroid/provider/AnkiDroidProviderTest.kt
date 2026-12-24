package fi.nikosavola.ankidroid.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AnkiDroidProviderTest {
  private lateinit var fake: FakeAnkiProvider
  private lateinit var provider: AnkiDroidProvider

  @Before
  fun setUp() {
    fake =
      Robolectric.setupContentProvider(FakeAnkiProvider::class.java, AnkiDroidContract.AUTHORITY)
    provider = AnkiDroidProvider(ApplicationProvider.getApplicationContext<Context>())
  }

  @Test
  fun listDecksReadsCountsAndOptions() {
    val decks = provider.listDecks()

    assertEquals(
      listOf(
        Deck(1L, "Default", DueCounts(0, 2, 5), """{"new":{}}""", hasOptionsColumn = true),
        Deck(2L, "Japani", null, null, hasOptionsColumn = true),
      ),
      decks,
    )
  }

  @Test
  fun listDecksIsNullWithoutACursor() {
    fake.mode = FakeAnkiProvider.Mode.NO_CURSOR

    assertNull(provider.listDecks())
  }

  @Test
  fun listDecksIsNullWhenTheProviderThrows() {
    fake.mode = FakeAnkiProvider.Mode.THROW

    assertNull(provider.listDecks())
  }

  @Test
  fun searchesCarryTheDeckSelectorLast() {
    fake.cards = mapOf(5L to 3L)

    provider.countCards(DECKS.scope("introduced:1"))
    provider.searchNewCardPositions(DECKS, wanted = 1)
    provider.searchMostOverdue(DECKS, wanted = 1)

    val searches = fake.searches.filterNot { it.startsWith("cid:") }
    assertEquals("introduced:1 (did:2)", searches.first())
    assertTrue("$searches", searches.all { it.endsWith(" (did:2)") })
  }

  @Test
  fun newCardsComeInPositionOrder() {
    fake.cards = mapOf(1L to 9L, 2L to 4L, 3L to 7L, 4L to 4L)

    assertEquals(
      listOf(CardPosition(2L, 4L), CardPosition(4L, 4L), CardPosition(3L, 7L)),
      provider.searchNewCardPositions(DECKS, wanted = 3),
    )
    assertEquals(emptyList<CardPosition>(), provider.searchNewCardPositions(DECKS, wanted = 0))
  }

  @Test
  fun onlyTheFirstNewCardsOfALargeDeckAreRendered() {
    fake.cards = (1L..5_000L).associateWith { 10_000L - it }

    val found = provider.searchNewCardPositions(DECKS, wanted = 20)

    assertEquals((5_000L downTo 4_981L).toList(), found.map { it.cardId })
    assertTrue("${fake.rendered} rendered", fake.rendered < 100)
    assertTrue("${fake.searches.size} searches", fake.searches.size < 40)
  }

  @Test
  fun theMostOverdueCardsAreFoundWithoutRendering() {
    fake.cards = (1L..300L).associateWith { -it }

    val found = provider.searchMostOverdue(DECKS, wanted = 40)

    assertEquals((261L..300L).toSet(), found.toSet())
    assertEquals(0, fake.rendered)
  }

  @Test
  fun cardsDueTheSameDayDoNotExceedTheWantedNumber() {
    fake.cards = (1L..300L).associateWith { -2L }

    assertEquals(40, provider.searchMostOverdue(DECKS, wanted = 40).size)
  }

  @Test
  fun aFailedSearchIsNullNotEmpty() {
    fake.mode = FakeAnkiProvider.Mode.THROW

    assertNull(provider.searchCardIds("is:new"))
    assertNull(provider.countCards("is:new"))
  }

  @Test
  fun noteFieldsAndNoteTypesAreRead() {
    assertEquals(NoteFields(10L, 7L, listOf("Front", "Paris", "")), provider.noteFields(10L))
    assertEquals(
      NoteType(7L, listOf("Front", "Back", "Extra"), ".cloze { color: blue }"),
      provider.noteType(7L),
    )
    assertNull(provider.noteType(8L))
  }

  @Test
  fun answersAreConfirmedByRepsAndRecorded() {
    val store =
      object : AppliedAnswerStore {
        val marked = mutableListOf<String>()

        override fun appliedIds(): Set<String> = setOf("old")

        override fun markApplied(id: String) {
          marked += id
        }
      }
    val answers =
      listOf(
        ReviewAnswer("old", noteId = 10L, ord = 0, ease = 3, timeTakenMs = 1L, deckId = 1L),
        ReviewAnswer("new", noteId = 10L, ord = 0, ease = 3, timeTakenMs = 1L, deckId = 1L),
      )

    val outcome = provider.writeAnswers(answers, store)

    assertEquals(listOf("old", "new"), outcome.settled)
    assertEquals(listOf("new"), store.marked)
    assertEquals(1, fake.answered)
    assertEquals("the user's deck is selected again", 1L, fake.selectedDeck)
  }

  private companion object {
    val DECKS = DeckSelector(listOf(2L))
  }
}

/** Decks, selected deck, cards search and answering, enough for the library-level contract. */
class FakeAnkiProvider : ContentProvider() {
  enum class Mode {
    NORMAL,
    NO_CURSOR,
    THROW,
  }

  var mode = Mode.NORMAL
  val searches = mutableListOf<String>()

  /** Each card's `due`: a new card's position or the days until a review. */
  var cards = emptyMap<Long, Long>()

  /** AnkiDroid renders every card it returns with more than its id. */
  var rendered = 0
  var selectedDeck = 1L
  var answered = 0

  override fun onCreate() = true

  override fun query(
    uri: Uri,
    projection: Array<out String>?,
    selection: String?,
    selectionArgs: Array<out String>?,
    sortOrder: String?,
  ): Cursor? {
    if (mode == Mode.THROW) throw IllegalStateException("collection not open")
    if (mode == Mode.NO_CURSOR) return null
    val segments = uri.pathSegments
    return when (segments.firstOrNull()) {
      "decks" -> {
        MatrixCursor(arrayOf("deck_id", "deck_name", "options", "deck_count")).apply {
          addRow(arrayOf<Any?>(1L, "Default", """{"new":{}}""", "[0,2,5]"))
          addRow(arrayOf<Any?>(2L, "Japani", null, null))
        }
      }
      "selected_deck" -> {
        MatrixCursor(arrayOf("deck_id", "deck_name")).apply {
          addRow(arrayOf<Any>(selectedDeck, "Deck $selectedDeck"))
        }
      }
      "cards" -> {
        searches += selection.orEmpty()
        val found = cards.filter { (id, due) -> matches(selection.orEmpty(), id, due) }
        if (projection?.toList() != listOf("_id")) rendered += found.size
        MatrixCursor(arrayOf("_id", "due")).apply {
          for ((id, due) in found) addRow(arrayOf<Any>(id, due))
        }
      }
      "notes" if segments.size == 2 -> {
        MatrixCursor(arrayOf("mid", "flds")).apply {
          addRow(arrayOf<Any>(7L, "Front\u001fParis\u001f"))
        }
      }
      "notes" -> {
        MatrixCursor(arrayOf("reps")).apply { addRow(arrayOf<Any>(answered.toLong())) }
      }
      "models" -> {
        MatrixCursor(arrayOf("field_names", "css")).apply {
          if (segments.getOrNull(1) == "7") {
            addRow(arrayOf<Any>("Front\u001fBack\u001fExtra", ".cloze { color: blue }"))
          }
        }
      }
      else -> {
        null
      }
    }
  }

  private fun matches(search: String, id: Long, due: Long): Boolean {
    if (search.startsWith("cid:")) return "$id" in search.removePrefix("cid:").split(",")
    val latest = LATEST.find(search)?.groupValues?.get(1)?.toLong()
    return latest != null && due <= latest
  }

  override fun update(
    uri: Uri,
    values: ContentValues?,
    selection: String?,
    selectionArgs: Array<out String>?,
  ): Int =
    when (uri.pathSegments.firstOrNull()) {
      "selected_deck" -> {
        selectedDeck = values?.getAsLong("deck_id") ?: selectedDeck
        1
      }
      "schedule" -> {
        answered++
        1
      }
      else -> {
        0
      }
    }

  override fun getType(uri: Uri): String? = null

  override fun insert(uri: Uri, values: ContentValues?): Uri? = null

  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

  private companion object {
    val LATEST = Regex("prop:(?:pos|due)<=(-?\\d+)")
  }
}
