//! Protobuf wire format for the due batch. The schema is `prost`-annotated Rust structs with a
//! derived codec, so there is no `protoc` or `build.rs` and it builds anywhere the crate does.
//! `sync.rs` wraps [`encode_due_batch`] and [`decode_due_batch`] in zstd for the transfer.

use crate::day::DEFAULT_ROLLOVER_HOUR;
use crate::models::{
    CoreError, DeckInfo, DueCounts, DueSibling, Subdeck, WearosAnswer, WearosCard, WearosDueBatch,
};
use crate::sched::{CardScheduleState, DeckScheduleConfig};
use prost::Message;

#[derive(Clone, PartialEq, prost::Message)]
struct CardPb {
    #[prost(int64, tag = "1")]
    id: i64,
    #[prost(int64, tag = "2")]
    note_id: i64,
    #[prost(int32, tag = "3")]
    ord: i32,
    #[prost(string, tag = "4")]
    front: String,
    #[prost(string, tag = "5")]
    back: String,
    #[prost(int32, tag = "6")]
    button_count: i32,
    #[prost(string, repeated, tag = "7")]
    next_review_times: Vec<String>,
    // Additive: absent from older encoders. `None` (not an all-default message) means "the phone
    // did not send state", which callers must distinguish from a genuinely new card's zeros.
    #[prost(message, optional, tag = "8")]
    state: Option<CardStatePb>,
    // Additive: `optional`, so an older encoder that omits them decodes to `None`, not 0.
    #[prost(int64, optional, tag = "9")]
    due_day: Option<i64>,
    #[prost(int64, optional, tag = "10")]
    due_at_secs: Option<i64>,
    #[prost(int64, optional, tag = "11")]
    queued_day: Option<i64>,
    #[prost(int64, optional, tag = "12")]
    deck_id: Option<i64>,
    #[prost(int64, optional, tag = "13")]
    new_position: Option<i64>,
    #[prost(int64, optional, tag = "14")]
    buried_until_day: Option<i64>,
}

/// Scheduler state for one card, read from `FlashCardsContract.Card`.
#[derive(Clone, PartialEq, prost::Message)]
struct CardStatePb {
    #[prost(int32, tag = "1")]
    queue: i32,
    // Additive: an older encoder omits it (decodes to 0), so senders must set it explicitly.
    #[prost(int32, tag = "8")]
    card_type: i32,
    #[prost(double, tag = "2")]
    interval_days: f64,
    #[prost(int32, tag = "3")]
    learning_step: i32,
    #[prost(double, tag = "4")]
    stability: f64,
    // Additive: an older encoder omits it (decodes to 0.0), which reads as "unknown ease".
    #[prost(double, tag = "7")]
    ease_factor: f64,
    #[prost(double, tag = "5")]
    difficulty: f64,
    #[prost(double, tag = "6")]
    elapsed_days: f64,
    // Additive: an older encoder omits it (decodes to 0), which reads as "unknown last review".
    #[prost(int64, tag = "9")]
    last_review_secs: i64,
    #[prost(int64, optional, tag = "10")]
    fuzz_seed: Option<i64>,
    // Additive: an older encoder omits both (decodes to None), so previews fall back to the
    // default retention and the default weights' decay.
    #[prost(double, optional, tag = "11")]
    fsrs_retention: Option<f64>,
    #[prost(double, optional, tag = "12")]
    fsrs_decay: Option<f64>,
    #[prost(int32, tag = "13")]
    lapses: i32,
    #[prost(int64, optional, tag = "14")]
    due_day: Option<i64>,
}

#[derive(Clone, PartialEq, prost::Message)]
struct DueBatchPb {
    #[prost(int64, tag = "1")]
    deck_id: i64,
    #[prost(string, tag = "2")]
    deck_name: String,
    #[prost(message, repeated, tag = "3")]
    cards: Vec<CardPb>,
    // Additive: the deck's scheduling config, absent from older encoders.
    #[prost(message, optional, tag = "4")]
    schedule_config: Option<DeckConfigPb>,
    // Additive and optional: absent (older encoder) restores Anki's default, while 0 is a real
    // midnight rollover.
    #[prost(int32, optional, tag = "5")]
    rollover_hour: Option<i32>,
    // Additive: absent decodes as 0, which reads as "fetch time unknown".
    #[prost(int64, tag = "6")]
    fetched_at_ms: i64,
    #[prost(int64, optional, tag = "7")]
    queue_day: Option<i64>,
    #[prost(message, repeated, tag = "8")]
    subdecks: Vec<SubdeckPb>,
    #[prost(int64, optional, tag = "9")]
    first_day: Option<i64>,
    #[prost(message, repeated, tag = "10")]
    due_counts: Vec<DueCountsPb>,
    #[prost(message, repeated, tag = "11")]
    due_siblings: Vec<DueSiblingPb>,
}

#[derive(Clone, PartialEq, prost::Message)]
struct DueSiblingPb {
    #[prost(int64, tag = "1")]
    config_id: i64,
    #[prost(int64, tag = "2")]
    note_id: i64,
    #[prost(int64, tag = "3")]
    due_day: i64,
}

#[derive(Clone, PartialEq, prost::Message)]
struct DueCountsPb {
    #[prost(int64, tag = "1")]
    config_id: i64,
    #[prost(int64, tag = "2")]
    first_day: i64,
    #[prost(int32, repeated, tag = "3")]
    counts: Vec<i32>,
}

#[derive(Clone, PartialEq, prost::Message)]
struct SubdeckPb {
    #[prost(int64, tag = "1")]
    deck_id: i64,
    #[prost(string, tag = "2")]
    name: String,
    #[prost(message, optional, tag = "3")]
    schedule_config: Option<DeckConfigPb>,
}

#[derive(Clone, PartialEq, prost::Message)]
struct DeckExtrasPb {
    #[prost(message, repeated, tag = "1")]
    subdecks: Vec<SubdeckPb>,
    #[prost(message, repeated, tag = "2")]
    due_counts: Vec<DueCountsPb>,
    #[prost(message, repeated, tag = "3")]
    due_siblings: Vec<DueSiblingPb>,
}

/// The deck scheduling config, from AnkiDroid's deck `OPTIONS` JSON.
#[derive(Clone, PartialEq, prost::Message)]
#[expect(clippy::struct_excessive_bools, reason = "each mirrors one of Anki's deck options")]
struct DeckConfigPb {
    #[prost(double, repeated, tag = "1")]
    learn_steps: Vec<f64>,
    #[prost(double, repeated, tag = "2")]
    relearn_steps: Vec<f64>,
    #[prost(int32, tag = "3")]
    graduating_interval_days: i32,
    #[prost(int32, tag = "4")]
    easy_interval_days: i32,
    #[prost(double, tag = "5")]
    hard_multiplier: f64,
    #[prost(double, tag = "6")]
    interval_multiplier: f64,
    #[prost(double, tag = "7")]
    easy_bonus: f64,
    #[prost(int32, tag = "8")]
    max_interval_days: i32,
    #[prost(double, tag = "9")]
    lapse_multiplier: f64,
    #[prost(int32, tag = "10")]
    lapse_min_interval_days: i32,
    #[prost(double, repeated, tag = "11")]
    fsrs_weights: Vec<f64>,
    #[prost(double, tag = "12")]
    desired_retention: f64,
    // Additive and optional: absent restores Anki's defaults, while 0 is a real limit (a deck with
    // new cards switched off).
    #[prost(int32, optional, tag = "13")]
    new_per_day: Option<i32>,
    #[prost(int32, optional, tag = "14")]
    reviews_per_day: Option<i32>,
    // Additive: absent decodes to 0, which is Anki's default (mix with reviews).
    #[prost(int32, tag = "15")]
    new_mix: i32,
    #[prost(int32, tag = "16")]
    interday_learning_mix: i32,
    // Additive: absent decodes to None (false), matching decks whose cards carry no FSRS state.
    #[prost(bool, optional, tag = "17")]
    fsrs_cards_in_deck: Option<bool>,
    #[prost(bool, optional, tag = "18")]
    fsrs: Option<bool>,
    // Additive: absent restores Anki's defaults, which are 0 or off for the rest.
    #[prost(double, optional, tag = "19")]
    initial_ease: Option<f64>,
    #[prost(int32, optional, tag = "20")]
    leech_threshold: Option<i32>,
    #[prost(bool, tag = "21")]
    leech_suspend: bool,
    #[prost(bool, tag = "22")]
    bury_new: bool,
    #[prost(bool, tag = "23")]
    bury_reviews: bool,
    #[prost(bool, tag = "24")]
    bury_interday_learning: bool,
    #[prost(int32, tag = "25")]
    new_gather_priority: i32,
    #[prost(int32, tag = "26")]
    new_sort_order: i32,
    #[prost(int32, tag = "27")]
    review_order: i32,
    #[prost(int64, tag = "28")]
    config_id: i64,
    #[prost(double, repeated, tag = "29")]
    easy_days: Vec<f64>,
}

impl From<WearosCard> for CardPb {
    fn from(c: WearosCard) -> Self {
        Self {
            id: c.id,
            note_id: c.note_id,
            ord: c.ord,
            front: c.front,
            back: c.back,
            button_count: c.button_count,
            next_review_times: c.next_review_times,
            state: c.state.map(CardStatePb::from),
            due_day: c.due_day,
            due_at_secs: c.due_at_secs,
            queued_day: c.queued_day,
            deck_id: c.deck_id,
            new_position: c.new_position,
            buried_until_day: c.buried_until_day,
        }
    }
}

impl From<CardScheduleState> for CardStatePb {
    fn from(s: CardScheduleState) -> Self {
        Self {
            queue: s.queue,
            card_type: s.card_type,
            interval_days: s.interval_days,
            learning_step: s.learning_step,
            stability: s.stability,
            difficulty: s.difficulty,
            elapsed_days: s.elapsed_days,
            ease_factor: s.ease_factor,
            last_review_secs: s.last_review_secs,
            fuzz_seed: s.fuzz_seed,
            fsrs_retention: s.fsrs_retention,
            fsrs_decay: s.fsrs_decay,
            lapses: s.lapses,
            due_day: s.due_day,
        }
    }
}

impl From<CardStatePb> for CardScheduleState {
    fn from(s: CardStatePb) -> Self {
        Self {
            queue: s.queue,
            card_type: s.card_type,
            interval_days: s.interval_days,
            learning_step: s.learning_step,
            stability: s.stability,
            difficulty: s.difficulty,
            elapsed_days: s.elapsed_days,
            ease_factor: s.ease_factor,
            last_review_secs: s.last_review_secs,
            fuzz_seed: s.fuzz_seed,
            fsrs_retention: s.fsrs_retention,
            fsrs_decay: s.fsrs_decay,
            lapses: s.lapses,
            due_day: s.due_day,
        }
    }
}

impl From<DeckScheduleConfig> for DeckConfigPb {
    fn from(c: DeckScheduleConfig) -> Self {
        Self {
            learn_steps: c.learn_steps,
            relearn_steps: c.relearn_steps,
            graduating_interval_days: c.graduating_interval_days,
            easy_interval_days: c.easy_interval_days,
            hard_multiplier: c.hard_multiplier,
            interval_multiplier: c.interval_multiplier,
            easy_bonus: c.easy_bonus,
            max_interval_days: c.max_interval_days,
            lapse_multiplier: c.lapse_multiplier,
            lapse_min_interval_days: c.lapse_min_interval_days,
            fsrs_weights: c.fsrs_weights,
            desired_retention: c.desired_retention,
            new_per_day: Some(c.new_per_day),
            reviews_per_day: Some(c.reviews_per_day),
            new_mix: c.new_mix,
            interday_learning_mix: c.interday_learning_mix,
            fsrs_cards_in_deck: Some(c.fsrs_cards_in_deck),
            fsrs: c.fsrs,
            initial_ease: Some(c.initial_ease),
            leech_threshold: Some(c.leech_threshold),
            leech_suspend: c.leech_suspend,
            bury_new: c.bury_new,
            bury_reviews: c.bury_reviews,
            bury_interday_learning: c.bury_interday_learning,
            new_gather_priority: c.new_gather_priority,
            new_sort_order: c.new_sort_order,
            review_order: c.review_order,
            config_id: c.config_id,
            easy_days: c.easy_days,
        }
    }
}

impl From<DeckConfigPb> for DeckScheduleConfig {
    fn from(c: DeckConfigPb) -> Self {
        let defaults = Self::default();
        Self {
            learn_steps: c.learn_steps,
            relearn_steps: c.relearn_steps,
            graduating_interval_days: c.graduating_interval_days,
            easy_interval_days: c.easy_interval_days,
            hard_multiplier: c.hard_multiplier,
            interval_multiplier: c.interval_multiplier,
            easy_bonus: c.easy_bonus,
            max_interval_days: c.max_interval_days,
            lapse_multiplier: c.lapse_multiplier,
            lapse_min_interval_days: c.lapse_min_interval_days,
            fsrs_weights: c.fsrs_weights,
            desired_retention: c.desired_retention,
            new_per_day: c.new_per_day.unwrap_or(defaults.new_per_day),
            reviews_per_day: c.reviews_per_day.unwrap_or(defaults.reviews_per_day),
            new_mix: c.new_mix,
            interday_learning_mix: c.interday_learning_mix,
            fsrs_cards_in_deck: c.fsrs_cards_in_deck.unwrap_or(false),
            config_id: c.config_id,
            easy_days: c.easy_days,
            fsrs: c.fsrs,
            initial_ease: c.initial_ease.unwrap_or(defaults.initial_ease),
            leech_threshold: c.leech_threshold.unwrap_or(defaults.leech_threshold),
            leech_suspend: c.leech_suspend,
            bury_new: c.bury_new,
            bury_reviews: c.bury_reviews,
            bury_interday_learning: c.bury_interday_learning,
            new_gather_priority: c.new_gather_priority,
            new_sort_order: c.new_sort_order,
            review_order: c.review_order,
        }
    }
}

impl From<CardPb> for WearosCard {
    fn from(c: CardPb) -> Self {
        Self {
            id: c.id,
            note_id: c.note_id,
            ord: c.ord,
            front: c.front,
            back: c.back,
            button_count: c.button_count,
            next_review_times: c.next_review_times,
            state: c.state.map(CardScheduleState::from),
            due_day: c.due_day,
            due_at_secs: c.due_at_secs,
            queued_day: c.queued_day,
            deck_id: c.deck_id,
            new_position: c.new_position,
            buried_until_day: c.buried_until_day,
        }
    }
}

impl From<DueSibling> for DueSiblingPb {
    fn from(s: DueSibling) -> Self {
        Self { config_id: s.config_id, note_id: s.note_id, due_day: s.due_day }
    }
}

impl From<DueSiblingPb> for DueSibling {
    fn from(s: DueSiblingPb) -> Self {
        Self { config_id: s.config_id, note_id: s.note_id, due_day: s.due_day }
    }
}

impl From<DueCounts> for DueCountsPb {
    fn from(c: DueCounts) -> Self {
        Self { config_id: c.config_id, first_day: c.first_day, counts: c.counts }
    }
}

impl From<DueCountsPb> for DueCounts {
    fn from(c: DueCountsPb) -> Self {
        Self { config_id: c.config_id, first_day: c.first_day, counts: c.counts }
    }
}

impl From<Subdeck> for SubdeckPb {
    fn from(d: Subdeck) -> Self {
        Self {
            deck_id: d.deck_id,
            name: d.name,
            schedule_config: d.schedule_config.map(DeckConfigPb::from),
        }
    }
}

impl From<SubdeckPb> for Subdeck {
    fn from(d: SubdeckPb) -> Self {
        Self {
            deck_id: d.deck_id,
            name: d.name,
            schedule_config: d.schedule_config.map(DeckScheduleConfig::from),
        }
    }
}

impl From<WearosDueBatch> for DueBatchPb {
    fn from(b: WearosDueBatch) -> Self {
        Self {
            deck_id: b.deck_id,
            deck_name: b.deck_name,
            cards: b.cards.into_iter().map(CardPb::from).collect(),
            schedule_config: b.schedule_config.map(DeckConfigPb::from),
            rollover_hour: Some(b.rollover_hour),
            fetched_at_ms: b.fetched_at_ms,
            queue_day: b.queue_day,
            subdecks: b.subdecks.into_iter().map(Into::into).collect(),
            first_day: b.first_day,
            due_counts: b.due_counts.into_iter().map(Into::into).collect(),
            due_siblings: b.due_siblings.into_iter().map(Into::into).collect(),
        }
    }
}

impl From<DueBatchPb> for WearosDueBatch {
    fn from(b: DueBatchPb) -> Self {
        Self {
            deck_id: b.deck_id,
            deck_name: b.deck_name,
            cards: b.cards.into_iter().map(WearosCard::from).collect(),
            schedule_config: b.schedule_config.map(DeckScheduleConfig::from),
            rollover_hour: b.rollover_hour.unwrap_or(DEFAULT_ROLLOVER_HOUR),
            fetched_at_ms: b.fetched_at_ms,
            queue_day: b.queue_day,
            subdecks: b.subdecks.into_iter().map(Into::into).collect(),
            first_day: b.first_day,
            due_counts: b.due_counts.into_iter().map(Into::into).collect(),
            due_siblings: b.due_siblings.into_iter().map(Into::into).collect(),
        }
    }
}

/// Encode a due batch as protobuf bytes (infallible; prost encoding cannot fail).
pub fn encode_due_batch(batch: WearosDueBatch) -> Vec<u8> {
    DueBatchPb::from(batch).encode_to_vec()
}

/// Decode protobuf bytes produced by [`encode_due_batch`].
pub fn decode_due_batch(bytes: &[u8]) -> Result<WearosDueBatch, CoreError> {
    Ok(DueBatchPb::decode(bytes)?.into())
}

/// Encode one card as protobuf bytes (infallible; prost encoding cannot fail). Used to store a
/// card's full state in the watch's local pool.
pub fn encode_card(card: WearosCard) -> Vec<u8> {
    CardPb::from(card).encode_to_vec()
}

/// Decode protobuf bytes produced by [`encode_card`].
pub fn decode_card(bytes: &[u8]) -> Result<WearosCard, CoreError> {
    Ok(CardPb::decode(bytes)?.into())
}

/// What the pool stores with a deck besides its options.
#[derive(Default)]
pub struct DeckExtras {
    pub subdecks: Vec<Subdeck>,
    pub due_counts: Vec<DueCounts>,
    pub due_siblings: Vec<DueSibling>,
}

pub fn encode_deck_extras(extras: DeckExtras) -> Vec<u8> {
    DeckExtrasPb {
        subdecks: extras.subdecks.into_iter().map(Into::into).collect(),
        due_counts: extras.due_counts.into_iter().map(Into::into).collect(),
        due_siblings: extras.due_siblings.into_iter().map(Into::into).collect(),
    }
    .encode_to_vec()
}

pub fn decode_deck_extras(bytes: &[u8]) -> Result<DeckExtras, CoreError> {
    let extras = DeckExtrasPb::decode(bytes)?;
    Ok(DeckExtras {
        subdecks: extras.subdecks.into_iter().map(Into::into).collect(),
        due_counts: extras.due_counts.into_iter().map(Into::into).collect(),
        due_siblings: extras.due_siblings.into_iter().map(Into::into).collect(),
    })
}

/// Encode a deck schedule config as protobuf bytes (infallible).
pub fn encode_deck_config(config: DeckScheduleConfig) -> Vec<u8> {
    DeckConfigPb::from(config).encode_to_vec()
}

/// Decode protobuf bytes produced by [`encode_deck_config`].
pub fn decode_deck_config(bytes: &[u8]) -> Result<DeckScheduleConfig, CoreError> {
    Ok(DeckConfigPb::decode(bytes)?.into())
}

#[derive(Clone, PartialEq, prost::Message)]
struct AnswerPb {
    #[prost(string, tag = "1")]
    id: String,
    #[prost(int64, tag = "2")]
    note_id: i64,
    #[prost(int32, tag = "3")]
    ord: i32,
    #[prost(int32, tag = "4")]
    ease: i32,
    #[prost(int64, tag = "5")]
    time_taken_ms: i64,
    // Additive field: an old encoder omits it (decodes to 0) and an old decoder ignores it, so watch
    // and phone stay wire-compatible across versions. 0 means unknown deck, and the phone uses the
    // selected one.
    #[prost(int64, tag = "6")]
    deck_id: i64,
}

#[derive(Clone, PartialEq, prost::Message)]
struct AnswersPb {
    #[prost(message, repeated, tag = "1")]
    answers: Vec<AnswerPb>,
}

impl From<WearosAnswer> for AnswerPb {
    fn from(a: WearosAnswer) -> Self {
        Self {
            id: a.id,
            note_id: a.note_id,
            ord: a.ord,
            ease: a.ease,
            time_taken_ms: a.time_taken_ms,
            deck_id: a.deck_id,
        }
    }
}

impl From<AnswerPb> for WearosAnswer {
    fn from(a: AnswerPb) -> Self {
        Self {
            id: a.id,
            note_id: a.note_id,
            ord: a.ord,
            ease: a.ease,
            time_taken_ms: a.time_taken_ms,
            deck_id: a.deck_id,
        }
    }
}

/// Encode buffered answers as protobuf bytes (infallible; prost encoding cannot fail).
pub fn encode_answers(answers: Vec<WearosAnswer>) -> Vec<u8> {
    AnswersPb { answers: answers.into_iter().map(AnswerPb::from).collect() }.encode_to_vec()
}

/// Decode protobuf bytes produced by [`encode_answers`].
pub fn decode_answers(bytes: &[u8]) -> Result<Vec<WearosAnswer>, CoreError> {
    Ok(AnswersPb::decode(bytes)?.answers.into_iter().map(WearosAnswer::from).collect())
}

#[derive(Clone, PartialEq, prost::Message)]
struct DeckPb {
    #[prost(int64, tag = "1")]
    id: i64,
    #[prost(string, tag = "2")]
    full_name: String,
}

#[derive(Clone, PartialEq, prost::Message)]
struct DecksPb {
    #[prost(message, repeated, tag = "1")]
    decks: Vec<DeckPb>,
}

impl From<DeckInfo> for DeckPb {
    fn from(d: DeckInfo) -> Self {
        Self { id: d.id, full_name: d.full_name }
    }
}

impl From<DeckPb> for DeckInfo {
    fn from(d: DeckPb) -> Self {
        Self { id: d.id, full_name: d.full_name }
    }
}

/// Encode the watch-visible deck list as protobuf bytes (infallible; prost encoding cannot fail).
pub fn encode_decks(decks: Vec<DeckInfo>) -> Vec<u8> {
    DecksPb { decks: decks.into_iter().map(DeckPb::from).collect() }.encode_to_vec()
}

/// Decode protobuf bytes produced by [`encode_decks`].
pub fn decode_decks(bytes: &[u8]) -> Result<Vec<DeckInfo>, CoreError> {
    Ok(DecksPb::decode(bytes)?.decks.into_iter().map(DeckInfo::from).collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_an_older_encoder_without_the_optional_fields_decodes_to_anki_defaults() {
        let old = DueBatchPb {
            deck_id: 1,
            deck_name: "D".to_string(),
            cards: Vec::new(),
            schedule_config: Some(DeckConfigPb {
                new_per_day: None,
                reviews_per_day: None,
                ..Default::default()
            }),
            rollover_hour: None,
            fetched_at_ms: 0,
            queue_day: None,
            ..Default::default()
        };
        let decoded = decode_due_batch(&old.encode_to_vec()).unwrap();
        assert_eq!(decoded.rollover_hour, DEFAULT_ROLLOVER_HOUR);
        let config = decoded.schedule_config.unwrap();
        assert_eq!(config.new_per_day, 20);
        assert_eq!(config.reviews_per_day, 200);
    }
}
