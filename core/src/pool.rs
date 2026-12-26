//! On-watch multi-day card pool: the phone ships a deck's whole due pool (today's scheduler batch,
//! intraday learning cards, upcoming days, and new cards) and the watch stores it in SQLite so it
//! can build each day's queue offline, the way Anki would, for the days the phone is not reachable.
//!
//! AnkiDroid still owns the real schedule: a queue built here is advisory and every grade is
//! reconciled by AnkiDroid on write-back. This module only decides *what is due today* from the
//! stored pool and refreshes the interval previews the watch UI shows.

use crate::balance::{Balancer, Due, due_card};
use crate::day::{Clock, day_index, elapsed_days_between};
use crate::db::{get_db_connection, insert_answer};
use crate::models::{CoreError, WearosAnswer, WearosCard, WearosDueBatch};
use crate::proto::{
    DeckExtras, decode_card, decode_deck_config, decode_deck_extras, encode_card,
    encode_deck_config, encode_deck_extras,
};
use crate::queue::{DayQueue, DeckTree, Grade, PoolRow, StudyQueue, Today, build};
use crate::sched::{
    DeckScheduleConfig, LEARN_AHEAD_SECS, QUEUE_NEW, as_on_ankidroids_buttons, button_labels_at,
};
use rusqlite::{Connection, OptionalExtension, Transaction, TransactionBehavior, params};
use std::collections::{HashMap, HashSet};

/// `grade_log.kind` values: the queue the card was in before the grade. All but the intraday
/// learning cards count against the daily limits.
pub const GRADE_KIND_NEW: i64 = 0;
pub const GRADE_KIND_LEARNING: i64 = 1;
pub const GRADE_KIND_REVIEW: i64 = 2;
pub const GRADE_KIND_DAY_LEARNING: i64 = 3;

/// A deck's stored pool summary for the watch's deck list.
#[derive(uniffi::Record)]
pub struct PoolDeckSummary {
    pub deck_id: i64,
    pub name: String,
    /// Cards [`pool_today_batch`] would return right now.
    pub due_now: i32,
    /// Learning cards due later today, beyond the learn-ahead window.
    pub learning_later: i32,
    /// When the next of those is due (epoch seconds), if any.
    pub next_learning_due_secs: Option<i64>,
    pub total_cards: i32,
}

/// Whether the watch graded row `p` after the phone read a batch at `?1`: the answer is still
/// buffered, or the phone confirmed it later than that.
const GRADED_SINCE: &str = "(EXISTS (
    SELECT 1 FROM buffered_answers b WHERE b.note_id = p.note_id AND b.card_ord = p.ord
) OR (p.graded = 1 AND p.settled_at_ms > ?1))";

/// Store or refresh a deck's whole pool.
///
/// Replaces the deck's stored cards with the batch's, except for the cards the phone read before it
/// applied the watch's latest grade. Those stay as the watch graded them, also when they were graded
/// in another deck.
#[uniffi::export]
pub fn pool_store_batch(batch: WearosDueBatch) -> Result<(), CoreError> {
    let mut conn = get_db_connection()?;
    let tx = conn.transaction()?;
    let deck_id = batch.deck_id;

    tx.execute(
        "INSERT OR REPLACE INTO pool_decks
             (deck_id, name, config, rollover_hour, fetched_at_ms, queue_day, extras, first_day)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8)",
        params![
            deck_id,
            batch.deck_name,
            batch.schedule_config.map(encode_deck_config),
            batch.rollover_hour,
            batch.fetched_at_ms,
            batch.queue_day,
            encode_deck_extras(DeckExtras {
                subdecks: batch.subdecks,
                due_counts: batch.due_counts,
                due_siblings: batch.due_siblings,
            }),
            batch.first_day
        ],
    )?;

    // An older phone build doesn't say when it read the batch.
    let read_at_ms = if batch.fetched_at_ms > 0 { batch.fetched_at_ms } else { i64::MAX };
    let mut graded_since = HashMap::new();
    let mut stmt = tx.prepare(&format!(
        "SELECT p.card_id FROM pool_deck_cards p WHERE p.graded = 1 AND {GRADED_SINCE}"
    ))?;
    for card_id in stmt.query_map(params![read_at_ms], |r| r.get::<_, i64>(0))? {
        let card_id = card_id?;
        let graded = stored_rows(&tx, card_id)?.into_iter().find(|row| row.graded);
        graded_since.extend(graded.map(|row| (card_id, row)));
    }
    drop(stmt);
    tx.execute(
        &format!("DELETE FROM pool_deck_cards AS p WHERE p.deck_id = ?2 AND NOT {GRADED_SINCE}"),
        params![read_at_ms, deck_id],
    )?;

    for (position, card) in batch.cards.into_iter().enumerate() {
        let card_id = card.id;
        let note_id = card.note_id;
        let ord = card.ord;
        let row = match graded_since.get(&card_id) {
            Some(graded) => graded.in_deck(deck_id, card.deck_id)?,
            None => StoredRow {
                deck_id,
                due_day: card.due_day,
                due_at_secs: card.due_at_secs,
                is_new: card.state.as_ref().is_some_and(|s| s.queue == QUEUE_NEW),
                graded: false,
                settled_at_ms: None,
                card: encode_card(card),
            },
        };
        // OR IGNORE keeps the rows that the delete above spared.
        tx.execute(
            "INSERT OR IGNORE INTO pool_deck_cards
                 (card_id, deck_id, note_id, ord, position, card, due_day, due_at_secs, is_new,
                  graded, settled_at_ms)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)",
            params![
                card_id,
                deck_id,
                note_id,
                ord,
                position as i64,
                row.card,
                row.due_day,
                row.due_at_secs,
                row.is_new,
                row.graded,
                row.settled_at_ms
            ],
        )?;
    }

    tx.commit()?;
    Ok(())
}

/// Forget every pooled deck (and its cards) not in `keep_deck_ids`, so unselected decks don't
/// linger on the watch after the phone's filtering changes.
#[uniffi::export]
pub fn pool_forget_decks(keep_deck_ids: Vec<i64>) -> Result<(), CoreError> {
    let mut conn = get_db_connection()?;
    let tx = conn.transaction()?;

    if keep_deck_ids.is_empty() {
        tx.execute("DELETE FROM pool_deck_cards", [])?;
        tx.execute("DELETE FROM pool_decks", [])?;
    } else {
        let placeholders = vec!["?"; keep_deck_ids.len()].join(", ");
        tx.execute(
            &format!("DELETE FROM pool_deck_cards WHERE deck_id NOT IN ({placeholders})"),
            rusqlite::params_from_iter(keep_deck_ids.iter()),
        )?;
        tx.execute(
            &format!("DELETE FROM pool_decks WHERE deck_id NOT IN ({placeholders})"),
            rusqlite::params_from_iter(keep_deck_ids.iter()),
        )?;
    }

    tx.commit()?;
    Ok(())
}

/// Whether a deck is currently pooled. Lets the caller skip a queue fetch for a deck the watch has
/// never been sent (or has since forgotten).
#[uniffi::export]
pub fn pool_has_deck(deck_id: i64) -> Result<bool, CoreError> {
    let conn = get_db_connection()?;
    let count: i64 = conn.query_row(
        "SELECT COUNT(*) FROM pool_decks WHERE deck_id = ?1",
        params![deck_id],
        |r| r.get(0),
    )?;
    Ok(count > 0)
}

/// Minimum age of a deck's pool before a write-back triggers a refetch from the phone.
const RECONCILE_INTERVAL_MS: i64 = 30 * 60 * 1_000;

/// Whether a deck's pool is old enough to be worth refetching after a write-back.
///
/// The pool already schedules offline, so the refetch only corrects drift against AnkiDroid. Doing
/// it after every upload would re-send the whole pool every few minutes of study. A deck that is not
/// pooled is never refetched this way.
#[uniffi::export]
pub fn pool_needs_reconcile(deck_id: i64, now_ms: i64) -> Result<bool, CoreError> {
    let conn = get_db_connection()?;
    let fetched_at: Option<i64> = conn
        .query_row(
            "SELECT fetched_at_ms FROM pool_decks WHERE deck_id = ?1",
            params![deck_id],
            |r| r.get(0),
        )
        .optional()?;
    Ok(fetched_at.is_some_and(|at| now_ms.saturating_sub(at) >= RECONCILE_INTERVAL_MS))
}

/// Every card id stored in the pool, so the watch can prune its cached card images against it.
#[uniffi::export]
pub fn pool_card_ids() -> Result<Vec<i64>, CoreError> {
    let conn = get_db_connection()?;
    let mut stmt = conn.prepare("SELECT DISTINCT card_id FROM pool_deck_cards")?;
    let ids = stmt.query_map([], |r| r.get::<_, i64>(0))?.collect::<Result<Vec<_>, _>>()?;
    Ok(ids)
}

/// Summaries for the watch's deck list: how much is due now, how much learning arrives later today,
/// and how big the deck is. Sorted by name, case-insensitive.
#[uniffi::export]
pub fn pool_deck_summaries(
    now_ms: i64,
    utc_offset_secs: i32,
) -> Result<Vec<PoolDeckSummary>, CoreError> {
    let conn = get_db_connection()?;
    let mut stmt = conn.prepare("SELECT deck_id FROM pool_decks")?;
    let decks = stmt.query_map([], |r| r.get(0))?.collect::<Result<Vec<i64>, _>>()?;
    drop(stmt);

    let mut summaries = Vec::with_capacity(decks.len());
    for deck_id in decks {
        let total_cards: i64 = conn.query_row(
            "SELECT COUNT(*) FROM pool_deck_cards WHERE deck_id = ?1",
            params![deck_id],
            |r| r.get(0),
        )?;
        let day = DeckDay::load(&conn, deck_id, now_ms, utc_offset_secs)?;
        let ahead = day.clock.now_secs + LEARN_AHEAD_SECS;
        let later =
            || day.queue.learning.iter().filter_map(|r| r.due_at_secs).filter(|at| *at > ahead);
        let learning_later = later().count();
        summaries.push(PoolDeckSummary {
            deck_id,
            due_now: (day.queue.learning.len() - learning_later + day.queue.main.len()) as i32,
            learning_later: learning_later as i32,
            next_learning_due_secs: later().min(),
            total_cards: total_cards as i32,
            name: day.name,
        });
    }

    summaries.sort_by_cached_key(|s| s.name.to_lowercase());
    Ok(summaries)
}

/// Today's cards for one deck in the order Anki would show them right now.
#[uniffi::export]
pub fn pool_today_batch(
    deck_id: i64,
    now_ms: i64,
    utc_offset_secs: i32,
) -> Result<WearosDueBatch, CoreError> {
    let StudyDay { batch, queue, .. } = pool_study_queue(deck_id, now_ms, utc_offset_secs)?;
    Ok(WearosDueBatch { cards: queue.iter().map(|c| c.card.clone()).collect(), ..batch })
}

/// What a review session starts from.
pub struct StudyDay {
    /// The deck's batch without its cards.
    pub batch: WearosDueBatch,
    pub queue: StudyQueue,
    pub balancer: Option<Balancer>,
}

/// Today's queue for a review session (crate-internal).
pub fn pool_study_queue(
    deck_id: i64,
    now_ms: i64,
    utc_offset_secs: i32,
) -> Result<StudyDay, CoreError> {
    let conn = get_db_connection()?;
    let day = DeckDay::load(&conn, deck_id, now_ms, utc_offset_secs)?;
    let balancer = day.balancer(&conn, deck_id, utc_offset_secs)?;
    Ok(day.into_study_day(balancer, deck_id, now_ms, utc_offset_secs))
}

/// A pooled deck and its queue for the current Anki day.
struct DeckDay {
    name: String,
    config: Option<DeckScheduleConfig>,
    extras: DeckExtras,
    rollover_hour: i32,
    fetched_at_ms: i64,
    first_day: Option<i64>,
    /// The pool's own cards by due day, for the load balancer.
    due: Vec<Due>,
    any_graded: bool,
    clock: Clock,
    today: i64,
    queue: DayQueue,
}

impl DeckDay {
    fn load(
        conn: &Connection,
        deck_id: i64,
        now_ms: i64,
        utc_offset_secs: i32,
    ) -> Result<Self, CoreError> {
        let stored = load_deck(conn, deck_id)?;
        let config = stored.config.map(|b| decode_deck_config(&b)).transpose()?;
        let extras = stored.extras.map(|b| decode_deck_extras(&b)).transpose()?.unwrap_or_default();
        let clock = Clock::new(now_ms, utc_offset_secs, stored.rollover_hour);
        let today = day_index(now_ms, utc_offset_secs, stored.rollover_hour);
        let rows = load_pool_rows(conn, deck_id)?;
        let tree = DeckTree::new(deck_id, config.as_ref(), &extras.subdecks);
        let due = rows
            .iter()
            .filter_map(|r| due_card(&r.card, r.due_day, &tree, stored.first_day))
            .collect();
        let any_graded = rows.iter().any(|r| r.graded);
        let queue = build(
            rows,
            &Today {
                tree,
                grades: grades_on(conn, deck_id, today)?,
                clock,
                day: today,
                day_ends_at: clock.now_secs + i64::from(clock.secs_until_rollover()),
                collection_day: stored.first_day.map(|first| today - first),
                has_ankis_queue: stored.queue_day == Some(today),
            },
        );
        Ok(Self {
            name: stored.name,
            config,
            extras,
            due,
            any_graded,
            rollover_hour: stored.rollover_hour,
            fetched_at_ms: stored.fetched_at_ms,
            first_day: stored.first_day,
            clock,
            today,
            queue,
        })
    }

    /// Anki's load balancer for today, or `None` when the collection has it off.
    fn balancer(
        &self,
        conn: &Connection,
        deck_id: i64,
        utc_offset_secs: i32,
    ) -> Result<Option<Balancer>, CoreError> {
        let (counts, Some(today)) = (&self.extras.due_counts, self.clock.day) else {
            return Ok(None);
        };
        if counts.is_empty() {
            return Ok(None);
        }
        let tree = DeckTree::new(deck_id, self.config.as_ref(), &self.extras.subdecks);
        let mut due = graded_elsewhere(conn, deck_id)?;
        let moved = self.any_graded || !due.is_empty();
        due.extend(self.due.iter().copied());
        let siblings = &self.extras.due_siblings;
        Ok(Balancer::new(counts, siblings, &due, tree.easy_days(), moved, today, utc_offset_secs))
    }

    fn into_study_day(
        self,
        balancer: Option<Balancer>,
        deck_id: i64,
        now_ms: i64,
        utc_offset_secs: i32,
    ) -> StudyDay {
        let tree = DeckTree::new(deck_id, self.config.as_ref(), &self.extras.subdecks);
        let fetched_day = day_index(self.fetched_at_ms, utc_offset_secs, self.rollover_hour);
        let finalize = |mut row: PoolRow| {
            if let Some(state) = row.card.state.as_mut() {
                if state.last_review_secs > 0 {
                    state.elapsed_days = elapsed_days_between(
                        state.last_review_secs,
                        now_ms,
                        utc_offset_secs,
                        self.rollover_hour,
                    ) as f64;
                }
                state.due_day = state.due_day.or(row.due_day);
            }
            if let (Some(config), Some(state)) =
                (tree.config_of(&row.card), row.card.state.as_ref())
            {
                let balancing =
                    balancer.as_ref().map(|b| b.for_card(config, state, row.card.note_id));
                row.card.next_review_times = if has_ankidroids_labels(&row, self.today, fetched_day)
                {
                    let shipped = &row.card.next_review_times;
                    as_on_ankidroids_buttons(shipped, config, state, self.clock, balancing)
                } else {
                    button_labels_at(config, state, self.clock, balancing, row.card.button_count)
                };
            }
            row.card
        };
        let queue = StudyQueue::new(
            self.queue.learning.into_iter().map(finalize).collect(),
            self.queue.main.into_iter().map(finalize).collect(),
            self.clock.now_secs,
        );
        let batch = WearosDueBatch {
            deck_id,
            deck_name: self.name,
            cards: Vec::new(),
            schedule_config: self.config,
            rollover_hour: self.rollover_hour,
            fetched_at_ms: self.fetched_at_ms,
            queue_day: None,
            subdecks: self.extras.subdecks,
            first_day: self.first_day,
            due_counts: self.extras.due_counts,
            due_siblings: self.extras.due_siblings,
        };
        StudyDay { batch, queue, balancer }
    }
}

/// The cards graded in other pooled decks, which this deck's counts have on their old day.
fn graded_elsewhere(conn: &Connection, deck_id: i64) -> Result<Vec<Due>, CoreError> {
    let mut stmt = conn.prepare(
        "SELECT deck_id FROM pool_deck_cards p
          WHERE graded = 1 AND deck_id != ?1 AND due_day IS NOT NULL AND NOT EXISTS (
              SELECT 1 FROM pool_deck_cards own WHERE own.deck_id = ?1 AND own.card_id = p.card_id
          ) GROUP BY deck_id",
    )?;
    let decks = stmt.query_map(params![deck_id], |r| r.get(0))?.collect::<Result<Vec<i64>, _>>()?;
    let own: HashSet<i64> = load_pool_rows(conn, deck_id)?.iter().map(|r| r.card.id).collect();
    let mut due: Vec<Due> = Vec::new();
    for other in decks {
        let stored = load_deck(conn, other)?;
        let config = stored.config.map(|b| decode_deck_config(&b)).transpose()?;
        let extras = stored.extras.map(|b| decode_deck_extras(&b)).transpose()?.unwrap_or_default();
        let tree = DeckTree::new(other, config.as_ref(), &extras.subdecks);
        for row in load_pool_rows(conn, other)?.iter().filter(|r| r.graded) {
            let is_known =
                own.contains(&row.card.id) || due.iter().any(|d| d.card_id == row.card.id);
            due.extend(
                due_card(&row.card, row.due_day, &tree, stored.first_day).filter(|_| !is_known),
            );
        }
    }
    Ok(due)
}

/// Whether the card still shows the interval labels AnkiDroid computed for it, which are exact only
/// for an ungraded card from its queue for today. An older phone build doesn't mark that queue, so
/// there "ungraded and fetched today" has to do.
fn has_ankidroids_labels(row: &PoolRow, today: i64, fetched_day: i64) -> bool {
    !row.graded
        && !row.card.next_review_times.is_empty()
        && row.card.queued_day.map_or_else(
            || row.due_day.is_none() && row.due_at_secs.is_none() && fetched_day == today,
            |day| day == today,
        )
}

/// The deck's stored row, with the config and the rest still encoded.
struct StoredDeck {
    name: String,
    config: Option<Vec<u8>>,
    rollover_hour: i32,
    fetched_at_ms: i64,
    /// The day whose AnkiDroid queue the pool carries.
    queue_day: Option<i64>,
    extras: Option<Vec<u8>>,
    first_day: Option<i64>,
}

fn load_deck(conn: &Connection, deck_id: i64) -> Result<StoredDeck, CoreError> {
    Ok(conn.query_row(
        "SELECT name, config, rollover_hour, fetched_at_ms, queue_day, extras, first_day
         FROM pool_decks WHERE deck_id = ?1",
        params![deck_id],
        |r| {
            Ok(StoredDeck {
                name: r.get(0)?,
                config: r.get(1)?,
                rollover_hour: r.get(2)?,
                fetched_at_ms: r.get(3)?,
                queue_day: r.get(4)?,
                extras: r.get(5)?,
                first_day: r.get(6)?,
            })
        },
    )?)
}

fn load_pool_rows(conn: &Connection, deck_id: i64) -> Result<Vec<PoolRow>, CoreError> {
    let mut stmt = conn.prepare(
        "SELECT card, due_day, due_at_secs, is_new, graded, position
         FROM pool_deck_cards WHERE deck_id = ?1",
    )?;
    let mapped = stmt.query_map(params![deck_id], |r| {
        Ok((
            r.get::<_, Vec<u8>>(0)?,
            r.get::<_, Option<i64>>(1)?,
            r.get::<_, Option<i64>>(2)?,
            r.get::<_, i64>(3)? != 0,
            r.get::<_, i64>(4)? != 0,
            r.get::<_, i64>(5)?,
        ))
    })?;

    let mut rows = Vec::new();
    for row in mapped {
        let (blob, due_day, due_at_secs, is_new, graded, position) = row?;
        rows.push(PoolRow {
            card: decode_card(&blob)?,
            due_day,
            due_at_secs,
            is_new,
            graded,
            position,
        });
    }
    Ok(rows)
}

/// The day's grades that matter to the deck: those given while studying it, those of its cards given
/// while studying another deck above or below it, and those of siblings of its cards anywhere.
fn grades_on(conn: &Connection, deck_id: i64, day: i64) -> Result<Vec<Grade>, CoreError> {
    let mut stmt = conn.prepare(
        "WITH own AS (SELECT card_id, note_id FROM pool_deck_cards WHERE deck_id = ?1)
         SELECT card_id, note_id, kind, buries,
                deck_id = ?1 OR card_id IN (SELECT card_id FROM own) AS is_in_deck
           FROM grade_log
          WHERE day = ?2 AND (is_in_deck OR note_id IN (SELECT note_id FROM own))",
    )?;
    let grades = stmt
        .query_map(params![deck_id, day], |r| {
            Ok(Grade {
                card_id: r.get(0)?,
                note_id: r.get(1)?,
                kind: r.get(2)?,
                buries: r.get(3)?,
                is_in_deck: r.get(4)?,
            })
        })?
        .collect::<Result<_, _>>()?;
    Ok(grades)
}

/// What a grade replaced in the pool, so undo can put it back.
pub struct PoolUndo {
    card_id: i64,
    rows: Vec<StoredRow>,
    grade_log_id: i64,
    answer_id: String,
}

/// A card's stored row in one deck, as it was.
struct StoredRow {
    deck_id: i64,
    card: Vec<u8>,
    due_day: Option<i64>,
    due_at_secs: Option<i64>,
    is_new: bool,
    graded: bool,
    /// When the phone confirmed the grade.
    settled_at_ms: Option<i64>,
}

impl StoredRow {
    /// The card with the same state in another deck, where it is in `subdeck`.
    fn in_deck(&self, deck_id: i64, subdeck: Option<i64>) -> Result<Self, CoreError> {
        let card = WearosCard { deck_id: subdeck, ..decode_card(&self.card)? };
        Ok(Self { deck_id, card: encode_card(card), ..*self })
    }
}

/// What the grade log keeps about a grade.
pub struct LoggedGrade {
    pub day: i64,
    /// A `GRADE_KIND_*`.
    pub kind: i64,
    /// The siblings it buries, see [`crate::queue::buried_siblings`].
    pub buries: i64,
}

/// Store a graded card with its new state and due time in every deck that holds it, log the grade
/// for the daily limits and buffer the answer for the phone, all or nothing (crate-internal).
pub fn pool_apply_grade(
    card: &WearosCard,
    deck_id: i64,
    grade: &LoggedGrade,
    answer: &WearosAnswer,
) -> Result<PoolUndo, CoreError> {
    let mut conn = get_db_connection()?;
    // Takes the write lock before reading, or a batch being stored would fail the grade at once.
    let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let rows = stored_rows(&tx, card.id)?;
    for row in &rows {
        // A deck's row says which of its subdecks the card is in.
        let stored = WearosCard { deck_id: decode_card(&row.card)?.deck_id, ..card.clone() };
        write_row(
            &tx,
            card.id,
            &StoredRow {
                deck_id: row.deck_id,
                card: encode_card(stored),
                due_day: card.due_day,
                due_at_secs: card.due_at_secs,
                is_new: false,
                graded: true,
                settled_at_ms: None,
            },
        )?;
    }
    let grade_log_id = log_grade(&tx, deck_id, card, grade)?;
    insert_answer(&tx, answer)?;
    tx.commit()?;
    Ok(PoolUndo { card_id: card.id, rows, grade_log_id, answer_id: answer.id.clone() })
}

/// Reverse [`pool_apply_grade`] (crate-internal).
pub fn pool_undo_grade(undo: &PoolUndo) -> Result<(), CoreError> {
    let mut conn = get_db_connection()?;
    let tx = conn.transaction_with_behavior(TransactionBehavior::Immediate)?;
    for row in stored_rows(&tx, undo.card_id)? {
        if let Some(before) = undo.rows.iter().find(|r| r.deck_id == row.deck_id) {
            write_row(&tx, undo.card_id, before)?;
        } else if let Some(other) = undo.rows.first().filter(|_| row.graded) {
            // This deck arrived after the grade and got the card as graded.
            let subdeck = decode_card(&row.card)?.deck_id;
            write_row(&tx, undo.card_id, &other.in_deck(row.deck_id, subdeck)?)?;
        }
    }
    tx.execute("DELETE FROM grade_log WHERE id = ?1", params![undo.grade_log_id])?;
    tx.execute("DELETE FROM buffered_answers WHERE id = ?1", params![undo.answer_id])?;
    tx.commit()?;
    Ok(())
}

fn stored_rows(conn: &Connection, card_id: i64) -> Result<Vec<StoredRow>, CoreError> {
    let mut stmt = conn.prepare(
        "SELECT deck_id, card, due_day, due_at_secs, is_new, graded, settled_at_ms
         FROM pool_deck_cards WHERE card_id = ?1",
    )?;
    let rows = stmt
        .query_map(params![card_id], |r| {
            Ok(StoredRow {
                deck_id: r.get(0)?,
                card: r.get(1)?,
                due_day: r.get(2)?,
                due_at_secs: r.get(3)?,
                is_new: r.get(4)?,
                graded: r.get(5)?,
                settled_at_ms: r.get(6)?,
            })
        })?
        .collect::<Result<_, _>>()?;
    Ok(rows)
}

fn write_row(tx: &Transaction, card_id: i64, row: &StoredRow) -> Result<(), CoreError> {
    tx.execute(
        "UPDATE pool_deck_cards
            SET card = ?3, due_day = ?4, due_at_secs = ?5, is_new = ?6, graded = ?7,
                settled_at_ms = ?8
          WHERE deck_id = ?1 AND card_id = ?2",
        params![
            row.deck_id,
            card_id,
            row.card,
            row.due_day,
            row.due_at_secs,
            row.is_new,
            row.graded,
            row.settled_at_ms
        ],
    )?;
    Ok(())
}

fn log_grade(
    conn: &Connection,
    deck_id: i64,
    card: &WearosCard,
    grade: &LoggedGrade,
) -> Result<i64, CoreError> {
    conn.execute(
        "INSERT INTO grade_log (deck_id, card_id, note_id, day, kind, buries)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
        params![deck_id, card.id, card.note_id, grade.day, grade.kind, grade.buries],
    )?;
    Ok(conn.last_insert_rowid())
}

/// A look at the stored rows for the tests.
#[cfg(test)]
pub mod inspect {
    use super::{
        CoreError, LoggedGrade, WearosCard, decode_card, get_db_connection, log_grade, stored_rows,
    };

    pub struct PooledCard {
        pub card: WearosCard,
        pub due_day: Option<i64>,
        pub due_at_secs: Option<i64>,
        pub graded: bool,
    }

    /// The card's row in the first deck that holds it.
    pub fn pooled_card(card_id: i64) -> Option<PooledCard> {
        let row =
            stored_rows(&get_db_connection().unwrap(), card_id).unwrap().into_iter().next()?;
        Some(PooledCard {
            card: decode_card(&row.card).unwrap(),
            due_day: row.due_day,
            due_at_secs: row.due_at_secs,
            graded: row.graded,
        })
    }

    pub fn log(deck_id: i64, card_id: i64, day: i64, kind: i64) -> Result<i64, CoreError> {
        let card = WearosCard { id: card_id, ..Default::default() };
        log_grade(&get_db_connection()?, deck_id, &card, &LoggedGrade { day, kind, buries: 0 })
    }
}
