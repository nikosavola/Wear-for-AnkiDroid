//! What version 1.1.4 wrote. An update finds it in the watch's database, and the two apps still
//! exchange it for as long as only one of them is updated.

use super::{TestDb, db_path};
use crate::*;

const DUE_BATCH: &[u8] = include_bytes!("fixtures/release-1.1.4/due_batch.bin");
const ANSWERS: &[u8] = include_bytes!("fixtures/release-1.1.4/answers.bin");
const DECKS: &[u8] = include_bytes!("fixtures/release-1.1.4/decks.bin");
const DATABASE: &[u8] = include_bytes!("fixtures/release-1.1.4/watch.db");

#[test]
fn a_deck_from_a_released_phone_app_is_read() {
    let batch = deserialize_due_batch(DUE_BATCH.to_vec()).unwrap();

    assert_eq!((batch.deck_id, batch.deck_name.as_str()), (7, "Languages::Finnish"));
    assert_eq!((batch.rollover_hour, batch.fetched_at_ms), (3, 1_765_880_000_000));
    assert_eq!(batch.queue_day, Some(20_438));
    let [queued, due, learning, new] = batch.cards.as_slice() else { panic!("four cards") };
    assert_eq!((queued.id, queued.note_id, queued.ord), (1, 10, 1));
    assert_eq!(queued.front, "Front 1 <b>ä</b>");
    assert_eq!(queued.next_review_times, ["1m", "10m", "1d", "4d"]);
    assert_eq!((queued.queued_day, due.due_day), (Some(20_438), Some(20_440)));
    assert_eq!(learning.due_at_secs, Some(1_765_900_000));
    assert!(new.state.is_none());
    let state = due.state.as_ref().unwrap();
    assert_eq!((state.queue, state.card_type, state.learning_step), (2, 2, 1));
    assert_eq!((state.stability, state.difficulty, state.ease_factor), (14.5, 6.25, 2.3));
    assert_eq!((state.fsrs_retention, state.fuzz_seed), (Some(0.91), Some(99)));

    let config = batch.schedule_config.unwrap();
    assert_eq!((config.learn_steps, config.relearn_steps), (vec![1.0, 10.0], vec![15.0]));
    assert_eq!((config.new_per_day, config.reviews_per_day), (7, 90));
    assert_eq!((config.desired_retention, config.fsrs_cards_in_deck), (0.87, true));
    assert_eq!((config.new_mix, config.interday_learning_mix), (1, 2));
}

#[test]
fn grades_and_deck_names_from_a_released_app_are_read() {
    let answers = deserialize_answers(ANSWERS.to_vec()).unwrap();
    let read: Vec<_> = answers
        .iter()
        .map(|a| (a.id.as_str(), a.note_id, a.ord, a.ease, a.time_taken_ms, a.deck_id))
        .collect();
    assert_eq!(read, [("a", 10, 1, 3, 4200, 7), ("b", 20, 1, 3, 4200, 0)]);

    let decks = deserialize_decks(DECKS.to_vec()).unwrap();
    let read: Vec<_> = decks.iter().map(|d| (d.id, d.full_name.as_str())).collect();
    assert_eq!(read, [(1, "Default"), (7, "Languages::Finnish")]);
}

#[test]
fn an_update_keeps_the_decks_and_the_grades_that_were_not_sent() {
    let _db = TestDb::unopened();
    std::fs::write(db_path(), DATABASE).unwrap();
    init_database(db_path()).unwrap();

    let waiting: Vec<_> = get_buffered_answers().unwrap().into_iter().map(|a| a.id).collect();
    assert_eq!(waiting, ["kept"]);
    let mut kept = pool_card_ids().unwrap();
    kept.sort_unstable();
    assert_eq!(kept, [1, 2, 3, 4]);

    // On the day it was fetched for, the deck opens with the cards AnkiDroid had queued.
    let fetched_at_ms = 1_765_880_000_000;
    let batch = pool_today_batch(7, fetched_at_ms, 0).unwrap();
    assert_eq!(batch.deck_name, "Languages::Finnish");
    assert_eq!(batch.schedule_config.unwrap().new_per_day, 7);
    assert!(batch.cards.iter().any(|card| card.id == 1));
}
