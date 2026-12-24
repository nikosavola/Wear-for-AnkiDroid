//! In-progress review session.
//!
//! The queue follows Anki, not a one-shot list. Grading a card whose button lands on a learning step
//! (a sub-day interval like "1m" or "10m") sends it back into the session, so a lapse is relearned
//! before the deck is finished. Cards whose chosen interval is a day or more graduate and leave.
//!
//! This is an offline-first approximation. Every grade is buffered and later written back to
//! AnkiDroid, which owns the real SM-2 or FSRS schedule. When the phone shipped the deck's
//! scheduling config, a requeued card's state is advanced and its interval previews are recomputed
//! locally (see `sched`), so the card shows the numbers for its actual state, not the ones fetched
//! before the grade. Without that config the labels stay as fetched, and a per-card cap still forces
//! graduation so the session always ends.

use crate::balance::Balancer;
use crate::day::{Clock, day_index};
use crate::db::{get_db_connection, is_answer_buffered, remove_buffered_answers, save_answer};
use crate::models::{CoreError, Subdeck, WearosAnswer, WearosCard, WearosDueBatch};
use crate::pool::{
    GRADE_KIND_DAY_LEARNING, GRADE_KIND_LEARNING, GRADE_KIND_NEW, GRADE_KIND_REVIEW, LoggedGrade,
    PoolUndo, StudyDay, pool_apply_grade, pool_study_queue, pool_undo_grade,
};
use crate::queue::{DeckTree, QueuedCard, Source, StudyQueue, buried_siblings};
use crate::sched::{
    DeckScheduleConfig, LEARN_AHEAD_SECS, NextDue, QUEUE_DAY_LEARN, QUEUE_NEW, QUEUE_REVIEW,
    SECS_PER_DAY, answer, button_labels_at, preview_interval_secs,
};
use crate::util::unix_millis;
use std::sync::Mutex;
use std::sync::atomic::{AtomicU64, Ordering};

/// Process-lifetime sequence appended to every answer id. `unix_millis` alone collides when two
/// grades land in the same millisecond or the watch's clock steps backward, which happens often
/// after resyncs. A colliding id would `INSERT OR REPLACE` an earlier buffered review away.
static ANSWER_SEQ: AtomicU64 = AtomicU64::new(0);

/// Force a card to graduate after this many learning-step reappearances (excluding Again, which the
/// user is actively failing and may repeat freely).
///
/// Anki has no such cap: a card stays in learning until the user answers it out of the ladder. This
/// one bounds a session that has no step list or card state to follow, or that isn't backed by the
/// pool ([`ReviewSession::requeue_cap`]).
const MAX_LEARN_REQUEUES: u32 = 3;

/// End-of-session tally shown on the finished screen.
///
/// Counts reviews rather than distinct cards, so a card relearned within the session contributes
/// more than once. Breaks the total down by ease and sums the time spent.
#[derive(uniffi::Record)]
pub struct SessionSummary {
    pub total: i32,
    pub again: i32,
    pub hard: i32,
    pub good: i32,
    pub easy: i32,
    pub total_time_ms: i64,
}

/// What a pool-backed session needs to reschedule grades offline: the day boundary the pool was
/// built with. Present only for [`ReviewSession::from_pool`]. A batch-built session leaves it None
/// and uses the shipped labels.
struct PoolContext {
    utc_offset_secs: i32,
    rollover_hour: i32,
}

/// A graded card as the pool stored it, and how to take that back.
struct PoolGrade {
    card: WearosCard,
    /// Whether the card's return follows the deck's steps, or is a guess without its config.
    scheduled: bool,
    clock: Clock,
    undo: PoolUndo,
}

/// One graded review, kept so undo can reverse it (LIFO) and the summary can aggregate.
struct GradeEvent {
    answer: WearosAnswer,
    /// The queue entry as it was at the front when graded, to push back on undo (restores the
    /// pre-grade `learn_requeues`), and the list it came from.
    front_before: QueuedCard,
    source: Source,
    /// The queue's learning cutoff to go back to on undo.
    cutoff_before: i64,
    /// Whether the card is still among the cards left to review, or left the session.
    requeued: bool,
    /// What this grade replaced in the pool, when grading in pool mode.
    pool_undo: Option<PoolUndo>,
}

/// "3/12": learning cards that come due during the session raise the total.
#[derive(Clone, Copy)]
struct Progress {
    done: usize,
    total: usize,
}

#[derive(uniffi::Object)]
pub struct ReviewSession {
    deck_name: String,
    /// The deck being reviewed, stamped onto each answer so the phone can select the right deck at
    /// write-back time even when a buffer spans several decks reviewed offline.
    deck_id: i64,
    /// Number of distinct due cards the session started with; the denominator of the progress string.
    initial_total: usize,
    /// The deck's scheduling config, when the phone shipped it: drives the local recompute of a
    /// requeued card's previews. `None` leaves the fetched labels alone.
    schedule_config: Option<DeckScheduleConfig>,
    /// The decks below this one, whose cards follow their own options.
    subdecks: Vec<Subdeck>,
    first_day: Option<i64>,
    /// Anki's "next day starts at" hour from the batch, so a reopened deck keeps the same day
    /// boundary the phone used.
    rollover_hour: i32,
    /// When the phone fetched the batch, epoch ms; 0 = unknown. Carried so a persisted session keeps
    /// the pool's age.
    fetched_at_ms: i64,
    /// Set for a pool-backed session ([`ReviewSession::from_pool`]): grades then reschedule the card
    /// in the pool too, not just in the buffer.
    pool: Option<PoolContext>,
    balancer: Mutex<Option<Balancer>>,
    queue: Mutex<StudyQueue>,
    is_revealed: Mutex<bool>,
    progress: Mutex<Progress>,
    /// Every grade so far, newest last. Backs undo and the end-of-session summary.
    history: Mutex<Vec<GradeEvent>>,
    /// Serializes `answer_card` and `undo_last_answer`. Each touches `queue`, `history` and
    /// `progress` under separate locks, so without this a grade and undo double-tap could interleave
    /// and pop the wrong tail entry. Always acquired first and released last.
    op_lock: Mutex<()>,
}

#[uniffi::export]
impl ReviewSession {
    #[uniffi::constructor]
    pub fn new(batch: WearosDueBatch) -> Self {
        let now_secs = (unix_millis() / 1_000) as i64;
        let queue = StudyQueue::new(Vec::new(), batch.cards, now_secs);
        Self::with_queue(WearosDueBatch { cards: Vec::new(), ..batch }, queue, None, None)
    }

    /// Build a session for a deck the watch has pooled, queuing today's cards. Unlike [`Self::new`],
    /// grading also reschedules the card in the pool (new due day / learning due time) so it comes
    /// back on the right day without the phone, and undo reverses that.
    #[uniffi::constructor]
    pub fn from_pool(deck_id: i64, now_ms: i64, utc_offset_secs: i32) -> Result<Self, CoreError> {
        let StudyDay { batch, queue, balancer } =
            pool_study_queue(deck_id, now_ms, utc_offset_secs)?;
        let pool = PoolContext { utc_offset_secs, rollover_hour: batch.rollover_hour };
        Ok(Self::with_queue(batch, queue, Some(pool), balancer))
    }

    pub fn get_deck_name(&self) -> String {
        self.deck_name.clone()
    }

    /// The number of due cards the session started with (not the live remaining count).
    pub fn get_total_cards(&self) -> i32 {
        self.initial_total as i32
    }

    pub fn is_revealed(&self) -> bool {
        *self.is_revealed.lock().unwrap()
    }

    pub fn get_current_card(&self) -> Option<WearosCard> {
        let card = self.queue.lock().unwrap().iter().next().map(|qc| qc.card.clone())?;
        Some(self.with_current_labels(card))
    }

    /// Ids of up to `count` cards queued after the current one, so the watch can warm their images.
    pub fn upcoming_card_ids(&self, count: u32) -> Vec<i64> {
        self.queue
            .lock()
            .unwrap()
            .iter()
            .skip(1)
            .take(count as usize)
            .map(|qc| qc.card.id)
            .collect()
    }

    /// The cards queued after the current one, so the watch can pre-parse their HTML off the main
    /// thread instead of on the frame that shows them.
    pub fn upcoming_cards(&self, count: u32) -> Vec<WearosCard> {
        self.queue
            .lock()
            .unwrap()
            .iter()
            .skip(1)
            .take(count as usize)
            .map(|qc| qc.card.clone())
            .collect()
    }

    /// The cards still to review, front first (requeued learning cards included with their refreshed
    /// previews/state). The watch persists this so a reopened deck resumes where the user left off.
    pub fn remaining_batch(&self) -> WearosDueBatch {
        let _op = self.op_lock.lock().unwrap();
        let cards = self.queue.lock().unwrap().iter().map(|qc| qc.card.clone()).collect();
        WearosDueBatch {
            deck_id: self.deck_id,
            deck_name: self.deck_name.clone(),
            cards,
            schedule_config: self.schedule_config.clone(),
            rollover_hour: self.rollover_hour,
            fetched_at_ms: self.fetched_at_ms,
            queue_day: None,
            subdecks: self.subdecks.clone(),
            first_day: self.first_day,
            due_counts: Vec::new(),
            due_siblings: Vec::new(),
        }
    }

    pub fn reveal_answer(&self) {
        *self.is_revealed.lock().unwrap() = true;
    }

    pub fn answer_card(
        &self,
        ease: i32,
        time_taken_ms: i64,
    ) -> Result<Option<WearosAnswer>, CoreError> {
        let _op = self.op_lock.lock().unwrap();
        let (mut cutoff_before, popped) = {
            let mut queue = self.queue.lock().unwrap();
            (queue.cutoff(), queue.pop_front())
        };
        let Some((source, front)) = popped else {
            return Err(CoreError::StateError {
                error_message: "Session is already finished.".to_string(),
            });
        };

        let card = &front.card;
        let seq = ANSWER_SEQ.fetch_add(1, Ordering::Relaxed);
        let id = format!("{}_{}_{}_{}", card.id, card.ord, unix_millis(), seq);
        let answer = WearosAnswer {
            id,
            note_id: card.note_id,
            ord: card.ord,
            ease,
            time_taken_ms,
            deck_id: self.deck_id,
        };

        // Buffer locally if a DB is configured. The answer reaches AnkiDroid on sync. A grade that
        // cannot be persisted must fail loudly: put the card back at the front and surface the error
        // so the user re-grades, instead of the review silently never syncing.
        let has_db = get_db_connection().is_ok();
        if has_db && let Err(e) = save_answer(answer.clone()) {
            self.queue.lock().unwrap().push_front(source, front);
            return Err(e);
        }

        // Pool mode also reschedules the card offline and logs the grade for the daily limits. That
        // write has the same loud-failure contract as save_answer: a failure rolls the buffered answer
        // back and re-fronts the card, so the pool and the session do not disagree.
        let pool_grade = match &self.pool {
            Some(pool) => match self.reschedule_in_pool(card, ease, pool) {
                Ok(grade) => Some(grade),
                Err(e) => {
                    if has_db {
                        let _ = remove_buffered_answers(vec![answer.id]);
                    }
                    self.queue.lock().unwrap().push_front(source, front);
                    return Err(e);
                }
            },
            None => None,
        };

        let requeued = pool_grade.as_ref().map_or_else(
            || self.requeue_in_batch(&front, ease),
            |grade| self.requeue_from_pool(&front, ease, grade),
        );
        if let (Some(grade), Some(pool)) = (&pool_grade, &self.pool) {
            cutoff_before = self.move_cutoff(cutoff_before, grade.clock, pool);
        }
        self.count_answered(requeued);

        self.history.lock().unwrap().push(GradeEvent {
            answer: answer.clone(),
            front_before: front,
            source,
            cutoff_before,
            requeued,
            pool_undo: pool_grade.map(|g| g.undo),
        });

        *self.is_revealed.lock().unwrap() = false;
        Ok(Some(answer))
    }
}

/// Session-internal helpers, kept out of the `#[uniffi::export]` impl so the macro never tries to
/// lift/lower the private types (`QueuedCard`, `PoolContext`, `PoolGradeOutcome`) they traffic in.
impl ReviewSession {
    fn with_queue(
        batch: WearosDueBatch,
        queue: StudyQueue,
        pool: Option<PoolContext>,
        balancer: Option<Balancer>,
    ) -> Self {
        let total = queue.len();
        Self {
            deck_name: batch.deck_name,
            deck_id: batch.deck_id,
            schedule_config: batch.schedule_config,
            subdecks: batch.subdecks,
            first_day: batch.first_day,
            rollover_hour: batch.rollover_hour,
            fetched_at_ms: batch.fetched_at_ms,
            pool,
            balancer: Mutex::new(balancer),
            initial_total: total,
            queue: Mutex::new(queue),
            is_revealed: Mutex::new(false),
            progress: Mutex::new(Progress { done: 0, total }),
            history: Mutex::new(Vec::new()),
            op_lock: Mutex::new(()),
        }
    }

    /// The options the card is scheduled with: those of the deck it is in.
    fn config_of(&self, card: &WearosCard) -> Option<&DeckScheduleConfig> {
        DeckTree::new(self.deck_id, self.schedule_config.as_ref(), &self.subdecks).config_of(card)
    }

    /// The card with its interval labels as the load balancer places it now that others have moved.
    fn with_current_labels(&self, card: WearosCard) -> WearosCard {
        let (Some(pool), Some(config), Some(state)) =
            (&self.pool, self.config_of(&card), card.state.as_ref())
        else {
            return card;
        };
        let clock = Clock::new(unix_millis() as i64, pool.utc_offset_secs, pool.rollover_hour);
        let labels = self.balancer.lock().unwrap().as_ref().filter(|b| b.has_moved()).map(|b| {
            let balancing = b.for_card(config, state, card.note_id);
            button_labels_at(config, state, clock, Some(balancing), card.button_count)
        });
        match labels {
            Some(next_review_times) => WearosCard { next_review_times, ..card },
            None => card,
        }
    }

    /// The loud-failure rollback for a failed undo: the event goes back on history.
    fn fail_undo(&self, event: GradeEvent, e: CoreError) -> CoreError {
        self.history.lock().unwrap().push(event);
        e
    }
    /// Put a card graded outside the pool at the back, or let it graduate. Returns whether it is
    /// still in the session.
    ///
    /// Again is always a relearn step and may repeat freely; other buttons requeue only while the
    /// chosen interval is a learning step and the per-card cap hasn't been hit.
    fn requeue_in_batch(&self, front: &QueuedCard, ease: i32) -> bool {
        let is_again = ease == 1;
        let requeue = is_again
            || (self.is_learning_step(&front.card, ease)
                && front.learn_requeues < self.requeue_cap());
        if requeue {
            self.queue.lock().unwrap().push_back(QueuedCard {
                card: self.refresh_previews(&front.card, ease),
                learn_requeues: front.learn_requeues + u32::from(!is_again),
                show_at: front.show_at,
            });
        }
        requeue
    }

    /// Put a card graded in the pool back when it is due again before the day ends. Returns whether
    /// it is still among the cards to review now, inside the learn-ahead window.
    fn requeue_from_pool(&self, front: &QueuedCard, ease: i32, grade: &PoolGrade) -> bool {
        let Some(show_at) = grade.card.due_at_secs else { return false };
        let day_ends_at = grade.clock.now_secs + i64::from(grade.clock.secs_until_rollover());
        let capped = !grade.scheduled && front.learn_requeues >= MAX_LEARN_REQUEUES;
        if show_at >= day_ends_at || capped {
            return false;
        }
        self.queue.lock().unwrap().requeue(QueuedCard {
            card: grade.card.clone(),
            learn_requeues: front.learn_requeues + u32::from(ease != 1),
            show_at,
        });
        show_at <= grade.clock.now_secs + LEARN_AHEAD_SECS
    }

    /// Let the learning cards that came due in, or start the new day's queue once the day has
    /// changed. Returns the cutoff an undo goes back to.
    fn move_cutoff(&self, before: i64, clock: Clock, pool: &PoolContext) -> i64 {
        let day_of = |secs: i64| day_index(secs * 1_000, pool.utc_offset_secs, pool.rollover_hour);
        if day_of(before) != day_of(clock.now_secs)
            && let Ok(StudyDay { queue, balancer, .. }) =
                pool_study_queue(self.deck_id, clock.now_secs * 1_000, pool.utc_offset_secs)
        {
            *self.queue.lock().unwrap() = queue;
            *self.balancer.lock().unwrap() = balancer;
            return clock.now_secs;
        }
        self.queue.lock().unwrap().set_cutoff(clock.now_secs);
        before
    }

    fn count_answered(&self, requeued: bool) {
        let left = self.queue.lock().unwrap().len();
        let mut progress = self.progress.lock().unwrap();
        progress.done += usize::from(!requeued);
        progress.total = progress.total.max(progress.done + left);
    }

    /// Reschedule one graded card in the pool and log the grade.
    fn reschedule_in_pool(
        &self,
        card: &WearosCard,
        ease: i32,
        pool: &PoolContext,
    ) -> Result<PoolGrade, CoreError> {
        let now_ms = unix_millis() as i64;
        let clock = Clock::new(now_ms, pool.utc_offset_secs, pool.rollover_hour);
        let today = day_index(now_ms, pool.utc_offset_secs, pool.rollover_hour);
        let scheduled = self.scheduled(card, ease, clock);
        let is_scheduled = scheduled.is_some();
        let graded = scheduled.unwrap_or_else(|| guessed(card, ease, clock));
        let (due_day, due_at_secs) = match graded.due {
            NextDue::AtSecs(at) => (None, Some(at)),
            NextDue::InDays(days) => (Some(today + days), None),
            NextDue::Never => (None, None),
        };
        let card = WearosCard { due_day, due_at_secs, ..graded.card };
        let grade = LoggedGrade {
            day: today,
            kind: grade_kind_before(graded.queue_before),
            buries: self.config_of(&card).map_or(0, buried_siblings),
        };
        let undo = pool_apply_grade(&card, self.deck_id, &grade)?;
        Ok(PoolGrade { card, scheduled: is_scheduled, clock, undo })
    }

    /// The card after this grade, as Anki schedules it from the deck's options and the card's state.
    /// `None` when either is missing (older phone, mock cards).
    fn scheduled(&self, card: &WearosCard, ease: i32, clock: Clock) -> Option<GradedCard> {
        let (config, state) = (self.config_of(card)?, card.state.as_ref()?);
        let mut balancer = self.balancer.lock().unwrap();
        let balancing = balancer.as_ref().map(|b| b.for_card(config, state, card.note_id));
        let answered = answer(config, state, ease, clock, balancing);
        if let Some(balancer) = balancer.as_mut() {
            balancer.answered(card.id, card.note_id, config, &answered.state);
        }
        let balancing =
            balancer.as_ref().map(|b| b.for_card(config, &answered.state, card.note_id));
        let labels = button_labels_at(config, &answered.state, clock, balancing, card.button_count);
        drop(balancer);
        Some(GradedCard {
            card: WearosCard {
                next_review_times: labels,
                state: Some(answered.state),
                ..card.clone()
            },
            due: answered.due,
            queue_before: Some(state.queue),
        })
    }

    /// How many learning-step reappearances this session tolerates before forcing graduation.
    ///
    /// With the deck's step list, walking the ladder with Good graduates the card at the last step
    /// before this bound. The bound is the step count plus one, so a card repeating a single step
    /// (Hard) still terminates.
    fn requeue_cap(&self) -> u32 {
        self.schedule_config.as_ref().map_or(MAX_LEARN_REQUEUES, |c| c.learn_steps.len() as u32 + 1)
    }

    /// Whether the chosen button lands on a learning step, so the card should reappear this session
    /// rather than graduate out.
    ///
    /// Prefers the interval we compute from the deck's own config, which is the value Anki would
    /// schedule; falls back to reading the shipped label's unit (seconds/minutes/hours) when the
    /// phone sent no config or the card carries no state (older builds, mock cards). With neither,
    /// only Again reappears.
    fn is_learning_step(&self, card: &WearosCard, ease: i32) -> bool {
        if let (Some(config), Some(state)) = (self.config_of(card), &card.state) {
            // The computed previews are always in ease order (Again/Hard/Good/Easy), unlike the
            // shipped label list, which drops Hard for 3-button cards.
            let secs = preview_interval_secs(config, state, unix_millis() as i64);
            return secs.get(ease_slot(ease)).is_some_and(|secs| *secs < SECS_PER_DAY);
        }
        interval_label(card, ease).map_or(ease == 1, label_is_subday)
    }

    /// The card as it will be after this grade, with its interval previews recomputed from the
    /// deck's own scheduling config. Falls back to the card untouched when the phone shipped no
    /// config or no per-card state (older builds, mock cards), leaving AnkiDroid's labels in place.
    fn refresh_previews(&self, card: &WearosCard, ease: i32) -> WearosCard {
        // unix_millis() is u128 for the answer id; the scheduler takes i64 milliseconds.
        let clock = Clock::without_zone(unix_millis() as i64);
        self.scheduled(card, ease, clock).map_or_else(|| card.clone(), |graded| graded.card)
    }
}

/// A card after a grade and when it comes back.
struct GradedCard {
    card: WearosCard,
    due: NextDue,
    queue_before: Option<i32>,
}

/// Without the deck's options, the shipped label's unit tells a learning step from a longer wait,
/// which then hides the card until tomorrow. The next phone refresh corrects the guess.
fn guessed(card: &WearosCard, ease: i32, clock: Clock) -> GradedCard {
    const STEP_SECS: i64 = 600;
    let is_step = interval_label(card, ease).map_or(ease == 1, label_is_subday);
    let due =
        if is_step { NextDue::AtSecs(clock.now_secs + STEP_SECS) } else { NextDue::InDays(1) };
    GradedCard { card: card.clone(), due, queue_before: card.state.as_ref().map(|s| s.queue) }
}

/// The button slot a grade reads off the preview list (Again/Hard/Good/Easy, in that order).
fn ease_slot(ease: i32) -> usize {
    usize::try_from(ease - 1).unwrap_or(0).min(3)
}

#[uniffi::export]
impl ReviewSession {
    /// Whether there's a graded review to step back to.
    pub fn can_undo(&self) -> bool {
        self.history.lock().unwrap().last().is_some_and(|event| still_ours(&event.answer.id))
    }

    /// Undo the most recent grade: reverse its queue effect (pull the requeued copy back off the tail
    /// or un-graduate), restore the card to the front un-revealed, and drop its buffered answer so it
    /// never reaches the phone. Returns the card that is current again, or `None` if nothing to undo.
    pub fn undo_last_answer(&self) -> Result<Option<WearosCard>, CoreError> {
        let _op = self.op_lock.lock().unwrap();
        if !self.can_undo() {
            return Ok(None);
        }
        let popped = self.history.lock().unwrap().pop();
        let Some(event) = popped else {
            return Ok(None);
        };

        // Drop the buffered answer first. If it cannot be removed it may still sync to AnkiDroid and
        // reschedule the card, so fail loudly and leave the session as it was, with the event back on
        // history and the queue untouched. An undo that did not take must not look like it did. This
        // mirrors answer_card's loud-failure contract.
        if get_db_connection().is_ok()
            && let Err(e) = remove_buffered_answers(vec![event.answer.id.clone()])
        {
            return Err(self.fail_undo(event, e));
        }

        // Pool mode also put the grade back into the pool row and grade log; restore both, or fail
        // loudly with the event back on history so nothing but the buffer diverges.
        if let Some(undo) = &event.pool_undo
            && let Err(e) = pool_undo_grade(undo)
        {
            return Err(self.fail_undo(event, e));
        }
        if let Some(balancer) = self.balancer.lock().unwrap().as_mut() {
            balancer.undone(event.front_before.card.id);
        }

        {
            let mut queue = self.queue.lock().unwrap();
            queue.remove(event.front_before.card.id);
            queue.set_cutoff(event.cutoff_before);
            queue.push_front(event.source, event.front_before);
        }
        if !event.requeued {
            let mut progress = self.progress.lock().unwrap();
            progress.done = progress.done.saturating_sub(1);
        }

        *self.is_revealed.lock().unwrap() = false;
        Ok(self.get_current_card())
    }

    /// Progress as done-of-total. Because relearning cards stay in the queue, this only reaches N/N
    /// once every lapse has actually been relearned out of the session.
    pub fn get_progress_string(&self) -> String {
        let progress = *self.progress.lock().unwrap();
        format!("{}/{}", progress.done, progress.total)
    }

    /// Done-of-total as a fraction in [0.0, 1.0], for the watch's circular progress ring
    /// (get_progress_string gives the matching "N/M" label). 0.0 when the session started empty.
    pub fn get_progress_fraction(&self) -> f32 {
        let progress = self.progress.lock().unwrap();
        if progress.total == 0 {
            return 0.0;
        }
        progress.done as f32 / progress.total as f32
    }

    /// Tally of every review graded so far this session (after undo, reflects the current state).
    pub fn get_summary(&self) -> SessionSummary {
        let mut s =
            SessionSummary { total: 0, again: 0, hard: 0, good: 0, easy: 0, total_time_ms: 0 };
        let history = self.history.lock().unwrap();
        s.total = history.len() as i32;
        for e in history.iter() {
            match e.answer.ease {
                1 => s.again += 1,
                2 => s.hard += 1,
                3 => s.good += 1,
                _ => s.easy += 1, // ease 4 (and any out-of-range) counts as Easy
            }
            s.total_time_ms += e.answer.time_taken_ms;
        }
        drop(history); // release the lock before returning (clippy::significant_drop_tightening)
        s
    }
}

/// False once AnkiDroid has the answer. Undoing it here can't take it back there, so grading the card
/// again would review it twice.
fn still_ours(answer_id: &str) -> bool {
    is_answer_buffered(answer_id).unwrap_or(true)
}

/// The interval label AnkiDroid computed for the button `ease` selects, e.g. "10m" or "4d". Maps the
/// Anki ease (1..=4) to the right slot for 3- and 4-button cards (3-button has no Hard: Again/Good/
/// Easy), clamping defensively. `None` when the card carries no interval labels.
fn interval_label(card: &WearosCard, ease: i32) -> Option<&str> {
    if card.next_review_times.is_empty() {
        return None;
    }
    let idx = match card.button_count {
        n if n >= 4 => (ease - 1).max(0) as usize,
        3 => match ease {
            1 => 0, // Again
            4 => 2, // Easy
            _ => 1, // Good (ease 3), and any stray value
        },
        2 => usize::from(ease > 1),
        _ => 0,
    };
    let idx = idx.min(card.next_review_times.len() - 1);
    card.next_review_times.get(idx).map(String::as_str)
}

/// Which queue a grade took the card from, for the pool's daily limits.
const fn grade_kind_before(queue: Option<i32>) -> i64 {
    match queue {
        Some(QUEUE_NEW) => GRADE_KIND_NEW,
        Some(QUEUE_REVIEW) => GRADE_KIND_REVIEW,
        Some(QUEUE_DAY_LEARN) => GRADE_KIND_DAY_LEARNING,
        _ => GRADE_KIND_LEARNING,
    }
}

/// True for sub-day interval units (seconds/minutes/hours), false for day/month/year. Labels look
/// like "45s", "1m", "1.5h", "4d", "3.2mo", "1y"; note "m" is minutes but "mo" is months.
fn label_is_subday(label: &str) -> bool {
    let unit: String = label.chars().filter(char::is_ascii_alphabetic).collect();
    matches!(unit.as_str(), "s" | "m" | "h")
}

/// Hooks for the tests that replay a recorded Anki session.
#[cfg(test)]
impl ReviewSession {
    /// Bring a queued card to the front; false when it isn't shown today.
    pub fn show(&self, card_id: i64) -> bool {
        self.queue.lock().unwrap().show(card_id)
    }

    /// The exact intervals behind the current card's buttons.
    pub fn button_secs(&self) -> Vec<f64> {
        let card = self.get_current_card().unwrap();
        let (config, state) = (self.config_of(&card).unwrap(), card.state.as_ref().unwrap());
        let pool = self.pool.as_ref().unwrap();
        let clock = Clock::new(unix_millis() as i64, pool.utc_offset_secs, pool.rollover_hour);
        let balancer = self.balancer.lock().unwrap();
        let balancing = balancer.as_ref().map(|b| b.for_card(config, state, card.note_id));
        let secs = crate::sched::interval_secs_at(config, state, clock, balancing);
        drop(balancer);
        secs
    }
}
