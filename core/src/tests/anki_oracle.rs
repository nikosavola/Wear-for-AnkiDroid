//! Replays weeks of offline review that the real Anki recorded (`scripts/anki-oracle.py`) and
//! checks that the watch shows the same cards with the same intervals and stores the same schedule.

use super::{cleanup_db, db_test_guard};
use crate::day::day_index;
use crate::pool::inspect::pooled_card;
use crate::queue::DeckTree;
use crate::util::set_test_clock;
use crate::*;
use serde::Deserialize;
use std::collections::BTreeMap;

const FIXTURE: &str = include_str!("fixtures/anki-26.05.json");

#[derive(Deserialize)]
struct Oracle {
    tz_offset: i32,
    scenarios: Vec<Scenario>,
}

#[derive(Deserialize)]
struct Scenario {
    seed: u64,
    rollover: i32,
    fsrs: bool,
    synced_at: i64,
    first_day: i64,
    decks: Vec<Deck>,
    cards: Vec<Row>,
    load_balancer: bool,
    later: Vec<Later>,
    sessions: Vec<Session>,
}

#[derive(Deserialize)]
struct Deck {
    id: i64,
    name: String,
    options: serde_json::Value,
    /// The deck's override of the preset's desired retention.
    retention: Option<f64>,
}

/// A card outside the pool that Anki's load balancer counts.
#[derive(Deserialize)]
struct Later {
    nid: i64,
    did: i64,
    day: i64,
}

#[derive(Deserialize)]
struct Session {
    at: i64,
    queue: Vec<i64>,
    answers: Vec<Answer>,
    finished: bool,
}

#[derive(Deserialize)]
struct Answer {
    at: i64,
    ease: i32,
    buttons: [i64; 4],
    after: Row,
}

/// A card as AnkiDroid's provider lists it, with `due` as an absolute day or time.
#[derive(Deserialize, Clone)]
struct Row {
    id: i64,
    nid: i64,
    did: i64,
    ord: i32,
    #[serde(rename = "type")]
    ctype: i32,
    queue: i32,
    due: i64,
    ivl: i64,
    factor: i64,
    left: i64,
    reps: i64,
    lapses: i32,
    last: i64,
    #[serde(default)]
    s: f64,
    #[serde(default)]
    d: f64,
    dr: Option<f64>,
    decay: Option<f64>,
    queued_day: Option<i64>,
    /// The interval labels of a card in the queue on the day of the sync.
    #[serde(default)]
    labels: Vec<String>,
    /// The same intervals as AnkiDroid's provider labels them.
    #[serde(default)]
    provider_labels: Vec<String>,
}

fn load() -> Oracle {
    let text = std::env::var("ANKI_ORACLE")
        .map_or_else(|_| FIXTURE.to_string(), |path| std::fs::read_to_string(path).unwrap());
    serde_json::from_str(&text).unwrap()
}

/// The state the phone derives from a row (`AnkiDroidBridge.stateOf`).
fn state_of(row: &Row, config: &DeckScheduleConfig) -> CardScheduleState {
    let steps = if row.ctype == 3 { &config.relearn_steps } else { &config.learn_steps };
    let len = steps.len() as i64;
    let learning_step = match (len, row.queue) {
        (0, _) => -1,
        (_, 0) => 0,
        _ => (len - row.left % 1000).clamp(0, len - 1) as i32,
    };
    CardScheduleState {
        queue: row.queue,
        card_type: row.ctype,
        interval_days: row.ivl as f64,
        learning_step,
        ease_factor: row.factor as f64 / 1000.0,
        stability: row.s,
        difficulty: row.d,
        fsrs_retention: row.dr,
        fsrs_decay: row.decay,
        last_review_secs: row.last,
        fuzz_seed: Some(row.id + row.reps),
        lapses: row.lapses,
        due_day: matches!(row.queue, 2 | 3).then_some(row.due),
        ..Default::default()
    }
}

impl Scenario {
    fn preset_of(&self, later: &Later) -> i64 {
        let deck = self.decks.iter().find(|d| d.id == later.did).unwrap();
        deck.options["id"].as_i64().unwrap()
    }

    fn pools_note(&self, note_id: i64) -> bool {
        self.cards.iter().any(|c| c.nid == note_id)
    }
}

/// The batch the phone sends for a recorded deck: the one its tests built from the same recording
/// when `ORACLE_BATCHES` names their folder, otherwise put together here.
fn batch_of(scenario: &Scenario, tz: i32) -> WearosDueBatch {
    if let Ok(folder) = std::env::var("ORACLE_BATCHES") {
        let bytes = std::fs::read(format!("{folder}/{}.batch", scenario.seed)).unwrap();
        // AnkiDroid doesn't tell the phone about a changed rollover hour.
        let rollover_hour = scenario.rollover;
        return WearosDueBatch { rollover_hour, ..deserialize_due_batch(bytes).unwrap() };
    }
    let configs: Vec<_> = scenario
        .decks
        .iter()
        .map(|deck| {
            let preset = parse_deck_schedule_config(deck.options.to_string()).unwrap();
            DeckScheduleConfig {
                fsrs: Some(scenario.fsrs),
                desired_retention: deck.retention.unwrap_or(preset.desired_retention),
                ..preset
            }
        })
        .collect();
    let root = &scenario.decks[0];
    let cards = scenario.cards.iter().map(|row| {
        let deck = scenario.decks.iter().position(|d| d.id == row.did).unwrap();
        WearosCard {
            id: row.id,
            note_id: row.nid,
            ord: row.ord,
            button_count: 4,
            due_day: (matches!(row.queue, 2 | 3) && row.queued_day.is_none()).then_some(row.due),
            due_at_secs: (row.queue == 1).then_some(row.due),
            queued_day: row.queued_day,
            next_review_times: row.provider_labels.clone(),
            state: Some(state_of(row, &configs[deck])),
            deck_id: (row.did != root.id).then_some(row.did),
            new_position: (row.queue == 0).then_some(row.due),
            ..Default::default()
        }
    });
    let subdecks = scenario.decks.iter().zip(&configs).skip(1).map(|(deck, config)| Subdeck {
        deck_id: deck.id,
        name: deck.name.clone(),
        schedule_config: Some(config.clone()),
    });
    WearosDueBatch {
        deck_id: root.id,
        deck_name: root.name.clone(),
        cards: cards.collect(),
        rollover_hour: scenario.rollover,
        fetched_at_ms: scenario.synced_at * 1000,
        queue_day: Some(day_index(scenario.synced_at * 1000, tz, scenario.rollover)),
        subdecks: subdecks.collect(),
        first_day: Some(scenario.first_day),
        due_counts: due_counts(scenario, tz),
        due_siblings: scenario
            .later
            .iter()
            .filter(|later| scenario.pools_note(later.nid))
            .map(|later| DueSibling {
                config_id: scenario.preset_of(later),
                note_id: later.nid,
                due_day: later.day,
            })
            .collect(),
        schedule_config: Some(configs[0].clone()),
    }
}

/// The cards per day in each preset that are neither in the pool nor siblings of its cards.
fn due_counts(scenario: &Scenario, tz: i32) -> Vec<DueCounts> {
    let first_day = day_index(scenario.synced_at * 1000, tz, scenario.rollover);
    let preset_ids = scenario.decks.iter().map(|d| d.options["id"].as_i64().unwrap());
    let mut presets: BTreeMap<_, _> = preset_ids.map(|id| (id, vec![0; 99 + 7])).collect();
    for later in &scenario.later {
        let counts = presets.get_mut(&scenario.preset_of(later)).unwrap();
        counts[(later.day - first_day) as usize] += i32::from(!scenario.pools_note(later.nid));
    }
    presets
        .into_iter()
        .map(|(config_id, counts)| DueCounts { config_id, first_day, counts })
        .collect()
}

/// What differed, counted by kind, with the first example of each.
#[derive(Default)]
struct Differences(BTreeMap<&'static str, (usize, String)>);

impl Differences {
    fn check(&mut self, what: &'static str, same: bool, example: impl FnOnce() -> String) {
        if !same {
            self.0.entry(what).or_insert_with(|| (0, example())).0 += 1;
        }
    }
}

fn close(a: f64, b: f64) -> bool {
    (a - b).abs() <= 1e-6 * a.abs().max(1.0)
}

/// The phone always counts the coming days, and tells from AnkiDroid's labels whether to send them.
fn synced(scenario: &Scenario, tz: i32, diff: &mut Differences) -> WearosDueBatch {
    let batch = batch_of(scenario, tz);
    let found = labels_show_load_balancer(&batch, scenario.synced_at * 1000, tz);
    diff.check("load balancer", found.is_none_or(|on| on == scenario.load_balancer), || {
        format!("deck {}: {found:?}", scenario.seed)
    });
    if scenario.load_balancer {
        return batch;
    }
    WearosDueBatch { due_counts: Vec::new(), due_siblings: Vec::new(), ..batch }
}

/// Every label for today's queue reads as on Anki's buttons, whether the watch works it out or gets
/// it from AnkiDroid's provider.
fn check_labels(batch: &WearosDueBatch, scenario: &Scenario, tz: i32, diff: &mut Differences) {
    let unlabelled = |mut card: WearosCard| {
        card.next_review_times = Vec::new();
        card
    };
    let cards = batch.cards.iter().cloned().map(unlabelled).collect();
    let bare = WearosDueBatch { cards, ..batch.clone() };
    for (from, batch) in [("computed", &bare), ("shipped", batch)] {
        pool_store_batch(batch.clone()).unwrap();
        for card in pool_today_batch(batch.deck_id, batch.fetched_at_ms, tz).unwrap().cards {
            let want = &scenario.cards.iter().find(|c| c.id == card.id).unwrap().labels;
            diff.check("labels", want.is_empty() || card.next_review_times == *want, || {
                let ours = &card.next_review_times;
                format!("{from}, deck {} card {}: {ours:?} not {want:?}", scenario.seed, card.id)
            });
        }
    }
}

/// Reviews the same week through the pool and the session, as the app does.
#[test]
fn test_anki_oracle_shows_the_same_cards_and_stores_the_same_schedule() {
    let _guard = db_test_guard();
    let oracle = load();
    let mut diff = Differences::default();
    let mut answers = 0;
    for scenario in &oracle.scenarios {
        let batch = synced(scenario, oracle.tz_offset, &mut diff);
        let path = open_pool(scenario.seed);
        check_labels(&batch, scenario, oracle.tz_offset, &mut diff);
        for (n, review) in scenario.sessions.iter().enumerate() {
            set_test_clock(Some(review.at * 1000));
            let session =
                ReviewSession::from_pool(batch.deck_id, review.at * 1000, oracle.tz_offset)
                    .unwrap();
            let name = format!("deck {} session {n}", scenario.seed);
            answers += replay(&session, &batch, review, &name, &mut diff);
        }
        cleanup_db(&path);
    }
    set_test_clock(None);
    let lines: Vec<_> =
        diff.0.iter().map(|(what, (n, first))| format!("{what}: {n}, first: {first}")).collect();
    assert!(answers > 0);
    assert!(lines.is_empty(), "{answers} answers, differences:\n{}", lines.join("\n"));
}

fn open_pool(seed: u64) -> String {
    let path = std::env::temp_dir().join(format!("test_wearos_oracle_{seed}.db"));
    let path = path.to_str().unwrap().to_string();
    cleanup_db(&path);
    init_database(path.clone()).unwrap();
    path
}

/// Gives the recorded answers in one session. Returns how many there were.
fn replay(
    session: &ReviewSession,
    batch: &WearosDueBatch,
    review: &Session,
    name: &str,
    diff: &mut Differences,
) -> usize {
    let queue: Vec<i64> = std::iter::once(session.get_current_card())
        .flatten()
        .map(|c| c.id)
        .chain(session.upcoming_card_ids(1000))
        .collect();
    diff.check("queue at start", queue == review.queue, || {
        format!("{name}: watch {queue:?}, Anki {:?}", review.queue)
    });
    for (done, answer) in review.answers.iter().enumerate() {
        let id = answer.after.id;
        let shown = session.get_current_card().map(|c| c.id);
        diff.check("card shown", shown == Some(id), || {
            format!("{name}: watch {shown:?}, Anki {id}")
        });
        if !session.show(id) {
            diff.check("card missing", false, || format!("{name}: {id}"));
            return done;
        }
        set_test_clock(Some(answer.at * 1000));
        let before = session.get_current_card().unwrap();
        let context = || format!("{name} card {id} ease {}: was {:?}", answer.ease, before.state);
        let buttons = session.button_secs();
        let same = buttons.iter().zip(answer.buttons).all(|(a, b)| *a as i64 == b);
        diff.check("buttons", same, || {
            format!("{}: watch {buttons:?}, Anki {:?}", context(), answer.buttons)
        });
        session.answer_card(answer.ease, 3000).unwrap();
        check_stored(batch, &answer.after, context, diff);
    }
    let finished = session.get_current_card().is_none();
    diff.check("finished", finished == review.finished, || {
        format!("{name}: watch {finished}, Anki {}", review.finished)
    });
    review.answers.len()
}

/// Compares the card the pool stored after an answer with Anki's.
fn check_stored(
    batch: &WearosDueBatch,
    want: &Row,
    context: impl Fn() -> String,
    diff: &mut Differences,
) {
    let stored = pooled_card(want.id).unwrap();
    let now = stored.card.state.clone().unwrap();
    let tree = DeckTree::new(batch.deck_id, batch.schedule_config.as_ref(), &batch.subdecks);
    let config = tree.config_of(&stored.card).unwrap();
    let steps = if want.ctype == 3 { &config.relearn_steps } else { &config.learn_steps };
    let step = if matches!(want.ctype, 1 | 3) && !steps.is_empty() {
        (steps.len() as i64 - want.left % 1000).clamp(0, steps.len() as i64 - 1) as i32
    } else {
        -1
    };
    diff.check("type", now.card_type == want.ctype, || {
        format!("{} -> {} not {}", context(), now.card_type, want.ctype)
    });
    diff.check("queue", now.queue == want.queue, || {
        format!("{} -> {} not {}", context(), now.queue, want.queue)
    });
    diff.check("interval", now.interval_days as i64 == want.ivl, || {
        format!("{} -> {} not {}", context(), now.interval_days, want.ivl)
    });
    diff.check("step", now.learning_step == step, || {
        format!("{} -> {} not {step}", context(), now.learning_step)
    });
    let same = want.ctype == 1 || close(now.ease_factor, want.factor as f64 / 1000.0);
    diff.check("ease", same, || {
        format!("{} -> {} not {}", context(), now.ease_factor, want.factor)
    });
    // The two FSRS versions can round the last stored digit differently.
    let same = (now.stability - want.s).abs() < 5e-6_f64.mul_add(want.s, 1.1e-4)
        && (now.difficulty - want.d).abs() < 1.1e-3;
    diff.check("memory", same, || {
        format!("{} -> {}/{} not {}/{}", context(), now.stability, now.difficulty, want.s, want.d)
    });
    if want.queue >= 0 {
        let due = stored.due_day.or(stored.due_at_secs);
        diff.check("due", due == Some(want.due), || {
            format!("{} -> {due:?} not {} (queue {})", context(), want.due, want.queue)
        });
    }
}
