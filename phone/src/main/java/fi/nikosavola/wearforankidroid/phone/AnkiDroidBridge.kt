package fi.nikosavola.wearforankidroid.phone

import android.content.Context
import android.util.Log
import fi.nikosavola.ankidroid.provider.AnkiDroidProvider
import fi.nikosavola.ankidroid.provider.DeckSelector
import fi.nikosavola.ankidroid.provider.NoteType
import fi.nikosavola.ankidroid.provider.ProviderCard
import fi.nikosavola.ankidroid.provider.ReviewAnswer
import java.util.TimeZone
import uniffi.wearos_core.CardScheduleState
import uniffi.wearos_core.DeckScheduleConfig
import uniffi.wearos_core.DueCounts
import uniffi.wearos_core.DueSibling
import uniffi.wearos_core.WearosAnswer
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.contentForCloze
import uniffi.wearos_core.dayIndex
import uniffi.wearos_core.defaultRolloverHour
import uniffi.wearos_core.elapsedDaysBetween
import uniffi.wearos_core.fillTypeAnswer
import uniffi.wearos_core.inlineCardCss
import uniffi.wearos_core.labelsShowLoadBalancer
import uniffi.wearos_core.parseDeckScheduleConfig
import uniffi.wearos_core.parseReviewTimes
import uniffi.wearos_core.typeAnswerField

/**
 * Result of a write-back pass. `settled` are the ids safe to clear from the watch buffer (applied,
 * or terminally unmatched); `unplaced` are ids the phone examined but could not place this pass,
 * reported so the watch counts a real failed placement rather than every push.
 */
typealias WriteBackOutcome = fi.nikosavola.ankidroid.provider.WriteBackOutcome

/**
 * The app's view of AnkiDroid: maps the provider library's raw rows onto the Rust core's `Wearos*`
 * types and adds the watch-specific logic (due pool, previews state, mock decks, read-only mode).
 */
class AnkiDroidBridge(
  private val context: Context,
  private val clock: () -> Long = System::currentTimeMillis,
  private val timeZone: TimeZone = TimeZone.getDefault(),
) {
  companion object {
    private const val TAG = "AnkiDroidBridge"
    private const val NO_FRONT_TEXT = "No Front Text"
    private const val NO_BACK_TEXT = "No Back Text"

    fun stripBase64Images(html: String): String {
      val regex = Regex("data:image/[^;]+;base64,[a-zA-Z0-9+/=\\s\\r\\n]+")
      return html.replace(regex, "data:image/placeholder")
    }

    /**
     * A copy of [batch] with inline base64 image data stripped from every card's front and back
     * (the watch renders from separately-synced bitmaps, so the heavy data URIs must not ride the
     * wire).
     */
    fun stripBase64Batch(batch: WearosDueBatch): WearosDueBatch =
      batch.copy(
        cards =
          batch.cards.map {
            it.copy(front = stripBase64Images(it.front), back = stripBase64Images(it.back))
          },
      )

    // Card type 3 is relearning: it decides learn vs relearn steps, which the queue cannot (a
    // lapsed card sits in the learning queue).
    private const val CARD_TYPE_NEW = 0
    private const val CARD_TYPE_REVIEW = 2
    private const val CARD_TYPE_RELEARNING = 3
    private const val QUEUE_NEW = 0
    private const val QUEUE_LEARNING = 1
    private const val QUEUE_REVIEW = 2
    private const val QUEUE_DAY_LEARNING = 3
    private const val QUEUE_BURIED = -2
    private const val QUEUE_SCHEDULER_BURIED = -3

    // Above this a learning card's `due` is a time, below it a day.
    private const val FIRST_DUE_TIME = 1_000_000_000L

    // Collection settings that AnkiDroid doesn't expose, as last seen from its behaviour.
    private const val SEEN_SETTINGS_PREFS = "seen_settings"
    private const val KEY_LOAD_BALANCER = "load_balancer"

    // How long the collection-wide facts are reused, so the decks of one sync share them.
    private const val FACTS_TTL_MS = 60_000L

    /** The queue a buried card returns to the next day. */
    private fun unburiedQueue(queue: Int, type: Int, due: Long): Int =
      when {
        queue != QUEUE_BURIED && queue != QUEUE_SCHEDULER_BURIED -> queue
        type == CARD_TYPE_NEW -> QUEUE_NEW
        type == CARD_TYPE_REVIEW -> QUEUE_REVIEW
        due > FIRST_DUE_TIME -> QUEUE_LEARNING
        else -> QUEUE_DAY_LEARNING
      }

    /**
     * Anki's stored `left` packs two counters: `left % 1000` is the reps left before graduation,
     * `left / 1000` the reps still completable before the day cutoff. Comparing the former with the
     * deck's step count gives the card's position on the learning ladder.
     *
     * A new card (queue 0) has `left` 0 because it has never been answered, not because it is out
     * of steps, so it is on the first step. Verified against AnkiDroid by
     * `AnkiDroidProviderLiveTest.previewsAgreeWithAnkiDroidForAFreshlyAddedCard`.
     */
    fun learningStepFor(left: Long, stepCount: Int, queue: Int): Int {
      if (stepCount <= 0) return -1
      if (queue == 0) return 0
      val repsLeftBeforeGraduation = (left % 1000).toInt()
      return (stepCount - repsLeftBeforeGraduation).coerceIn(0, stepCount - 1)
    }
  }

  // Lazy so the content resolver is looked up on first use.
  private val provider by lazy { AnkiDroidProvider(context.contentResolver) }

  private var facts: CollectionFacts? = null

  private fun facts(): CollectionFacts =
    synchronized(this) {
      val now = clock()
      facts?.takeIf { now - it.readAtMs in 0..FACTS_TTL_MS }
        ?: CollectionFacts(provider, now).also { facts = it }
    }

  /** A card as the pool ships it, without interval labels (the watch works those out). */
  private fun cardOf(card: ProviderCard, decks: PoolDecks): WearosCard {
    val (front, back) = sidesOf(card)
    val state = stateOf(card, decks.configOf(card))
    return WearosCard(
      id = card.id ?: 0L,
      noteId = card.noteId,
      ord = card.ord,
      front = front,
      back = back,
      buttonCount = 4,
      nextReviewTimes = emptyList(),
      dueDay = state?.dueDay,
      dueAtSecs = card.due.takeIf { state?.queue == QUEUE_LEARNING },
      state = state,
      deckId = decks.subdeckOf(card),
      newPosition = card.due.takeIf { state?.queue == QUEUE_NEW },
    )
  }

  /** Note types read so far: only cards with a type-in answer or classes to style need them. */
  private val noteTypes = mutableMapOf<Long, NoteType?>()

  /**
   * The card's question and answer as AnkiDroid's reviewer would show them in night mode, as far as
   * plain HTML allows: a `{{type:Field}}` placeholder filled the way it is when nothing was typed
   * (gone from the question, the expected answer on the back), and the note type's class rules
   * written inline for the watch's CSS-less text renderer.
   */
  internal fun sidesOf(card: ProviderCard): Pair<String, String> {
    var question = card.question ?: return NO_FRONT_TEXT to (card.answer ?: NO_BACK_TEXT)
    var answer = card.answer ?: NO_BACK_TEXT
    val typeField = typeAnswerField(question)
    if (typeField == null && !question.contains("class") && !answer.contains("class")) {
      return question to answer
    }
    val (fields, noteType) =
      try {
        val note = provider.noteFields(card.noteId)
        note to note?.let { noteTypeOf(it.modelId) }
      } catch (e: Exception) {
        Log.w(TAG, "Couldn't read note ${card.noteId}: ${e.message}")
        null to null
      }
    if (typeField != null) {
      val expected =
        noteType
          ?.fieldNames
          ?.indexOf(typeField.field)
          ?.let { fields?.values?.getOrNull(it) }
          ?.let { if (typeField.cloze) contentForCloze(it, (card.ord + 1).toUInt()) else it }
      question = fillTypeAnswer(question, null)
      answer = fillTypeAnswer(answer, expected)
    }
    noteType?.css?.let { css ->
      question = inlineCardCss(question, css, card.ord.toUInt())
      answer = inlineCardCss(answer, css, card.ord.toUInt())
    }
    return question to answer
  }

  /** The stylesheet of [noteId]'s note type, for the phone-side card render; null if unknown. */
  fun noteTypeCss(noteId: Long): String? =
    try {
      provider.noteFields(noteId)?.let { noteTypeOf(it.modelId) }?.css
    } catch (e: Exception) {
      Log.w(TAG, "Couldn't read note $noteId's note type: ${e.message}")
      null
    }

  private fun noteTypeOf(modelId: Long): NoteType? =
    synchronized(noteTypes) { noteTypes.getOrPut(modelId) { provider.noteType(modelId) } }

  /**
   * Deck OPTIONS payloads captured while listing decks, keyed by deck id (null = that deck row has
   * none). Swapped whole after each listing, so readers never see a half-updated map.
   */
  @Volatile private var deckOptionsByDeck: Map<Long, String?> = emptyMap()

  /** Each deck's `[learn, review, new]` due counts from the same listing, limits applied. */
  @Volatile private var deckCountsByDeck: Map<Long, List<Int>> = emptyMap()

  /** [deckId]'s `[learn, review, new]` counts from the last [fetchAllDecks]; null if unknown. */
  fun dueCounts(deckId: DeckId): List<Int>? = deckCountsByDeck[deckId.value]

  /**
   * [deckId] and the decks below it with their options, or null when AnkiDroid has no such deck.
   * AnkiDroid exposes deck options only through its deck list (there is no per-deck URI).
   */
  private fun poolDecks(deckId: DeckId): PoolDecks? {
    val listed = fetchAllDecks()
    val name = listed.find { it.first == deckId }?.second
    if (name == null) {
      Log.w(TAG, "Requested deck ${deckId.value} not found.")
      return null
    }
    val fsrs = facts().usesFsrs
    val configs = deckOptionsByDeck.mapValues { (_, options) ->
      // Watch apps from before `fsrs` only know the other one.
      parseOptions(options)?.copy(fsrs = fsrs, fsrsCardsInDeck = fsrs == true)
    }
    // did: matches one deck exactly, while AnkiDroid's queue includes the subdecks.
    val names =
      listed
        .filter { (id, other) -> id == deckId || other.startsWith("$name::") }
        .associate { (id, other) -> id.value to other }
    val config = configs[deckId.value]
    // One line per sync: the watch's offline previews are only as correct as this config.
    Log.i(
      TAG,
      "Deck config: steps=${config?.learnSteps}, relearn=${config?.relearnSteps}, " +
        "ints=${config?.graduatingIntervalDays}/${config?.easyIntervalDays}, " +
        "fsrs=${config?.fsrsEnabled()} (${config?.fsrsWeights?.size} weights, " +
        "retention=${config?.desiredRetention}), ${names.size - 1} subdecks",
    )
    return PoolDecks(
      rootId = deckId.value,
      names = names,
      configs = names.mapValues { (id, _) -> configs[id] },
      presetDecks =
        configs.entries.groupBy({ (_, options) -> options?.configId ?: 0L }, { (id, _) -> id }),
    )
  }

  private fun parseOptions(options: String?): DeckScheduleConfig? =
    try {
      options?.let(::parseDeckScheduleConfig)
    } catch (e: Exception) {
      Log.w(TAG, "Deck options unparseable (${e.message}); previews stay as fetched.", e)
      null
    }

  /** One card's scheduler state; null when the provider exposes none of the columns. */
  private fun stateOf(card: ProviderCard, config: DeckScheduleConfig?): CardScheduleState? {
    val cardType = card.type ?: -1
    val queue = unburiedQueue(card.queue ?: return null, cardType, card.due ?: 0L)
    val lastReviewSecs = card.lastReviewSecs?.coerceAtLeast(0L) ?: 0L
    return CardScheduleState(
      queue = queue,
      cardType = cardType,
      easeFactor = card.sm2Factor?.let { it / 1000.0 } ?: 0.0,
      intervalDays = card.interval ?: 0.0,
      learningStep = learningStepOf(card, queue, config),
      stability = card.fsrsStability ?: 0.0,
      difficulty = card.fsrsDifficulty ?: 0.0,
      fsrsRetention = card.fsrsDesiredRetention,
      fsrsDecay = card.fsrsDecay,
      elapsedDays = elapsedDaysSince(lastReviewSecs),
      lastReviewSecs = lastReviewSecs,
      // rslib's fuzz seed for the card's next answer: card id + reps.
      fuzzSeed = card.id?.let { id -> card.reps?.let { id + it } },
      lapses = card.lapses ?: 0,
      dueDay = dueDayOf(card, queue),
    )
  }

  private fun learningStepOf(card: ProviderCard, queue: Int, config: DeckScheduleConfig?): Int {
    val steps = if (card.type == CARD_TYPE_RELEARNING) config?.relearnSteps else config?.learnSteps
    return card.left?.let { learningStepFor(it, steps?.size ?: 0, queue) } ?: -1
  }

  private fun dueDayOf(card: ProviderCard, queue: Int): Long? {
    // In a filtered deck `due` is the card's place in that deck.
    val isFiltered = card.originalDeckId != null && card.originalDeckId != 0L
    val due = card.due.takeIf { queue in QUEUE_REVIEW..QUEUE_DAY_LEARNING && !isFiltered }
    return due?.let { firstDay()?.plus(it) }
  }

  /** The Anki day number of the collection's first day, which the `due` of a review counts from. */
  private fun firstDay(): Long? = facts().collectionDay?.let { todayDayIndex() - it }

  /** Anki days since [lastSeconds], counted across day rollovers like rslib does. */
  private fun elapsedDaysSince(lastSeconds: Long): Double {
    if (lastSeconds <= 0) return 0.0
    val now = clock()
    return elapsedDaysBetween(
        lastSeconds,
        now,
        timeZone.getOffset(now) / 1000,
        defaultRolloverHour(),
      )
      .toDouble()
  }

  fun isAnkiDroidAvailable(): Boolean = provider.isAvailable()

  /** Query all available decks in AnkiDroid dynamically. */
  fun fetchAllDecks(): List<Pair<DeckId, String>> {
    // Unavailable provider returns an empty list, never fake decks: substituting mocks would
    // overwrite the user's real cached decks and offer phantom decks to sync.
    if (!isAnkiDroidAvailable()) return emptyList()
    return fetchDeckList().orEmpty().ifEmpty { listOf(Pair(DeckId(1L), "Default")) }
  }

  /**
   * AnkiDroid's decks exactly as it lists them, or null when the listing failed (AnkiDroid not set
   * up yet, provider error), with no stand-in deck either way.
   */
  fun fetchDeckList(): List<Pair<DeckId, String>>? {
    // The deck listing already carries every column, including OPTIONS, so the scheduling config
    // costs no extra provider query: capture it here and let fetchDeckScheduleConfig reuse it.
    val decks = provider.listDecks() ?: return null
    deckOptionsByDeck = decks.filter { it.hasOptionsColumn }.associate { it.id to it.optionsJson }
    deckCountsByDeck =
      decks.mapNotNull { deck -> deck.dueCounts?.let { deck.id to it.toList() } }.toMap()
    return decks.map { Pair(DeckId(it.id), it.name) }
  }

  /**
   * Best-effort per-deck due counts from the Deck provider's counts column, when the installed
   * AnkiDroid exposes one (`deck_count`, a JSON `[learn, review, new]`). Returns a map of deck id
   * to total, empty when the column is absent, AnkiDroid is unavailable, or anything fails. Callers
   * must treat a missing entry as unknown, never as zero. Call it off the main thread.
   */
  fun fetchDeckCounts(): Map<DeckId, Int> {
    if (!isAnkiDroidAvailable()) return emptyMap()
    return provider.deckDueTotals().mapKeys { DeckId(it.key) }
  }

  /** Query the user's active, currently selected deck from AnkiDroid dynamically. */
  fun getSelectedDeck(): Pair<DeckId, String> =
    provider.selectedDeck()?.let { Pair(DeckId(it.id), it.name) } ?: Pair(DeckId(1L), "Default")

  /** Fetch the due cards batch. Returns mock cards only when [forceMock] is set (offline demo). */
  fun fetchDueBatch(deckId: DeckId, limit: Int, forceMock: Boolean = false): WearosDueBatch {
    if (forceMock) {
      Log.i(TAG, "Mock mode forced. Returning mock due batch.")
      return mockDueBatch(deckId)
    }
    // Unavailable gives an empty batch, never mocks: mock cards stamped with the real deck id would
    // clobber the cached deck and, if graded, enter the buffer as answers that never settle.
    if (!isAnkiDroidAvailable()) {
      Log.w(TAG, "AnkiDroid unavailable; returning empty batch for deck ${deckId.value}.")
      return emptyBatch(deckId)
    }

    return try {
      val decks = poolDecks(deckId) ?: return emptyBatch(deckId)
      Log.i(TAG, "Using AnkiDroid deck: ${redact(decks.name)} (ID: $deckId)")
      WearosDueBatch(
        deckId = decks.rootId,
        deckName = decks.name,
        cards = todaysQueue(decks, limit),
        scheduleConfig = decks.config,
      )
    } catch (e: Exception) {
      // Return an empty batch (not mocks) so a transient provider error can't overwrite the
      // real cached deck with phantom cards.
      Log.e(
        TAG,
        "Failed to query AnkiDroid ContentProvider: ${e.message}. Returning empty batch.",
        e,
      )
      emptyBatch(deckId)
    }
  }

  /** Up to [limit] cards of AnkiDroid's own queue for today, with its interval labels. */
  private fun todaysQueue(decks: PoolDecks, limit: Int): List<WearosCard> =
    provider.schedule(decks.rootId, limit).map { scheduled ->
      val card =
        provider.card(scheduled.noteId, scheduled.ord)?.let { cardOf(it, decks) }
          ?: WearosCard(
            id = 0L,
            noteId = scheduled.noteId,
            ord = scheduled.ord,
            front = NO_FRONT_TEXT,
            back = NO_BACK_TEXT,
            buttonCount = 4,
            nextReviewTimes = emptyList(),
          )
      card.copy(
        buttonCount = scheduled.buttonCount ?: 4,
        nextReviewTimes = parseReviewTimes(scheduled.nextReviewTimes ?: "1m, 10m, 4d, 7d"),
        dueDay = null,
        queuedDay = todayDayIndex(),
      )
    }

  /**
   * An empty batch tagged with the requested id, never a substitute deck: the watch matches the
   * arrival on the id it asked for, so a different deck just leaves it waiting out the full
   * download timeout.
   */
  private fun emptyBatch(deckId: DeckId): WearosDueBatch =
    WearosDueBatch(deckId = deckId.value, deckName = "Deck ${deckId.value}", cards = emptyList())

  /**
   * Fetch a multi-day card pool for [deckId]: today's scheduler queue plus what Anki would show
   * over the next [horizonDays] days, so the watch can keep reviewing offline. Today's cards keep
   * AnkiDroid's exact interval labels; the rest carry their scheduler state and absolute due day,
   * and the watch works out the labels from the deck options. [extraNew] more new cards join
   * today's queue, past the daily limit.
   *
   * Falls back to today's batch alone in mock mode, when AnkiDroid is unreachable, when the deck no
   * longer exists, or on an AnkiDroid too old to expose the cards search endpoint.
   */
  fun fetchDuePool(
    deckId: DeckId,
    todayLimit: Int,
    horizonDays: Int = POOL_HORIZON_DAYS,
    forceMock: Boolean = false,
    extraNew: Int = 0,
  ): WearosDueBatch {
    if (forceMock || !isAnkiDroidAvailable()) return fetchDueBatch(deckId, todayLimit, forceMock)
    return try {
      val decks = poolDecks(deckId) ?: return emptyBatch(deckId)
      poolOf(decks, todayLimit, horizonDays, extraNew)
    } catch (e: Exception) {
      Log.e(TAG, "Failed to read the pool from AnkiDroid: ${e.message}", e)
      emptyBatch(deckId)
    }
  }

  private fun poolOf(
    presets: PoolDecks,
    todayLimit: Int,
    horizonDays: Int,
    extraNew: Int,
  ): WearosDueBatch {
    val now = clock()
    val todayIndex = todayDayIndex()
    // Ask AnkiDroid for its whole queue for today (order, limits and deck overrides applied), not
    // just a first slice, so the watch's day matches the phone's.
    val dueToday = deckCountsByDeck[presets.rootId]
    val wanted = dueToday?.sum()?.coerceIn(todayLimit, MAX_TODAY_QUEUE) ?: todayLimit
    val today = todaysQueue(presets, wanted)
    val decks = withEffectiveNewLimit(presets, dueToday)

    val queued = today.mapTo(HashSet()) { it.id }
    val candidates = candidatesFor(decks, today, horizonDays, extraNew)
    val extra = candidates.new.take(extraNew).toSet()
    val buried = candidates.buried.toSet()
    val dueIn = candidates.upcoming.flatMap { (day, ids) -> ids.map { it to day } }.toMap()
    val ahead =
      nearestFirst(candidates, decks.config, MAX_POOL_CARDS - today.size).filter { it !in queued }
    val rows =
      if (ahead.isEmpty()) emptyList() else provider.searchCards("cid:${ahead.joinToString(",")}")
    val byId = rows.orEmpty().filter(decks::studies).associateBy { it.id }
    val pooled = ahead.mapNotNull { id ->
      byId[id]
        ?.let { cardOf(it, decks) }
        ?.let { card ->
          card.copy(
            dueDay = dueIn[id]?.let { todayIndex + it } ?: card.dueDay,
            queuedDay = todayIndex.takeIf { id in extra },
            buriedUntilDay = (todayIndex + 1).takeIf { id in buried },
          )
        }
    }

    val cards = today + pooled
    val scheduled = decks.withOwnRetention(cards)
    val batch =
      WearosDueBatch(
        deckId = decks.rootId,
        deckName = decks.name,
        cards = cards,
        // AnkiDroid doesn't expose its own "next day starts at" hour yet
        // (ankidroid/Anki-Android#20773 tracks that), so days follow Anki's default.
        rolloverHour = defaultRolloverHour(),
        fetchedAtMs = now,
        scheduleConfig = scheduled.config,
        queueDay = todayIndex.takeIf { isCompleteQueue(today.size, wanted, dueToday) },
        subdecks = scheduled.subdecks(),
        firstDay = firstDay(),
      )
    return withForecast(batch, scheduled, todayIndex)
  }

  /** The cards the watch may need after today's queue, all found with id-only searches. */
  private fun candidatesFor(
    decks: PoolDecks,
    today: List<WearosCard>,
    horizonDays: Int,
    extraNew: Int,
  ): PoolCandidates {
    fun search(terms: String) = provider.searchCardIds(decks.selector.scope(terms)).orEmpty()

    val queuedNew = today.filter { it.state?.queue == QUEUE_NEW }.mapTo(HashSet()) { it.id }
    // Burying skips the other cards of a new note, so a day can use up more than its limit.
    val days = if (decks.config?.buryNew == true) horizonDays + 1 else horizonDays
    val decksOfNew by lazy {
      decks.names.keys
        .flatMap { deckId ->
          val ids = provider.searchCardIds(DeckSelector(listOf(deckId)).scope("is:new"))
          ids.orEmpty().map { it to deckId }
        }
        .toMap()
    }
    val new =
      pickNewCards(decks, days, extraNew, { decksOfNew[it] }) { deckIds, wanted ->
        provider
          .searchNewCardPositions(DeckSelector(deckIds), wanted + queuedNew.size)
          .filter { it.cardId !in queuedNew }
          .take(wanted)
      }
    // Today's queue is among the overdue cards.
    val overdue =
      ((decks.config?.reviewsPerDay ?: 0) * horizonDays + today.size).coerceAtMost(MAX_POOL_CARDS)
    val queued = today.mapTo(HashSet()) { it.id }
    return PoolCandidates(
      today = search("is:learn -is:suspended -is:buried") + new.take(extraNew),
      buried = search("is:buried"),
      heldBack = provider.searchMostOverdue(decks.selector, overdue).filter { it !in queued },
      upcoming = (1..horizonDays).associateWith { search("prop:due=$it") },
      new = new,
    )
  }

  /**
   * [decks] with the deck's real daily new limit. The preset's `new.perDay` misses deck-level
   * overrides, so it is inferred from what AnkiDroid queued today; see [effectiveNewPerDay].
   */
  private fun withEffectiveNewLimit(decks: PoolDecks, dueToday: List<Int>?): PoolDecks {
    val config = decks.config ?: return decks
    val newPerDay =
      effectiveNewPerDay(
        presetNewPerDay = config.newPerDay,
        newQueuedToday = dueToday?.getOrNull(2),
        introducedToday = provider.countCards(decks.selector.scope("introduced:1")),
        newAvailable =
          provider.countCards(decks.selector.scope("is:new -is:suspended -is:buried")) ?: 0,
        reviewLimitReached =
          (dueToday?.sum() ?: 0) + (provider.countCards(decks.selector.scope("rated:1")) ?: 0) >=
            config.reviewsPerDay,
      )
    if (newPerDay == config.newPerDay) return decks
    Log.i(TAG, "Effective new/day $newPerDay (preset ${config.newPerDay})")
    return decks.copy(
      configs = decks.configs + (decks.rootId to config.copy(newPerDay = newPerDay)),
    )
  }

  /**
   * [batch] with what Anki's load balancer weighs when it places a review: how many other cards are
   * due on each coming day. Left out when AnkiDroid's own labels show that it is turned off.
   */
  private fun withForecast(
    batch: WearosDueBatch,
    decks: PoolDecks,
    todayIndex: Long,
  ): WearosDueBatch {
    val pooled = batch.cards.mapTo(HashSet()) { it.id }
    val outside =
      decks.configs.values
        .filterNotNull()
        .distinctBy { it.configId }
        .associateWith { preset ->
          val sharing = decks.presetDecks[preset.configId].orEmpty()
          if (sharing.isEmpty()) {
            emptyMap()
          } else {
            facts().forecast(preset.configId, sharing).filterKeys { it !in pooled }
          }
        }
    val siblings = siblingsIn(outside.filterKeys { it.buryReviews }, batch.cards, todayIndex)
    val counts = outside.map { (preset, dueIn) ->
      val perDay = IntArray(FORECAST_DAYS)
      dueIn.forEach { (id, day) -> if (id !in siblings) perDay[day]++ }
      DueCounts(preset.configId, todayIndex, perDay.toList())
    }
    val full = batch.copy(dueCounts = counts, dueSiblings = siblings.values.toList())
    val now = batch.fetchedAtMs
    val shown = labelsShowLoadBalancer(full, now, timeZone.getOffset(now) / 1000)
    Log.d(TAG, "Load balancer: $shown")
    // One setting for the whole collection, so what another deck or an earlier sync showed holds.
    val seen = context.getSharedPreferences(SEEN_SETTINGS_PREFS, Context.MODE_PRIVATE)
    shown?.let { seen.edit().putBoolean(KEY_LOAD_BALANCER, it).apply() }
    return if (shown ?: seen.getBoolean(KEY_LOAD_BALANCER, true)) full else batch
  }

  /** The cards of [outside] that share a note with one of [cards], by id. */
  private fun siblingsIn(
    outside: Map<DeckScheduleConfig, Map<Long, Int>>,
    cards: List<WearosCard>,
    todayIndex: Long,
  ): Map<Long, DueSibling> {
    if (outside.isEmpty() || cards.isEmpty()) return emptyMap()
    val notes = cards.map { it.noteId }.distinct()
    val siblings = provider.searchCardIds("nid:${notes.joinToString(",")}").orEmpty()
    return buildMap {
      for ((preset, dueIn) in outside) {
        val found = siblings.filter { it in dueIn }
        if (found.isEmpty()) continue
        val rows = provider.searchCards("cid:${found.joinToString(",")}", includeContent = false)
        for (row in rows.orEmpty()) {
          val id = row.id ?: continue
          val day = dueIn[id] ?: continue
          put(id, DueSibling(preset.configId, row.noteId, todayIndex + day))
        }
      }
    }
  }

  /** Today's Anki day number for this bridge's clock and time zone, for date-scoped decisions. */
  fun todayDayIndex(): Long {
    val now = clock()
    return dayIndex(now, timeZone.getOffset(now) / 1000, defaultRolloverHour())
  }

  /**
   * The deck's pool with [limit] more new cards for today than its daily limit allows, like Anki's
   * custom study.
   */
  fun fetchNewCards(deckId: DeckId, limit: Int, forceMock: Boolean = false): WearosDueBatch =
    fetchDuePool(deckId, todayLimit = limit, forceMock = forceMock, extraNew = limit)

  /**
   * Write answers back to AnkiDroid's schedule table. Returns a [WriteBackOutcome] whose `settled`
   * ids are safe to clear from the watch buffer (applied, or terminally unmatched) and whose
   * `unplaced` ids were examined but could not be placed this pass (kept buffered for retry). The
   * procedure itself (deck toggle, reps confirmation, retry semantics) lives in the provider
   * library.
   */
  fun writeAnswersBack(answers: List<WearosAnswer>, readOnly: Boolean = false): WriteBackOutcome {
    if (readOnly) {
      // Read-only test mode runs the full sync round-trip, including the clear_answers handshake
      // that empties the watch buffer, without touching the real collection. The reviews are
      // discarded, not scheduled.
      Log.w(
        TAG,
        "Read-only mode ON: NOT writing ${answers.size} answers to AnkiDroid; reporting them " +
          "settled so the watch buffer clears.",
      )
      return WriteBackOutcome(settled = answers.map { it.id }, unplaced = emptyList())
    }
    val reviews = answers.map {
      ReviewAnswer(
        id = it.id,
        noteId = it.noteId,
        ord = it.ord,
        ease = it.ease,
        timeTakenMs = it.timeTakenMs,
        deckId = it.deckId,
      )
    }
    return provider.writeAnswers(reviews, PrefsAppliedAnswerStore(context)).also {
      synchronized(this) { facts = null }
    }
  }
}
