package fi.nikosavola.wearforankidroid.collection

import com.sun.net.httpserver.HttpServer
import fi.nikosavola.wearforankidroid.synctest.SyncServerRule
import java.io.File
import java.net.InetSocketAddress
import net.ankiweb.rsdroid.testing.RustBackendLoader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The watch's collection against Anki's own server and a second client. */
@RunWith(RobolectricTestRunner::class)
class AnkiCollectionSyncTest {
  private val folder = TemporaryFolder()
  private val server = SyncServerRule { folder.root }

  @get:Rule val rules: RuleChain = RuleChain.outerRule(folder).around(server)

  private val watch by lazy {
    AnkiCollection.open(File(folder.root, "watch"), RustBackendLoader::ensureSetup)
  }

  @After
  fun closeWatch() {
    if (System.getenv("ANKI_PYTHON") != null) watch.close()
  }

  private fun signIn(): SyncAccount =
    (watch.signIn(server.url, "user", "pass") as SignInOutcome.SignedIn).account

  private fun signInToSeededServer(): SyncAccount {
    server.client("seed")
    val account = signIn()
    assertEquals(SyncOutcome.Synced(downloadedAll = true), watch.sync(account))
    return account
  }

  private fun deck(name: String): DeckCounts =
    watch.decks(System.currentTimeMillis() / 1000).first { it.name == name }

  private fun gradeNext(deckId: Long, grade: Grade, atMillis: Long): StudyCard {
    val card = watch.queue(deckId, 1).cards.single()
    watch.answer(card, grade, atMillis, tookMillis = 4_000)
    return card
  }

  @Test
  fun `the first sync downloads the decks and their cards`() {
    signInToSeededServer()

    assertEquals(5, deck("Languages::Japanese").newCards)
    assertEquals(5, deck("Languages").newCards)
    val card = watch.queue(deck("Languages").id, 2).cards.first()
    assertTrue(card.frontHtml, "front 1" in card.frontHtml)
    assertTrue(card.backHtml, "back 1" in card.backHtml)
    assertEquals(listOf("<1m", "<6m", "<10m"), card.intervals.take(3))
    // Anki spreads the easy interval over a few days.
    assertTrue(card.intervals.last(), Regex("[345]d").matches(card.intervals.last()))
    val cloze = watch.queue(deck("Science").id, 1).cards.single()
    assertTrue(cloze.frontHtml, "[...]" in cloze.frontHtml)
  }

  @Test
  fun `reviews reach the server with their own time, and undone ones don't`() {
    val account = signInToSeededServer()
    val deckId = deck("Languages").id
    val now = System.currentTimeMillis()

    val first = gradeNext(deckId, Grade.EASY, now - 60_000)
    gradeNext(deckId, Grade.AGAIN, now - 30_000)
    assertTrue(watch.undoAnswer())
    val second = gradeNext(deckId, Grade.GOOD, now - 10_000)
    assertEquals(SyncOutcome.Synced(downloadedAll = false), watch.sync(account))

    val reviews = server.dump().getJSONArray("reviews")
    assertEquals(2, reviews.length())
    assertEquals(
      listOf(first.id to 4, second.id to 3),
      List(2) { reviews.getJSONArray(it).let { row -> row.getLong(1) to row.getInt(2) } },
    )
    assertEquals(now - 60_000, reviews.getJSONArray(0).getLong(0))
    assertEquals(4_000, reviews.getJSONArray(0).getInt(3))
    assertFalse(watch.undoAnswer())
  }

  @Test
  fun `only an answer can be undone, not the choice of a deck after a sync`() {
    val account = signInToSeededServer()
    gradeNext(deck("Languages").id, Grade.EASY, System.currentTimeMillis())
    assertTrue(watch.canUndoAnswer())
    watch.sync(account)

    watch.queue(deck("Science").id, 1)

    assertFalse(watch.canUndoAnswer())
    assertFalse(watch.undoAnswer())
    gradeNext(deck("Science").id, Grade.GOOD, System.currentTimeMillis())
    assertTrue(watch.undoAnswer())
    assertFalse(watch.canUndoAnswer())
  }

  @Test
  fun `a card added elsewhere arrives without losing the watch's reviews`() {
    val account = signInToSeededServer()
    gradeNext(deck("Languages").id, Grade.EASY, System.currentTimeMillis())
    server.client("add")

    assertEquals(SyncOutcome.Synced(downloadedAll = false), watch.sync(account))

    assertEquals(5, deck("Languages").newCards)
    val dump = server.dump()
    assertEquals(7, dump.getJSONArray("cards").length())
    assertEquals(1, dump.getJSONArray("reviews").length())
  }

  @Test
  fun `a change that can't be merged is left for the user to decide`() {
    val account = signInToSeededServer()
    gradeNext(deck("Languages").id, Grade.EASY, System.currentTimeMillis())
    server.client("reset")

    assertEquals(SyncOutcome.NeedsServerCopy, watch.sync(account))
    assertEquals(4, deck("Languages").newCards)
    assertEquals(0, server.dump().getJSONArray("reviews").length())

    assertEquals(SyncOutcome.Synced(downloadedAll = true), watch.replaceWithServerCopy(account))
    assertEquals(5, deck("Languages").newCards)
  }

  @Test
  fun `the counts change next when a learning card comes due, or with the day`() {
    val account = signInToSeededServer()
    val now = System.currentTimeMillis()
    val nowSeconds = now / 1000
    val dayEnd = watch.comingUp(nowSeconds).countsChangeSeconds
    assertTrue("$dayEnd", dayEnd in nowSeconds..nowSeconds + 86_400)
    assumeTrue("Too close to the end of Anki's day", dayEnd - nowSeconds > 2 * 3_600)
    assertEquals(0, watch.reviewedToday())

    server.client("hours")
    watch.sync(account)
    val first = gradeNext(deck("Languages").id, Grade.AGAIN, now)
    val later = watch.comingUp(nowSeconds)

    // An hour and up to 5 random minutes, less the 20 that Anki shows a card early.
    val minutes = (later.countsChangeSeconds - nowSeconds) / 60
    assertTrue("$minutes", minutes in 38..45)
    assertEquals(listOf(deck("Languages::Japanese").id), later.learning.map { it.deckId })
    assertEquals(1, watch.reviewedToday())

    // Also after a review in another deck.
    val second = gradeNext(deck("Science").id, Grade.AGAIN, now)
    val both = watch.comingUp(nowSeconds).learning
    assertEquals(2, both.size)
    assertNotEquals(first.id, second.id)
    // At the time it gives, the card is counted and no longer coming up. A second before, neither.
    val change = watch.comingUp(nowSeconds).countsChangeSeconds
    val counted = { at: Long -> watch.decks(at).sumOf { it.learning } }
    assertTrue(counted(change) > counted(change - 1))
    assertEquals(both.size, watch.comingUp(change - 1).learning.size)
    assertTrue(watch.comingUp(change).learning.size < both.size)
  }

  @Test
  fun `a card that comes again tomorrow doesn't hide one that comes in an hour`() {
    val account = signInToSeededServer()
    val nowSeconds = System.currentTimeMillis() / 1000
    val dayEnd = watch.comingUp(nowSeconds).countsChangeSeconds
    assumeTrue("Too close to the end of Anki's day", dayEnd - nowSeconds > 2 * 3_600)
    server.client("hours")
    watch.sync(account)
    // An hour, and then a day.
    gradeNext(deck("Languages").id, Grade.GOOD, nowSeconds * 1000)
    gradeNext(deck("Languages").id, Grade.AGAIN, nowSeconds * 1000)

    assertEquals(1, watch.comingUp(nowSeconds).learning.size)
  }

  @Test
  fun `an address that sends the sign-in elsewhere is told from no answer at all`() {
    val proxy = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    proxy.createContext("/") {
      it.responseHeaders["Location"] = "${server.url.value}sync/hostKey"
      it.sendResponseHeaders(301, -1)
      it.close()
    }
    proxy.start()

    fun reasonAt(port: Int): SyncOutcome.Reason {
      val url = SyncServerUrl.parse("http://127.0.0.1:$port") as SyncServerUrl.Parsed.Valid
      return (watch.signIn(url.url, "user", "pass") as SignInOutcome.Failed).reason
    }
    val port = proxy.address.port
    assertEquals(SyncOutcome.Reason.OTHER, reasonAt(port))

    proxy.stop(0)
    assertEquals(SyncOutcome.Reason.NETWORK, reasonAt(port))
  }

  @Test
  fun `an empty server is reported until another app fills it`() {
    val account = signIn()
    assertEquals(SyncOutcome.ServerEmpty, watch.sync(account))

    server.client("seed")

    assertEquals(SyncOutcome.Synced(downloadedAll = true), watch.sync(account))
    assertEquals(5, deck("Languages").newCards)
  }

  @Test
  fun `a wiped server is not filled from the watch`() {
    val account = signInToSeededServer()
    server.client("wipe", "wiper")

    assertEquals(SyncOutcome.ServerEmpty, watch.sync(account))

    assertEquals(0, server.dump().getJSONArray("cards").length())
    assertEquals(5, deck("Languages").newCards)
  }

  @Test
  fun `wrong passwords, old keys and dead servers are told apart`() {
    assertEquals(SignInOutcome.WrongPassword, watch.signIn(server.url, "user", "nope"))
    val expired = SyncAccount(server.url, "user", "0123456789abcdef")
    assertEquals(
      SyncOutcome.Reason.SIGNED_OUT,
      (watch.sync(expired) as SyncOutcome.Failed).reason,
    )
    val nowhere = (SyncServerUrl.parse("http://127.0.0.1:9") as SyncServerUrl.Parsed.Valid).url
    assertEquals(
      SyncOutcome.Reason.NETWORK,
      (watch.signIn(nowhere, "user", "pass") as SignInOutcome.Failed).reason,
    )
  }
}
