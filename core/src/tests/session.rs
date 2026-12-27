//! The review session on its own: grading, coming back, undo, progress and the recap. How grades
//! reschedule the pool is in `pool.rs`.

use super::{TestDb, sm2_deck_config};
use crate::*;

/// A card the phone sent without scheduling data: Again and Hard are learning steps, Good and Easy
/// wait for days.
fn card(id: i64) -> WearosCard {
    WearosCard {
        id,
        note_id: id * 10,
        front: format!("Q{id}"),
        back: format!("A{id}"),
        button_count: 4,
        next_review_times: ["1m", "10m", "4d", "7d"].map(String::from).to_vec(),
        ..Default::default()
    }
}

fn session_with(
    schedule_config: Option<DeckScheduleConfig>,
    cards: Vec<WearosCard>,
) -> ReviewSession {
    let now_ms = crate::util::unix_millis() as i64;
    pool_store_batch(WearosDueBatch {
        deck_id: 1,
        deck_name: "Deck".to_string(),
        cards,
        rollover_hour: DEFAULT_ROLLOVER_HOUR,
        fetched_at_ms: now_ms,
        schedule_config,
        ..Default::default()
    })
    .unwrap();
    ReviewSession::from_pool(1, now_ms, 0).unwrap()
}

fn session(cards: Vec<WearosCard>) -> ReviewSession {
    session_with(None, cards)
}

fn current(session: &ReviewSession) -> Option<i64> {
    session.get_current_card().map(|c| c.id)
}

#[test]
fn a_session_goes_through_its_cards_and_ends() {
    let _db = TestDb::new();
    let session = session(vec![card(1), card(2)]);
    assert_eq!(session.get_deck_name(), "Deck");
    assert_eq!(session.get_total_cards(), 2);
    assert_eq!(session.get_progress_string(), "0/2");
    assert!(session.get_progress_fraction().abs() < f32::EPSILON);

    session.reveal_answer();
    assert!(session.is_revealed());
    session.answer_card(3, 5_000).unwrap();
    assert!(!session.is_revealed(), "the next card starts with its question");
    assert_eq!(current(&session), Some(2));
    assert_eq!(session.get_progress_string(), "1/2");
    assert!((session.get_progress_fraction() - 0.5).abs() < f32::EPSILON);

    session.answer_card(4, 2_000).unwrap();
    assert_eq!(current(&session), None);
    assert_eq!(session.get_progress_string(), "2/2");
    assert!(matches!(session.answer_card(3, 0), Err(CoreError::StateError { .. })));

    let sent = get_buffered_answers().unwrap();
    let sent: Vec<_> =
        sent.iter().map(|a| (a.deck_id, a.note_id, a.ord, a.ease, a.time_taken_ms)).collect();
    assert_eq!(sent, [(1, 10, 0, 3, 5_000), (1, 20, 0, 4, 2_000)]);
}

#[test]
fn a_session_without_cards_has_no_progress() {
    let _db = TestDb::new();
    let session = session(Vec::new());
    assert_eq!(current(&session), None);
    assert!(session.get_progress_fraction().abs() < f32::EPSILON);
    assert!(!session.can_undo());
    assert!(session.undo_last_answer().unwrap().is_none());
}

#[test]
fn the_cards_after_the_current_one_can_be_prepared() {
    let _db = TestDb::new();
    let session = session(vec![card(1), card(2), card(3)]);
    assert_eq!(session.upcoming_card_ids(1), [2]);
    assert_eq!(session.upcoming_card_ids(5), [2, 3]);
    let cards: Vec<_> = session.upcoming_cards(5).into_iter().map(|c| c.front).collect();
    assert_eq!(cards, ["Q2", "Q3"]);
}

#[test]
fn undo_goes_back_one_card_at_a_time() {
    let _db = TestDb::new();
    let session = session(vec![card(1), card(2)]);
    session.answer_card(3, 1_000).unwrap();
    session.answer_card(3, 2_000).unwrap();

    for (id, left, progress) in [(2, 1, "1/2"), (1, 0, "0/2")] {
        assert!(session.can_undo());
        assert_eq!(session.undo_last_answer().unwrap().unwrap().id, id);
        assert_eq!(session.get_progress_string(), progress);
        assert_eq!(get_buffered_answers().unwrap().len(), left);
        assert!(!session.is_revealed());
    }
    assert!(!session.can_undo());
}

#[test]
fn undo_ends_once_the_phone_has_the_answer() {
    let _db = TestDb::new();
    let session = session(vec![card(1), card(2)]);
    session.answer_card(3, 1_000).unwrap();
    assert!(session.can_undo());

    let sent = get_buffered_answers().unwrap().remove(0).id;
    remove_buffered_answers(vec![sent]).unwrap();
    assert!(!session.can_undo());
    assert!(session.undo_last_answer().unwrap().is_none());
    assert_eq!(session.get_progress_string(), "1/2");
    assert_eq!(session.get_summary().total, 1);
}

#[test]
fn a_card_on_a_learning_step_comes_back_until_it_leaves() {
    let _db = TestDb::new();
    let session = session(vec![card(1)]);
    session.answer_card(2, 1_000).unwrap();
    assert_eq!(session.get_progress_string(), "0/1");
    assert_eq!(current(&session), Some(1));

    session.answer_card(3, 1_000).unwrap();
    assert_eq!(session.get_progress_string(), "1/1");
    assert_eq!(current(&session), None);
}

#[test]
fn a_card_with_three_buttons_has_no_label_for_hard() {
    let three_buttons = |id| WearosCard {
        button_count: 3,
        next_review_times: ["1m", "4d", "10m"].map(String::from).to_vec(),
        ..card(id)
    };
    for (ease, comes_back) in [(1, true), (3, false), (4, true)] {
        let _db = TestDb::new();
        let session = session(vec![three_buttons(1)]);
        session.answer_card(ease, 0).unwrap();
        assert_eq!(current(&session).is_some(), comes_back, "ease {ease}");
    }
}

#[test]
fn a_card_without_scheduling_data_leaves_after_three_steps() {
    let _db = TestDb::new();
    let session = session(vec![card(1)]);
    for _ in 0..3 {
        session.answer_card(2, 0).unwrap();
        assert_eq!(current(&session), Some(1));
    }
    session.answer_card(2, 0).unwrap();
    assert_eq!(current(&session), None);
    assert_eq!(session.get_progress_string(), "1/1");
}

#[test]
fn again_brings_a_card_back_any_number_of_times() {
    let _db = TestDb::new();
    let session = session(vec![card(1)]);
    for _ in 0..6 {
        session.answer_card(1, 0).unwrap();
        assert_eq!(current(&session), Some(1));
        assert_eq!(session.get_progress_string(), "0/1");
    }
}

#[test]
fn the_recap_counts_every_review_that_was_not_undone() {
    let _db = TestDb::new();
    let session = session(vec![card(1), card(2), card(3)]);
    assert_eq!(session.get_summary().total, 0);

    session.answer_card(1, 1_000).unwrap();
    session.answer_card(3, 2_000).unwrap();
    session.answer_card(4, 3_000).unwrap();
    let s = session.get_summary();
    assert_eq!((s.total, s.again, s.hard, s.good, s.easy), (3, 1, 0, 1, 1));
    assert_eq!(s.total_time_ms, 6_000);

    session.undo_last_answer().unwrap();
    let s = session.get_summary();
    assert_eq!((s.total, s.easy, s.total_time_ms), (2, 0, 3_000));
}

#[test]
fn a_card_left_open_counts_a_minute_in_the_recap_but_is_sent_as_it_was() {
    let _db = TestDb::new();
    let session = session(vec![card(1)]);
    session.answer_card(4, 3_600_000).unwrap();
    assert_eq!(get_buffered_answers().unwrap()[0].time_taken_ms, 3_600_000);
    assert_eq!(session.get_summary().total_time_ms, 60_000);
}

/// A learning card with the labels from before it was graded, when it was on its first step.
fn learning_card(learning_step: i32) -> WearosCard {
    WearosCard {
        next_review_times: ["1m", "10m", "10m", "4d"].map(String::from).to_vec(),
        state: Some(CardScheduleState { queue: 1, learning_step, ..Default::default() }),
        ..card(1)
    }
}

#[test]
fn a_card_comes_back_with_the_labels_of_its_next_step() {
    let _db = TestDb::new();
    let session = session_with(Some(sm2_deck_config()), vec![learning_card(0)]);
    session.answer_card(3, 1_000).unwrap();

    let card = session.get_current_card().unwrap();
    assert_eq!(card.next_review_times, ["<1m", "<10m", "1d", "4d"]);
    assert_eq!(card.state.unwrap().learning_step, 1);
}

#[test]
fn a_card_keeps_its_labels_without_options_or_state() {
    let stateless = WearosCard { state: None, ..learning_card(0) };
    for (config, card) in [(None, learning_card(0)), (Some(sm2_deck_config()), stateless)] {
        let _db = TestDb::new();
        let session = session_with(config, vec![card]);
        session.answer_card(3, 1_000).unwrap();
        let card = session.get_current_card().expect("the label says 10 minutes");
        assert_eq!(card.next_review_times, ["1m", "10m", "10m", "4d"]);
    }
}

#[test]
fn the_decks_steps_decide_when_a_card_leaves_and_not_an_old_label() {
    let _db = TestDb::new();
    // Its label for Good still says 10 minutes, but this is its last step.
    let session = session_with(Some(sm2_deck_config()), vec![learning_card(1)]);
    session.answer_card(3, 1_000).unwrap();
    assert_eq!(current(&session), None);
}

#[test]
fn a_card_with_options_may_stay_on_a_step_as_in_anki() {
    let _db = TestDb::new();
    let session = session_with(Some(sm2_deck_config()), vec![learning_card(1)]);
    for _ in 0..10 {
        session.answer_card(2, 1_000).unwrap();
        assert_eq!(current(&session), Some(1));
    }
    session.answer_card(3, 1_000).unwrap();
    assert_eq!(current(&session), None);
}
