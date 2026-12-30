package fi.nikosavola.wearforankidroid.collection

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CardPicturesTest {
  private fun nameOf(source: String) = CardPictures.names("a <img class=x src=$source> b").toList()

  @Test
  fun `a name is read the way Anki writes it`() {
    assertEquals(listOf("map.png"), nameOf("map.png"))
    assertEquals(listOf("a b.png"), nameOf("'a b.png'"))
    assertEquals(listOf("a b.png"), nameOf("\"a%20b.png\""))
    assertEquals(listOf("R&D \"x\".png"), nameOf("\"R&amp;D &quot;x&quot;.png\""))
    assertEquals(listOf("50% off.png"), nameOf("\"50% off.png\""))
    // One letter, although macOS writes it as two.
    assertEquals(listOf("k\u00e4rki.png"), nameOf("\"ka\u0308rki.png\""))
  }

  @Test
  fun `pictures from elsewhere have no name`() {
    assertEquals(emptyList<String>(), nameOf("\"https://example.com/a.png\""))
    assertEquals(emptyList<String>(), nameOf("\"data:image/png;base64,AAAA\""))
    assertEquals(emptySet<String>(), CardPictures.names("<img data-src=\"a.png\"> <img>"))
  }

  @Test
  fun `a tag ends where a browser ends it`() {
    assertEquals(
      "a [a.png] b",
      CardPictures.replace("a <img alt=\"5 > 3\" src='a.png'> b") { "[$it]" },
    )
    assertEquals("a [a.png] b", CardPictures.replace("a <img src='a.png' title=5\"> b") { "[$it]" })
    val drawn = "<img src=\"data:image/png;base64,${"A".repeat(2_000_000)}\">"
    assertEquals("[null]", CardPictures.replace(drawn) { "[$it]" })
  }

  @Test
  fun `each picture is replaced where it is`() {
    val html = "one <IMG SRC='a.png'> two <img src=\"http://x.org/b.png\" /> three"

    assertEquals("one [a.png] two [null] three", CardPictures.replace(html) { "[$it]" })
    assertEquals("one \$1 two \$1 three", CardPictures.replace(html) { "\$1" })
  }
}
