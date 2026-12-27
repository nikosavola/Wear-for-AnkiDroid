//! Wire-format round trips (zstd + proto) for due batches, answers, and decks.

use crate::proto::{
    decode_answers, decode_decks, decode_due_batch, encode_answers, encode_decks, encode_due_batch,
};
use crate::*;

#[test]
fn test_serialization_due_batch() {
    let card = WearosCard {
        id: 1,
        note_id: 2,
        ord: 0,
        front: "Q".to_string(),
        back: "A".to_string(),
        button_count: 4,
        next_review_times: vec![
            "1m".to_string(),
            "10m".to_string(),
            "4d".to_string(),
            "7d".to_string(),
        ],
        ..Default::default()
    };
    let batch = WearosDueBatch {
        deck_id: 123,
        deck_name: "Test Deck".to_string(),
        cards: vec![card],
        rollover_hour: 4,
        ..Default::default()
    };

    let bytes = serialize_due_batch(batch).unwrap();
    let deserialized = deserialize_due_batch(bytes).unwrap();

    assert_eq!(deserialized.deck_id, 123);
    assert_eq!(deserialized.deck_name, "Test Deck");
    assert_eq!(deserialized.cards.len(), 1);
    assert_eq!(deserialized.cards[0].id, 1);
    assert_eq!(deserialized.cards[0].front, "Q");
}

fn card_with_front(front: &str) -> WearosCard {
    WearosCard {
        id: 1,
        note_id: 2,
        ord: 0,
        front: front.to_string(),
        back: "A".to_string(),
        button_count: 4,
        next_review_times: vec!["1m".to_string()],
        ..Default::default()
    }
}

#[test]
fn test_due_batch_is_zstd_framed_and_smaller() {
    // A repetitive payload must come back zstd-framed and meaningfully smaller than raw JSON.
    let front = "<b>repeated content </b>".repeat(200);
    let json_len = serde_json::to_vec(&card_with_front(&front)).unwrap().len();
    let batch = WearosDueBatch {
        deck_id: 1,
        deck_name: "D".to_string(),
        cards: vec![card_with_front(&front)],
        rollover_hour: 4,
        ..Default::default()
    };
    let bytes = serialize_due_batch(batch).unwrap();
    // zstd frame magic number (little-endian 0xFD2FB528).
    assert_eq!(&bytes[..4], &[0x28, 0xb5, 0x2f, 0xfd], "payload is not zstd-framed");
    assert!(
        bytes.len() < json_len,
        "zstd+proto did not shrink the payload: {} vs {json_len}",
        bytes.len()
    );
}

#[test]
fn test_due_batch_round_trips_via_zstd_proto() {
    let batch = WearosDueBatch {
        deck_id: 55,
        deck_name: "文法".to_string(),
        cards: vec![card_with_front("<b>Q</b>"), card_with_front("Q2")],
        rollover_hour: 4,
        ..Default::default()
    };
    let restored = deserialize_due_batch(serialize_due_batch(batch).unwrap()).unwrap();
    assert_eq!(restored.deck_id, 55);
    assert_eq!(restored.deck_name, "文法");
    assert_eq!(restored.cards.len(), 2);
    assert_eq!(restored.cards[0].front, "<b>Q</b>");
    assert_eq!(restored.cards[1].front, "Q2");
    assert_eq!(restored.cards[0].next_review_times, vec!["1m".to_string()]);
}

#[test]
fn test_deserialize_due_batch_rejects_garbage() {
    // Not a valid zstd frame: a clear SerializationError, not a panic. (WearosDueBatch isn't
    // Debug, so match the result rather than unwrap_err.)
    let result = deserialize_due_batch(vec![b'n', b'o', b'p', b'e']);
    assert!(matches!(result, Err(CoreError::SerializationError { .. })));
}

#[test]
fn test_empty_answers_round_trip() {
    let restored = deserialize_answers(serialize_answers(vec![]).unwrap()).unwrap();
    assert!(restored.is_empty());
}

#[test]
fn test_decks_round_trip_via_proto() {
    // Decks go over the wire as protobuf, not ad-hoc "id:name" text: a name containing
    // a colon or newline must survive.
    let decks = vec![
        DeckInfo { id: 1, full_name: "Japani::文法".to_string() },
        DeckInfo { id: 2, full_name: "Weird: Deck\nName".to_string() },
    ];
    let restored = deserialize_decks(serialize_decks(decks).unwrap()).unwrap();
    assert_eq!(restored.len(), 2);
    assert_eq!(restored[0].id, 1);
    assert_eq!(restored[0].full_name, "Japani::文法");
    assert_eq!(restored[1].id, 2);
    assert_eq!(restored[1].full_name, "Weird: Deck\nName");
}

#[test]
fn test_empty_decks_round_trip() {
    let restored = deserialize_decks(serialize_decks(vec![]).unwrap()).unwrap();
    assert!(restored.is_empty());
}

#[test]
fn test_deserialize_decks_rejects_garbage() {
    let result = deserialize_decks(vec![0xff, 0xff, 0xff, 0xff, 0xff]);
    assert!(matches!(result, Err(CoreError::SerializationError { .. })));
}

#[test]
fn test_deserialize_due_batch_rejects_decompression_bomb() {
    use std::io::Read;
    // A frame that inflates far past any real batch must be refused while decoding, not after
    // the allocation. 40MB of zeros compresses to a few KB but exceeds the 32MB cap.
    let bomb = zstd::encode_all(std::io::repeat(0u8).take(40 * 1024 * 1024), 3).unwrap();
    let Err(err) = deserialize_due_batch(bomb) else {
        panic!("a 40MB decompression bomb must be rejected");
    };
    assert!(err.to_string().contains("cap"), "expected the size-cap rejection, got: {err}");
}

#[test]
fn test_due_batch_without_scheduler_data_decodes_as_none() {
    // A phone build that predates the scheduler fields sends neither, and the watch must see
    // "absent" rather than an all-zero config it would compute wrong previews from.
    let batch = WearosDueBatch {
        deck_id: 1,
        deck_name: "D".to_string(),
        cards: vec![WearosCard {
            id: 7,
            note_id: 70,
            ord: 0,
            front: "Q".to_string(),
            back: "A".to_string(),
            button_count: 4,
            next_review_times: vec!["1m".to_string()],
            ..Default::default()
        }],
        rollover_hour: 4,
        ..Default::default()
    };

    let decoded = deserialize_due_batch(serialize_due_batch(batch).unwrap()).unwrap();
    assert!(decoded.schedule_config.is_none());
    assert!(decoded.cards[0].state.is_none());
}

// ---- Multi-day pool wire fields (due dates, last review, rollover, daily limits) ----

#[test]
fn test_zero_limits_and_midnight_rollover_survive_the_wire() {
    // A deck with new cards switched off and a midnight rollover are real settings, not "absent".
    let card = WearosCard {
        id: 1,
        note_id: 10,
        ord: 0,
        front: "Q".to_string(),
        back: "A".to_string(),
        button_count: 4,
        next_review_times: vec!["1m".to_string()],
        state: Some(CardScheduleState { last_review_secs: 0, ..Default::default() }),
        ..Default::default()
    };
    let batch = WearosDueBatch {
        deck_id: 1,
        deck_name: "D".to_string(),
        cards: vec![card],
        schedule_config: Some(DeckScheduleConfig {
            new_per_day: 0,
            reviews_per_day: 0,
            ..Default::default()
        }),
        rollover_hour: 0,
        ..Default::default()
    };

    let decoded = deserialize_due_batch(serialize_due_batch(batch).unwrap()).unwrap();
    assert!(decoded.cards[0].due_day.is_none(), "absent due_day must stay None");
    assert!(decoded.cards[0].due_at_secs.is_none(), "absent due_at_secs must stay None");
    assert_eq!(decoded.cards[0].state.as_ref().unwrap().last_review_secs, 0);
    assert_eq!(decoded.fetched_at_ms, 0);
    assert_eq!(decoded.rollover_hour, 0, "a midnight rollover stays midnight");
    let config = decoded.schedule_config.unwrap();
    assert_eq!(config.new_per_day, 0, "a deck with new cards off stays off");
    assert_eq!(config.reviews_per_day, 0);
}

/// A batch with something else in every field.
fn batch_with_every_field() -> WearosDueBatch {
    let config = |config_id| DeckScheduleConfig {
        learn_steps: vec![60.0, 600.0],
        relearn_steps: vec![1_200.0],
        graduating_interval_days: 2,
        easy_interval_days: 5,
        hard_multiplier: 1.15,
        interval_multiplier: 0.95,
        easy_bonus: 1.35,
        max_interval_days: 3_650,
        lapse_multiplier: 0.1,
        lapse_min_interval_days: 3,
        fsrs_weights: vec![0.4, 1.2],
        desired_retention: 0.87,
        new_per_day: 21,
        reviews_per_day: 201,
        new_mix: 1,
        interday_learning_mix: 2,
        fsrs_cards_in_deck: true,
        config_id,
        fsrs: Some(true),
        initial_ease: 2.6,
        leech_threshold: 9,
        leech_suspend: true,
        bury_new: true,
        bury_reviews: true,
        bury_interday_learning: true,
        new_gather_priority: 3,
        new_sort_order: 4,
        review_order: 6,
        easy_days: vec![1.0, 0.5],
    };
    let state = CardScheduleState {
        queue: 2,
        card_type: 3,
        interval_days: 12.0,
        learning_step: 1,
        ease_factor: 2.4,
        stability: 14.5,
        difficulty: 6.5,
        fsrs_retention: Some(0.88),
        fsrs_decay: Some(0.15),
        elapsed_days: 7.0,
        last_review_secs: 1_791_000_000,
        fuzz_seed: Some(1_234),
        lapses: 8,
        due_day: Some(20_734),
    };
    WearosDueBatch {
        deck_id: 10,
        deck_name: "文法".to_string(),
        cards: vec![WearosCard {
            id: 11,
            note_id: 12,
            ord: 13,
            front: "Q".to_string(),
            back: "A".to_string(),
            button_count: 4,
            next_review_times: vec!["1m".to_string(), "4d".to_string()],
            due_day: Some(20_735),
            due_at_secs: Some(1_791_331_200),
            queued_day: Some(20_733),
            state: Some(state),
            deck_id: Some(14),
            new_position: Some(15),
            buried_until_day: Some(20_736),
        }],
        rollover_hour: 5,
        fetched_at_ms: 1_791_331_200_000,
        schedule_config: Some(config(16)),
        queue_day: Some(20_737),
        subdecks: vec![Subdeck {
            deck_id: 17,
            name: "文法::B".to_string(),
            schedule_config: Some(config(18)),
        }],
        first_day: Some(19_000),
        due_counts: vec![DueCounts { config_id: 19, first_day: 20_738, counts: vec![3, 0, 5] }],
        due_siblings: vec![DueSibling { config_id: 20, note_id: 21, due_day: 20_739 }],
    }
}

/// The phone and the watch update separately, so the bytes of a message must never change. A new
/// field goes into the fixture, an existing one keeps its tag.
#[test]
fn test_the_wire_format_stays_as_released() {
    let released = include_bytes!("fixtures/due-batch.pb").as_slice();
    assert_eq!(encode_due_batch(batch_with_every_field()), released);
    assert_eq!(encode_due_batch(decode_due_batch(released).unwrap()), released);

    let answer = WearosAnswer {
        id: "a".to_string(),
        note_id: 1,
        ord: 2,
        ease: 3,
        time_taken_ms: 4,
        deck_id: 5,
    };
    let released = [10, 13, 10, 1, b'a', 16, 1, 24, 2, 32, 3, 40, 4, 48, 5];
    assert_eq!(encode_answers(vec![answer]), released);
    assert_eq!(encode_answers(decode_answers(&released).unwrap()), released);

    let released = [10, 5, 8, 1, 18, 1, b'D'];
    assert_eq!(encode_decks(vec![DeckInfo { id: 1, full_name: "D".to_string() }]), released);
    assert_eq!(encode_decks(decode_decks(&released).unwrap()), released);
}
