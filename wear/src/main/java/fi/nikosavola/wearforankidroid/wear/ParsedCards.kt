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
    // The question as it is above the answer, with what it hides until then. Null when the back has
    // no marker, because Anki then shows only the back, which has all of a cloze card.
    val displayFrontOpen: String?,
    val cleanFrontOpen: String,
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

  /** One side as it is shown and as it is read out. */
  private class Side(html: String) {
    private val clean = PictureMarks.toPlaceholders(cleanHtml(SoundMarks.remove(html)))
    // Nothing else would show on a side with only a recording or a {{tts}} field. Cards from the
    // phone still have the tag of the sound, which isn't on the watch.
    private val onlyHeard =
      clean.isBlank() &&
        ("[sound:" in html || SPOKEN in html || SoundMarks.names(html).isNotEmpty())

    val display = if (onlyHeard) SoundMarks.placeholder else htmlForDisplay(SoundMarks.remove(html))
    val spoken =
      if (onlyHeard) {
        SPOKEN.findAll(html).joinToString(" ") { cleanHtml(it.groupValues[1]) }.ifBlank { display }
      } else {
        clean
      }
  }

  // What {{tts}} becomes.
  private val SPOKEN = Regex("""\[anki:tts[^]]*](.*?)\[/anki:tts]""", RegexOption.DOT_MATCHES_ALL)

  private fun parse(card: WearosCard): ParsedCard {
    val answer = answerHtml(card.back)
    val front = Side(questionHtml(card.front))
    val open = Side(card.front)
    val back = Side(answer)
    return ParsedCard(
      answerBack = SoundMarks.remove(answer),
      typeExpected = typeAnswerExpected(card.back),
      displayFront = front.display,
      displayBack = back.display,
      cleanFront = front.spoken,
      cleanBack = back.spoken,
      displayFrontOpen = open.display.takeIf { answer != card.back },
      cleanFrontOpen = open.spoken,
      frontSounds = SoundMarks.names(card.front),
      backSounds = SoundMarks.names(if (answer == card.back) withoutQuestion(card) else answer),
    )
  }

  // Without a marker for the answer the question can be in the back, and isn't played again. On a
  // cloze card the back has another text, whose recordings Anki plays again.
  private fun withoutQuestion(card: WearosCard) = card.back.replaceFirst(card.front, "")
}
