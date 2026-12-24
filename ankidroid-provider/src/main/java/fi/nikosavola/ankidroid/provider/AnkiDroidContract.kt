package fi.nikosavola.ankidroid.provider

import android.net.Uri

/**
 * AnkiDroid's flashcard ContentProvider: authority, URIs and the column names this library reads.
 */
public object AnkiDroidContract {
  public const val PACKAGE_NAME: String = "com.ichi2.anki"
  public const val AUTHORITY: String = "com.ichi2.anki.flashcards"
  public const val PERMISSION: String = "com.ichi2.anki.permission.READ_WRITE_DATABASE"

  public val SCHEDULE_URI: Uri = Uri.parse("content://$AUTHORITY/schedule")
  public val DECKS_URI: Uri = Uri.parse("content://$AUTHORITY/decks")
  public val SELECTED_DECK_URI: Uri = Uri.parse("content://$AUTHORITY/selected_deck")

  /** Notes search: the selection is an Anki browser query (`col.findNotes`). */
  public val NOTES_URI: Uri = Uri.parse("content://$AUTHORITY/notes")

  /**
   * Cards search: the selection is an Anki browser query (`col.findCards`). Newer AnkiDroid only.
   */
  public val CARDS_URI: Uri = Uri.parse("content://$AUTHORITY/cards")

  public fun noteUri(noteId: Long): Uri = Uri.parse("content://$AUTHORITY/notes/$noteId")

  public fun noteTypeUri(modelId: Long): Uri = Uri.parse("content://$AUTHORITY/models/$modelId")

  /** Separates a note's field values and a note type's field names. */
  public const val FIELD_SEPARATOR: String = "\u001f"

  public fun noteCardsUri(noteId: Long): Uri = Uri.parse("content://$AUTHORITY/notes/$noteId/cards")

  public fun cardUri(noteId: Long, ord: Int): Uri =
    Uri.parse("content://$AUTHORITY/notes/$noteId/cards/$ord")

  public object DeckColumns {
    public const val ID: String = "deck_id"
    public const val NAME: String = "deck_name"

    /** rslib's schema11 deck config JSON. */
    public const val OPTIONS: String = "options"

    /** JSON `[learn, review, new]`, daily limits applied. */
    public const val COUNTS: String = "deck_count"
  }

  public object NoteColumns {
    public const val MODEL_ID: String = "mid"
    public const val FIELDS: String = "flds"
  }

  public object NoteTypeColumns {
    public const val FIELD_NAMES: String = "field_names"
    public const val CSS: String = "css"
  }

  public object ScheduleColumns {
    public const val NOTE_ID: String = "note_id"

    // Literally "ord", not "card_ord".
    public const val ORD: String = "ord"
    public const val BUTTON_COUNT: String = "button_count"
    public const val NEXT_REVIEW_TIMES: String = "next_review_times"
  }

  public object CardColumns {
    public const val ID: String = "_id"
    public const val NOTE_ID: String = "note_id"
    public const val ORD: String = "ord"
    public const val QUESTION: String = "question"
    public const val ANSWER: String = "answer"
    public const val QUEUE: String = "queue"
    public const val TYPE: String = "type"
    public const val DUE: String = "due"
    public const val INTERVAL: String = "interval"
    public const val LEFT: String = "left"
    public const val FSRS_STABILITY: String = "fsrs_stability"
    public const val FSRS_DIFFICULTY: String = "fsrs_difficulty"
    public const val FSRS_DESIRED_RETENTION: String = "fsrs_desired_retention"
    public const val FSRS_DECAY: String = "fsrs_decay"
    public const val SM2_FACTOR: String = "sm2_factor"
    public const val LAST_REVIEW_SECS: String = "last_review_time_secs"
    public const val REPS: String = "reps"
    public const val LAPSES: String = "lapses"
    public const val DECK_ID: String = "deck_id"

    /** The home deck of a card that is in a filtered deck, otherwise 0. */
    public const val ORIGINAL_DECK_ID: String = "original_deck_id"
  }

  /** Answering a card is an update on [SCHEDULE_URI] with these keys and a null selection. */
  public object ReviewColumns {
    public const val NOTE_ID: String = "note_id"
    public const val ORD: String = "ord"
    public const val EASE: String = "answer_ease"
    public const val TIME_TAKEN: String = "time_taken"
  }
}
