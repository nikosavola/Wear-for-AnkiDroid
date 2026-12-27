//! In-progress review session over a pooled deck.
//!
//! The queue follows Anki, not a one-shot list. A grade that lands on a learning step puts the card
//! back into the session, so a lapse is relearned before the deck is finished. A card that waits a
//! day or more leaves.
//!
//! This works offline. Every grade is buffered and later written back to AnkiDroid, which owns the
//! real schedule. Until then the watch schedules the card itself with the deck's options (see
//! `sched`) and keeps it in the pool, so it comes back on the right day without the phone.

use crate::balance::Balancer;
use crate::day::{Clock, day_index};
use crate::db::{MAX_COUNTED_ANSWER_MS, is_answer_buffered};
use crate::models::{CoreError, Subdeck, WearosAnswer, WearosCard};
use crate::pool::{
    LoggedGrade, PoolUndo, StudyDay, pool_apply_grade, pool_study_queue, pool_undo_grade,
};
use crate::queue::{DeckTree, QueuedCard, Source, StudyQueue, buried_siblings};
use crate::sched::{
    DeckScheduleConfig, LEARN_AHEAD_SECS, NextDue, QUEUE_LEARN, answer, button_labels_at,
};
use crate::util::unix_millis;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, MutexGuard};

/// Process-lifetime sequence appended to every answer id. `unix_millis` alone collides when two
/// grades land in the same millisecond or the watch's clock steps backward, which happens often
/// after resyncs. A colliding id would `INSERT OR REPLACE` an earlier buffered review away.
static ANSWER_SEQ: AtomicU64 = AtomicU64::new(0);

/// How often a card without scheduling data comes back before it leaves the session, not counting
/// Again, which may repeat freely.
///
/// Anki has no such cap. Its cards walk down a list of steps, while these repeat the interval on the
/// label the phone sent.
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

/// One graded review, kept so undo can reverse it (LIFO) and the summary can aggregate.
struct GradeEvent {
    answer: WearosAnswer,
    /// The card as it was at the front when graded, and the list it came from.
    front_before: QueuedCard,
    source: Source,
    /// The queue's learning cutoff to go back to on undo.
    cutoff_before: i64,
    /// Whether the card is still among the cards left to review, or left the session.
    requeued: bool,
    /// What this grade replaced in the pool.
    pool_undo: PoolUndo,
}

struct State {
    queue: StudyQueue,
    /// `None` when the collection has Anki's load balancer off.
    balancer: Option<Balancer>,
    /// "3/12": learning cards that come due during the session raise the total.
    done: usize,
    total: usize,
    /// Every grade so far, newest last.
    history: Vec<GradeEvent>,
    is_revealed: bool,
}

#[derive(uniffi::Object)]
pub struct ReviewSession {
    deck_name: String,
    /// The deck being reviewed, stamped onto each answer so the phone can select the right deck at
    /// write-back time even when a buffer spans several decks reviewed offline.
    deck_id: i64,
    /// Number of distinct due cards the session started with.
    initial_total: usize,
    /// The deck's options. Without them the labels the phone sent decide when a card comes back.
    schedule_config: Option<DeckScheduleConfig>,
    /// The decks below this one, whose cards follow their own options.
    subdecks: Vec<Subdeck>,
    rollover_hour: i32,
    utc_offset_secs: i32,
    /// Not held during database work, because the UI reads it on the main thread.
    state: Mutex<State>,
    /// Lets one grade or undo finish before the next starts. Always taken before `state`.
    op_lock: Mutex<()>,
}

#[uniffi::export]
impl ReviewSession {
    /// Start reviewing today's cards of a deck the watch has pooled.
    #[uniffi::constructor]
    pub fn from_pool(deck_id: i64, now_ms: i64, utc_offset_secs: i32) -> Result<Self, CoreError> {
        let StudyDay { batch, queue, balancer } =
            pool_study_queue(deck_id, now_ms, utc_offset_secs)?;
        let total = queue.len();
        Ok(Self {
            deck_name: batch.deck_name,
            deck_id,
            initial_total: total,
            schedule_config: batch.schedule_config,
            subdecks: batch.subdecks,
            rollover_hour: batch.rollover_hour,
            utc_offset_secs,
            state: Mutex::new(State {
                queue,
                balancer,
                done: 0,
                total,
                history: Vec::new(),
                is_revealed: false,
            }),
            op_lock: Mutex::new(()),
        })
    }

    pub fn get_deck_name(&self) -> String {
        self.deck_name.clone()
    }

    /// The number of due cards the session started with (not the live remaining count).
    pub fn get_total_cards(&self) -> i32 {
        self.initial_total as i32
    }

    pub fn is_revealed(&self) -> bool {
        self.state().is_revealed
    }

    pub fn get_current_card(&self) -> Option<WearosCard> {
        let state = self.state();
        let card = state.queue.iter().next()?.card.clone();
        Some(self.with_current_labels(card, state.balancer.as_ref()))
    }

    /// Ids of up to `count` cards queued after the current one, so the watch can warm their images.
    pub fn upcoming_card_ids(&self, count: u32) -> Vec<i64> {
        self.state().queue.iter().skip(1).take(count as usize).map(|c| c.card.id).collect()
    }

    /// The cards queued after the current one, so the watch can pre-parse their HTML off the main
    /// thread instead of on the frame that shows them.
    pub fn upcoming_cards(&self, count: u32) -> Vec<WearosCard> {
        self.state().queue.iter().skip(1).take(count as usize).map(|c| c.card.clone()).collect()
    }

    pub fn reveal_answer(&self) {
        self.state().is_revealed = true;
    }

    /// Grade the current card: buffer the answer for the phone, reschedule the card in the pool and
    /// go on to the next. When the grade can't be stored, the card stays where it is, so the user
    /// can grade it again instead of the review silently never syncing.
    pub fn answer_card(&self, ease: i32, time_taken_ms: i64) -> Result<(), CoreError> {
        let _op = self.op_lock.lock().unwrap();
        let Some(front) = self.state().queue.iter().next().cloned() else {
            return Err(CoreError::StateError {
                error_message: "Session is already finished.".to_string(),
            });
        };
        let seq = ANSWER_SEQ.fetch_add(1, Ordering::Relaxed);
        let answer = WearosAnswer {
            id: format!("{}_{}_{}_{}", front.card.id, front.card.ord, unix_millis(), seq),
            note_id: front.card.note_id,
            ord: front.card.ord,
            ease,
            time_taken_ms,
            deck_id: self.deck_id,
        };
        let clock = self.clock();
        let graded = self.graded(&front.card, ease, clock);
        let stored = LoggedGrade {
            day: clock.today,
            queue_before: graded.queue_before,
            buries: self.config_of(&front.card).map_or(0, buried_siblings),
        };
        let pool_undo = pool_apply_grade(&graded.card, self.deck_id, &stored, &answer)
            .inspect_err(|_| self.take_back(front.card.id))?;
        let next_day = self.next_day(clock);

        let mut state = self.state();
        let cutoff = state.queue.cutoff();
        let Some((source, front_before)) = state.queue.pop_front() else { return Ok(()) };
        let requeued = requeue(&mut state.queue, &front_before, ease, &graded, clock);
        let cutoff_before = if let Some(StudyDay { queue, balancer, .. }) = next_day {
            state.queue = queue;
            state.balancer = balancer;
            clock.now_secs
        } else {
            state.queue.set_cutoff(clock.now_secs);
            cutoff
        };
        state.done += usize::from(!requeued);
        state.total = state.total.max(state.done + state.queue.len());
        state.history.push(GradeEvent {
            answer,
            front_before,
            source,
            cutoff_before,
            requeued,
            pool_undo,
        });
        state.is_revealed = false;
        drop(state);
        Ok(())
    }
}

/// Session-internal helpers, kept out of the `#[uniffi::export]` impl so the macro never tries to
/// lift/lower the private types they traffic in.
impl ReviewSession {
    fn state(&self) -> MutexGuard<'_, State> {
        self.state.lock().unwrap()
    }

    /// The cards done and all of today's, those that came back included.
    fn progress(&self) -> (usize, usize) {
        let state = self.state();
        (state.done, state.total)
    }

    fn clock(&self) -> Clock {
        Clock::new(unix_millis() as i64, self.utc_offset_secs, self.rollover_hour)
    }

    /// The options the card is scheduled with: those of the deck it is in.
    fn config_of(&self, card: &WearosCard) -> Option<&DeckScheduleConfig> {
        DeckTree::new(self.deck_id, self.schedule_config.as_ref(), &self.subdecks).config_of(card)
    }

    /// The card with its interval labels as the load balancer places it now that others have moved.
    fn with_current_labels(&self, card: WearosCard, balancer: Option<&Balancer>) -> WearosCard {
        let (Some(balancer), Some(config), Some(state)) =
            (balancer.filter(|b| b.has_moved()), self.config_of(&card), card.state.as_ref())
        else {
            return card;
        };
        let balancing = balancer.for_card(config, state, card.note_id);
        let next_review_times =
            button_labels_at(config, state, self.clock(), Some(balancing), card.button_count);
        WearosCard { next_review_times, ..card }
    }

    /// The card after this grade, as Anki schedules it from the deck's options and the card's state,
    /// or as its labels suggest when the phone sent neither.
    fn graded(&self, card: &WearosCard, ease: i32, clock: Clock) -> GradedCard {
        let (Some(config), Some(before)) = (self.config_of(card), card.state.as_ref()) else {
            return guessed(card, ease, clock);
        };
        let mut state = self.state();
        let balancer = &mut state.balancer;
        let balancing = balancer.as_ref().map(|b| b.for_card(config, before, card.note_id));
        let answered = answer(config, before, ease, clock, balancing);
        if let Some(balancer) = balancer.as_mut() {
            balancer.answered(card.id, card.note_id, config, &answered.state);
        }
        let balancing =
            balancer.as_ref().map(|b| b.for_card(config, &answered.state, card.note_id));
        let labels = button_labels_at(config, &answered.state, clock, balancing, card.button_count);
        drop(state);
        let card =
            WearosCard { next_review_times: labels, state: Some(answered.state), ..card.clone() };
        GradedCard::new(card, answered.due, true, before.queue, clock)
    }

    /// Forget where the load balancer put a card, when its grade wasn't stored or was undone.
    fn take_back(&self, card_id: i64) {
        if let Some(balancer) = self.state().balancer.as_mut() {
            balancer.undone(card_id);
        }
    }

    /// The new day's queue, when the day has changed since the last answer.
    fn next_day(&self, clock: Clock) -> Option<StudyDay> {
        let before_ms = self.state().queue.cutoff() * 1_000;
        let is_same_day =
            day_index(before_ms, self.utc_offset_secs, self.rollover_hour) == clock.today;
        if is_same_day {
            return None;
        }
        pool_study_queue(self.deck_id, clock.now_secs * 1_000, self.utc_offset_secs).ok()
    }
}

/// Put a graded card back when it is due again before the day ends. Returns whether it is still
/// among the cards to review now, inside the learn-ahead window.
fn requeue(
    queue: &mut StudyQueue,
    front: &QueuedCard,
    ease: i32,
    graded: &GradedCard,
    clock: Clock,
) -> bool {
    let Some(show_at) = graded.card.due_at_secs else { return false };
    let capped = !graded.follows_options && front.learn_requeues >= MAX_LEARN_REQUEUES;
    if show_at >= clock.day_ends_at_secs || capped {
        return false;
    }
    queue.requeue(QueuedCard {
        card: graded.card.clone(),
        learn_requeues: front.learn_requeues + u32::from(ease != 1),
        show_at,
    });
    show_at <= clock.now_secs + LEARN_AHEAD_SECS
}

/// A card after a grade, due when it comes back.
struct GradedCard {
    card: WearosCard,
    /// Whether its return follows the deck's options, or is a guess without them.
    follows_options: bool,
    /// The queue the grade took it from.
    queue_before: i32,
}

impl GradedCard {
    fn new(
        card: WearosCard,
        due: NextDue,
        follows_options: bool,
        queue_before: i32,
        clock: Clock,
    ) -> Self {
        let (due_day, due_at_secs) = match due {
            NextDue::AtSecs(at) => (None, Some(at)),
            NextDue::InDays(days) => (Some(clock.today + days), None),
            NextDue::Never => (None, None),
        };
        Self { card: WearosCard { due_day, due_at_secs, ..card }, follows_options, queue_before }
    }
}

/// Without the deck's options, the shipped label's unit tells a learning step from a longer wait,
/// which then hides the card until tomorrow. The next phone refresh corrects the guess.
fn guessed(card: &WearosCard, ease: i32, clock: Clock) -> GradedCard {
    const STEP_SECS: i64 = 600;
    let is_step = interval_label(card, ease).map_or(ease == 1, label_is_subday);
    let due =
        if is_step { NextDue::AtSecs(clock.now_secs + STEP_SECS) } else { NextDue::InDays(1) };
    let queue_before = card.state.as_ref().map_or(QUEUE_LEARN, |s| s.queue);
    GradedCard::new(card.clone(), due, false, queue_before, clock)
}

#[uniffi::export]
impl ReviewSession {
    /// Whether there's a graded review to step back to.
    pub fn can_undo(&self) -> bool {
        let last = self.state().history.last().map(|event| event.answer.id.clone());
        last.is_some_and(|id| still_ours(&id))
    }

    /// Undo the most recent grade: put the card back to the front un-revealed, as it was, and drop
    /// its buffered answer so it never reaches the phone. Returns the card that is current again, or
    /// `None` if there is nothing to undo.
    pub fn undo_last_answer(&self) -> Result<Option<WearosCard>, CoreError> {
        let _op = self.op_lock.lock().unwrap();
        if !self.can_undo() {
            return Ok(None);
        }
        let Some(event) = self.state().history.pop() else { return Ok(None) };
        // An answer that is still buffered may sync and reschedule the card, so an undo that didn't
        // take must not look like it did.
        if let Err(e) = pool_undo_grade(&event.pool_undo) {
            self.state().history.push(event);
            return Err(e);
        }

        self.take_back(event.front_before.card.id);
        let mut state = self.state();
        state.queue.remove(event.front_before.card.id);
        state.queue.set_cutoff(event.cutoff_before);
        state.queue.push_front(event.source, event.front_before);
        if !event.requeued {
            state.done = state.done.saturating_sub(1);
        }
        state.is_revealed = false;
        drop(state);
        Ok(self.get_current_card())
    }

    /// Progress as done-of-total. Because relearning cards stay in the queue, this only reaches N/N
    /// once every lapse has actually been relearned out of the session.
    pub fn get_progress_string(&self) -> String {
        let (done, total) = self.progress();
        format!("{done}/{total}")
    }

    /// Done-of-total as a fraction in [0.0, 1.0], for the watch's circular progress ring
    /// (get_progress_string gives the matching "N/M" label). 0.0 when the session started empty.
    pub fn get_progress_fraction(&self) -> f32 {
        let (done, total) = self.progress();
        if total == 0 { 0.0 } else { done as f32 / total as f32 }
    }

    /// Tally of every review graded so far this session (after undo, reflects the current state).
    pub fn get_summary(&self) -> SessionSummary {
        let mut s =
            SessionSummary { total: 0, again: 0, hard: 0, good: 0, easy: 0, total_time_ms: 0 };
        for GradeEvent { answer, .. } in &self.state().history {
            s.total += 1;
            match answer.ease {
                1 => s.again += 1,
                2 => s.hard += 1,
                3 => s.good += 1,
                _ => s.easy += 1, // ease 4 (and any out-of-range) counts as Easy
            }
            s.total_time_ms += answer.time_taken_ms.min(MAX_COUNTED_ANSWER_MS);
        }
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
        self.state().queue.show(card_id)
    }

    /// The exact intervals behind the current card's buttons.
    pub fn button_secs(&self) -> Vec<f64> {
        let card = self.get_current_card().unwrap();
        let (config, state) = (self.config_of(&card).unwrap(), card.state.as_ref().unwrap());
        let session = self.state();
        let balancing = session.balancer.as_ref().map(|b| b.for_card(config, state, card.note_id));
        let secs = crate::sched::interval_secs_at(config, state, self.clock(), balancing);
        drop(session);
        secs
    }
}
