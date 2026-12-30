package fi.nikosavola.wearforankidroid.wear

import android.util.LruCache
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.answerHtml
import uniffi.wearos_core.cleanHtml
import uniffi.wearos_core.htmlForDisplay
import uniffi.wearos_core.questionHtml
import uniffi.wearos_core.typeAnswerExpected

/**
 * The per-card strings the review screen renders: the Rust HTML passes (answer split, display HTML,
 * plain text) for one card, parsed once. Upcoming cards are parsed in the background so the frame
 * that shows a card only swaps already-built strings; a cache miss parses inline. The Rust
 * functions are pure, so a background thread is safe.
 */
internal object ParsedCards {
  // The current card plus the next couple, mirroring the bitmap cache. Keyed by the card's text, so
  // a card edited on the phone is parsed again.
  private const val MAX_ENTRIES = 6

  private val cache = LruCache<Pair<String, String>, ParsedCard>(MAX_ENTRIES)

  internal data class ParsedCard(
    val answerBack: String,
    val typeExpected: String?,
    val displayFront: String,
    val displayBack: String,
    val cleanFront: String,
    val cleanBack: String,
    val frontSounds: Set<String>,
    val backSounds: Set<String>,
  )

  /** The card's parsed strings, parsing them now on a miss (the first card of a session). */
  fun parsed(card: WearosCard): ParsedCard {
    val key = card.front to card.back
    return cache.get(key) ?: parse(card).also { cache.put(key, it) }
  }

  /** Parse the cards the queue will show next. */
  fun prefetch(cards: List<WearosCard>) {
    cards.forEach(::parsed)
  }

  private fun parse(card: WearosCard): ParsedCard {
    val front = SoundMarks.remove(questionHtml(card.front))
    val backWithSounds = answerHtml(card.back)
    val answerBack = SoundMarks.remove(backWithSounds)
    val frontSounds = SoundMarks.names(card.front)
    val backSounds = SoundMarks.names(backWithSounds)
    val cleanFront = PictureMarks.toPlaceholders(cleanHtml(front))
    val cleanBack = PictureMarks.toPlaceholders(cleanHtml(answerBack))
    // Nothing else would show on a side with only a recording.
    val onlySoundInFront = cleanFront.isBlank() && hasSound(card.front)
    val onlySoundInBack = cleanBack.isBlank() && hasSound(backWithSounds)
    return ParsedCard(
      answerBack = answerBack,
      typeExpected = typeAnswerExpected(card.back),
      displayFront = if (onlySoundInFront) SoundMarks.placeholder else htmlForDisplay(front),
      displayBack = if (onlySoundInBack) SoundMarks.placeholder else htmlForDisplay(answerBack),
      cleanFront = if (onlySoundInFront) SoundMarks.placeholder else cleanFront,
      cleanBack = if (onlySoundInBack) SoundMarks.placeholder else cleanBack,
      frontSounds = frontSounds,
      // Without a marker for the answer, the back still has the question in it.
      backSounds = if (backWithSounds == card.back) backSounds - frontSounds else backSounds,
    )
  }

  // Cards from the phone still have the tag of the sound, which isn't on the watch.
  private fun hasSound(html: String) = "[sound:" in html || SoundMarks.names(html).isNotEmpty()
}
