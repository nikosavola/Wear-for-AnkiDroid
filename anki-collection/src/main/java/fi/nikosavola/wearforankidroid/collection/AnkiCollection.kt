package fi.nikosavola.wearforankidroid.collection

import android.database.SQLException
import anki.card_rendering.RenderedTemplateNode
import anki.decks.DeckTreeNode
import anki.generic.Empty
import anki.scheduler.CardAnswer
import anki.scheduler.SchedulingState
import anki.scheduler.SchedulingStates
import anki.search.SortOrder
import anki.sync.FullUploadOrDownloadRequest
import anki.sync.SyncAuth
import anki.sync.SyncCollectionResponse.ChangesRequired
import anki.sync.SyncLoginRequest
import java.io.Closeable
import java.io.File
import net.ankiweb.rsdroid.Backend
import net.ankiweb.rsdroid.BackendException
import net.ankiweb.rsdroid.BackendFactory
import net.ankiweb.rsdroid.exceptions.BackendInterruptedException
import net.ankiweb.rsdroid.exceptions.BackendInvalidInputException
import net.ankiweb.rsdroid.exceptions.BackendNetworkException
import net.ankiweb.rsdroid.exceptions.BackendSyncException
import net.ankiweb.rsdroid.exceptions.BackendTemplateException

/**
 * An Anki collection on this device, run by Anki's own engine. Every call blocks, and the engine
 * runs one at a time, so a grade given during a sync waits for it.
 *
 * It never uploads a whole collection. That would replace what is on the server.
 */
class AnkiCollection private constructor(private val backend: Backend) : Closeable {
  fun decks(nowSeconds: Long): List<DeckCounts> = buildList {
    fun add(node: DeckTreeNode, parent: String) {
      val name = if (parent.isEmpty()) node.name else "$parent::${node.name}"
      add(
        DeckCounts(
          node.deckId,
          name,
          node.newCount,
          node.learnCount,
          node.reviewCount,
          node.totalIncludingChildren,
        ),
      )
      node.childrenList.forEach { add(it, name) }
    }
    backend.deckTree(nowSeconds).childrenList.forEach { add(it, "") }
  }

  /** How many cards were reviewed today, on any device that has synced. */
  fun reviewedToday(): Int = backend.searchCards("rated:1", unsorted).size

  /** The cards in learning that [decks] doesn't count yet, and when it will. */
  fun comingUp(nowSeconds: Long): ComingUp {
    val aheadSeconds = backend.getPreferences().scheduling.learnAheadSecs
    val dayEnd = backend.schedTimingToday().nextDayAt
    val later =
      backend
        .searchCards("is:learn", unsorted)
        .take(MAX_LEARNING)
        .map(backend::getCard)
        // Those on a step of a day or more have a day in place of the time.
        .filter { it.queue == QUEUE_LEARNING && it.due in nowSeconds + aheadSeconds..<dayEnd }
        .map { LearningCard(it.deckId, it.due.toLong()) }
    // It counts those due before now and the time ahead, so not yet in that very second.
    val firstShown = later.minOfOrNull { it.dueSeconds - aheadSeconds + 1 } ?: dayEnd
    return ComingUp(later, minOf(dayEnd, firstShown))
  }

  /**
   * The cards with a picture in their note or template, or also those [withSounds], that come up
   * within [days], if the order of the new ones isn't random. Doesn't touch the queue or the
   * current deck, so it can go on during a review.
   */
  fun cardsWithMedia(days: Int, withSounds: Boolean): List<Long> {
    val media = buildList {
      add("\"<img\"")
      // A bare colon would search a field.
      if (withSounds) add("\"[sound\\:\"")
      addAll(fieldsWithMedia(withSounds))
    }
    val any = media.joinToString(" OR ", "(", ")")

    fun search(which: String) = backend.searchCards("$any -is:suspended $which", byDue)

    val reviews = search("(is:learn OR prop:due<=$days)")
    val new =
      decks(System.currentTimeMillis() / MILLIS_PER_SECOND)
        .filter { it.newCards > 0 }
        .flatMap { search("is:new did:${it.id}").take(it.newCards * (days + 1)) }
    return (reviews + new).distinct()
  }

  /**
   * Finds the notes with the name of a file in a field, where the template makes it a picture or a
   * sound. One that a template has on every card would only crowd out the cards with their own.
   */
  private fun fieldsWithMedia(withSounds: Boolean): List<String> =
    backend.getNotetypeNames().flatMap { type ->
      val notetype = backend.getNotetype(type.id)
      val templates = notetype.templatesList.map { it.config }
      val media = mediaIn(templates.joinToString("") { it.qFormat + it.aFormat })
      val names = if (withSounds) media.pictures + media.sounds else media.pictures
      val used = names.mapNotNull { FIELD.find(it)?.groupValues?.last() }
      notetype.fieldsList
        .map { it.name }
        .filter { it in used }
        .map { field -> "(mid:${type.id} \"${SPECIAL.replace(field, """\\$0""")}:_*\")" }
    }

  /** What both sides of a card need. */
  fun mediaOf(cardId: Long): CardMedia = render(cardId).let { mediaIn(it.front + it.back) }

  private fun mediaIn(html: String) = CardMedia(CardPictures.names(html), CardSounds.names(html))

  private class Sides(val front: String, val back: String, val css: String)

  /** Like Anki, puts what is wrong with the card's template on both sides. */
  private fun render(cardId: Long): Sides =
    try {
      backend.renderExistingCard(cardId, false, false).let {
        Sides(it.questionNodesList.html(), it.answerNodesList.html(), it.css)
      }
    } catch (e: BackendTemplateException) {
      Sides(e.message.orEmpty(), e.message.orEmpty(), css = "")
    }

  /** The next [limit] cards of [deckId] and its subdecks, in the order Anki shows them. */
  fun queue(deckId: Long, limit: Int): StudyQueue {
    backend.setCurrentDeck(deckId)
    val queued = backend.getQueuedCards(limit, false)
    val cards =
      queued.cardsList.map { card ->
        val sides = render(card.card.id)
        StudyCard(
          queued = card,
          frontHtml = sides.front,
          backHtml = sides.back,
          css = sides.css,
          intervals = backend.describeNextStates(card.states).map { it.withoutIsolates() },
        )
      }
    return StudyQueue(
      cards,
      RemainingCounts(queued.newCount, queued.learningCount, queued.reviewCount),
    )
  }

  /**
   * Grades the card at the front of the queue. False when [card] isn't there any more, as after a
   * sync that changed the queue.
   */
  fun answer(card: StudyCard, grade: Grade, answeredAtMillis: Long, tookMillis: Long): Boolean {
    val states = card.queued.states
    val answer =
      CardAnswer.newBuilder()
        .setCardId(card.id)
        .setCurrentState(states.current)
        .setNewState(states.after(grade))
        .setRating(grade.rating())
        .setAnsweredAtMillis(answeredAtMillis)
        .setMillisecondsTaken(tookMillis.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
        .build()
    return try {
      backend.answerCard(answer)
      answerStep = backend.getUndoStatus().undo
      true
    } catch (_: BackendInvalidInputException) {
      false
    }
  }

  /** The fields of [card]'s note by name, in the note type's order. */
  fun fields(card: StudyCard): List<Pair<String, String>> {
    val note = backend.getNote(card.queued.card.noteId)
    return backend.getNotetype(note.notetypeId).fieldsList.map { it.name }.zip(note.fieldsList)
  }

  /** Lets [deckId] show [count] more new cards today than its limit allows. */
  fun allowMoreNewCards(deckId: Long, count: Int) {
    backend.extendLimits(deckId, count, 0)
  }

  // What the engine calls an answer in its undo history. Selecting a deck is in there as well.
  private var answerStep: String? = null

  /** Whether the last change was an answer, which can be taken back. A sync ends that. */
  fun canUndoAnswer(): Boolean = answerStep != null && backend.getUndoStatus().undo == answerStep

  /** Takes back the last answer. False when there is none, as after a sync. */
  fun undoAnswer(): Boolean {
    if (!canUndoAnswer()) return false
    backend.undo()
    return true
  }

  fun signIn(server: SyncServerUrl, username: String, password: String): SignInOutcome =
    try {
      val auth =
        backend.syncLogin(
          SyncLoginRequest.newBuilder()
            .setUsername(username)
            .setPassword(password)
            .setEndpoint(server.value)
            .build(),
        )
      SignInOutcome.SignedIn(SyncAccount(server, username, auth.hkey))
    } catch (_: BackendSyncException.BackendSyncAuthFailedException) {
      SignInOutcome.WrongPassword
    } catch (e: BackendException) {
      // Such as a proxy that sends http on to https, which the engine counts as no connection.
      val isAnswer = "HTTP status" in e.message.orEmpty()
      SignInOutcome.Failed(if (isAnswer) SyncOutcome.Reason.OTHER else e.reason(), e.message)
    }

  /** Merges with the server. Downloads everything the first time, when this side has no cards. */
  fun sync(account: SyncAccount): SyncOutcome = attempt {
    when (backend.syncCollection(account.auth(), false).required) {
      ChangesRequired.NO_CHANGES,
      ChangesRequired.NORMAL_SYNC -> synced(downloadedAll = false)
      ChangesRequired.FULL_DOWNLOAD -> download(account)
      ChangesRequired.FULL_UPLOAD -> SyncOutcome.ServerEmpty
      ChangesRequired.FULL_SYNC -> if (isEmpty()) download(account) else SyncOutcome.NeedsServerCopy
      ChangesRequired.UNRECOGNIZED,
      null -> SyncOutcome.Failed(SyncOutcome.Reason.OTHER, null)
    }
  }

  /** Downloads the server's collection over this one. Changes that weren't synced are lost. */
  fun replaceWithServerCopy(account: SyncAccount): SyncOutcome = attempt { download(account) }

  /** Stops a sync that runs on another thread. */
  fun abortSync() = backend.abortSync()

  override fun close() {
    backend.closeCollection(false)
    backend.close()
  }

  // Two empty collections count as in sync.
  private fun synced(downloadedAll: Boolean): SyncOutcome =
    if (isEmpty()) SyncOutcome.ServerEmpty else SyncOutcome.Synced(downloadedAll)

  // The engine leaves the counts out when the time is zero.
  private fun isEmpty(): Boolean =
    backend.deckTree(System.currentTimeMillis() / MILLIS_PER_SECOND).childrenList.all {
      it.totalIncludingChildren == 0
    }

  // A download that fails leaves the collection as it was.
  private fun download(account: SyncAccount): SyncOutcome {
    backend.fullUploadOrDownload(
      FullUploadOrDownloadRequest.newBuilder().setAuth(account.auth()).setUpload(false).build(),
    )
    return synced(downloadedAll = true)
  }

  private inline fun attempt(sync: () -> SyncOutcome): SyncOutcome =
    try {
      sync()
    } catch (_: BackendSyncException.BackendSyncAuthFailedException) {
      SyncOutcome.Failed(SyncOutcome.Reason.SIGNED_OUT, null)
    } catch (e: BackendException) {
      SyncOutcome.Failed(e.reason(), e.message)
    }

  companion object {
    private const val MILLIS_PER_SECOND = 1000
    // Far more than anyone has, since each is read on its own.
    private const val MAX_LEARNING = 1_000
    private const val QUEUE_LEARNING = 1
    // The name of a field in a template, behind any filters.
    private val FIELD = Regex("""\{\{(?:[^}:]*:)*([^}]+)}}""")
    // What a search takes for more than a character of a field's name.
    private val SPECIAL = Regex("""[\\*_]""")
    private val unsorted = SortOrder.newBuilder().setNone(Empty.getDefaultInstance()).build()

    private val byDue =
      SortOrder.newBuilder()
        .setBuiltin(SortOrder.Builtin.newBuilder().setColumn("cardDue").setReverse(false))
        .build()

    /**
     * Opens the collection in [directory], or an empty one. Only one may be open at a time.
     * [loadEngine] is for tests on a computer, which has no Android library to load.
     */
    fun open(
      directory: File,
      loadEngine: () -> Unit = { System.loadLibrary("rsdroid") },
    ): AnkiCollection {
      loadEngine()
      directory.mkdirs()
      val backend = BackendFactory.getBackend()
      try {
        backend.openCollection(File(directory, "collection.anki2").path)
      } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
        backend.close()
        throw e
      }
      return AnkiCollection(backend)
    }
  }
}

/**
 * [use] of an [AnkiCollection], or [onFailure] when it can't be read or written, such as a damaged
 * one or when the storage is full.
 */
fun <T> usingCollection(onFailure: (RuntimeException) -> T, use: () -> T): T =
  try {
    use()
  } catch (e: SQLException) {
    onFailure(e)
  } catch (e: BackendException) {
    onFailure(e)
  }

// The engine talks to AnkiWeb when the endpoint is missing, so it is always set.
private fun SyncAccount.auth(): SyncAuth =
  SyncAuth.newBuilder().setHkey(key).setEndpoint(server.value).build()

private fun BackendException.reason(): SyncOutcome.Reason =
  when (this) {
    is BackendNetworkException -> SyncOutcome.Reason.NETWORK
    is BackendInterruptedException -> SyncOutcome.Reason.INTERRUPTED
    else -> SyncOutcome.Reason.OTHER
  }

private fun SchedulingStates.after(grade: Grade): SchedulingState =
  when (grade) {
    Grade.AGAIN -> again
    Grade.HARD -> hard
    Grade.GOOD -> good
    Grade.EASY -> easy
  }

private fun Grade.rating(): CardAnswer.Rating =
  when (this) {
    Grade.AGAIN -> CardAnswer.Rating.AGAIN
    Grade.HARD -> CardAnswer.Rating.HARD
    Grade.GOOD -> CardAnswer.Rating.GOOD
    Grade.EASY -> CardAnswer.Rating.EASY
  }

private fun List<RenderedTemplateNode>.html(): String =
  joinToString("") { if (it.hasText()) it.text else it.replacement.currentText }

// Direction marks around the numbers in translated text.
private fun String.withoutIsolates(): String = filterNot { it == '\u2068' || it == '\u2069' }
