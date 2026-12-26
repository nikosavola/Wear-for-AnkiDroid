//! SQLite-backed local buffer for card answers, plus the connection bootstrap.

use crate::models::{CoreError, WearosAnswer};
use crate::util::{unix_millis, unix_secs};
use rusqlite::{Connection, Transaction, params};
use std::sync::Mutex;
use std::time::Duration;

// Plain `pub` in this private, non-re-exported module means crate-internal. Reach it as
// `crate::db::DB_CONN`; tests reset it to simulate an uninitialized process. Never part of the FFI.
pub static DB_CONN: Mutex<Option<String>> = Mutex::new(None);

/// How long a connection waits on a locked database before giving up. Every caller opens its own
/// short-lived [`Connection`], and three components share the file: the Activity buffering grades,
/// WearSyncService clearing them on sync, and the Tile reading stats. SQLite's default is 0ms, so a
/// collision would fail a write at once with SQLITE_BUSY instead of waiting its turn.
const BUSY_TIMEOUT: Duration = Duration::from_secs(5);

/// How far back [`init_database`] keeps review_log rows, 30 days. The counter only reports "since
/// local midnight", so older rows are dead weight. The wide window leaves room for weekly or
/// monthly stats.
const REVIEW_LOG_RETENTION_SECS: i64 = 30 * 24 * 60 * 60;

/// How far back [`init_database`] keeps grade_log rows, in Anki days. The pool only reads today's
/// counts, so older rows are dead weight. Rows carry an Anki day number (local, rollover-shifted)
/// but init has no timezone, so the window is measured in UTC days. That can keep one day too many
/// and never prunes a current day.
const GRADE_LOG_RETENTION_DAYS: i64 = 30;

/// How many times the phone may report a buffered answer as examined but unplaceable before it is
/// discarded. A valid answer clears within a sync or two. One the phone keeps failing to place (card
/// deleted, suspended, or never reaching the deck head) would be re-sent forever. Crate-internal
/// `pub`, like [`DB_CONN`], so the DB tests can reference it.
pub const MAX_SEND_ATTEMPTS: i64 = 8;

/// How long an unplaced answer must have been buffered before the orphan prune can drop it. A card
/// behind a learning step can be unplaceable for a while because its step is not due on the phone
/// yet, and quick repeated syncs would burn through the attempt count in minutes.
pub const MIN_ORPHAN_AGE_SECS: i64 = 3 * 24 * 60 * 60;

/// Open a connection with the crate's shared settings applied (see [`BUSY_TIMEOUT`]).
fn open_configured(path: &str) -> Result<Connection, CoreError> {
    let conn = Connection::open(path)?;
    conn.busy_timeout(BUSY_TIMEOUT)?;
    Ok(conn)
}

/// Whether `table` already has `column`, which makes `ADD COLUMN` migrations idempotent. A bare
/// ALTER errors if the column exists, and fresh DBs get every column from CREATE TABLE.
fn column_exists(conn: &Connection, table: &str, column: &str) -> Result<bool, CoreError> {
    Ok(conn
        .prepare(&format!("PRAGMA table_info({table})"))?
        .query_map([], |r| r.get::<_, String>(1))?
        .filter_map(Result::ok)
        .any(|name| name == column))
}

/// Add `column` with its `definition` to `table` unless it is already there. Fresh DBs get every
/// column from CREATE TABLE, so the ALTER only runs for a DB created before the column existed.
fn migrate_column(
    conn: &Connection,
    table: &str,
    column: &str,
    definition: &str,
) -> Result<(), CoreError> {
    if !column_exists(conn, table, column)? {
        conn.execute(&format!("ALTER TABLE {table} ADD COLUMN {column} {definition}"), [])?;
    }
    Ok(())
}

#[uniffi::export]
pub fn init_database(db_path: String) -> Result<(), CoreError> {
    let conn = open_configured(&db_path)?;

    // WAL is persisted in the DB file, so setting it once covers every later connection. Readers
    // do not block the writer, which is the real contention: Tile and UI stats reads against grade
    // writes and the service's clear transaction.
    let _mode: String = conn.query_row("PRAGMA journal_mode=WAL", [], |r| r.get(0))?;

    conn.execute(
        "CREATE TABLE IF NOT EXISTS buffered_answers (
            id TEXT PRIMARY KEY,
            note_id INTEGER NOT NULL,
            card_ord INTEGER NOT NULL,
            ease INTEGER NOT NULL,
            time_taken_ms INTEGER NOT NULL,
            created_at INTEGER NOT NULL,
            deck_id INTEGER NOT NULL DEFAULT 0,
            send_attempts INTEGER NOT NULL DEFAULT 0
        )",
        [],
    )?;

    // Migrate older buffers by adding missing columns. Defaults keep queued rows valid.
    // deck_id 0 means unknown deck. send_attempts backs the H4 orphan cap (see record_unplaced_answers).
    migrate_column(&conn, "buffered_answers", "deck_id", "INTEGER NOT NULL DEFAULT 0")?;
    migrate_column(&conn, "buffered_answers", "send_attempts", "INTEGER NOT NULL DEFAULT 0")?;

    // Append-only activity log for the "N reviewed today" counter and the pace. It is separate from
    // buffered_answers so it survives the clear that happens once the phone applies them.
    conn.execute("CREATE TABLE IF NOT EXISTS review_log (answered_at INTEGER NOT NULL)", [])?;
    migrate_column(&conn, "review_log", "time_taken_ms", "INTEGER NOT NULL DEFAULT 0")?;

    // The log only answers "how many since local midnight". Pruning beyond a generous window on each
    // init stops it growing one row per review forever on a watch with little storage.
    conn.execute(
        "DELETE FROM review_log WHERE answered_at < ?1",
        params![unix_secs() - REVIEW_LOG_RETENTION_SECS],
    )?;

    // The multi-day card pool (see pool.rs): each deck's schedule config and fetch age, its cards, and
    // an append-only log of grades per day for the daily new and review limits.
    conn.execute(
        "CREATE TABLE IF NOT EXISTS pool_decks (
            deck_id INTEGER PRIMARY KEY,
            name TEXT NOT NULL,
            config BLOB,
            rollover_hour INTEGER NOT NULL,
            fetched_at_ms INTEGER NOT NULL
        )",
        [],
    )?;
    // The table name differs from older versions, whose key allowed a card in one deck only.
    conn.execute(
        "CREATE TABLE IF NOT EXISTS pool_deck_cards (
            card_id INTEGER NOT NULL,
            deck_id INTEGER NOT NULL,
            note_id INTEGER NOT NULL,
            ord INTEGER NOT NULL,
            position INTEGER NOT NULL,
            card BLOB NOT NULL,
            due_day INTEGER,
            due_at_secs INTEGER,
            is_new INTEGER NOT NULL,
            graded INTEGER NOT NULL DEFAULT 0,
            settled_at_ms INTEGER,
            PRIMARY KEY (deck_id, card_id)
        )",
        [],
    )?;
    conn.execute(
        "CREATE INDEX IF NOT EXISTS idx_pool_deck_cards_card_id ON pool_deck_cards(card_id)",
        [],
    )?;
    if column_exists(&conn, "pool_cards", "card")? {
        migrate_column(&conn, "pool_cards", "graded", "INTEGER NOT NULL DEFAULT 0")?;
        conn.execute_batch(
            "BEGIN;
             INSERT OR IGNORE INTO pool_deck_cards
                 (card_id, deck_id, note_id, ord, position, card, due_day, due_at_secs, is_new, graded)
             SELECT card_id, deck_id, note_id, ord, position, card, due_day, due_at_secs, is_new, graded
               FROM pool_cards;
             DROP TABLE pool_cards;
             COMMIT;",
        )?;
    }
    // Missing columns on a DB created before they existed.
    migrate_column(&conn, "pool_deck_cards", "settled_at_ms", "INTEGER")?;
    migrate_column(&conn, "pool_decks", "queue_day", "INTEGER")?;
    migrate_column(&conn, "pool_decks", "extras", "BLOB")?;
    migrate_column(&conn, "pool_decks", "first_day", "INTEGER")?;
    conn.execute(
        "CREATE TABLE IF NOT EXISTS grade_log (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            deck_id INTEGER NOT NULL,
            card_id INTEGER NOT NULL,
            day INTEGER NOT NULL,
            kind INTEGER NOT NULL,
            note_id INTEGER NOT NULL DEFAULT 0,
            buries INTEGER NOT NULL DEFAULT 0
        )",
        [],
    )?;
    migrate_column(&conn, "grade_log", "note_id", "INTEGER NOT NULL DEFAULT 0")?;
    migrate_column(&conn, "grade_log", "buries", "INTEGER NOT NULL DEFAULT 0")?;
    conn.execute(
        "DELETE FROM grade_log WHERE day < ?1",
        params![unix_secs().div_euclid(86_400) - GRADE_LOG_RETENTION_DAYS],
    )?;

    {
        let mut db = DB_CONN.lock().unwrap();
        *db = Some(db_path);
    }

    Ok(())
}

// Crate-internal helper the session module shares via `crate::db::get_db_connection`. `pub` in this
// private module keeps it off the FFI surface without a lint suppression.
pub fn get_db_connection() -> Result<Connection, CoreError> {
    // Clone the path out of the guard in one statement so the lock releases before the blocking open.
    let Some(path) = DB_CONN.lock().unwrap().clone() else {
        return Err(CoreError::DatabaseError {
            error_message: "Database has not been initialized. Call init_database first."
                .to_string(),
        });
    };
    open_configured(&path)
}

#[uniffi::export]
pub fn save_answer(answer: WearosAnswer) -> Result<(), CoreError> {
    let mut conn = get_db_connection()?;
    let tx = conn.transaction()?;
    insert_answer(&tx, &answer)?;
    tx.commit()?;
    Ok(())
}

/// Buffers the answer and counts it for today. Both belong in one transaction.
pub fn insert_answer(tx: &Transaction, answer: &WearosAnswer) -> Result<(), CoreError> {
    let now = unix_secs();
    tx.execute(
        "INSERT OR REPLACE INTO buffered_answers
             (id, note_id, card_ord, ease, time_taken_ms, created_at, deck_id)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)",
        params![
            answer.id,
            answer.note_id,
            answer.ord,
            answer.ease,
            answer.time_taken_ms,
            now,
            answer.deck_id
        ],
    )?;
    // Log the activity for the daily counter. It is append-only and never undone or cleared.
    tx.execute(
        "INSERT INTO review_log (answered_at, time_taken_ms) VALUES (?1, ?2)",
        params![now, answer.time_taken_ms],
    )?;
    Ok(())
}

/// Number of reviews logged at or after `since_secs` (epoch seconds). The caller passes local
/// midnight to get "reviewed today", which keeps timezone handling on the Kotlin side.
#[uniffi::export]
pub fn reviews_since(since_secs: i64) -> Result<i32, CoreError> {
    let conn = get_db_connection()?;
    let count: i64 = conn.query_row(
        "SELECT COUNT(*) FROM review_log WHERE answered_at >= ?1",
        params![since_secs],
        |r| r.get(0),
    )?;
    Ok(count as i32)
}

#[uniffi::export]
pub fn get_buffered_answers() -> Result<Vec<WearosAnswer>, CoreError> {
    let conn = get_db_connection()?;
    // rowid breaks ties within the same second: created_at has 1-second resolution, so a fast
    // learning chain can stamp several grades with one timestamp and come back swapped.
    let mut stmt = conn.prepare(
        "SELECT id, note_id, card_ord, ease, time_taken_ms, deck_id
         FROM buffered_answers ORDER BY created_at ASC, rowid ASC",
    )?;

    let answers = stmt
        .query_map([], |row| {
            Ok(WearosAnswer {
                id: row.get(0)?,
                note_id: row.get(1)?,
                ord: row.get(2)?,
                ease: row.get(3)?,
                time_taken_ms: row.get(4)?,
                deck_id: row.get(5)?,
            })
        })?
        .collect::<Result<Vec<_>, _>>()?;

    Ok(answers)
}

/// Whether the answer `id` still waits on the watch. The phone's confirmation removes it.
pub fn is_answer_buffered(id: &str) -> Result<bool, CoreError> {
    let conn = get_db_connection()?;
    let sql = "SELECT EXISTS(SELECT 1 FROM buffered_answers WHERE id = ?1)";
    Ok(conn.query_row(sql, params![id], |row| row.get(0))?)
}

/// Snapshot of the local answer buffer for status UI: how many reviews are waiting to reach the
/// phone, and how old the oldest one is (seconds; 0 when the buffer is empty).
#[derive(uniffi::Record)]
pub struct BufferStats {
    pub count: i32,
    pub oldest_age_secs: i64,
}

/// Count and oldest age of the buffered, unsynced answers, so the watch can nudge the user when
/// reviews have sat unsynced for a while.
#[uniffi::export]
pub fn buffered_answer_stats() -> Result<BufferStats, CoreError> {
    let conn = get_db_connection()?;
    let (count, oldest): (i64, Option<i64>) =
        conn.query_row("SELECT COUNT(*), MIN(created_at) FROM buffered_answers", [], |row| {
            Ok((row.get(0)?, row.get(1)?))
        })?;
    let oldest_age_secs = oldest.map_or(0, |t| (unix_secs() - t).max(0));
    Ok(BufferStats { count: count as i32, oldest_age_secs })
}

/// The most time that counts for one answer, as Anki has it by default. A card left open while the
/// watch was put away says nothing about the pace.
pub const MAX_COUNTED_ANSWER_MS: i64 = 60_000;

/// How many of the latest reviews tell the pace.
const PACE_REVIEWS: i64 = 100;

/// Mean answer time (ms) of the latest reviews, or `None` without any. Lets the Tile replace its flat
/// per-card estimate with the user's real observed pace.
#[uniffi::export]
pub fn average_answer_time_ms() -> Result<Option<i64>, CoreError> {
    let conn = get_db_connection()?;
    // AVG over no rows is SQL NULL, which maps to None through Option<f64>.
    let avg: Option<f64> = conn.query_row(
        "SELECT AVG(MIN(time_taken_ms, ?1)) FROM (
             SELECT time_taken_ms FROM review_log
              WHERE time_taken_ms > 0 ORDER BY rowid DESC LIMIT ?2)",
        params![MAX_COUNTED_ANSWER_MS, PACE_REVIEWS],
        |row| row.get(0),
    )?;
    Ok(avg.map(|a| a.round() as i64))
}

/// Count one failed placement against exactly the ids the phone reported unplaced, then drop those
/// that have now exceeded [`MAX_SEND_ATTEMPTS`] and are older than [`MIN_ORPHAN_AGE_SECS`].
///
/// The phone only reports ids it actually examined and could not place, so an attempt here means a
/// real failed placement rather than merely pushing while the phone was away. Returns how many were
/// discarded.
#[uniffi::export]
pub fn record_unplaced_answers(ids: Vec<String>) -> Result<u32, CoreError> {
    let mut conn = get_db_connection()?;
    let tx = conn.transaction()?;
    let prune_before = unix_secs() - MIN_ORPHAN_AGE_SECS;

    let mut discarded = 0usize;
    for id in &ids {
        tx.execute(
            "UPDATE buffered_answers SET send_attempts = send_attempts + 1 WHERE id = ?1",
            params![id],
        )?;
        discarded += tx.execute(
            "DELETE FROM buffered_answers
             WHERE id = ?1 AND send_attempts > ?2 AND created_at <= ?3",
            params![id, MAX_SEND_ATTEMPTS, prune_before],
        )?;
    }

    tx.commit()?;
    Ok(discarded as u32)
}

#[uniffi::export]
pub fn remove_buffered_answers(ids: Vec<String>) -> Result<(), CoreError> {
    let mut conn = get_db_connection()?;
    let tx = conn.transaction()?;
    let now_ms = unix_millis() as i64;

    for id in ids {
        // A batch that the phone read before now may still have the card as it was before the grade.
        tx.execute(
            "UPDATE pool_deck_cards SET settled_at_ms = ?2
              WHERE graded = 1 AND (note_id, ord) IN (
                  SELECT note_id, card_ord FROM buffered_answers WHERE id = ?1
              )",
            params![id, now_ms],
        )?;
        tx.execute("DELETE FROM buffered_answers WHERE id = ?1", params![id])?;
    }

    tx.commit()?;
    Ok(())
}
