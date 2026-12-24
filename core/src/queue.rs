//! Anki's study queue over the pooled cards, following rslib `scheduler/queue`: [`build`] gathers a
//! day's cards (`builder/`, `decks/limits.rs`, `review_order_sql`) and [`StudyQueue`] decides which
//! one is shown next (`queue/learning.rs`).

use crate::day::Clock;
use crate::models::{Subdeck, WearosCard};
use crate::pool::{
    GRADE_KIND_DAY_LEARNING, GRADE_KIND_LEARNING, GRADE_KIND_NEW, GRADE_KIND_REVIEW,
};
use crate::sched::{
    CardScheduleState, DeckScheduleConfig, LEARN_AHEAD_SECS, QUEUE_DAY_LEARN, QUEUE_LEARN,
    QUEUE_SUSPENDED, REVIEW_MIX_AFTER, REVIEW_MIX_BEFORE, REVIEW_MIX_MIXED,
};
use std::collections::{HashMap, VecDeque};

/// A card as stored in the pool, plus the columns that decide which bucket it falls into.
pub struct PoolRow {
    pub card: WearosCard,
    pub due_day: Option<i64>,
    pub due_at_secs: Option<i64>,
    pub is_new: bool,
    /// Set once the card has been graded locally since it was stored, which invalidates the phone's
    /// shipped interval labels.
    pub graded: bool,
    pub position: i64,
}

impl PoolRow {
    /// The day the card is due, if the pool or the phone knows it.
    fn due(&self) -> Option<i64> {
        self.due_day.or_else(|| self.card.state.as_ref().and_then(|s| s.due_day))
    }

    fn queue(&self) -> Option<i32> {
        self.card.state.as_ref().map(|s| s.queue)
    }

    /// Today's batch from older phones lists learning cards without a due time.
    fn is_intraday_learning(&self) -> bool {
        self.due_at_secs.is_some() || (self.due_day.is_none() && self.queue() == Some(QUEUE_LEARN))
    }

    fn is_day_learning(&self) -> bool {
        self.queue() == Some(QUEUE_DAY_LEARN)
    }

    /// An untouched card from AnkiDroid's own queue for `today`.
    fn is_queued_on(&self, today: i64) -> bool {
        self.card.queued_day == Some(today) && self.due_day.is_none() && !self.graded
    }
}

/// One local grade of the day. `kind` is a `GRADE_KIND_*`.
pub struct Grade {
    pub card_id: i64,
    pub note_id: i64,
    pub kind: i64,
    /// Which siblings the graded card's options bury, see [`buried_siblings`].
    pub buries: i64,
    /// Whether it counts towards the deck's limits. A grade in an unrelated deck only buries.
    pub is_in_deck: bool,
}

/// The studied deck (first) and its subdecks, in Anki's deck order.
pub struct DeckTree<'a> {
    nodes: Vec<DeckNode<'a>>,
}

struct DeckNode<'a> {
    id: i64,
    parent: Option<usize>,
    config: Option<&'a DeckScheduleConfig>,
}

impl<'a> DeckTree<'a> {
    pub fn new(
        deck_id: i64,
        config: Option<&'a DeckScheduleConfig>,
        subdecks: &'a [Subdeck],
    ) -> Self {
        let mut nodes = vec![DeckNode { id: deck_id, parent: None, config }];
        for deck in subdecks {
            let above = deck.name.rsplit_once("::").map_or("", |(parent, _)| parent);
            let parent = subdecks.iter().position(|d| d.name == above).map_or(0, |i| i + 1);
            let config = deck.schedule_config.as_ref().or(config);
            nodes.push(DeckNode { id: deck.deck_id, parent: Some(parent), config });
        }
        Self { nodes }
    }

    fn index_of(&self, card: &WearosCard) -> usize {
        card.deck_id.and_then(|id| self.nodes.iter().position(|n| n.id == id)).unwrap_or(0)
    }

    /// The options the card follows: those of the deck it is in.
    pub fn config_of(&self, card: &WearosCard) -> Option<&'a DeckScheduleConfig> {
        self.nodes[self.index_of(card)].config
    }

    /// Each preset's share of reviews per weekday, for the load balancer.
    pub fn easy_days(&self) -> HashMap<i64, Vec<f32>> {
        let configs = self.nodes.iter().filter_map(|n| n.config);
        configs
            .map(|c| (c.config_id, c.easy_days.iter().map(|share| *share as f32).collect()))
            .collect()
    }

    fn with_parents(&self, index: usize) -> impl Iterator<Item = usize> {
        std::iter::successors(Some(index), |i| self.nodes[*i].parent)
    }
}

/// What a day's queue is built for.
pub struct Today<'a> {
    pub tree: DeckTree<'a>,
    pub grades: Vec<Grade>,
    pub clock: Clock,
    pub day: i64,
    pub day_ends_at: i64,
    /// Days since the collection was created, which seeds Anki's random orders.
    pub collection_day: Option<i64>,
    /// The phone shipped AnkiDroid's complete queue for today. AnkiDroid already applied every
    /// limit to it, including deck-level overrides the provider doesn't expose, so nothing else
    /// from the pool joins it.
    pub has_ankis_queue: bool,
}

/// A day's cards: every intraday learning card due before the day ends, by due time, and the main
/// queue in the order it is studied.
pub struct DayQueue {
    pub learning: Vec<PoolRow>,
    pub main: Vec<PoolRow>,
}

pub fn build(rows: Vec<PoolRow>, ctx: &Today) -> DayQueue {
    let buried = Buried::by_grades(&ctx.grades);
    let mut gather = Gather::new(&rows, ctx);

    let mut learning = Vec::new();
    let mut queued = Vec::new();
    let mut day_learning = Vec::new();
    let mut reviews = Vec::new();
    let mut new_cards = Vec::new();
    for row in rows {
        if row.queue() == Some(QUEUE_SUSPENDED)
            || row.card.buried_until_day.is_some_and(|day| ctx.day < day)
        {
            continue;
        }
        if row.is_intraday_learning() {
            if row.due_at_secs.is_none_or(|at| at < ctx.day_ends_at) {
                learning.push(row);
            }
        } else if buried.contains(&row) {
            // Waits for the next day.
        } else if row.is_queued_on(ctx.day) {
            queued.push(row);
        } else if ctx.has_ankis_queue {
            // Waits for a later day.
        } else if row.is_new {
            new_cards.push(row);
        } else if row.due().is_none_or(|day| day <= ctx.day) {
            if row.is_day_learning() { day_learning.push(row) } else { reviews.push(row) }
        }
    }

    learning.sort_by_key(|r| learning_key(&r.card, r.due_at_secs.unwrap_or(0)));
    for row in &learning {
        gather.see(&row.card);
    }

    // AnkiDroid's own queue first, in its order. Only then does the pool fill up what is left of the
    // limits.
    queued.sort_by_key(|r| r.position);
    let mut main = MainQueue::default();
    for row in queued {
        gather.see(&row.card);
        gather.limits.take(&ctx.tree, ctx.tree.index_of(&row.card), CardClass::of(&row));
        main.push(row);
    }
    let order = ctx.tree.nodes[0].config.map_or(0, |c| c.review_order);
    day_learning.sort_by_cached_key(|r| ReviewKey::new(order, r, ctx));
    reviews.sort_by_cached_key(|r| ReviewKey::new(order, r, ctx));
    sort_by_gather_priority(&mut new_cards, ctx);
    main.day_learning.extend(gather.take_all(day_learning, CardClass::DayLearning));
    main.reviews.extend(gather.take_all(reviews, CardClass::Review));
    let mut new_cards = gather.take_all(new_cards, CardClass::New);
    sort_new(&mut new_cards, ctx);
    main.new_cards.extend(new_cards);

    DayQueue { learning, main: main.merged(ctx.tree.nodes[0].config) }
}

/// Which part of the main queue a card is gathered into.
#[derive(Clone, Copy, PartialEq, Eq)]
enum CardClass {
    DayLearning,
    Review,
    New,
}

impl CardClass {
    fn of(row: &PoolRow) -> Self {
        if row.is_new {
            Self::New
        } else if row.is_day_learning() {
            Self::DayLearning
        } else {
            Self::Review
        }
    }

    /// Whether a sibling shown earlier holds back a card of this class.
    const fn buried_by(self, config: &DeckScheduleConfig) -> bool {
        match self {
            Self::DayLearning => config.bury_interday_learning,
            Self::Review => config.bury_reviews,
            Self::New => config.bury_new,
        }
    }

    /// The class's bit in [`Grade::buries`].
    const fn bit(self) -> i64 {
        1 << self.gather_order()
    }

    /// rslib's `gather_ord`, after the intraday learning cards at 0.
    const fn gather_order(self) -> i64 {
        match self {
            Self::DayLearning => 1,
            Self::Review => 2,
            Self::New => 3,
        }
    }
}

/// The classes of siblings that grading a card with these options buries, as bits.
pub fn buried_siblings(config: &DeckScheduleConfig) -> i64 {
    [CardClass::DayLearning, CardClass::Review, CardClass::New]
        .into_iter()
        .filter(|class| class.buried_by(config))
        .map(CardClass::bit)
        .sum()
}

#[derive(Default)]
struct MainQueue {
    reviews: Vec<PoolRow>,
    day_learning: Vec<PoolRow>,
    new_cards: Vec<PoolRow>,
}

impl MainQueue {
    fn push(&mut self, row: PoolRow) {
        match CardClass::of(&row) {
            CardClass::DayLearning => self.day_learning.push(row),
            CardClass::Review => self.reviews.push(row),
            CardClass::New => self.new_cards.push(row),
        }
    }

    fn merged(self, config: Option<&DeckScheduleConfig>) -> Vec<PoolRow> {
        let day_learn_mix = config.map_or(REVIEW_MIX_MIXED, |c| c.interday_learning_mix);
        let new_mix = config.map_or(REVIEW_MIX_MIXED, |c| c.new_mix);
        merge(merge(self.reviews, self.day_learning, day_learn_mix), self.new_cards, new_mix)
    }
}

/// Cards that Anki buried when a sibling was graded today: siblings in the queues gathered at or
/// after the graded card's own.
struct Buried<'a> {
    by_note: HashMap<i64, Vec<&'a Grade>>,
}

impl<'a> Buried<'a> {
    fn by_grades(grades: &'a [Grade]) -> Self {
        let mut by_note: HashMap<i64, Vec<_>> = HashMap::new();
        for grade in grades {
            by_note.entry(grade.note_id).or_default().push(grade);
        }
        Self { by_note }
    }

    fn contains(&self, row: &PoolRow) -> bool {
        let class = CardClass::of(row);
        self.by_note.get(&row.card.note_id).is_some_and(|grades| {
            grades.iter().any(|grade| {
                let gathered_at = match grade.kind {
                    GRADE_KIND_LEARNING => 0,
                    GRADE_KIND_DAY_LEARNING => CardClass::DayLearning.gather_order(),
                    GRADE_KIND_REVIEW => CardClass::Review.gather_order(),
                    _ => CardClass::New.gather_order(),
                };
                grade.card_id != row.card.id
                    && grade.buries & class.bit() != 0
                    && gathered_at <= class.gather_order()
            })
        })
    }
}

/// Collects cards within the daily limits, holding back siblings of the cards already seen.
struct Gather<'a, 'b> {
    tree: &'b DeckTree<'a>,
    limits: Limits,
    /// Per note, the options of its cards seen so far.
    seen: HashMap<i64, Vec<&'a DeckScheduleConfig>>,
}

impl<'a, 'b> Gather<'a, 'b> {
    fn new(rows: &[PoolRow], ctx: &'b Today<'a>) -> Self {
        Self { tree: &ctx.tree, limits: Limits::new(rows, ctx), seen: HashMap::new() }
    }

    /// Note the card as shown today and return whether an earlier sibling holds it back.
    fn see_as(&mut self, card: &WearosCard, class: CardClass) -> bool {
        let siblings = self.seen.entry(card.note_id).or_default();
        let held_back = siblings.iter().any(|config| class.buried_by(config));
        siblings.extend(self.tree.config_of(card));
        held_back
    }

    fn see(&mut self, card: &WearosCard) {
        self.see_as(card, CardClass::New);
    }

    fn take_all(&mut self, rows: Vec<PoolRow>, class: CardClass) -> Vec<PoolRow> {
        let mut taken = Vec::new();
        for row in rows {
            if self.limits.reached(self.tree, 0, class) {
                break;
            }
            let deck = self.tree.index_of(&row.card);
            if !self.limits.reached(self.tree, deck, class) && !self.see_as(&row.card, class) {
                self.limits.take(self.tree, deck, class);
                taken.push(row);
            }
        }
        taken
    }
}

/// What is left of each deck's daily limits. New cards also count against the review limit, Anki's
/// default (`newCardsIgnoreReviewLimit`, a collection setting the provider doesn't expose).
struct Limits(Vec<Remaining>);

struct Remaining {
    review: i64,
    new: i64,
}

impl Limits {
    fn new(rows: &[PoolRow], ctx: &Today) -> Self {
        let tree = &ctx.tree;
        let mut limits: Vec<_> =
            tree.nodes
                .iter()
                .map(|node| {
                    node.config.map_or(Remaining { review: i64::MAX, new: i64::MAX }, |c| {
                        Remaining { review: c.reviews_per_day.into(), new: c.new_per_day.into() }
                    })
                })
                .collect();
        for grade in ctx.grades.iter().filter(|g| g.is_in_deck) {
            let deck = rows
                .iter()
                .find(|r| r.card.id == grade.card_id)
                .map_or(0, |r| tree.index_of(&r.card));
            for index in tree.with_parents(deck) {
                match grade.kind {
                    GRADE_KIND_NEW => {
                        limits[index].new -= 1;
                        limits[index].review -= 1;
                    }
                    GRADE_KIND_REVIEW | GRADE_KIND_DAY_LEARNING => limits[index].review -= 1,
                    _ => {}
                }
            }
        }
        for limit in &mut limits {
            limit.new = limit.new.min(limit.review);
        }
        Self(limits)
    }

    fn reached(&self, tree: &DeckTree, deck: usize, class: CardClass) -> bool {
        tree.with_parents(deck).any(|index| {
            let limit = &self.0[index];
            (if class == CardClass::New { limit.new } else { limit.review }) <= 0
        })
    }

    fn take(&mut self, tree: &DeckTree, deck: usize, class: CardClass) {
        for index in tree.with_parents(deck) {
            let limit = &mut self.0[index];
            if class == CardClass::New {
                limit.new -= 1;
            } else {
                limit.review -= 1;
                limit.new = limit.new.min(limit.review);
            }
        }
    }
}

/// Sort key for a due card under Anki's `ReviewCardOrder`: the order's own values, then Anki's
/// per-card hash.
#[derive(PartialEq)]
struct ReviewKey(f64, f64, i64);

impl Eq for ReviewKey {}

impl PartialOrd for ReviewKey {
    fn partial_cmp(&self, other: &Self) -> Option<std::cmp::Ordering> {
        Some(self.cmp(other))
    }
}

impl Ord for ReviewKey {
    fn cmp(&self, other: &Self) -> std::cmp::Ordering {
        self.0
            .total_cmp(&other.0)
            .then(self.1.total_cmp(&other.1))
            .then_with(|| self.2.cmp(&other.2))
    }
}

impl ReviewKey {
    fn new(order: i32, row: &PoolRow, ctx: &Today) -> Self {
        let Some(state) = row.card.state.as_ref() else {
            return Self(f64::NEG_INFINITY, 0.0, row.position);
        };
        let fsrs = ctx.tree.nodes[0].config.is_some_and(DeckScheduleConfig::fsrs_enabled);
        let deck = ctx.tree.index_of(&row.card) as f64;
        // Without a due day the card comes from an older phone build, which listed it as due.
        let due = row.due().map_or(f64::NEG_INFINITY, |d| d as f64);
        // SQLite puts missing values first, and last when descending.
        let difficulty = if state.stability > 0.0 {
            f64::from(state.difficulty as f32)
        } else {
            f64::NEG_INFINITY
        };
        let retrievability =
            || retrievability(state, row.due(), ctx).map_or(f64::NEG_INFINITY, f64::from);
        let (first, second) = match order {
            1 => (due, deck),
            2 => (deck, due),
            3 => (state.interval_days, 0.0),
            4 => (-state.interval_days, 0.0),
            5 if fsrs => (-difficulty, 0.0),
            5 => (state.ease_factor, 0.0),
            6 if fsrs => (difficulty, 0.0),
            6 => (-state.ease_factor, 0.0),
            7 => (retrievability(), 0.0),
            8 => (0.0, 0.0),
            9 => (row.card.note_id as f64, f64::from(row.card.ord)),
            10 => (-row.card.note_id as f64, f64::from(row.card.ord)),
            11 => (-retrievability(), 0.0),
            12 => (relative_overdueness(state, row.due(), fsrs, ctx), 0.0),
            _ => (due, 0.0),
        };
        // Anki hashes the time the card was last changed, which is almost always its last review.
        let tie = if row.due().is_some() {
            fnv_hash(&[row.card.id, state.last_review_secs]) as i64
        } else {
            row.position
        };
        Self(first, second, tie)
    }
}

/// rslib's `extract_fsrs_retrievability`; `None` without a memory state.
fn retrievability(state: &CardScheduleState, due: Option<i64>, ctx: &Today) -> Option<f32> {
    if state.stability <= 0.0 {
        return None;
    }
    let elapsed_secs = match due {
        Some(due) if state.last_review_secs == 0 => {
            (ctx.day - due + state.interval_days as i64) * 86_400
        }
        _ => ctx.clock.now_secs - state.last_review_secs,
    };
    let days = elapsed_secs.max(0) as f32 / 86_400.0;
    let decay = state.fsrs_decay.map_or(fsrs::FSRS5_DEFAULT_DECAY, |d| d as f32);
    let memory = fsrs::MemoryState {
        stability: state.stability as f32,
        difficulty: state.difficulty as f32,
    };
    Some(fsrs::current_retrievability(memory, days, decay))
}

/// rslib's `RelativeOverdueness` clause.
fn relative_overdueness(
    state: &CardScheduleState,
    due: Option<i64>,
    fsrs: bool,
    ctx: &Today,
) -> f64 {
    let overdue_days = due.map_or(0, |d| ctx.day - d);
    if !fsrs {
        return -(1.0 + (overdue_days as f64 + 0.001) / state.interval_days);
    }
    if let (Some(current), Some(desired)) = (retrievability(state, due, ctx), state.fsrs_retention)
    {
        let decay = state.fsrs_decay.map_or(fsrs::FSRS5_DEFAULT_DECAY, |d| d as f32);
        let forgotten = |r: f32| r.max(0.0001).powf(-1.0 / decay) - 1.0;
        return f64::from(-forgotten(current) / forgotten(desired as f32));
    }
    let elapsed = (overdue_days + state.interval_days as i64).max(0) as f32;
    f64::from(-(elapsed + 0.001) / (state.interval_days as f32).max(1.0))
}

/// Anki's default is deck by deck, each by position. The pool holds the lowest positions, so the
/// priorities that start elsewhere in the deck fall back to position order.
fn sort_by_gather_priority(new_cards: &mut [PoolRow], ctx: &Today) {
    const BY_DECK: [i32; 2] = [0, 5];
    let priority = ctx.tree.nodes[0].config.map_or(0, |c| c.new_gather_priority);
    new_cards.sort_by_key(|r| {
        let deck = if BY_DECK.contains(&priority) { ctx.tree.index_of(&r.card) } else { 0 };
        (deck, r.card.new_position.map(|at| (at, r.card.ord)), r.position)
    });
}

/// Anki's `NewCardSortOrder`, applied to the cards already gathered.
fn sort_new(new_cards: &mut [PoolRow], ctx: &Today) {
    let order = ctx.tree.nodes[0].config.map_or(0, |c| c.new_sort_order);
    let hash = |id: i64| ctx.collection_day.map_or(0, |day| fnv_hash(&[id, day]));
    match order {
        0 => new_cards.sort_by_key(|r| r.card.ord),
        2 => new_cards.sort_by_key(|r| (r.card.ord, hash(r.card.id))),
        3 => new_cards.sort_by_key(|r| (hash(r.card.note_id), r.card.ord)),
        4 => new_cards.sort_by_key(|r| hash(r.card.id)),
        _ => {}
    }
}

/// 64-bit FNV-1a over the values' bytes, Anki's `fnvhash`.
fn fnv_hash(values: &[i64]) -> u64 {
    values
        .iter()
        .flat_map(|v| v.to_le_bytes())
        .fold(0xcbf2_9ce4_8422_2325, |h, byte| (h ^ u64::from(byte)).wrapping_mul(0x0100_0000_01b3))
}

/// rslib's `merge_day_learning` / `merge_new`: put `other` after, before, or spread evenly through
/// `reviews`.
fn merge<T>(reviews: Vec<T>, other: Vec<T>, mix: i32) -> Vec<T> {
    match mix {
        REVIEW_MIX_AFTER => reviews.into_iter().chain(other).collect(),
        REVIEW_MIX_BEFORE => other.into_iter().chain(reviews).collect(),
        _ => intersperse(reviews, other),
    }
}

/// rslib's `Intersperser`: spreads `two` evenly through `one`, using its exact float comparison so
/// ties fall the same way.
fn intersperse<T>(one: Vec<T>, two: Vec<T>) -> Vec<T> {
    let ratio = (one.len() + 1) as f32 / (two.len() + 1) as f32;
    let mut out = Vec::with_capacity(one.len() + two.len());
    let (mut one, mut two) = (one.into_iter().peekable(), two.into_iter().peekable());
    let (mut one_idx, mut two_idx) = (0usize, 0usize);
    loop {
        let take_two = match (one.peek().is_some(), two.peek().is_some()) {
            (true, true) => ((two_idx + 1) as f32 * ratio) < (one_idx + 1) as f32,
            (false, true) => true,
            (true, false) => false,
            (false, false) => break,
        };
        if take_two {
            out.extend(two.next());
            two_idx += 1;
        } else {
            out.extend(one.next());
            one_idx += 1;
        }
    }
    out
}

/// Cards that were never answered go last among the learning cards.
fn learning_key(card: &WearosCard, due_at: i64) -> (bool, i64) {
    (card.state.as_ref().is_some_and(|s| !s.was_answered(card.id)), due_at)
}

/// A card waiting in a session.
#[derive(Clone)]
pub struct QueuedCard {
    pub card: WearosCard,
    /// Learning-step reappearances so far, not counting Again.
    pub learn_requeues: u32,
    /// When a learning card may be shown. Usually its due time, but see [`StudyQueue::requeue`].
    pub show_at: i64,
}

impl QueuedCard {
    pub fn new(card: WearosCard) -> Self {
        Self { show_at: card.due_at_secs.unwrap_or(0), card, learn_requeues: 0 }
    }
}

/// Which list a card was taken from, so undo can put it back.
#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Source {
    Learning,
    Main,
}

/// The cards left to study, shown the way Anki does: learning cards that are due, then the main
/// queue, then learning cards due within the learn-ahead window. Learning cards due later in the day
/// wait their turn unseen.
#[derive(Default)]
pub struct StudyQueue {
    learning: Vec<QueuedCard>,
    main: VecDeque<QueuedCard>,
    /// Learning cards due by then are shown first. Moves on with each answer, so that a card isn't
    /// swapped for another while the user looks at it.
    cutoff: i64,
}

impl StudyQueue {
    pub fn new(learning: Vec<WearosCard>, main: Vec<WearosCard>, now_secs: i64) -> Self {
        Self {
            learning: learning.into_iter().map(QueuedCard::new).collect(),
            main: main.into_iter().map(QueuedCard::new).collect(),
            cutoff: now_secs,
        }
    }

    pub fn iter(&self) -> impl Iterator<Item = &QueuedCard> {
        self.shown().map(|(_, card)| card)
    }

    fn shown(&self) -> impl Iterator<Item = (Source, &QueuedCard)> {
        let now = self.cutoff;
        let ahead = now + LEARN_AHEAD_SECS;
        let learning = |c| (Source::Learning, c);
        self.learning
            .iter()
            .filter(move |c| c.show_at <= now)
            .map(learning)
            .chain(self.main.iter().map(|c| (Source::Main, c)))
            .chain(
                self.learning
                    .iter()
                    .filter(move |c| c.show_at > now && c.show_at <= ahead)
                    .map(learning),
            )
    }

    pub fn len(&self) -> usize {
        self.shown().count()
    }

    pub const fn cutoff(&self) -> i64 {
        self.cutoff
    }

    pub const fn set_cutoff(&mut self, now_secs: i64) {
        self.cutoff = now_secs;
    }

    pub fn pop_front(&mut self) -> Option<(Source, QueuedCard)> {
        let (source, id) = self.shown().next().map(|(source, c)| (source, c.card.id))?;
        let card = match source {
            Source::Main => self.main.pop_front(),
            Source::Learning => self.take_learning(id),
        };
        card.map(|card| (source, card))
    }

    pub fn push_front(&mut self, source: Source, card: QueuedCard) {
        match source {
            Source::Main => self.main.push_front(card),
            Source::Learning => self.learning.insert(0, card),
        }
    }

    pub fn push_back(&mut self, card: QueuedCard) {
        self.main.push_back(card);
    }

    /// Put a graded learning card back by due time. When only learning cards are left, it goes
    /// behind the next one instead of being shown again at once.
    pub fn requeue(&mut self, mut card: QueuedCard) {
        let ahead = self.cutoff + LEARN_AHEAD_SECS;
        if self.main.is_empty()
            && card.show_at <= ahead
            && let Some(next) = self.learning.first()
            && next.show_at >= card.show_at
            && next.show_at + 1 < ahead
        {
            card.show_at = next.show_at + 1;
        }
        let key = learning_key(&card.card, card.show_at);
        let at = self
            .learning
            .binary_search_by_key(&key, |c| learning_key(&c.card, c.show_at))
            .unwrap_or_else(|i| i);
        self.learning.insert(at, card);
    }

    /// Take out every copy of a card.
    pub fn remove(&mut self, card_id: i64) {
        self.learning.retain(|c| c.card.id != card_id);
        self.main.retain(|c| c.card.id != card_id);
    }

    fn take_learning(&mut self, card_id: i64) -> Option<QueuedCard> {
        let at = self.learning.iter().position(|c| c.card.id == card_id)?;
        Some(self.learning.remove(at))
    }
}

#[cfg(test)]
impl StudyQueue {
    /// Bring a queued card to the front; false when it isn't shown today.
    pub fn show(&mut self, card_id: i64) -> bool {
        if let Some(mut card) = self.take_learning(card_id) {
            card.show_at = i64::MIN;
            self.learning.insert(0, card);
            return true;
        }
        let Some(at) = self.main.iter().position(|c| c.card.id == card_id) else { return false };
        let card = self.main.remove(at);
        self.main.extend(card);
        self.main.rotate_right(1);
        true
    }
}
