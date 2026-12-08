package fi.nikosavola.wearforankidroid.wear

import java.io.File
import uniffi.wearos_core.DeckInfo
import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.WearosDueBatch
import uniffi.wearos_core.poolStoreBatch
import uniffi.wearos_core.serializeDecks

/** Negative, so it can never collide with an AnkiDroid deck id. */
internal const val DEMO_DECK_ID = -1L

private const val DEMO_DECK_NAME = "Demo deck"

private val DEMO_CARDS =
  listOf(
    "Welcome to Wear for AnkiDroid" to "Tap the card to reveal the answer.",
    "How do you read a long answer?" to "Scroll with the bezel, or swipe up and down.",
    "How do you grade a card?" to
      "Use the curved buttons along the bottom edge: Again, Hard, Good and Easy.",
    "What if you misgrade?" to "Open the menu and choose Undo.",
    "Where do real decks come from?" to
      "Install the phone app. It sends your AnkiDroid decks here, and your grades go back.",
  )

/**
 * Pools a small built-in deck, so the review flow can be tried without a paired phone. The next
 * deck list from a phone drops it, and its grades are never uploaded (see [uploadBufferedAnswers]).
 */
internal fun installDemoDeck(filesDir: File) {
  writeDecksCacheProto(filesDir, serializeDecks(listOf(DeckInfo(DEMO_DECK_ID, DEMO_DECK_NAME))))
  val cards = DEMO_CARDS.mapIndexed { i, (front, back) ->
    val id = -(i + 1).toLong()
    WearosCard(
      id = id,
      noteId = id,
      ord = 0,
      front = front,
      back = back,
      buttonCount = 4,
      nextReviewTimes = listOf("1m", "6m", "1d", "4d"),
    )
  }
  poolStoreBatch(
    WearosDueBatch(
      deckId = DEMO_DECK_ID,
      deckName = DEMO_DECK_NAME,
      cards = cards,
      fetchedAtMs = System.currentTimeMillis(),
    ),
  )
}
