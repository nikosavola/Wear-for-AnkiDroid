//! Shared data models and the error type crossing the UniFFI boundary.
//!
//! The `prost` tags are the format between phone and watch, which update separately, and of the
//! watch's database. Never change or reuse one. A new field must make sense when it is missing.

use crate::sched::{CardScheduleState, DeckScheduleConfig};

#[derive(uniffi::Record, Clone, prost::Message)]
pub struct WearosCard {
    #[prost(int64, tag = "1")]
    pub id: i64,
    #[prost(int64, tag = "2")]
    pub note_id: i64,
    #[prost(int32, tag = "3")]
    pub ord: i32,
    #[prost(string, tag = "4")]
    pub front: String,
    #[prost(string, tag = "5")]
    pub back: String,
    #[prost(int32, tag = "6")]
    pub button_count: i32,
    #[prost(string, repeated, tag = "7")]
    pub next_review_times: Vec<String>,
    /// Absolute Anki day number (`day_index`) this card is due. `None` means today's batch from the
    /// phone's scheduler, or a new card.
    #[uniffi(default = None)]
    #[prost(int64, optional, tag = "9")]
    pub due_day: Option<i64>,
    /// Epoch seconds the card is due within its day, for intraday learning cards only.
    #[uniffi(default = None)]
    #[prost(int64, optional, tag = "10")]
    pub due_at_secs: Option<i64>,
    /// The Anki day on which this card sat in AnkiDroid's own scheduler queue (today's batch). Such
    /// a card keeps AnkiDroid's order and has already been counted against its daily limits,
    /// including deck-level overrides the provider doesn't expose. `None` for every other card.
    #[uniffi(default = None)]
    #[prost(int64, optional, tag = "11")]
    pub queued_day: Option<i64>,
    /// The card's scheduler state, used to recompute interval previews offline once the labels
    /// above go stale (a card graded and requeued within the session). `None` on older phone
    /// builds and for the mock fallback, where the shipped labels are all there is.
    #[uniffi(default = None)]
    #[prost(message, optional, tag = "8")]
    pub state: Option<CardScheduleState>,
    /// The subdeck the card is in, when that isn't the batch's own deck.
    #[uniffi(default = None)]
    #[prost(int64, optional, tag = "12")]
    pub deck_id: Option<i64>,
    /// A new card's position (its `due`), which orders the new cards.
    #[uniffi(default = None)]
    #[prost(int64, optional, tag = "13")]
    pub new_position: Option<i64>,
    /// The Anki day a card buried in AnkiDroid comes back on. `None` for every other card.
    #[uniffi(default = None)]
    #[prost(int64, optional, tag = "14")]
    pub buried_until_day: Option<i64>,
}

/// A deck below the batch's deck. Its cards follow its own options, as in Anki.
#[derive(uniffi::Record, Clone)]
pub struct Subdeck {
    pub deck_id: i64,
    /// Full `::`-separated name, which places it in the tree.
    pub name: String,
    pub schedule_config: Option<DeckScheduleConfig>,
}

#[derive(uniffi::Record, Clone)]
#[cfg_attr(test, derive(Default))]
pub struct WearosDueBatch {
    pub deck_id: i64,
    pub deck_name: String,
    pub cards: Vec<WearosCard>,
    /// Anki's "next day starts at" hour for this batch (default 4am local time), so the watch can
    /// decide what is due each day offline with the same boundary the phone used.
    #[uniffi(default = 4)]
    pub rollover_hour: i32,
    /// When the phone fetched this batch, epoch milliseconds; 0 = unknown.
    #[uniffi(default = 0)]
    pub fetched_at_ms: i64,
    /// The deck's scheduling config (learning steps, graduation intervals, FSRS weights) from
    /// AnkiDroid's deck `OPTIONS`. `None` when the phone could not read it, in which case previews
    /// stay as AnkiDroid shipped them.
    #[uniffi(default = None)]
    pub schedule_config: Option<DeckScheduleConfig>,
    /// The Anki day whose AnkiDroid queue this batch carries (the cards marked with
    /// [`WearosCard::queued_day`], possibly none). On that day the watch adds no pooled new cards,
    /// since AnkiDroid already applied its own limits. `None` from older phone builds.
    #[uniffi(default = None)]
    pub queue_day: Option<i64>,
    /// Decks below this one, in Anki's deck order.
    #[uniffi(default = [])]
    pub subdecks: Vec<Subdeck>,
    /// The Anki day number of the collection's first day. Anki seeds its daily random card orders
    /// with the days since then.
    #[uniffi(default = None)]
    pub first_day: Option<i64>,
    /// How many cards outside this batch are due on the coming days, for Anki's load balancer.
    /// Empty when the collection has it off.
    #[uniffi(default = [])]
    pub due_counts: Vec<DueCounts>,
    /// The cards among those that share a note with a card in this batch, which `due_counts` leaves
    /// out. Only needed for presets that bury review siblings.
    #[uniffi(default = [])]
    pub due_siblings: Vec<DueSibling>,
}

/// A card outside the batch that shares a note with one in it.
#[derive(uniffi::Record, Clone, prost::Message)]
pub struct DueSibling {
    #[prost(int64, tag = "1")]
    pub config_id: i64,
    #[prost(int64, tag = "2")]
    pub note_id: i64,
    #[prost(int64, tag = "3")]
    pub due_day: i64,
}

/// The cards due per day among the decks that share a preset.
#[derive(uniffi::Record, Clone, prost::Message)]
pub struct DueCounts {
    #[prost(int64, tag = "1")]
    pub config_id: i64,
    /// The Anki day number of the first count.
    #[prost(int64, tag = "2")]
    pub first_day: i64,
    #[prost(int32, repeated, tag = "3")]
    pub counts: Vec<i32>,
}

#[derive(uniffi::Record, Clone, prost::Message)]
pub struct WearosAnswer {
    #[prost(string, tag = "1")]
    pub id: String,
    #[prost(int64, tag = "2")]
    pub note_id: i64,
    #[prost(int32, tag = "3")]
    pub ord: i32,
    #[prost(int32, tag = "4")]
    pub ease: i32,
    #[prost(int64, tag = "5")]
    pub time_taken_ms: i64,
    /// Deck this card was reviewed in, so the phone can select the right deck before answering when a
    /// buffer spans several decks reviewed offline and synced together. 0 means unknown, for older
    /// buffers and cross-version wire data: the phone uses the deck AnkiDroid has selected.
    #[prost(int64, tag = "6")]
    pub deck_id: i64,
}

/// A flat deck as AnkiDroid exposes it: an id plus a `::`-separated full name. Fed to
/// [`crate::deck_children`] to drive the watch's folder navigation.
#[derive(uniffi::Record, Clone, prost::Message)]
pub struct DeckInfo {
    #[prost(int64, tag = "1")]
    pub id: i64,
    #[prost(string, tag = "2")]
    pub full_name: String,
}

/// One entry in a folder level: either a folder to descend into (`is_folder`) or a studyable deck.
///
/// `id` is the deck id at this exact node, or -1 when a folder has no directly-studyable deck of
/// its own. `path` is the full `::`-joined path (used as the key to descend).
#[derive(uniffi::Record, Clone)]
pub struct DeckNodeInfo {
    pub id: i64,
    pub name: String,
    pub path: String,
    pub is_folder: bool,
}

/// The contents of one folder level in the deck hierarchy.
#[derive(uniffi::Record)]
pub struct DeckLevel {
    /// The deck sitting exactly at the current path, present when the folder itself is studyable
    /// (Anki parent decks are real decks). Null at the root.
    pub own_deck: Option<DeckNodeInfo>,
    /// Immediate children, folders first then decks, each sorted by name.
    pub children: Vec<DeckNodeInfo>,
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum CoreError {
    #[error("Database error: {error_message}")]
    DatabaseError { error_message: String },
    #[error("Serialization error: {error_message}")]
    SerializationError { error_message: String },
    #[error("State error: {error_message}")]
    StateError { error_message: String },
}

// `?` conversions let the db, proto and sync layers propagate their native errors as the right
// CoreError variant. The message is kept verbatim via `to_string()`.
impl From<rusqlite::Error> for CoreError {
    fn from(e: rusqlite::Error) -> Self {
        Self::DatabaseError { error_message: e.to_string() }
    }
}

impl From<prost::DecodeError> for CoreError {
    fn from(e: prost::DecodeError) -> Self {
        Self::SerializationError { error_message: e.to_string() }
    }
}

// zstd compression failures surface as std::io::Error. The core has no other raw io::Error source,
// so mapping it to SerializationError cannot mislabel anything else.
impl From<std::io::Error> for CoreError {
    fn from(e: std::io::Error) -> Self {
        Self::SerializationError { error_message: e.to_string() }
    }
}
