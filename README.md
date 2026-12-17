# kelma-fsrs-v6

Independent Apache-2.0-licensed FSRS-6 scheduler and local parameter optimizer for
Kotlin Multiplatform.

Scheduling, immutable replay, dataset formatting, and optimization are
implemented in `commonMain`. The only production dependency is
`kotlinx-datetime` for study-day timezone handling; there is no Python, PyTorch,
Go, Compose, SQLDelight, Ktor, Anki, or rslib runtime dependency. Supported
targets are JVM, Android, iOS, macOS, and Linux.

## Behavioral contract

The scheduling behavior follows `py-fsrs==6.3.1`:

- 21 FSRS-6 parameters;
- completed 24-hour elapsed days;
- ties-to-even interval rounding;
- learning and relearning steps;
- short-term scheduling enabled;
- deterministic replay ordered by review timestamp and immutable review ID;
- identical duplicate reviews ignored and conflicting duplicate IDs rejected;
- FSRS-6 fuzzing rejected; FSRS-7 spreads due dates deterministically (`kelma-fsrs7-policy` v4, below).

The committed oracle contains 705 trajectories and has SHA-256:

```text
27c0777605a7ce95e1eaf38200bbe2e0b6daf41d8227486a6b4a84d427db8c1c
```

Python generates development fixtures only. It is not a library or application
runtime dependency.

## Usage

```kotlin
import tech.kelma.fsrs.Card
import tech.kelma.fsrs.Rating
import tech.kelma.fsrs.ReviewEvent
import tech.kelma.fsrs.Scheduler
import tech.kelma.fsrs.SchedulerConfig
import tech.kelma.fsrs.replay

val scheduler = Scheduler(SchedulerConfig.default())
val initial = Card.new(id = 42, dueAtMillis = firstReviewMillis)
val results = scheduler.replay(
    initial,
    listOf(
        ReviewEvent(
            id = firstReviewMillis,
            cardId = 42,
            rating = Rating.Good,
            reviewedAtMillis = firstReviewMillis,
        ),
    ),
)
val current = results.last().card
```

All models are immutable. Applications persist review history and derived card
state themselves; this library does not own queues, daily limits, ordering,
burying, sync, clocks, or UI.

## Verification

```bash
./gradlew jvmTest testAndroidHostTest linuxX64Test
./gradlew macosArm64Test iosSimulatorArm64Test
./tools/verify_optimizer_fixture.py
```

Regenerate the embedded common-test source after intentionally replacing the
pinned fixture:

```bash
./tools/embed_fixture.py
```

The generator refuses any fixture whose hash is not explicitly pinned.

## Local optimization

`FsrsOptimizer` formats content-free immutable reviews, checks eligibility,
initializes and trains all 21 parameters, reports progress, and returns an
unapplied candidate:

```kotlin
val result = FsrsOptimizer(
    StudyDayPolicy(timeZoneId = "America/New_York", dayStartHour = 4),
).optimize(reviews)

val candidate = (result as? OptimizationResult.CandidateReady)?.candidate
```

The default policy requires 1,000 qualifying cross-day reviews over 100 cards,
with both recalled and forgotten outcomes. Optimization is deterministic and
cancellable at defined checkpoints. It does not mutate active scheduler
settings or publish anything; applications must provide a separate reviewed
Apply action. See [OPTIMIZER_DATASET.md](OPTIMIZER_DATASET.md) and the pinned
[optimizer oracle](tools/optimizer_oracle/).

## FSRS-7

`Scheduler7(Fsrs7Config(...))` schedules with FSRS-7 (fsrs-rs v7.0.0, 34
parameters, `DefaultParameters7`) under Kelma's policy (`kelma-fsrs7-policy`
v4): memory advances with fractional elapsed days on every answer, so same-day
reviews count. New and forgotten cards go through the learning and relearning
steps exactly as under FSRS-6 (`learningStep`, shared with `Scheduler`) and
graduate to a Review at FSRS-7's interval, at least a day. Without steps,
FSRS-7 picks short delays itself: an interval that rounds to at least a day is
a Review interval; shorter ones stay Learning or Relearning, in whole minutes,
at least 60 s. With `Fsrs7Config.switchedAtMillis` (when the account switched
to FSRS-7, KelmaSync's `fsrs7_switched_at_ms`), an answer given before the
switch can't leave a card short-term: it becomes a Review due one day later
(policy v2). With `Fsrs7Config.fuzzSinceMillis` (when the account turned
"Spread out due dates" on, KelmaSync's `fuzzing_since_ms`), an answer given
since then that makes the card a Review is due after `fuzzedDays` of its whole
days: the standard FSRS ranges and a draw seeded with the card's previous
answer, so every app agrees to the day (policy v4). With
`Fsrs7Config.spacedRetriesSinceMillis` (when the account turned "Wait longer
after repeated Agains" on, KelmaSync's `spaced_retries_since_ms`), a learning
or relearning run's second Again given since then waits at least 10 minutes,
and its third and every later one at least 20 minutes; the card stays in its
run (policy v6; `Card.againsInRun` counts them; v5 ended the run at the fourth).
`Fsrs7Config.policyVersion` reproduces v1-v5.
`Card.stabilityFast` holds FSRS-7's fast memory trace. `Scheduler` and
`Scheduler7` share the `CardScheduler` interface and `replay`. Parity with
KelmaSync, the web review core, and the Anki add-on is pinned by
`testdata/fsrs-rs-7.0.0-vectors.json` (`Fsrs7ParityTest`),
`testdata/kelma-fsrs7-policy-v2-vectors.json`,
`testdata/kelma-fsrs7-policy-v3-vectors.json`,
`testdata/kelma-fsrs7-policy-v4-vectors.json`,
`testdata/kelma-fsrs7-policy-v5-vectors.json` and
`testdata/kelma-fsrs7-policy-v6-vectors.json` (`Fsrs7PolicyTest`).

## License and provenance

Kelma code is licensed under Apache License 2.0. See [LICENSE](LICENSE) and
[NOTICE](NOTICE). Permissive upstream provenance and intentional behavioral
differences are documented in [UPSTREAM.md](UPSTREAM.md) and
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). No Anki/rslib or other AGPL
implementation code is included.
