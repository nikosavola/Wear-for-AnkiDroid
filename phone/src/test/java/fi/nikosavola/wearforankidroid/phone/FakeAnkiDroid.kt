package fi.nikosavola.wearforankidroid.phone

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri

/** A card as Anki stores it: [due] is a collection day, a time or a new card's position. */
data class FakeCard(
  val id: Long,
  val noteId: Long = id + 1000,
  val deckId: Long = 42L,
  val ord: Int = 0,
  val queue: Int = 2,
  val type: Int = 2,
  val due: Long = 0L,
  val interval: Long = 10L,
  val factor: Long = 2500L,
  val left: Long = 0L,
  val reps: Long = 0L,
  val lapses: Int = 0,
  val lastReviewSecs: Long = 0L,
  val stability: Double? = null,
  val difficulty: Double? = null,
  val retention: Double? = null,
  val decay: Double? = null,
  val originalDeckId: Long = 0L,
  val front: String = "front $id",
  val back: String = "back $id",
)

data class FakeDeck(
  val id: Long,
  val name: String,
  val options: String,
  /** The `deck_count` value; null leaves the column out, like an older AnkiDroid. */
  val counts: String? = null,
)

/** A card of AnkiDroid's queue for today with its button labels. */
data class FakeQueued(
  val cardId: Long,
  val labels: String = "1m, 10m, 4d, 7d",
  val buttons: Int = 4,
)

/**
 * AnkiDroid's flashcard provider over a list of cards. Card searches are evaluated term by term
 * like rslib's `sqlwriter.rs` does, so a search selects what it would in AnkiDroid. A term it
 * doesn't know fails the query.
 */
class FakeAnkiDroid : ContentProvider() {
  var decks: List<FakeDeck> = emptyList()
  var cards: List<FakeCard> = emptyList()
  var queue: List<FakeQueued> = emptyList()

  /** The collection's age, which a review's `due` counts in. */
  var today = 0L

  /** Ids that `introduced:1` and `rated:1` find. */
  var introducedToday: Set<Long> = emptySet()

  /** Off models an AnkiDroid too old to have `/cards`, whose query is null. */
  var exposeCardsEndpoint = true

  /** Off models an AnkiDroid whose cards come without their id. */
  var exposeCardIds = true

  /** Off models an AnkiDroid that can't list its decks yet (collection not set up). */
  var exposeDecks = true

  /** Off models AnkiDroid's process dying during a schedule query. */
  var answersSchedule = true

  /** Every note's type id and `\u001f`-joined field values. */
  var noteFields = 7L to "Front\u001fBack"
  var fieldNames = "Front\u001fBack"
  var noteTypeCss = ""

  /** The `limit` the bridge asked the schedule for. */
  var scheduleLimit: Int? = null

  /** Rows of searches that AnkiDroid has to render, unlike those for ids alone. */
  var renderedRows = 0
  var idSearches = 0

  override fun onCreate() = true

  override fun query(
    uri: Uri,
    projection: Array<out String>?,
    selection: String?,
    selectionArgs: Array<out String>?,
    sortOrder: String?,
  ): Cursor? =
    when (uri.pathSegments.firstOrNull()) {
      "decks" -> if (exposeDecks) deckCursor() else null
      "schedule" ->
        if (answersSchedule) scheduleCursor(selectionArgs?.firstOrNull()?.toInt() ?: 0) else null
      "cards" -> searchCursor(selection.orEmpty(), requireNotNull(projection))
      "notes" if uri.pathSegments.size == 2 ->
        MatrixCursor(arrayOf("mid", "flds")).apply {
          addRow(arrayOf<Any>(noteFields.first, noteFields.second))
        }
      "notes" -> cardCursor(uri, requireNotNull(projection))
      "models" ->
        MatrixCursor(arrayOf("field_names", "css")).apply {
          if (uri.lastPathSegment == noteFields.first.toString()) {
            addRow(arrayOf<Any>(fieldNames, noteTypeCss))
          }
        }
      else -> null
    }

  private fun deckCursor(): Cursor {
    val withCounts = decks.all { it.counts != null }
    val columns =
      listOf("deck_id", "deck_name", "options") + listOf("deck_count").filter { withCounts }
    return MatrixCursor(columns.toTypedArray()).apply {
      decks.forEach {
        addRow(listOfNotNull(it.id, it.name, it.options, it.counts.takeIf { withCounts }))
      }
    }
  }

  private fun scheduleCursor(limit: Int): Cursor {
    scheduleLimit = limit
    return MatrixCursor(arrayOf("note_id", "ord", "button_count", "next_review_times")).apply {
      queue.take(limit).forEach { queued ->
        val card = cards.single { it.id == queued.cardId }
        addRow(arrayOf<Any>(card.noteId, card.ord, queued.buttons, queued.labels))
      }
    }
  }

  private fun cardCursor(uri: Uri, columns: Array<out String>): Cursor {
    val (noteId, ord) = uri.pathSegments[1].toLong() to uri.pathSegments[3].toInt()
    val known = columns.filter { exposeCardIds || it != "_id" }.toTypedArray()
    return rows(cards.filter { it.noteId == noteId && it.ord == ord }, known)
  }

  private fun searchCursor(search: String, columns: Array<out String>): Cursor? {
    if (!exposeCardsEndpoint) return null
    val matches = AnkiSearch(search, today, introducedToday)
    val found = cards.filter(matches::matches)
    if (columns.contentEquals(arrayOf("_id"))) idSearches++ else renderedRows += found.size
    return rows(found, columns)
  }

  private fun rows(found: List<FakeCard>, columns: Array<out String>) =
    MatrixCursor(columns).apply {
      found.forEach { card -> addRow(columns.map { value(card, it) }) }
    }

  private fun value(card: FakeCard, column: String): Any? =
    when (column) {
      "_id" -> card.id
      "note_id" -> card.noteId
      "ord" -> card.ord
      "question" -> card.front
      "answer" -> card.back
      "queue" -> card.queue
      "type" -> card.type
      "due" -> card.due
      "interval" -> card.interval
      "left" -> card.left
      "sm2_factor" -> card.factor
      "reps" -> card.reps
      "lapses" -> card.lapses
      "last_review_time_secs" -> card.lastReviewSecs
      "fsrs_stability" -> card.stability
      "fsrs_difficulty" -> card.difficulty
      "fsrs_desired_retention" -> card.retention
      "fsrs_decay" -> card.decay
      "deck_id" -> card.deckId
      "original_deck_id" -> card.originalDeckId
      else -> throw UnsupportedOperationException("unknown column $column")
    }

  override fun getType(uri: Uri): String? = null

  override fun insert(uri: Uri, values: ContentValues?): Uri? = null

  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

  override fun update(
    uri: Uri,
    values: ContentValues?,
    selection: String?,
    selectionArgs: Array<out String>?,
  ): Int = 0
}

/** The part of Anki's search syntax the bridge uses. */
private class AnkiSearch(search: String, val today: Long, val introducedToday: Set<Long>) {
  private val tokens = ArrayDeque(TOKEN.findAll(search).map { it.value }.toList())
  private val expression = either().also { check(tokens.isEmpty()) { "left over in '$search'" } }

  fun matches(card: FakeCard): Boolean = expression(card)

  private fun either(): (FakeCard) -> Boolean {
    val options = mutableListOf(all())
    while (tokens.firstOrNull() == "or") {
      tokens.removeFirst()
      options += all()
    }
    return { card -> options.any { it(card) } }
  }

  private fun all(): (FakeCard) -> Boolean {
    val terms = buildList { while (tokens.firstOrNull() !in setOf(null, "or", ")")) add(one()) }
    return { card -> terms.all { it(card) } }
  }

  private fun one(): (FakeCard) -> Boolean =
    when (val token = tokens.removeFirst()) {
      "-" -> one().let { term -> { card -> !term(card) } }
      "(" -> either().also { check(tokens.removeFirst() == ")") }
      else -> { card ->
        matches(token, card)
      }
    }

  private fun matches(term: String, card: FakeCard): Boolean {
    val ids by lazy { term.substringAfter(':').split(',').map { it.toLong() }.toSet() }
    return when {
      term.startsWith("prop:") -> matchesProperty(term, card)
      term.startsWith("cid:") -> card.id in ids
      term.startsWith("nid:") -> card.noteId in ids
      term.startsWith("did:") -> card.deckId in ids || card.originalDeckId in ids
      term == "deck:filtered" -> card.originalDeckId != 0L
      term == "introduced:1" || term == "rated:1" -> card.id in introducedToday
      // Any card graded at all, as the fakes hold no review log and no older reviews.
      term == "rated:30" -> card.reps > 0 || card.lastReviewSecs > 0
      term == "is:new" -> card.type == 0
      term == "is:learn" -> card.type == 1 || card.type == 3
      term == "is:review" -> card.type == 2 || card.type == 3
      term == "is:suspended" -> card.queue == -1
      term == "is:buried" -> card.queue == -2 || card.queue == -3
      else -> throw UnsupportedOperationException("unknown search term $term")
    }
  }

  private fun matchesProperty(term: String, card: FakeCard): Boolean {
    val (name, operator, bound) = requireNotNull(PROPERTY.matchEntire(term)) { term }.destructured
    val value =
      when (name) {
        "due" -> dueIn(card)
        "pos" -> card.due.takeIf { card.type == 0 }
        "s" -> return card.stability != null
        else -> throw UnsupportedOperationException("unknown property $name")
      } ?: return false
    return when (operator) {
      "<=" -> value <= bound.toLong()
      ">=" -> value >= bound.toLong()
      "<" -> value < bound.toLong()
      ">" -> value > bound.toLong()
      else -> value == bound.toLong()
    }
  }

  private fun dueIn(card: FakeCard): Long? =
    when (card.queue) {
      2,
      3 -> card.due - today
      1 -> 0L
      else -> null
    }

  private companion object {
    val TOKEN = Regex("[()]|-(?=[(a-z])|[^\\s()]+")
    val PROPERTY = Regex("prop:([a-z]+)(<=|>=|<|>|=)(-?\\d+)")
  }
}
