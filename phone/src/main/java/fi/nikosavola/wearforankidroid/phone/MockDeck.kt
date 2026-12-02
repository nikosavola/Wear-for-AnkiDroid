package fi.nikosavola.wearforankidroid.phone

import uniffi.wearos_core.WearosCard
import uniffi.wearos_core.WearosDueBatch

/** Virtual cards for emulators and demos, served when AnkiDroid is absent or mock mode is on. */
internal fun mockDueBatch(deckId: DeckId): WearosDueBatch {
  val mockCards =
    listOf(
      WearosCard(
        id = 101,
        noteId = 1001,
        ord = 0,
        front = "What is the primary architectural language of the WearOS core?",
        back = "Rust! For high safety, memory efficiency, and native speeds on our watch.",
        buttonCount = 4,
        nextReviewTimes = listOf("1m", "10m", "4d", "7d"),
      ),
      WearosCard(
        id = 102,
        noteId = 1002,
        ord = 0,
        front = "How do the phone and watch synchronize offline-first?",
        back = "Using the Google Wearable DataClient API with local SQLite buffers.",
        buttonCount = 4,
        nextReviewTimes = listOf("2m", "15m", "5d", "9d"),
      ),
      WearosCard(
        id = 103,
        noteId = 1003,
        ord = 0,
        front = "Is Wear for AnkiDroid affiliated with the abandoned 'wlky/AnkiDroid-Wear'?",
        back =
          "No, it is a clean, blank-slate re-architecture designed against modern WearOS 6 APIs.",
        buttonCount = 3,
        nextReviewTimes = listOf("1m", "8m", "3d"),
      ),
      WearosCard(
        id = 104,
        noteId = 1004,
        ord = 0,
        front = "What FSRS stands for in modern spacing repetition?",
        back = "Free Spaced Repetition Scheduler (the successor of SM-2 algorithm).",
        buttonCount = 4,
        nextReviewTimes = listOf("1m", "12m", "6d", "12d"),
      ),
    )

  return WearosDueBatch(
    deckId = deckId.value,
    deckName =
      if (deckId == DeckId(123L)) {
        "Japanese Vocab (Mock)"
      } else if (deckId == DeckId(456L)) {
        "Medical Anatomy (Mock)"
      } else {
        "WearOS Dev (Mock Deck)"
      },
    cards = mockCards,
  )
}
