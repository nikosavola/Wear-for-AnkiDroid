package fi.nikosavola.architecture

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two apps share no code for the names they use on the Data Layer, and Play services drops an
 * event whose path the receiver's manifest doesn't list, without a word in either log.
 */
class WearLinkTest {
  private val root =
    generateSequence(File("").absoluteFile) { it.parentFile }
      .first { File(it, "settings.gradle.kts").exists() }

  private class App(folder: File) {
    private val sources =
      File(folder, "src/main/java")
        .walk()
        .filter { it.extension == "kt" }
        .joinToString("\n") { it.readText() }

    /** Every quoted Data Layer path, without its trailing slash. */
    val paths = PATH.findAll(sources).map { it.groupValues[1] }.toSet()

    /** The keys of the values inside the items. */
    val keys = KEY.findAll(sources).map { it.groupValues[1] }.toSet()

    val capabilitiesLookedFor = CAPABILITY.findAll(sources).map { it.value }.toSet()

    val capabilities =
      CAPABILITY.findAll(File(folder, "src/main/res/values/wear.xml").readText())
        .map { it.value }
        .toSet()

    val listensTo =
      PREFIX.findAll(File(folder, "src/main/AndroidManifest.xml").readText())
        .map { it.groupValues[1] }
        .toSet()
  }

  private val phone = App(File(root, "phone"))
  private val watch = App(File(root, "wear"))

  @Test
  fun `both apps know every path`() {
    assertTrue("found ${phone.paths}", phone.paths.size >= 8)
    assertEquals(phone.paths, watch.paths)
  }

  @Test
  fun `each path wakes the app it is meant for`() {
    // The phone reads the text size when it draws, so no event is needed.
    val unheard = phone.paths - phone.listensTo - watch.listensTo - "/text_scale"
    assertEquals(emptySet<String>(), unheard)
    assertEquals(emptySet<String>(), phone.listensTo intersect watch.listensTo)
  }

  @Test
  fun `the watch reads every value the phone sends and the other way around`() {
    // Only there to make a repeated item differ, or for the sender itself.
    val unread = setOf("synced_at", "content_key")
    assertEquals(phone.keys - unread, watch.keys - unread)
  }

  @Test
  fun `each app advertises the capability that the other looks for`() {
    assertEquals(phone.capabilities, watch.capabilitiesLookedFor)
    assertEquals(watch.capabilities, phone.capabilitiesLookedFor)
  }

  private companion object {
    val CAPABILITY = Regex("anki_wear_[a-z]+")
    val PATH =
      Regex(
        "\"(/(?:decks|due_batch|card_image|answers|clear_answers|unplaced_answers|text_scale" +
          "|request_[a-z]+))/?\"",
      )
    val KEY =
      Regex(
        "\"((?:batch|decks_proto|answers|image)_(?:asset|bytes)|percent|synced_at" +
          "|content_key)\"",
      )
    val PREFIX = Regex("android:pathPrefix=\"([^\"]+)\"")
  }
}
