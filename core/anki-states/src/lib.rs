//! Anki's own scheduler state machine, compiled from rslib sources vendored verbatim under
//! `core/vendor/anki` (see `UPSTREAM.toml` there; `scripts/vendor-rslib.sh --check` guards them).
//!
//! The vendored files reach into the rest of rslib through `crate::...` paths. This crate provides
//! exactly those paths. Plain data types (ids, `FsrsMemoryState`, `RevlogReviewKind`,
//! `PreviewDelays`) are real; everything that would touch a collection, its storage, or the load
//! balancer only has to type-check, and its bodies are `unreachable!()` because the public API
//! below never builds a load balancer context or a `Collection`.

// Upstream code under its own lints and style; our pedantic set would only flag the vendored
// files and the Collection/load-balancer paths we compile but never call.
#![allow(
    dead_code,
    unused,
    clippy::all,
    clippy::pedantic,
    clippy::nursery,
    reason = "vendored rslib code and type-check-only stubs"
)]

// timespan.rs imports `anki_i18n::I18n` from its sibling crate; point that name back here.
extern crate self as anki_i18n;

#[rustfmt::skip]
#[path = "../../vendor/anki/rslib/src/scheduler/states/mod.rs"]
mod states;

#[rustfmt::skip]
#[path = "../../vendor/anki/rslib/src/scheduler/timespan.rs"]
mod timespan;

pub use card::FsrsMemoryState;
pub use states::load_balancer::LoadBalancer;
pub use states::review::{
    EASE_FACTOR_AGAIN_DELTA, EASE_FACTOR_EASY_DELTA, EASE_FACTOR_HARD_DELTA, INITIAL_EASE_FACTOR,
    MINIMUM_EASE_FACTOR,
};
pub use states::{
    CardState, FilteredState, LearnState, NewState, NormalState, PreviewState, RelearnState,
    ReschedulingFilterState, ReviewState, SchedulingStates,
};

use std::collections::HashMap;

use states::interval_kind::IntervalKind;
use states::steps::LearningSteps;
use states::StateContext;

/// The deck-config and per-answer inputs rslib's `CardStateUpdater::state_context` reads
/// (answering/mod.rs), owned so callers need not hold rslib's borrowed types.
#[derive(Debug, Clone)]
pub struct SchedulingConfig {
    /// Learning steps in minutes, as rslib stores them.
    pub learn_steps_mins: Vec<f32>,
    /// Relearning steps in minutes.
    pub relearn_steps_mins: Vec<f32>,
    pub graduating_interval_good: u32,
    pub graduating_interval_easy: u32,
    pub initial_ease_factor: f32,
    pub hard_multiplier: f32,
    pub easy_multiplier: f32,
    pub interval_multiplier: f32,
    pub maximum_review_interval: u32,
    pub leech_threshold: u32,
    pub lapse_multiplier: f32,
    pub minimum_lapse_interval: u32,
    /// In `0.0..1.0`, from rslib's `get_fuzz_factor`; `None` leaves intervals unfuzzed.
    pub fuzz_factor: Option<f32>,
    /// FSRS's four outcomes for the card; `None` when the deck uses SM-2.
    pub fsrs_next_states: Option<fsrs::NextStates>,
    pub fsrs_short_term_with_steps_enabled: bool,
    pub fsrs_allow_short_term: bool,
}

/// A card due within the balancer's range, `in_days` from today.
pub struct DueCard {
    pub card_id: i64,
    pub note_id: i64,
    pub preset_id: i64,
    pub in_days: u32,
}

/// Anki's load balancer over the given cards. `easy_days` has each preset's seven percentages from
/// Monday on, or none. `day_ends_at` is the next rollover in seconds of local time.
pub fn load_balancer(
    due: Vec<DueCard>,
    easy_days: HashMap<i64, Vec<f32>>,
    day_ends_at: i64,
) -> Option<LoadBalancer> {
    // A preset stands in for the decks that use it.
    let presets = easy_days.keys().map(|id| (decks::DeckId(*id), deckconfig::DeckConfigId(*id)));
    LoadBalancer::new(
        0,
        presets.collect(),
        timestamp::TimestampSecs(day_ends_at),
        &storage::SqliteStorage { due, easy_days },
    )
    .ok()
}

/// Which preset the balancer schedules a card in, and its note when siblings should be spread out.
#[derive(Clone, Copy)]
pub struct Balancing<'a> {
    pub balancer: &'a LoadBalancer,
    pub preset_id: i64,
    pub note_id: Option<i64>,
    pub fuzz_seed: Option<u64>,
}

pub fn card_scheduled(balancer: &mut LoadBalancer, card: &DueCard) {
    balancer.add_card(
        card::CardId(card.card_id),
        notes::NoteId(card.note_id),
        deckconfig::DeckConfigId(card.preset_id),
        card.in_days,
    );
}

pub fn card_undone(balancer: &mut LoadBalancer, card_id: i64) {
    balancer.remove_card(card::CardId(card_id));
}

/// rslib's `CardState::next_states` with a context built like `state_context`, for a card in a
/// normal deck. Without `balancing` an interval only gets its plain fuzz.
pub fn next_states(
    current: CardState,
    config: &SchedulingConfig,
    balancing: Option<Balancing>,
) -> SchedulingStates {
    let load_balancer_ctx = balancing.map(|b| {
        let preset = deckconfig::DeckConfigId(b.preset_id);
        b.balancer.review_context(b.note_id.map(notes::NoteId), preset).set_fuzz_seed(b.fuzz_seed)
    });
    let ctx = StateContext {
        fuzz_factor: config.fuzz_factor,
        fsrs_next_states: config.fsrs_next_states.clone(),
        fsrs_short_term_with_steps_enabled: config.fsrs_short_term_with_steps_enabled,
        fsrs_allow_short_term: config.fsrs_allow_short_term,
        steps: LearningSteps::new(&config.learn_steps_mins),
        graduating_interval_good: config.graduating_interval_good,
        graduating_interval_easy: config.graduating_interval_easy,
        initial_ease_factor: config.initial_ease_factor,
        hard_multiplier: config.hard_multiplier,
        easy_multiplier: config.easy_multiplier,
        interval_multiplier: config.interval_multiplier,
        maximum_review_interval: config.maximum_review_interval,
        leech_threshold: config.leech_threshold,
        load_balancer_ctx,
        relearn_steps: LearningSteps::new(&config.relearn_steps_mins),
        lapse_multiplier: config.lapse_multiplier,
        minimum_lapse_interval: config.minimum_lapse_interval,
        in_filtered_deck: false,
        preview_delays: scheduler::answering::PreviewDelays::default(),
    };
    current.next_states(&ctx)
}

/// The delay of the step a learning card with `remaining_steps` is on, in seconds (rslib's
/// `LearningSteps::current_delay_secs`, which answering/current.rs uses for `scheduled_secs`).
pub fn current_delay_secs(steps_mins: &[f32], remaining_steps: u32) -> u32 {
    LearningSteps::new(steps_mins).current_delay_secs(remaining_steps)
}

/// The state's interval in seconds.
pub fn interval_secs(state: CardState) -> u32 {
    state.interval_kind().as_seconds()
}

/// The interval in seconds as `describe_next_states` labels it, where a learning step that reaches
/// the next rollover reads as days.
pub fn labelled_secs(state: CardState, secs_until_rollover: u32) -> u32 {
    state.interval_kind().maybe_as_days(secs_until_rollover).as_seconds()
}

/// When a card in this state is next due: a learning step that reaches the next rollover counts in
/// days, like any longer interval.
pub enum Placement {
    InSecs(u32),
    InDays(u32),
}

pub fn placement(state: CardState, secs_until_rollover: u32) -> Placement {
    match state.interval_kind().maybe_as_days(secs_until_rollover) {
        IntervalKind::InSecs(secs) => Placement::InSecs(secs),
        IntervalKind::InDays(days) => Placement::InDays(days),
    }
}

/// rslib's answer-button label ("<10m", "4d", "1.5mo") with Anki's English template strings.
pub fn answer_button_time(seconds: u32, learn_ahead_secs: u32) -> String {
    timespan::answer_button_time_collapsible(seconds, learn_ahead_secs, &I18n)
}

/// Stand-in for `anki_i18n::I18n` carrying only the English `scheduling-answer-button-time-*`
/// templates (ftl/core/scheduling.ftl). The f32 Display impl prints the shortest form ("1", "1.1"),
/// which is how Fluent renders these amounts.
pub struct I18n;

impl I18n {
    pub fn scheduling_answer_button_time_seconds(&self, amount: f32) -> String {
        format!("{amount}s")
    }

    pub fn scheduling_answer_button_time_minutes(&self, amount: f32) -> String {
        format!("{amount}m")
    }

    pub fn scheduling_answer_button_time_hours(&self, amount: f32) -> String {
        format!("{amount}h")
    }

    pub fn scheduling_answer_button_time_days(&self, amount: f32) -> String {
        format!("{amount}d")
    }

    pub fn scheduling_answer_button_time_months(&self, amount: f32) -> String {
        format!("{amount}mo")
    }

    pub fn scheduling_answer_button_time_years(&self, amount: f32) -> String {
        format!("{amount}y")
    }

    pub fn scheduling_end(&self) -> String {
        "(end)".to_string()
    }

    pub fn scheduling_time_span_seconds(&self, _amount: f32) -> String {
        unreachable!("time_span is not used")
    }

    pub fn scheduling_time_span_minutes(&self, _amount: f32) -> String {
        unreachable!("time_span is not used")
    }

    pub fn scheduling_time_span_hours(&self, _amount: f32) -> String {
        unreachable!("time_span is not used")
    }

    pub fn scheduling_time_span_days(&self, _amount: f32) -> String {
        unreachable!("time_span is not used")
    }

    pub fn scheduling_time_span_months(&self, _amount: f32) -> String {
        unreachable!("time_span is not used")
    }

    pub fn scheduling_time_span_years(&self, _amount: f32) -> String {
        unreachable!("time_span is not used")
    }
}

mod prelude {
    pub(crate) use crate::card::CardId;
    pub(crate) use crate::collection::Collection;
    pub(crate) use crate::deckconfig::DeckConfig;
    pub(crate) use crate::decks::DeckId;
    pub(crate) use crate::error::{AnkiError, OrNotFound, Result};
    pub(crate) use crate::timestamp::TimestampSecs;
}

mod card {
    use std::fmt;

    use crate::decks::DeckId;

    #[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
    pub struct CardId(pub i64);

    impl fmt::Display for CardId {
        fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            write!(f, "{}", self.0)
        }
    }

    /// rslib card/mod.rs.
    #[derive(Debug, Clone, Copy, PartialEq)]
    pub struct FsrsMemoryState {
        pub stability: f32,
        pub difficulty: f32,
    }

    impl From<fsrs::MemoryState> for FsrsMemoryState {
        fn from(value: fsrs::MemoryState) -> Self {
            Self { stability: value.stability, difficulty: value.difficulty }
        }
    }

    impl From<FsrsMemoryState> for fsrs::MemoryState {
        fn from(value: FsrsMemoryState) -> Self {
            Self { stability: value.stability, difficulty: value.difficulty }
        }
    }

    pub(crate) struct Card {
        pub deck_id: DeckId,
        pub original_deck_id: DeckId,
    }

    impl Card {
        pub(crate) fn get_fuzz_factor(&self, _for_reschedule: bool) -> Option<f32> {
            unreachable!("only reached through Collection")
        }
    }
}

mod decks {
    use std::fmt;

    use crate::deckconfig::DeckConfigId;

    #[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
    pub struct DeckId(pub i64);

    impl fmt::Display for DeckId {
        fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
            write!(f, "{}", self.0)
        }
    }

    pub(crate) struct Deck;

    impl Deck {
        pub(crate) fn config_id(&self) -> Option<DeckConfigId> {
            unreachable!("only reached through Collection")
        }
    }
}

mod deckconfig {
    #[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
    pub struct DeckConfigId(pub i64);

    pub struct DeckConfig {
        pub inner: DeckConfigInner,
    }

    pub struct DeckConfigInner {
        pub maximum_review_interval: u32,
        pub easy_days_percentages: Vec<f32>,
    }
}

mod notes {
    #[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
    pub struct NoteId(pub i64);
}

mod revlog {
    /// rslib revlog/mod.rs.
    #[derive(Debug, Clone, Copy, PartialEq, Eq)]
    pub enum RevlogReviewKind {
        Learning = 0,
        Review = 1,
        Relearning = 2,
        Filtered = 3,
        Manual = 4,
        Rescheduled = 5,
    }
}

mod error {
    use std::fmt;

    pub type Result<T, E = AnkiError> = std::result::Result<T, E>;

    #[derive(Debug)]
    pub enum AnkiError {
        InvalidInput(InvalidInputError),
    }

    impl From<InvalidInputError> for AnkiError {
        fn from(value: InvalidInputError) -> Self {
            Self::InvalidInput(value)
        }
    }

    #[derive(Debug)]
    pub struct InvalidInputError {
        pub message: String,
        pub source: Option<Box<dyn std::error::Error + Send + Sync>>,
        pub backtrace: Option<std::backtrace::Backtrace>,
    }

    pub(crate) trait OrNotFound<T> {
        fn or_not_found(self, identifier: impl fmt::Display) -> Result<T>;
    }

    impl<T> OrNotFound<T> for Option<T> {
        fn or_not_found(self, _identifier: impl fmt::Display) -> Result<T> {
            unreachable!("only reached through Collection")
        }
    }
}

mod timestamp {
    #[derive(Debug, Clone, Copy)]
    pub struct TimestampSecs(pub i64);

    impl TimestampSecs {
        pub(crate) fn adding_secs(self, secs: i64) -> Self {
            Self(self.0 + secs)
        }

        /// The balancer's times are already local, and it only asks for the weekday.
        pub(crate) fn local_datetime(self) -> crate::error::Result<chrono::NaiveDate> {
            let days = u64::try_from(self.0.div_euclid(86_400)).unwrap_or(0);
            Ok(chrono::NaiveDate::default() + chrono::Days::new(days))
        }
    }
}

mod storage {
    use std::collections::HashMap;

    use crate::card::{Card, CardId};
    use crate::deckconfig::{DeckConfig, DeckConfigId, DeckConfigInner};
    use crate::decks::{Deck, DeckId};
    use crate::error::Result;
    use crate::notes::NoteId;

    /// What the load balancer reads from the collection.
    #[derive(Default)]
    pub struct SqliteStorage {
        pub(crate) due: Vec<crate::DueCard>,
        pub(crate) easy_days: HashMap<i64, Vec<f32>>,
    }

    impl SqliteStorage {
        pub(crate) fn get_card(&self, _id: CardId) -> Result<Option<Card>> {
            unreachable!("no collection storage")
        }

        pub(crate) fn get_deck(&self, _id: DeckId) -> Result<Option<Deck>> {
            unreachable!("no collection storage")
        }

        pub(crate) fn get_all_cards_due_in_range(
            &self,
            min_day: u32,
            max_day: u32,
        ) -> Result<Vec<Vec<(CardId, NoteId, DeckId)>>> {
            let mut days = vec![Vec::new(); (max_day - min_day) as usize];
            for card in self.due.iter().filter(|c| (min_day..max_day).contains(&c.in_days)) {
                let ids = (CardId(card.card_id), NoteId(card.note_id), DeckId(card.preset_id));
                days[(card.in_days - min_day) as usize].push(ids);
            }
            Ok(days)
        }

        pub(crate) fn get_deck_config_map(&self) -> Result<HashMap<DeckConfigId, DeckConfig>> {
            let config = |percentages: &Vec<f32>| DeckConfig {
                inner: DeckConfigInner {
                    maximum_review_interval: 0,
                    easy_days_percentages: percentages.clone(),
                },
            };
            Ok(self.easy_days.iter().map(|(id, days)| (DeckConfigId(*id), config(days))).collect())
        }
    }
}

mod collection {
    use crate::deckconfig::{DeckConfig, DeckConfigId};
    use crate::decks::DeckId;
    use crate::error::Result;
    use crate::storage::SqliteStorage;

    pub struct Collection {
        pub(crate) storage: SqliteStorage,
    }

    impl Collection {
        pub(crate) fn home_deck_config(
            &self,
            _config_id: Option<DeckConfigId>,
            _home_deck_id: DeckId,
        ) -> Result<DeckConfig> {
            unreachable!("no collection")
        }
    }
}

mod scheduler {
    pub(crate) mod answering {
        /// rslib scheduler/answering/mod.rs.
        #[derive(Debug, Default)]
        pub(crate) struct PreviewDelays {
            pub again: u32,
            pub hard: u32,
            pub good: u32,
        }
    }
}
