package fi.nikosavola.wearforankidroid.collection

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncServerUrlTest {
  private fun parsed(typed: String): String? =
    (SyncServerUrl.parse(typed) as? SyncServerUrl.Parsed.Valid)?.url?.value

  @Test
  fun `an address without a scheme gets https, or http on a home network`() {
    assertEquals("https://anki.example.org/", parsed(" anki.example.org "))
    assertEquals("http://192.168.1.5:8080/", parsed("192.168.1.5:8080"))
    assertEquals("http://nas:8080/", parsed("nas:8080"))
    assertEquals("http://pi.local/", parsed("pi.local"))
  }

  @Test
  fun `paths end in exactly one slash`() {
    assertEquals("https://example.org/anki/", parsed("https://example.org/anki"))
    assertEquals("https://example.org/anki/", parsed("HTTPS://Example.org/anki//"))
  }

  @Test
  fun `AnkiWeb is refused under every name`() {
    for (typed in
      listOf("ankiweb.net", "https://sync.ankiweb.net/", "sync12.AnkiWeb.net", "ankiweb.net.")) {
      assertEquals(SyncServerUrl.Parsed.AnkiWeb, SyncServerUrl.parse(typed))
    }
    assertEquals("https://notankiweb.net/", parsed("notankiweb.net"))
  }

  @Test
  fun `anything that is not a plain web address is refused`() {
    for (typed in
      listOf("", "  ", "ftp://example.org", "https://", "https://a:b@example.org", "a b.org")) {
      assertEquals(typed, SyncServerUrl.Parsed.Malformed, SyncServerUrl.parse(typed))
    }
  }

  @Test
  fun `only http counts as unencrypted`() {
    assertTrue((SyncServerUrl.parse("nas") as SyncServerUrl.Parsed.Valid).url.isUnencrypted)
    assertFalse(
      (SyncServerUrl.parse("example.org") as SyncServerUrl.Parsed.Valid).url.isUnencrypted,
    )
  }
}
