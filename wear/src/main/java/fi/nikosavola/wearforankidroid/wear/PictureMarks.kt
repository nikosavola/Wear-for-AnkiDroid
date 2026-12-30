package fi.nikosavola.wearforankidroid.wear

import android.net.Uri

/**
 * Marks in a card's text where its pictures go. The core takes the picture tags out of the HTML,
 * but leaves these characters alone, which Unicode keeps out of any text for uses like this.
 */
internal object PictureMarks {
  /** What is shown and read out for a picture that isn't there. */
  const val PLACEHOLDER = "[picture]"

  private val MARK = Regex("\uFDD0([^\uFDD1]*)\uFDD1")

  // Encoded, so that a name can't look like a tag or an entity.
  fun mark(name: String): String = "\uFDD0${Uri.encode(name)}\uFDD1"

  fun find(text: CharSequence): Sequence<Pair<IntRange, String>> =
    MARK.findAll(text).map { it.range to Uri.decode(it.groupValues[1]) }

  fun names(text: CharSequence): Set<String> = find(text).map { it.second }.toSet()

  fun toPlaceholders(text: String): String = MARK.replace(text, PLACEHOLDER)
}
