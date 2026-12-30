package fi.nikosavola.wearforankidroid.wear.server

import fi.nikosavola.wearforankidroid.collection.AnkiCollection
import fi.nikosavola.wearforankidroid.collection.CardPictures
import fi.nikosavola.wearforankidroid.collection.CardSounds
import fi.nikosavola.wearforankidroid.collection.Grade
import fi.nikosavola.wearforankidroid.collection.StudyCard
import fi.nikosavola.wearforankidroid.wear.PictureMarks
import fi.nikosavola.wearforankidroid.wear.SoundMarks
import uniffi.wearos_core.NoteField
import uniffi.wearos_core.ReviewSessionInterface
import uniffi.wearos_core.SessionSummary
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.reviewerSides
import uniffi.wearos_core.sideParts

/**
 * A review of [deckId] straight from the collection on the watch, where Anki's engine picks the
 * cards and schedules them. Grades go into the collection at once.
 *
 * Creating it, [answerCard], [undoLastAnswer] and [reload] block on the engine, which may be busy
 * syncing. Everything else reads what those left behind, so the UI can call it.
 */
internal class CollectionSession(
  private val collection: AnkiCollection,
  private val deckId: Long,
  private val deckName: String,
) : ReviewSessionInterface {
  private class Front(val studyCard: StudyCard, val card: WearosCard)

  /** [finished] is how many cards it took out of today's queue, buried siblings included. */
  private class Graded(val grade: Grade, val millis: Long, val finished: Int)

  private data class State(
    val cards: List<Front>,
    val remaining: Int,
    val canUndo: Boolean,
    val grades: List<Graded>,
  )

  @Volatile private var state = load(emptyList())

  @Volatile private var revealed = false

  private fun load(grades: List<Graded>): State {
    val queue = collection.queue(deckId, CARDS_AHEAD)
    val remaining = queue.remaining.run { newCards + learning + review }
    return State(
      cards = queue.cards.map { Front(it, it.toWearosCard()) },
      remaining = remaining,
      canUndo = grades.isNotEmpty() && collection.canUndoAnswer(),
      grades = grades,
    )
  }

  private fun show(next: State) {
    revealed = false
    state = next
  }

  /**
   * Reads the queue again after a sync. False when the card on screen has changed. Its answer stays
   * open if it is still first.
   */
  @Synchronized
  fun reload(): Boolean {
    val shown = getCurrentCard()
    val wasRevealed = revealed
    show(load(state.grades))
    val current = getCurrentCard()
    revealed = wasRevealed && current?.id == shown?.id
    return current == shown
  }

  override fun answerCard(ease: Int, timeTakenMs: Long) {
    answerCard(getCurrentCard()?.id ?: return, ease, timeTakenMs)
  }

  /**
   * Grades the card with the id [shown]. Fails when a sync or an undo has put another one in front
   * since the user saw it.
   */
  @Synchronized
  fun answerCard(shown: Long, ease: Int, timeTakenMs: Long) {
    val grade = Grade.entries[ease - 1]
    val now = System.currentTimeMillis()

    fun answer(): Boolean {
      val front = state.cards.firstOrNull()?.takeIf { it.card.id == shown } ?: return false
      return collection.answer(front.studyCard, grade, now, timeTakenMs)
    }
    // The engine refuses the card at first when it was busy with another deck since.
    if (!answer()) {
      reload()
      check(answer()) { "The queue changed, so the card wasn't graded" }
    }
    val before = state
    val queue = load(before.grades)
    val finished = (before.remaining - queue.remaining).coerceAtLeast(0)
    show(queue.copy(grades = before.grades + Graded(grade, timeTakenMs, finished), canUndo = true))
  }

  @Synchronized
  override fun undoLastAnswer(): WearosCard? {
    if (state.grades.isEmpty()) return null
    val undone = collection.undoAnswer()
    show(load(if (undone) state.grades.dropLast(1) else state.grades))
    return getCurrentCard().takeIf { undone }
  }

  override fun canUndo(): Boolean = state.canUndo

  override fun getCurrentCard(): WearosCard? = state.cards.firstOrNull()?.card

  override fun getDeckName(): String = deckName

  private fun done(): Int = state.grades.sumOf { it.finished }

  // Learning cards stay in the queue until they graduate, and a sync can add cards.
  override fun getTotalCards(): Int = done() + state.remaining

  override fun getProgressFraction(): Float =
    getTotalCards().let { if (it == 0) 0f else done().toFloat() / it }

  override fun getProgressString(): String = "${done()}/${getTotalCards()}"

  override fun getSummary(): SessionSummary {
    val grades = state.grades
    val times = grades.groupingBy { it.grade }.eachCount()
    return SessionSummary(
      total = grades.size,
      again = times[Grade.AGAIN] ?: 0,
      hard = times[Grade.HARD] ?: 0,
      good = times[Grade.GOOD] ?: 0,
      easy = times[Grade.EASY] ?: 0,
      // As in the core: a card left open while the watch was away says nothing about the pace.
      totalTimeMs = grades.sumOf { it.millis.coerceAtMost(MAX_COUNTED_MILLIS) },
    )
  }

  override fun isRevealed(): Boolean = revealed

  override fun revealAnswer() {
    revealed = true
  }

  override fun upcomingCards(count: UInt): List<WearosCard> =
    state.cards.drop(1).take(count.toInt()).map { it.card }

  private fun StudyCard.toWearosCard(): WearosCard {
    val fields =
      if (TYPE_ANSWER in frontHtml) {
        collection.fields(this).map { (name, value) -> NoteField(name, value) }
      } else {
        emptyList()
      }
    val sides =
      reviewerSides(frontHtml, backHtml, css, templateIndex.toUInt(), fields, drawsMasks = true)
    return WearosCard(
      id = id,
      noteId = noteId,
      ord = templateIndex,
      front = sides.front.withMarks(),
      back = sides.back.withMarks(),
      buttonCount = Grade.entries.size,
      nextReviewTimes = intervals,
    )
  }

  private companion object {
    // The one on screen and the two the review screen prepares in advance.
    const val CARDS_AHEAD = 3

    const val MAX_COUNTED_MILLIS = 60_000L

    const val TYPE_ANSWER = "[[type:"

    fun String.withMarks(): String {
      val withSounds = CardSounds.replace(this) { it?.let(SoundMarks::mark) ?: "[video]" }
      return sideParts(withSounds).joinToString("") { part ->
        CardPictures.replace(part.html) { name ->
          name?.let { PictureMarks.mark(it, part.masks) } ?: PictureMarks.placeholder
        }
      }
    }
  }
}
