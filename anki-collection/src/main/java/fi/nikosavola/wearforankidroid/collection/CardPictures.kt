package fi.nikosavola.wearforankidroid.collection

import android.net.Uri
import java.text.Normalizer

/** The pictures in a card's HTML, by the name that they have in Anki's media. */
object CardPictures {
  private val TAG = Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE)
  private val SOURCE =
    Regex("""\ssrc\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+))""", RegexOption.IGNORE_CASE)
  private val ENTITIES =
    listOf("&quot;" to "\"", "&#39;" to "'", "&lt;" to "<", "&gt;" to ">", "&amp;" to "&")

  fun names(html: String): Set<String> = TAG.findAll(html).mapNotNull { nameIn(it.value) }.toSet()

  /** [replacement] gets null for a picture that isn't in Anki's media, such as one on the web. */
  fun replace(html: String, replacement: (String?) -> String): String =
    TAG.replace(html) { replacement(nameIn(it.value)) }

  private fun nameIn(tag: String): String? {
    val source =
      SOURCE.find(tag)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() } ?: return null
    val unescaped = ENTITIES.fold(source) { text, (entity, char) -> text.replace(entity, char) }
    if (unescaped.startsWith("data:", ignoreCase = true)) return null
    // A name with a percent sign of its own may not be an encoded one.
    val name = Uri.decode(unescaped).takeUnless { '\uFFFD' in it } ?: unescaped
    return Normalizer.normalize(name, Normalizer.Form.NFC).takeUnless { '/' in it }
  }
}
