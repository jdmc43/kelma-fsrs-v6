package tech.kelma.fsrs

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Kelma's FSRS-7 scheduling policy version (`kelma-fsrs7-policy`). v2 adds the switch rule
 * ([Fsrs7Config.switchedAtMillis]; without a switch time it is v1), v3 the learning steps, v4 spreading due
 * dates ([Fsrs7Config.fuzzSinceMillis]), v5 spaced retries ([Fsrs7Config.spacedRetriesSinceMillis]), v6 spaced
 * retries that keep the card in its run.
 * [Fsrs7Config.policyVersion] reproduces the older ones.
 */
const val Fsrs7PolicyVersion: Int = 6

/** fsrs-rs v7.0.0 FSRS-7 default parameters. */
val DefaultParameters7: List<Double> = listOf(
    0.1104, 2.2395, 3.9221, 11.7841, 6.1686, 0.6457, 3.6807, 1.9795, 0.0, 1.3826, 0.7024, 0.5999,
    0.8146, 0.6398, 1.0, 1.3207, 0.6707, 3.8668, 0.4416, 0.0934, 1.8631, 0.6162, 1.0869, 0.1567,
    0.0801, 0.2421, 0.9464, 0.1433, 0.7145, 0.0, 0.5667, 0.3734, 0.5333, 0.3048,
)

/**
 * fsrs-rs `parameter_clipper_v7.rs` bounds. Parameters 1-3 must also be
 * non-decreasing, and parameter 26 at least max(parameter 25, 0.5).
 */
private val Parameter7Bounds: List<Pair<Double, Double>> = listOf(
    0.0001 to 50.0, 0.0001 to 100.0, 0.0001 to 100.0, 0.0001 to 100.0,
    1.0 to 10.0, 0.001 to 4.0, 0.1 to 4.0,
    0.0 to 4.0, 0.0 to 1.2, 0.3 to 3.0, 0.01 to 1.5, 0.1 to 1.0, 0.0 to 3.5, 0.0 to 1.0, 1.0 to 7.0,
    0.0 to 4.0, 0.0 to 2.0, 0.5 to 6.0, 0.001 to 1.5, 0.001 to 1.0, 0.0 to 5.0, 0.0 to 1.0, 1.0 to 7.0,
    0.01 to 0.25, 0.01 to 0.95, 0.2 to 0.85, 0.5 to 0.99, 0.01 to 1.0, 0.1 to 1.0,
    0.0 to 0.9, 0.1 to 1.1, 0.0 to 1.0, 0.0 to 0.6, 0.0 to 0.6,
)

/** Throws [InvalidConfigurationException] unless [parameters] are a valid FSRS-7 set. */
fun validateParameters7(parameters: List<Double>) {
    if (parameters.size != 34) {
        throw InvalidConfigurationException("FSRS-7 needs 34 parameters, got ${parameters.size}")
    }
    parameters.forEachIndexed { index, value ->
        var (low, high) = Parameter7Bounds[index]
        if (index in 1..3) low = max(low, parameters[index - 1])
        if (index == 26) low = max(low, parameters[25])
        if (!value.isFinite() || value < low || value > high) {
            throw InvalidConfigurationException("FSRS-7 parameter[$index]=$value outside [$low,$high]")
        }
    }
}

/**
 * Every input capable of changing an FSRS-7 schedule. [switchedAtMillis] is
 * when the account switched to FSRS-7 (KelmaSync's `fsrs7_switched_at_ms`;
 * null when unknown): answers given before it can't leave a card short-term.
 * [fuzzSinceMillis] is when the account turned "Spread out due dates" on
 * (KelmaSync's `fuzzing_since_ms`; null when off): policy v4 spreads the
 * Review intervals of answers given since then ([fuzzedDays]).
 * [spacedRetriesSinceMillis] is when the account turned "Wait longer after
 * repeated Agains" on (KelmaSync's `spaced_retries_since_ms`; null when off):
 * policy v5 spaces the retries of a run's later Agains given since then
 * ([spacedRetry]).
 * [policyVersion] reproduces an older `kelma-fsrs7-policy`: 1 and 2 use the
 * first learning and relearning steps only as minimum short-term delays; 3 has
 * no fuzz; 4 no spaced retries.
 */
data class Fsrs7Config(
    val parameters: List<Double>,
    val desiredRetention: Double,
    val learningSteps: List<Duration>,
    val relearningSteps: List<Duration>,
    val maximumIntervalDays: Int,
    val switchedAtMillis: Long? = null,
    val policyVersion: Int = Fsrs7PolicyVersion,
    val fuzzSinceMillis: Long? = null,
    val spacedRetriesSinceMillis: Long? = null,
) {
    companion object {
        fun default(): Fsrs7Config = Fsrs7Config(
            parameters = DefaultParameters7,
            desiredRetention = 0.90,
            learningSteps = listOf(1.minutes, 10.minutes),
            relearningSteps = listOf(10.minutes),
            maximumIntervalDays = 36_500,
        )
    }

    internal fun validatedCopy(): Fsrs7Config {
        validateParameters7(parameters)
        if (policyVersion !in 1..Fsrs7PolicyVersion) {
            throw InvalidConfigurationException("Unknown FSRS-7 policy v$policyVersion")
        }
        // Retention, steps, and maximum interval follow the FSRS-6 rules.
        SchedulerConfig(
            parameters = DefaultParameters,
            desiredRetention = desiredRetention,
            learningSteps = learningSteps,
            relearningSteps = relearningSteps,
            maximumIntervalDays = maximumIntervalDays,
        ).validatedCopy()
        return copy(
            parameters = parameters.toList(),
            learningSteps = learningSteps.toList(),
            relearningSteps = relearningSteps.toList(),
        )
    }
}

/**
 * FSRS-7 with Kelma's policy (`kelma-fsrs7-policy` v3), identical to
 * KelmaSync's `Scheduler7`:
 *
 * - memory advances with the elapsed time in fractional days on every answer,
 *   so same-day reviews update memory like long-term ones;
 * - new and forgotten cards go through the learning and relearning steps,
 *   exactly as under FSRS-6 ([learningStep]); a card that leaves its steps,
 *   and a review answered Hard, Good or Easy, is a Review due after the model
 *   interval rounded (half to even) to whole days, at least one;
 * - with no steps for its phase, FSRS-7 picks short delays itself: an interval
 *   that rounds to at least a day is a Review interval, a shorter one keeps
 *   the card short-term (Learning, or Relearning after Review), due after the
 *   model interval in whole minutes, at least 60 s;
 * - an answer given before the account switched to FSRS-7 (v2) can't leave the
 *   card short-term: it is a Review, due one day later at least. Like
 *   rescheduling on an algorithm change, replaying old answers never puts
 *   cards into learning;
 * - with "Spread out due dates" on (v4, [Fsrs7Config.fuzzSinceMillis]), an
 *   answer given since then that makes the card a Review is due after
 *   [fuzzedDays] of its whole days, so cards learned together stop coming back
 *   together;
 * - with "Wait longer after repeated Agains" on ([Fsrs7Config.spacedRetriesSinceMillis]), a learning or
 *   relearning run's second Again given since then waits at least 10 minutes, its third and every later one at
 *   least 30 minutes; the card stays in its run, so it comes back the same day (v6). v5 waited an hour after the
 *   third and ended the run at the fourth (a Review due a day later). Memory is unchanged.
 */
class Scheduler7(configuration: Fsrs7Config) : CardScheduler {
    val config: Fsrs7Config = configuration.validatedCopy()
    private val model = Fsrs7Model(config.parameters)

    override fun retrievability(card: Card, atMillis: Long): Double {
        val lastReview = card.lastReviewAtMillis ?: return 0.0
        val memory = card.memory7() ?: return 0.0
        return model.retrievability(fractionalDays(lastReview, atMillis), memory)
    }

    /** Unrounded model interval in days for a memory state. */
    fun intervalDays(memory: Memory7): Double = model.interval(memory, config.desiredRetention)

    override fun review(card: Card, rating: Rating, reviewedAtMillis: Long): Card {
        val previous = card.memory7()
        val memory = when {
            previous == null && card.stability == null && card.difficulty == null && card.stabilityFast == null ->
                model.initialMemory(rating)
            previous != null && card.lastReviewAtMillis != null ->
                model.nextMemory(previous, fractionalDays(card.lastReviewAtMillis, reviewedAtMillis), rating)
            else -> throw IllegalArgumentException("Card ${card.id} has an incomplete FSRS-7 memory state")
        }
        val interval = min(model.interval(memory, config.desiredRetention), config.maximumIntervalDays.toDouble())
        val days = roundHalfEven(interval)
        val relearning = card.state == State.Review || card.state == State.Relearning
        val steps = if (relearning) config.relearningSteps else config.learningSteps
        val graduated = Placement(State.Review, null, max(days.toLong(), 1L) * MillisPerDay)
        val placement = when {
            config.switchedAtMillis?.let { reviewedAtMillis < it } == true -> graduated
            steps.isNotEmpty() && config.policyVersion >= 3 ->
                stepThrough(card, rating, steps, graduated, spacesRetries(reviewedAtMillis))
            days >= 1.0 -> graduated
            else -> {
                // Policy v1 and v2 use the first step as the floor; v3 gets here only without steps.
                val floor = steps.firstOrNull()?.inWholeMilliseconds ?: 60_000L
                val delay = roundHalfEven(interval * 1440.0).toLong() * 60_000L
                Placement(if (relearning) State.Relearning else State.Learning, null, max(delay, floor))
            }
        }
        val delayMillis = if (placement.state == State.Review && fuzzes(reviewedAtMillis)) {
            val wholeDays = (placement.delayMillis / MillisPerDay).toInt()
            fuzzedDays(wholeDays, config.maximumIntervalDays, card.lastReviewAtMillis ?: 0L).toLong() * MillisPerDay
        } else {
            placement.delayMillis
        }
        return card.copy(
            state = placement.state,
            step = placement.step,
            againsInRun = if (placement.state == State.Review) 0 else placement.againsInRun ?: card.againsInRun,
            stability = memory.stability,
            difficulty = memory.difficulty,
            stabilityFast = memory.stabilityFast,
            dueAtMillis = reviewedAtMillis + delayMillis,
            lastReviewAtMillis = reviewedAtMillis,
        )
    }

    /** Whether policy v4 spreads an answer given at [reviewedAtMillis]. */
    private fun fuzzes(reviewedAtMillis: Long): Boolean =
        config.policyVersion >= 4 && config.fuzzSinceMillis?.let { reviewedAtMillis >= it } == true

    /** Whether policy v5 spaces the retries of an answer given at [reviewedAtMillis]. */
    private fun spacesRetries(reviewedAtMillis: Long): Boolean =
        config.policyVersion >= 5 && config.spacedRetriesSinceMillis?.let { reviewedAtMillis >= it } == true

    /**
     * Policy v3's steps for the answered [card], with v5's spaced retries when [spaced]; a card without a step
     * starts them.
     */
    private fun stepThrough(
        card: Card,
        rating: Rating,
        steps: List<Duration>,
        graduated: Placement,
        spaced: Boolean,
    ): Placement {
        if (card.state == State.Review) {
            if (rating != Rating.Again) return graduated
            // This Again starts the relearning run.
            return Placement(State.Relearning, 0, steps[0].inWholeMilliseconds, againsInRun = if (spaced) 1 else 0)
        }
        val next = learningStep(card.step ?: 0, rating, steps) ?: return graduated
        if (rating == Rating.Again && spaced) {
            val agains = card.againsInRun + 1
            val retry = spacedRetry(agains, config.policyVersion) ?: return Placement(State.Review, null, MillisPerDay)
            return Placement(card.state, next.step, maxOf(next.delay, retry).inWholeMilliseconds, againsInRun = agains)
        }
        return Placement(card.state, next.step, next.delay.inWholeMilliseconds)
    }

    /** [againsInRun] is null when the answer leaves the count as it was. */
    private data class Placement(val state: State, val step: Int?, val delayMillis: Long, val againsInRun: Int? = null)

    companion object {
        const val MillisPerDay: Long = 86_400_000L

        fun fractionalDays(fromMillis: Long, toMillis: Long): Double =
            max((toMillis - fromMillis).toDouble() / MillisPerDay.toDouble(), 0.0)

        /** Round half to even, like Go's math.RoundToEven and Python's round. */
        fun roundHalfEven(value: Double): Double {
            val lower = floor(value)
            val difference = value - lower
            return when {
                difference > 0.5 -> lower + 1.0
                difference < 0.5 -> lower
                lower % 2.0 == 0.0 -> lower
                else -> lower + 1.0
            }
        }
    }
}

private fun Card.memory7(): Memory7? {
    val s = stability ?: return null
    val d = difficulty ?: return null
    val sf = stabilityFast ?: return null
    return Memory7(stability = s, difficulty = d, stabilityFast = sf)
}

/**
 * The shortest wait after a run's [againsInRun]-th Again (counting only those given while spaced retries were on), or
 * null when that Again ends the run. Policy v6: the first keeps the first step, the second waits at least 10 minutes,
 * the third and every later one at least 30 minutes; the run never ends. Policy v5 ([policyVersion] 5): an hour
 * after the third, and the fourth ended the run.
 */
internal fun spacedRetry(againsInRun: Int, policyVersion: Int = Fsrs7PolicyVersion): Duration? = when {
    againsInRun <= 1 -> Duration.ZERO
    againsInRun == 2 -> 10.minutes
    policyVersion == 5 && againsInRun == 3 -> 1.hours
    policyVersion == 5 -> null
    else -> 30.minutes
}

/**
 * Policy v4's spread of a Review interval of [days] whole days, as every port computes it (the apps agree to the
 * day): the standard FSRS ranges (±15% up to a week, ±10% to 20 days, ±5% beyond, plus a day) and a draw seeded with
 * the card's previous answer (epoch ms; 0 for its first), known before the answer, so the answer buttons show the
 * exact interval.
 */
fun fuzzedDays(days: Int, maximumIntervalDays: Int, previousAnswerMillis: Long): Int {
    if (days < 3) return days
    val d = days.toDouble()
    val delta = 1.0 + 0.15 * max(min(d, 7.0) - 2.5, 0.0) + 0.10 * max(min(d, 20.0) - 7.0, 0.0) +
        0.05 * max(d - 20.0, 0.0)
    var low = max(2, floor(d - delta + 0.5).toInt())
    val high = min(floor(d + delta + 0.5).toInt(), maximumIntervalDays)
    low = min(low, high)
    val unit = (splitmix64(previousAnswerMillis.toULong()) shr 11).toLong().toDouble() / (1L shl 53).toDouble()
    return low + floor(unit * (high - low + 1)).toInt()
}

/** SplitMix64 (one step), modulo 2^64. */
private fun splitmix64(value: ULong): ULong {
    var z = value + 0x9E3779B97F4A7C15uL
    z = (z xor (z shr 30)) * 0xBF58476D1CE4E5B9uL
    z = (z xor (z shr 27)) * 0x94D049BB133111EBuL
    return z xor (z shr 31)
}
