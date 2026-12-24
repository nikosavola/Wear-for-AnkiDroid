# /// script
# requires-python = ">=3.11"
# dependencies = ["anki==26.5"]
# ///
"""Record what the real Anki does with random decks, for the core's scheduler tests.

Studies each deck for a month, takes the card pool the phone would send to the watch, then reviews
for a week and writes down every card shown, its button intervals and the card after the answer. Each
deck has its own random options, with FSRS or SM-2, and the load balancer on or off.
`core/src/tests/anki_oracle.rs` replays the same week on the watch's scheduler.

    uv run scripts/anki-oracle.py                      # rewrite the committed fixture
    uv run scripts/anki-oracle.py --count 300 --seed 7 --out /tmp/more.json
    ANKI_ORACLE=/tmp/more.json cargo test --manifest-path core/Cargo.toml anki_oracle

Anki reads the system clock, so a small library shifts it for this process. macOS only.
"""

import argparse
import contextlib
import ctypes
import json
import os
import random
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
FIXTURE = ROOT / "core/src/tests/fixtures/anki-26.05.json"
# Direction marks around the numbers in translated text.
ISOLATES = {0x2068: None, 0x2069: None}
# FormatTimeSpan.ANSWER_BUTTONS
ANSWER_BUTTONS = 1
SHIM_ENV = "DYLD_INSERT_LIBRARIES"
SHIM = r"""
#include <sys/time.h>
#include <time.h>
static long long offset_ns = 0;
void oracle_set_offset_ns(long long ns) { offset_ns = ns; }
static int shifted_clock_gettime(clockid_t id, struct timespec *ts) {
  int r = clock_gettime(id, ts);
  if (r == 0 && id == CLOCK_REALTIME) {
    long long t = ts->tv_sec * 1000000000LL + ts->tv_nsec + offset_ns;
    ts->tv_sec = t / 1000000000LL;
    ts->tv_nsec = t % 1000000000LL;
  }
  return r;
}
static int shifted_gettimeofday(struct timeval *tv, void *tz) {
  int r = gettimeofday(tv, tz);
  if (r == 0) {
    long long t = tv->tv_sec * 1000000LL + tv->tv_usec + offset_ns / 1000;
    tv->tv_sec = t / 1000000LL;
    tv->tv_usec = t % 1000000LL;
  }
  return r;
}
__attribute__((used, section("__DATA,__interpose"))) static struct {
  const void *new_fn, *old_fn;
} hooks[] = {{(const void *)shifted_clock_gettime, (const void *)clock_gettime},
             {(const void *)shifted_gettimeofday, (const void *)gettimeofday}};
"""

DAY = 86_400
# 2026-09-07 00:00 UTC. The month of history and the offline week stay clear of a clock change.
START = 1_788_739_200
# A late sync has learning steps that reach the next day. None is past midnight local time, where the
# phone app would miss that a deck with a midnight rollover is already on its next day.
SYNC_HOURS = [9, 14, 19, 20]
TZ_OFFSET = 3 * 3_600
HISTORY_DAYS = 30
OFFLINE_DAYS = 7
HORIZON_DAYS = 7
NEW, LEARN, REVIEW, DAY_LEARN = 0, 1, 2, 3
BURIED = (-2, -3)
BY_RETRIEVABILITY = (7, 11, 12)
# Above this a learning card's due value is a time, below it a day number.
FIRST_DUE_TIME = 1_000_000_000


def restart_with_shifted_clock() -> None:
    folder = Path(tempfile.mkdtemp(prefix="anki-oracle-"))
    (folder / "shim.c").write_text(SHIM)
    library = folder / "shim.dylib"
    subprocess.run(["clang", "-dynamiclib", "-O1", "-o", library, folder / "shim.c"], check=True)
    # A zone without daylight saving: with a midnight rollover, Anki's easy days slip by a weekday
    # when the clocks change within an interval.
    env = {**os.environ, SHIM_ENV: str(library), "TZ": "Etc/GMT-3"}
    os.execve(sys.executable, [sys.executable, *sys.argv], env)


def set_clock(secs: float) -> None:
    shim = ctypes.CDLL(os.environ[SHIM_ENV])
    shim.oracle_set_offset_ns(ctypes.c_longlong(0))
    shim.oracle_set_offset_ns(ctypes.c_longlong(int(secs * 1e9) - time.time_ns()))


def anki_day(secs: int, rollover: int) -> int:
    return (secs + TZ_OFFSET - rollover * 3_600) // DAY


def random_config(rng: random.Random, fsrs: bool) -> dict:
    """The options that differ from Anki's defaults, nested like the legacy deck config."""
    weights: list[float] = []
    if fsrs and rng.random() < 0.6:
        from_default = [0.212, 1.2931, 2.3065, 8.2956, 6.4133, 0.8334, 3.0194, 0.001, 1.8722, 0.1666]
        from_default += [0.796, 1.4835, 0.0614, 0.2629, 1.6483, 0.6014, 1.8729, 0.5425, 0.0912]
        from_default += [0.0658, 0.1542]
        weights = [round(w * rng.uniform(0.9, 1.1), 4) for w in from_default]
        weights[:4] = sorted(weights[:4])
    steps = [[1, 10], [1, 10], [10], [], [15], [0.5, 5, 60], [1, 10, 1440], [10, 1440, 4320], [30, 360]]
    return {
        "new": {
            "delays": rng.choice(steps),
            "ints": rng.choice([[1, 4, 0], [1, 4, 0], [2, 5, 0], [3, 7, 0]]),
            "initialFactor": rng.choice([2500, 2500, 2300, 1800]),
            "perDay": rng.choice([0, 2, 5, 8, 20]),
            "bury": rng.random() < 0.3,
        },
        "rev": {
            "perDay": rng.choice([200, 200, 200, 12]),
            "hardFactor": rng.choice([1.2, 1.2, 1.0, 1.35]),
            "ivlFct": rng.choice([1.0, 1.0, 0.8, 1.25]),
            "ease4": rng.choice([1.3, 1.3, 1.5]),
            "maxIvl": rng.choice([36_500, 36_500, 20]),
            "bury": rng.random() < 0.3,
        },
        "lapse": {
            "delays": rng.choice([[10], [10], [], [1440], [10, 2880], [5, 60]]),
            "mult": rng.choice([0.0, 0.0, 0.5, 0.75]),
            "minInt": rng.choice([1, 1, 2]),
            "leechFails": rng.choice([8, 8, 2]),
            "leechAction": rng.choice([0, 1]),
        },
        "newMix": rng.randrange(3),
        "interdayLearningMix": rng.randrange(3),
        "buryInterdayLearning": rng.random() < 0.3,
        "newGatherPriority": rng.choice([0, 0, 1]),
        "newSortOrder": rng.choice([0, 0, 1, 2, 3, 4]),
        "easyDaysPercentages": rng.choice([[], [], [1, 1, 1, 1, 1, 0.5, 0], [0.5, 1, 1, 1, 0, 1, 1]]),
        "reviewOrder": rng.choice([0, 0, 0, 0, 0, 0, *range(1, 13)]),
        "fsrsParams6": weights,
        "desiredRetention": rng.choice([0.9, 0.9, 0.85, 0.925]),
    }


class BrokenQueueError(Exception):
    """Subdecks with different burying options can bury a card that is still queued, which Anki
    reports as its own bug."""


class Study:
    """One collection with the deck under test, reviewed with random grades."""

    def __init__(self, folder: str, seed: int, real_ties: bool) -> None:
        from anki.collection import Collection

        self.rng = random.Random(seed)
        self.retention_rng = random.Random(f"retention {seed}")
        # Anki orders cards that are due alike by a hash of when each last changed, which AnkiDroid
        # doesn't expose. It is the last review unless the card was buried or edited since.
        self.settle_ties = not real_ties
        self.rollover = self.rng.choice([4, 4, 4, 0, 7])
        self.now = START + 9 * 3_600
        set_clock(self.now)
        self.col = Collection(os.path.join(folder, f"{seed}.anki2"))
        self.fsrs = self.rng.random() < 0.5
        self.col.set_config("rollover", self.rollover)
        self.col.set_config("fsrs", self.fsrs)
        # On is Anki's default.
        self.load_balancer = self.rng.random() < 0.7
        self.col.set_config("loadBalancerEnabled", self.load_balancer)
        self.decks = self.make_decks()
        self.root = next(iter(self.decks))
        self.add_notes()
        self.col.decks.select(self.root)

    def make_decks(self) -> dict[int, str]:
        names = ["Deck"]
        if self.rng.random() < 0.25:
            names += ["Deck::A", "Deck::B"]
        decks = {}
        for name in names:
            did = self.col.decks.id(name)
            config = self.col.decks.get_config(self.col.decks.add_config_returning_id(name))
            for key, value in random_config(self.rng, self.fsrs).items():
                config[key] = {**config[key], **value} if isinstance(value, dict) else value
            self.col.decks.update_config(config)
            deck = self.col.decks.get(did)
            self.col.decks.set_config_id_for_deck_dict(deck, config["id"])
            if self.fsrs and self.retention_rng.random() < 0.3:
                deck = self.col.decks.get(did)
                deck["desiredRetention"] = self.retention_rng.choice([75, 80, 95])
                self.col.decks.save(deck)
            decks[did] = name
        return decks

    def add_notes(self) -> None:
        kinds = [self.col.models.by_name(n) for n in ("Basic", "Basic (and reversed card)")]
        for i in range(self.rng.choice([30, 60, 90])):
            note = self.col.new_note(self.rng.choice(kinds))
            note["Front"], note["Back"] = f"q{i}", f"a{i}"
            self.col.add_note(note, self.rng.choice(list(self.decks)))

    def tick(self, secs: int) -> None:
        self.now += secs
        set_clock(self.now)

    def reopen(self) -> None:
        """Open the deck from the deck list, which unburies yesterday's cards and rebuilds the queue."""
        self.col.decks.select(1)
        self.col.sched.deck_due_tree()
        if self.settle_ties:
            self.col.db.execute(
                "update cards set mod = coalesce(json_extract(data, '$.lrt'), 0) where type != 0"
            )
        self.col.decks.select(self.root)

    def queued(self, limit: int = 1) -> list:
        from anki.errors import InvalidInput

        try:
            return list(self.col.sched.get_queued_cards(fetch_limit=limit).cards)
        except InvalidInput as error:
            raise BrokenQueueError from error

    def forget_review_times(self) -> None:
        """Anki stores them on the card since version 25.07, and older cards still lack them."""
        self.col.db.execute("update cards set data = json_remove(data, '$.lrt') where queue = 2")

    def answer(self, queued, ease: int) -> None:
        from anki.scheduler.v3 import CardAnswer

        states = queued.states
        chosen = [states.again, states.hard, states.good, states.easy][ease - 1]
        self.col.sched.answer_card(
            CardAnswer(
                card_id=queued.card.id,
                current_state=states.current,
                new_state=chosen,
                rating=ease - 1,
                answered_at_millis=int(time.time() * 1_000),
                milliseconds_taken=3_000,
            )
        )

    def grade(self) -> int:
        return self.rng.choices([1, 2, 3, 4], [20, 12, 56, 12])[0]

    def deck_counts(self, did: int) -> list[int]:
        """The learning, review and new counts of the deck list."""
        node = self.col.sched.deck_due_tree(did)
        return [node.learn_count, node.review_count, node.new_count]

    def own_retention(self, did: int) -> float | None:
        """The deck's override of the preset's desired retention."""
        percent = self.col.decks.get(did)["desiredRetention"]
        return percent and percent / 100

    def day_offset(self) -> int:
        """Add to the collection's own day number to get days since the epoch."""
        return anki_day(self.now, self.rollover) - self.col.sched.today

    def row(self, cid: int) -> dict:
        """The card as the provider's columns give it, with `due` as an absolute day or time.

        A buried card gets the queue it returns to the next day.
        """
        c = self.col.get_card(cid)
        queue = int(c.queue)
        if is_buried := queue in BURIED:
            step = LEARN if c.due > FIRST_DUE_TIME else DAY_LEARN
            queue = {0: NEW, 1: step, 2: REVIEW, 3: step}[int(c.type)]
        due = c.due + self.day_offset() if queue in (REVIEW, DAY_LEARN) else c.due
        row = {"id": c.id, "nid": c.nid, "ord": c.ord, "did": c.did, "type": int(c.type)}
        row |= {"queue": queue, "due": due, "ivl": c.ivl, "factor": c.factor}
        row |= {"left": c.left, "reps": c.reps, "lapses": c.lapses, "last": c.last_review_time or 0}
        if is_buried:
            row["buried"] = True
        if c.memory_state:
            row |= {"s": c.memory_state.stability, "d": c.memory_state.difficulty}
            row |= {"dr": c.desired_retention, "decay": c.decay}
        return row


def interval_secs(state) -> int:
    normal = state.normal
    kind = normal.WhichOneof("kind")
    if kind == "review":
        return normal.review.scheduled_days * DAY
    if kind == "learning":
        return normal.learning.scheduled_secs
    return normal.relearning.learning.scheduled_secs


def pool(study: Study) -> list[dict]:
    """What `AnkiDroidBridge.fetchDuePool` ships, without its size limits: today's queue, learning
    cards, those held back today, upcoming days and new cards."""
    col, today = study.col, anki_day(study.now, study.rollover)
    rows: dict[int, dict] = {}

    def ship(cids, **extra) -> None:
        for cid in cids:
            rows.setdefault(cid, study.row(cid) | extra)

    for queued in study.queued(1_000):
        states = queued.states
        labels = [s.translate(ISOLATES) for s in col.sched.describe_next_states(states)]
        # AnkiDroid's `Scheduler.nextIvlStr`.
        provider_labels = [
            col.format_timespan(interval_secs(state), ANSWER_BUTTONS).translate(ISOLATES)
            for state in (states.again, states.hard, states.good, states.easy)
        ]
        ship([queued.card.id], queued_day=today, labels=labels, provider_labels=provider_labels)
    ship(col.find_cards("deck:Deck is:learn -is:suspended -is:buried"))
    ship(col.find_cards("deck:Deck prop:due<=0 -is:suspended -is:buried"))
    ship(col.find_cards("deck:Deck is:buried"))
    for k in range(1, HORIZON_DAYS + 1):
        ship(col.find_cards(f"deck:Deck prop:due={k} -is:suspended -is:buried"))
    ship(col.find_cards("deck:Deck is:new -is:suspended -is:buried", order="c.due asc, c.ord asc"))
    return list(rows.values())


def counted_later(study: Study, pooled: set[int]) -> list[dict]:
    """The cards outside the pool that Anki's load balancer counts, on their absolute day."""
    first, today = study.day_offset(), study.col.sched.today
    rows = study.col.db.all(
        "select id, nid, did, queue, type, due from cards where due >= ? and due < ?",
        today,
        today + 99 + HORIZON_DAYS,
    )
    return [
        {"id": cid, "nid": nid, "did": did, "queue": queue, "type": kind, "day": first + due}
        for cid, nid, did, queue, kind, due in rows
        if cid not in pooled
    ]


def record(folder: str, seed: int, real_ties: bool) -> dict:
    study = Study(folder, seed, real_ties)
    rng = study.rng
    for day in range(HISTORY_DAYS):
        study.now = START + day * DAY + rng.randrange(8 * 3_600, 20 * 3_600)
        study.tick(0)
        study.reopen()
        for _ in range(rng.choice([0, 20, 40, 60])):
            card = study.queued()
            if not card:
                break
            study.tick(rng.randrange(4, 30))
            study.answer(card[0], study.grade())

    study.now = START + HISTORY_DAYS * DAY + rng.choice(SYNC_HOURS) * 3_600
    study.tick(0)
    if rng.random() < 0.2:
        study.forget_review_times()
    study.reopen()
    scenario = {
        "seed": seed,
        "rollover": study.rollover,
        "fsrs": study.fsrs,
        "synced_at": study.now,
        "first_day": study.day_offset(),
        "decks": [
            {
                "id": did,
                "name": name,
                "options": study.col.decks.config_dict_for_deck_id(did),
                "counts": study.deck_counts(did),
                "retention": study.own_retention(did),
            }
            for did, name in study.decks.items()
        ],
        "cards": (cards := pool(study)),
        "load_balancer": study.load_balancer,
        "later": counted_later(study, {card["id"] for card in cards}),
        "sessions": [],
    }
    # On the day of the sync the watch keeps AnkiDroid's order. These orders change with the hour.
    order = study.col.decks.config_dict_for_deck_id(study.root)["reviewOrder"]
    first = 1 if study.fsrs and order in BY_RETRIEVABILITY else 0
    for day in range(first, OFFLINE_DAYS):
        # Late sessions take learning steps across the day's rollover.
        hours = sorted(rng.sample([10, 13, 18, 22, 26], rng.choice([0, 1, 1, 2])))
        for hour in hours:
            study.now = max(study.now + 60, START + (HISTORY_DAYS + day) * DAY + hour * 3_600)
            study.tick(0)
            study.reopen()
            session = {"at": study.now, "queue": [q.card.id for q in study.queued(1_000)]}
            session["answers"] = answers = []
            for _ in range(rng.choice([5, 15, 40])):
                card = study.queued()
                if not card:
                    break
                study.tick(rng.choice([4, 9, 15, 30, 400]))
                ease, shown = study.grade(), card[0]
                states = shown.states
                buttons = [states.again, states.hard, states.good, states.easy]
                study.answer(shown, ease)
                answers.append(
                    {
                        "at": study.now,
                        "ease": ease,
                        "buttons": [interval_secs(b) for b in buttons],
                        "after": study.row(shown.card.id),
                    }
                )
            session["finished"] = not study.queued()
            scenario["sessions"].append(session)
    study.col.close()
    return scenario


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--count", type=int, default=16)
    parser.add_argument("--seed", type=int, default=1)
    parser.add_argument("--out", type=Path, default=FIXTURE)
    parser.add_argument("--real-ties", action="store_true", help="keep Anki's own order for ties")
    args = parser.parse_args()
    if SHIM_ENV not in os.environ:
        restart_with_shifted_clock()

    from anki.buildinfo import buildhash, version

    with tempfile.TemporaryDirectory(prefix="anki-oracle-") as folder:
        seeds = range(args.seed, args.seed + args.count)
        scenarios = []
        for seed in seeds:
            with contextlib.suppress(BrokenQueueError):
                scenarios.append(record(folder, seed, args.real_ties))
    set_clock(START)
    head = {"anki": version, "commit": buildhash, "tz_offset": TZ_OFFSET}
    args.out.parent.mkdir(parents=True, exist_ok=True)
    body = ",\n".join(json.dumps(s, separators=(",", ":")) for s in scenarios)
    args.out.write_text(json.dumps(head)[:-1] + ', "scenarios": [\n' + body + "\n]}\n")
    answers = sum(len(x["answers"]) for s in scenarios for x in s["sessions"])
    print(f"{args.out}: {len(scenarios)} decks, {answers} answers, {args.out.stat().st_size} bytes")


if __name__ == "__main__":
    main()
