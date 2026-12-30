package fi.nikosavola.wearforankidroid.collection

import java.text.Normalizer

/** The names of the files that cards need. */
data class CardMedia(val pictures: Set<String> = emptySet(), val sounds: Set<String> = emptySet()) {
  operator fun plus(other: CardMedia): CardMedia =
    CardMedia(pictures + other.pictures, sounds + other.sounds)
}

private val ENTITIES =
  listOf(
    "&quot;" to "\"",
    "&#39;" to "'",
    "&nbsp;" to "\u00A0",
    "&lt;" to "<",
    "&gt;" to ">",
    "&amp;" to "&",
  )

internal fun String.withoutEntities(): String =
  ENTITIES.fold(this) { text, (entity, char) -> text.replace(entity, char) }

/** As Anki stores [name], or null when it isn't one of a file in its media. */
internal fun mediaName(name: String): String? =
  Normalizer.normalize(name, Normalizer.Form.NFC).takeUnless { it.isEmpty() || '/' in it }
