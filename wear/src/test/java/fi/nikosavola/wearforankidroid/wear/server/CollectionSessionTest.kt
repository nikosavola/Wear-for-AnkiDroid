package fi.nikosavola.wearforankidroid.wear.server

import anki.notes.Note
import com.google.protobuf.ByteString
import fi.nikosavola.wearforankidroid.collection.AnkiCollection
import fi.nikosavola.wearforankidroid.wear.ParsedCards
import fi.nikosavola.wearforankidroid.wear.PictureMarks
import java.io.File
import net.ankiweb.rsdroid.Backend
import net.ankiweb.rsdroid.testing.RustBackendLoader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uniffi.wearos_core.MaskKind
import uniffi.wearos_core.occlusionMasks

/** Reviews a collection made by Anki's engine, through the interface the review screen uses. */
@RunWith(RobolectricTestRunner::class)
class CollectionSessionTest {
  @get:Rule val folder = TemporaryFolder()

  private lateinit var collection: AnkiCollection

  @Before
  fun openCollection() {
    RustBackendLoader.ensureSetup()
    Backend().use { engine ->
      engine.openCollection(File(folder.root, "collection.anki2").path)
      engine.addCard("Basic", "one", "first")
      engine.addCard("Basic", "<img src=cat.jpg>", "a cat")
      engine.addCard("Basic (type in the answer)", "three", "typed")
      val other = engine.newDeck().toBuilder().setName("Other").build()
      engine.addDeck(other)
      engine.closeCollection(false)
    }
    collection = AnkiCollection.open(folder.root, RustBackendLoader::ensureSetup)
  }

  @After fun closeCollection() = collection.close()

  private fun Backend.addCard(type: String, vararg fields: String) {
    val typeId = getNotetypeIdByName(type)
    addNote(Note.newBuilder().setNotetypeId(typeId).addAllFields(fields.toList()).build(), DECK)
  }

  private fun addCards(vararg cards: Pair<String, String>) = addCards { engine ->
    cards.forEach { (front, back) -> engine.addCard("Basic", front, back) }
  }

  private fun addCards(add: (Backend) -> Unit) {
    collection.close()
    Backend().use { engine ->
      engine.openCollection(File(folder.root, "collection.anki2").path)
      add(engine)
      engine.closeCollection(false)
    }
    collection = AnkiCollection.open(folder.root, RustBackendLoader::ensureSetup)
  }

  private fun session() = CollectionSession(collection, DECK, "Default")

  @Test
  fun `cards come with their sides and button labels`() {
    val session = session()

    val card = requireNotNull(session.getCurrentCard())
    assertTrue(card.front, "one" in card.front)
    assertTrue(card.back, "first" in card.back)
    assertEquals(listOf("<1m", "<6m", "<10m"), card.nextReviewTimes.take(3))
    assertEquals("0/3", session.getProgressString())
    assertEquals(2, session.upcomingCards(2u).size)
  }

  @Test
  fun `a picture keeps its place and its name`() {
    val card = session().upcomingCards(2u).first()
    val parsed = ParsedCards.parsed(card)
    assertEquals(setOf("cat.jpg"), PictureMarks.names(parsed.displayFront))
    assertEquals("[picture]", parsed.cleanFront)
    assertEquals(emptySet<String>(), PictureMarks.names(parsed.displayBack))
  }

  @Test
  fun `only the picture of an image occlusion card has masks`() {
    val note =
      arrayOf(
        "{{c1::image-occlusion:rect:left=.1:top=.1:width=.3:height=.3:oi=1}}" +
          "{{c2::image-occlusion:ellipse:left=.5:top=.5:rx=.1:ry=.1:oi=1}}",
        "<img src=heart.png>",
        "<img src=header.png>",
        "<img src=extra.png>",
        "no comment",
      )
    addCards { engine ->
      engine.addImageOcclusionNotetype()
      engine.addCard("Image Occlusion", *note)
    }
    val session = session()
    repeat(3) { session.answerCard(4, 1_000) }

    val card = requireNotNull(session.getCurrentCard())

    fun masksIn(side: String) =
      PictureMarks.names(side).associate { picture ->
        val masks = occlusionMasks(PictureMarks.masksIn(picture))
        PictureMarks.nameIn(picture) to masks.map { it.kind }
      }
    assertEquals(
      mapOf(
        "header.png" to emptyList(),
        "heart.png" to listOf(MaskKind.ASKED, MaskKind.OTHER),
      ),
      masksIn(card.front),
    )
    assertEquals(
      mapOf(
        "header.png" to emptyList(),
        "heart.png" to listOf(MaskKind.OTHER, MaskKind.ANSWER),
        "extra.png" to emptyList(),
      ),
      masksIn(card.back),
    )
    val spoken = ParsedCards.parsed(card).cleanFront
    assertEquals(listOf("[picture]", "[picture]"), spoken.split(Regex("\\s+")))
  }

  @Test
  fun `each side has its own recordings and shows none of their names`() {
    addCards("[sound:a.mp3]" to "cat [sound:b &amp; c.mp3] <!-- [sound:d.ogg] -->")
    val session = session()
    repeat(3) { session.answerCard(4, 1_000) }

    val parsed = ParsedCards.parsed(requireNotNull(session.getCurrentCard()))

    assertEquals("[sound]" to "[sound]", parsed.displayFront to parsed.cleanFront)
    assertEquals("cat" to "cat", parsed.displayBack.trim() to parsed.cleanBack.trim())
    assertEquals(setOf("a.mp3"), parsed.frontSounds)
    assertEquals(listOf("b & c.mp3", "d.ogg"), parsed.backSounds.toList())
    assertFalse(parsed.answerBack, parsed.answerBack.any { it in '\uFDD0'..'\uFDD3' })
  }

  @Test
  fun `a card with a broken template says so and can be graded`() {
    collection.close()
    Backend().use { engine ->
      engine.openCollection(File(folder.root, "collection.anki2").path)
      val type = engine.getNotetypeLegacy(engine.getNotetypeIdByName("Basic")).toStringUtf8()
      val broken = type.replace("{{Front}}\"", "{{#Front}}{{Front}}\"")
      assertNotEquals(type, broken)
      engine.updateNotetypeLegacy(ByteString.copyFromUtf8(broken), true)
      engine.closeCollection(false)
    }
    collection = AnkiCollection.open(folder.root, RustBackendLoader::ensureSetup)
    val session = session()

    val front = ParsedCards.parsed(requireNotNull(session.getCurrentCard())).cleanFront
    session.answerCard(4, 1_000)

    assertTrue(front, "Front template has a problem" in front)
    assertEquals("1/3", session.getProgressString())
  }

  @Test
  fun `a video is named in its place`() {
    addCards("look" to "[sound:clip.MP4]")
    val session = session()
    repeat(3) { session.answerCard(4, 1_000) }

    val parsed = ParsedCards.parsed(requireNotNull(session.getCurrentCard()))

    assertEquals("[video]", parsed.cleanBack.trim())
    assertEquals(emptySet<String>(), parsed.backSounds)
  }

  @Test
  fun `a typed answer is on the back only`() {
    val card = session().upcomingCards(2u).last()
    assertFalse(card.front, "type:" in card.front)
    assertTrue(card.back, "<code id=typeans>typed</code>" in card.back)
  }

  @Test
  fun `easy finishes a card and undo brings it back unrevealed`() {
    val session = session()
    val first = session.getCurrentCard()?.id
    assertFalse(session.canUndo())
    session.revealAnswer()

    session.answerCard(4, 3_000)

    assertFalse(session.isRevealed())
    assertEquals("1/3", session.getProgressString())
    assertTrue(session.canUndo())
    assertEquals(first, session.undoLastAnswer()?.id)
    assertEquals("0/3", session.getProgressString())
    assertEquals(0, session.getSummary().total)
    assertFalse(session.canUndo())
  }

  @Test
  fun `a grade doesn't land on a card that came in front of the one on screen`() {
    val session = session()
    val shown = requireNotNull(session.getCurrentCard()).id
    session.answerCard(4, 1_000)
    val next = requireNotNull(session.getCurrentCard()).id
    session.undoLastAnswer()

    // Tapped for the next card while the undo was still busy.
    assertThrows(IllegalStateException::class.java) { session.answerCard(next, 3, 1_000) }

    assertEquals(shown, session.getCurrentCard()?.id)
    assertEquals(0, session.getSummary().total)
  }

  @Test
  fun `a card is still graded after the engine was busy with another deck`() {
    val session = session()
    val shown = requireNotNull(session.getCurrentCard()).id
    val other = collection.decks(System.currentTimeMillis() / 1000).first { it.name == "Other" }
    collection.queue(other.id, 1)

    session.answerCard(shown, 4, 1_000)

    assertEquals(1, session.getSummary().total)
  }

  @Test
  fun `a card only counts as done once it leaves the queue`() {
    val session = session()
    session.answerCard(1, 1_000)
    assertEquals("0/3", session.getProgressString())
    session.answerCard(4, 1_000)
    assertEquals("1/3", session.getProgressString())
    assertEquals(1 / 3f, session.getProgressFraction())
  }

  @Test
  fun `the queue ends once every card has graduated`() {
    val session = session()
    repeat(3) { session.answerCard(4, 1_000) }

    assertNull(session.getCurrentCard())
    assertEquals(1f, session.getProgressFraction())
    val summary = session.getSummary()
    assertEquals(3, summary.easy)
    assertEquals(3_000L, summary.totalTimeMs)
  }

  @Test
  fun `a reload keeps the answer open on the same card`() {
    val session = session()
    session.revealAnswer()
    assertTrue(session.reload())
    assertTrue(session.isRevealed())
  }

  @Test
  fun `a queue that changed meanwhile fails one grade and then goes on`() {
    val stale = session()
    session().answerCard(4, 1_000)

    assertThrows(IllegalStateException::class.java) { stale.answerCard(3, 1_000) }

    assertEquals(session().getCurrentCard()?.id, stale.getCurrentCard()?.id)
    stale.answerCard(4, 1_000)
    assertEquals(1, stale.getSummary().total)
  }

  private companion object {
    const val DECK = 1L
  }
}
