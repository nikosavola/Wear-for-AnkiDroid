package fi.nikosavola.wearforankidroid.collection

import org.junit.Assert.assertEquals
import org.junit.Test

class CardSoundsTest {
  private fun namesIn(html: String) = CardSounds.names(html).toList()

  @Test
  fun `names are read the way Anki reads them`() {
    assertEquals(listOf("a b.mp3", "R&D.ogg"), namesIn("[sound:a b.mp3] x [sound:R&amp;D.ogg]"))
    // Unlike a picture's, it isn't encoded.
    assertEquals(listOf("a%20b.mp3"), namesIn("[sound:a%20b.mp3]"))
    assertEquals(listOf("k\u00e4rki.mp3"), namesIn("[sound:ka\u0308rki.mp3]"))
    assertEquals(
      emptyList<String>(),
      namesIn("sound: a.mp3 [sound:] [sound:../a.mp3] [sound:a.mp3"),
    )
  }

  @Test
  fun `videos and what a spoken field contains aren't played`() {
    assertEquals(emptyList<String>(), namesIn("[sound:clip.MP4]"))
    val spoken = "[anki:tts lang=en_US]hi\n[sound:a.mp3][/anki:tts]hi [sound:b.mp3]"
    assertEquals(listOf("b.mp3"), namesIn(spoken))
    assertEquals(
      "[anki:tts lang=en_US]hi\n[/anki:tts]hi <b.mp3>",
      CardSounds.replace(spoken) { "<$it>" },
    )
    assertEquals("a null", CardSounds.replace("a [sound:clip.mp4]") { "$it" })
  }
}
