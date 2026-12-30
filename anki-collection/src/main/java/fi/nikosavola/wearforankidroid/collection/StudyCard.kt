package fi.nikosavola.wearforankidroid.collection

import anki.scheduler.QueuedCards

enum class Grade {
  AGAIN,
  HARD,
  GOOD,
  EASY,
}

data class DeckCounts(
  val id: Long,
  /** The whole path, with "::" between the levels. */
  val name: String,
  val newCards: Int,
  val learning: Int,
  val review: Int,
  /** Every card, subdecks included. */
  val totalCards: Int,
) {
  val due: Int
    get() = newCards + learning + review
}

/** A card in learning that comes due later today. */
data class LearningCard(val deckId: Long, val dueSeconds: Long)

/** [countsChangeSeconds] is when the counts change without a review or a sync. */
data class ComingUp(val learning: List<LearningCard>, val countsChangeSeconds: Long)

/** A card at the front of the queue, with what each button would do. */
class StudyCard
internal constructor(
  internal val queued: QueuedCards.QueuedCard,
  val frontHtml: String,
  val backHtml: String,
  val css: String,
  /** One label per [Grade], as Anki shows them. */
  val intervals: List<String>,
) {
  val id: Long
    get() = queued.card.id

  val noteId: Long
    get() = queued.card.noteId

  val templateIndex: Int
    get() = queued.card.templateIdx
}

data class RemainingCounts(val newCards: Int, val learning: Int, val review: Int)

data class StudyQueue(val cards: List<StudyCard>, val remaining: RemainingCounts)
