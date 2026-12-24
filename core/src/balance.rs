//! Anki's load balancer, which picks the quietest day inside a review interval's fuzz range.
//!
//! It needs to know how many cards are due on each of the next 99 days. The phone counts those that
//! aren't in the deck's pool, a week further so the watch can go on without it, and the pooled ones
//! move as the watch grades them.

use crate::day::{AnkiDay, Clock};
use crate::models::{DueCounts, DueSibling, WearosCard, WearosDueBatch};
use crate::queue::DeckTree;
use crate::sched::{
    CardScheduleState, DeckScheduleConfig, QUEUE_NEW, QUEUE_REVIEW, digits, provider_labels_at,
};
use anki_states::{Balancing, DueCard, LoadBalancer, card_scheduled, card_undone, load_balancer};
use std::collections::HashMap;

/// How far ahead Anki's balancer looks.
const BALANCED_DAYS: i64 = 99;

/// A pooled card on the Anki day it is due.
#[derive(Clone, Copy)]
pub struct Due {
    pub card_id: i64,
    pub note_id: i64,
    pub preset_id: i64,
    pub day: i64,
}

/// Whether the collection has the load balancer on, told from the interval labels AnkiDroid shipped
/// with its queue. AnkiDroid doesn't expose the setting. `None` when the labels fit both.
#[uniffi::export]
pub fn labels_show_load_balancer(
    batch: &WearosDueBatch,
    now_ms: i64,
    utc_offset_secs: i32,
) -> Option<bool> {
    let clock = Clock::new(now_ms, utc_offset_secs, batch.rollover_hour);
    let tree = DeckTree::new(batch.deck_id, batch.schedule_config.as_ref(), &batch.subdecks);
    let due: Vec<_> =
        batch.cards.iter().filter_map(|c| due_card(c, c.due_day, &tree, batch.first_day)).collect();
    let balancer = Balancer::new(
        &batch.due_counts,
        &batch.due_siblings,
        &due,
        tree.easy_days(),
        false,
        clock.day?,
        utc_offset_secs,
    )?;
    let (mut fits_on, mut fits_off) = (0, 0);
    for card in batch.cards.iter().filter(|c| !c.next_review_times.is_empty()) {
        let (Some(config), Some(state)) = (tree.config_of(card), &card.state) else { continue };
        let labels = |balancing| {
            let ours = provider_labels_at(config, state, clock, balancing, card.button_count);
            ours.iter().map(|l| digits(l)).eq(card.next_review_times.iter().map(|l| digits(l)))
        };
        fits_on += i32::from(labels(Some(balancer.for_card(config, state, card.note_id))));
        fits_off += i32::from(labels(None));
    }
    (fits_on != fits_off).then_some(fits_on > fits_off)
}

/// The day Anki counts a card on. It reads the due column whatever the queue, so a new card's
/// position counts as a day too. `due_day` is the pool's, when it differs from the card's state.
pub fn due_card(
    card: &WearosCard,
    due_day: Option<i64>,
    tree: &DeckTree,
    first_day: Option<i64>,
) -> Option<Due> {
    let state = card.state.as_ref()?;
    let day = match state.queue {
        QUEUE_NEW => first_day? + card.new_position?,
        _ => due_day.or(state.due_day)?,
    };
    let preset_id = tree.config_of(card)?.config_id;
    Some(Due { card_id: card.id, note_id: card.note_id, preset_id, day })
}

pub struct Balancer {
    days: LoadBalancer,
    /// Whether the watch graded something since the phone counted, so AnkiDroid's own interval
    /// labels may be out of date.
    moved: bool,
}

impl Balancer {
    pub fn new(
        counts: &[DueCounts],
        siblings: &[DueSibling],
        pooled: &[Due],
        easy_days: HashMap<i64, Vec<f32>>,
        moved: bool,
        day: AnkiDay,
        utc_offset_secs: i32,
    ) -> Option<Self> {
        let card = |card_id, note_id, preset_id, due: i64| {
            let in_days = u32::try_from(due - day.today).ok()?;
            (i64::from(in_days) < BALANCED_DAYS).then_some(DueCard {
                card_id,
                note_id,
                preset_id,
                in_days,
            })
        };
        let mut due: Vec<_> =
            pooled.iter().filter_map(|c| card(c.card_id, c.note_id, c.preset_id, c.day)).collect();
        // The other cards never move, so any unused id will do.
        let mut unused_ids = i64::MIN..;
        let mut unused = || unused_ids.next().unwrap_or_default();
        due.extend(
            siblings.iter().filter_map(|s| card(unused(), s.note_id, s.config_id, s.due_day)),
        );
        for preset in counts {
            for (due_day, count) in (preset.first_day..).zip(&preset.counts) {
                due.extend((0..*count).filter_map(|_| {
                    let id = unused();
                    card(id, id, preset.config_id, due_day)
                }));
            }
        }
        let day_ends_at = day.ends_at_secs + i64::from(utc_offset_secs);
        Some(Self { days: load_balancer(due, easy_days, day_ends_at)?, moved })
    }

    pub fn has_moved(&self) -> bool {
        self.moved
    }

    /// Where the balancer places this card.
    pub fn for_card(
        &self,
        config: &DeckScheduleConfig,
        state: &CardScheduleState,
        note_id: i64,
    ) -> Balancing<'_> {
        Balancing {
            balancer: &self.days,
            preset_id: config.config_id,
            note_id: config.bury_reviews.then_some(note_id),
            fuzz_seed: state.fuzz_seed.map(|seed| seed as u64),
        }
    }

    /// Count a graded card on its new day.
    pub fn answered(
        &mut self,
        card_id: i64,
        note_id: i64,
        config: &DeckScheduleConfig,
        state: &CardScheduleState,
    ) {
        self.moved = true;
        if state.queue == QUEUE_REVIEW {
            let (preset_id, in_days) = (config.config_id, state.interval_days as u32);
            card_scheduled(&mut self.days, &DueCard { card_id, note_id, preset_id, in_days });
        }
    }

    pub fn undone(&mut self, card_id: i64) {
        card_undone(&mut self.days, card_id);
    }
}
