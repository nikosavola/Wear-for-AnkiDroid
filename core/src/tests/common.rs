//! The database and the clock of the tests.

use crate::db::DB_CONN;
use crate::*;
use std::sync::{Mutex, MutexGuard, PoisonError};

/// Held by every test that uses the database, because the app has only one.
static DB_LOCK: Mutex<()> = Mutex::new(());

/// Keeps other tests from opening a database while this one checks that there is none.
pub fn no_database() -> MutexGuard<'static, ()> {
    // One failing test must not fail the rest.
    DB_LOCK.lock().unwrap_or_else(PoisonError::into_inner)
}

/// The file behind [`TestDb`].
pub fn db_path() -> String {
    let name = format!("wearos-core-test-{}.db", std::process::id());
    std::env::temp_dir().join(name).to_string_lossy().into_owned()
}

/// An empty database that only this test sees, removed when the test ends.
pub struct TestDb {
    _lock: MutexGuard<'static, ()>,
}

impl TestDb {
    pub fn new() -> Self {
        let db = Self::unopened();
        init_database(db_path()).unwrap();
        db
    }

    /// For a test that fills the file before the app opens it.
    pub fn unopened() -> Self {
        Self { _lock: no_database() }
    }
}

impl Drop for TestDb {
    fn drop(&mut self) {
        *DB_CONN.lock().unwrap() = None;
        for suffix in ["", "-wal", "-shm"] {
            let _ = std::fs::remove_file(format!("{}{suffix}", db_path()));
        }
    }
}

/// The start of an Anki day, so that a step of any length up to a day still fits into it.
fn start_of_day() -> Clock {
    Clock::new(0, 0, 0)
}

/// The intervals behind Again, Hard, Good and Easy, in seconds.
pub fn intervals(config: &DeckScheduleConfig, state: &CardScheduleState) -> Vec<f64> {
    interval_secs_at(config, state, start_of_day(), None)
}

pub fn labels(config: &DeckScheduleConfig, state: &CardScheduleState, buttons: i32) -> Vec<String> {
    button_labels_at(config, state, start_of_day(), None, buttons)
}

/// The card's state after it was answered with `ease`.
pub fn answered(
    config: &DeckScheduleConfig,
    state: &CardScheduleState,
    ease: i32,
) -> CardScheduleState {
    answer(config, state, ease, start_of_day(), None).state
}
