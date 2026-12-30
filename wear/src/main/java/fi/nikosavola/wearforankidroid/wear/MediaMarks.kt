package fi.nikosavola.wearforankidroid.wear

import android.net.Uri

/**
 * Marks in a card's text where its files go. The core takes the tags of pictures and sounds out of
 * the HTML, but leaves the characters [start] and [end] alone, which Unicode keeps out of any text
 * for uses like this. [placeholder] is what is shown and read out for a file that isn't there.
 */
internal sealed class MediaMarks(
  private val start: Char,
  private val end: Char,
  val placeholder: String,
) {
  private val mark = Regex("$start([^$end]*)$end")

  // Encoded, so that a name can't look like a tag or an entity.
  fun mark(name: String): String = "$start${Uri.encode(name)}$end"

  fun find(text: CharSequence): Sequence<Pair<IntRange, String>> =
    mark.findAll(text).map { it.range to Uri.decode(it.groupValues[1]) }

  /** In the order they come in. */
  fun names(text: CharSequence): Set<String> = find(text).map { it.second }.toSet()

  fun toPlaceholders(text: String): String = mark.replace(text, placeholder)

  fun remove(text: String): String = mark.replace(text, "")
}

/** What it marks is the name of a picture, which can have masks after it. */
internal data object PictureMarks : MediaMarks('\uFDD0', '\uFDD1', "[picture]") {
  // Anki takes it out of names.
  private const val BEFORE_MASKS = '\n'

  /** [masks] is how the core describes what covers the picture. */
  fun mark(name: String, masks: String): String =
    mark(if (masks.isEmpty()) name else name + BEFORE_MASKS + masks)

  fun nameIn(picture: String): String = picture.substringBefore(BEFORE_MASKS)

  fun masksIn(picture: String): String = picture.substringAfter(BEFORE_MASKS, "")
}

internal data object SoundMarks : MediaMarks('\uFDD2', '\uFDD3', "[sound]")
