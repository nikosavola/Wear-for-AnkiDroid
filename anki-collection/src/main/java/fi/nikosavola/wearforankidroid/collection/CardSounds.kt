package fi.nikosavola.wearforankidroid.collection

/** The recordings in a card's HTML, by the name that they have in Anki's media. */
object CardSounds {
  private val TAG = Regex("""\[sound:(.*?)]""")
  // What a {{tts}} field speaks can have a tag inside it, which Anki doesn't play.
  private val SPOKEN = Regex("""\[anki:tts.*?\[/anki:tts]""", RegexOption.DOT_MATCHES_ALL)

  private fun withoutSpoken(html: String) = SPOKEN.replace(html) { TAG.replace(it.value, "") }

  // Anki uses the same tag for videos.
  private val VIDEOS = setOf("avi", "flv", "m4v", "mkv", "mov", "mp4", "mpeg", "mpg", "ogv", "wmv")

  fun names(html: String): Set<String> =
    TAG.findAll(withoutSpoken(html)).mapNotNull { nameIn(it.groupValues[1]) }.toSet()

  /** [replacement] gets null for one that can't be played, such as a video. */
  fun replace(html: String, replacement: (String?) -> String): String =
    TAG.replace(withoutSpoken(html)) { replacement(nameIn(it.groupValues[1])) }

  private fun nameIn(tag: String): String? =
    mediaName(tag.withoutEntities())?.takeUnless {
      it.substringAfterLast('.').lowercase() in VIDEOS
    }
}
