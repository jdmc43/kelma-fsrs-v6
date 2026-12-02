package tech.kelma.fsrs

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

// FSRS-7 memory model: a Double port of open-spaced-repetition/fsrs-rs v7.0.0
// `src/model_v7.rs` and the review step in `src/model.rs` (BSD-3-Clause, see
// UPSTREAM.md). Operation order follows upstream and KelmaSync's Go port
// (`internal/fsrs/fsrs7_model.go`), so all stay within the shared fixture's
// tolerance of fsrs-rs's f32 results.

private const val S_MIN = 0.0001
private const val S_MAX = 36_500.0
private const val D_MIN = 1.0
private const val D_MAX = 10.0
private const val DR_MIN = 0.0001
private const val DR_MAX = 0.9999
private const val NEWTON_STEPS = 7
private const val BISECTION_STEPS = 50
private const val MIN_T = 1.0 / 86_400.0

/** An FSRS-7 memory state: slow trace [stability], fast trace [stabilityFast], and [difficulty]. */
data class Memory7(
    val stability: Double,
    val difficulty: Double,
    val stabilityFast: Double,
)

private fun clamp(value: Double, low: Double, high: Double): Double = min(max(value, low), high)

internal class Fsrs7Model(parameters: List<Double>) {
    private val w = parameters.toDoubleArray()

    private fun initialDifficulty(rating: Int): Double = w[4] - exp(w[5] * (rating - 1).toDouble()) + 1.0

    private fun nextDifficulty(difficulty: Double, rating: Int, retention: Double): Double {
        var delta = -w[6] * (rating.toDouble() - 3.0)
        if (rating == 1) delta *= retention + 0.1
        val damped = difficulty + (10.0 - difficulty) * delta / 9.0
        return clamp(initialDifficulty(4) * 0.01 + damped * 0.99, D_MIN, D_MAX)
    }

    private fun stabilityForSet(lastS: Double, lastD: Double, r: Double, rating: Int, start: Int): Double {
        val hardPenalty = if (rating == 2) w[start + 6] else 1.0
        val easyBonus = if (rating == 4) w[start + 7] else 1.0
        val failure = w[start + 3] * ((lastS + 1.0).pow(w[start + 4]) - 1.0) * exp((1.0 - r) * w[start + 5])
        val postLapse = min(lastS, failure)
        val increase = exp(w[start] - 1.5) *
            (11.0 - lastD) *
            lastS.pow(-w[start + 1]) *
            (exp((1.0 - r) * w[start + 2]) - 1.0) *
            hardPenalty * easyBonus + 1.0
        val result = if (rating > 1) max(postLapse, lastS * increase) else postLapse
        return clamp(result, S_MIN, S_MAX)
    }

    private fun fastRecall(t: Double, stabilityFast: Double): Double {
        val elapsed = max(t, 0.0)
        val sFast = clamp(stabilityFast, S_MIN, S_MAX)
        val decay = -clamp(w[23] * sFast.pow(w[33] - 0.3), 0.01, 0.95)
        val factor = exp(min(ln(w[25]) / decay, 60.0)) - 1.0
        return (1.0 + factor * (elapsed / sFast)).pow(decay)
    }

    /** Recall probability after [t] days, and its derivative in t. */
    private fun curve(t: Double, memory: Memory7): Pair<Double, Double> {
        val elapsed = max(t, 0.0)
        val s = max(memory.stability, S_MIN)
        val sFast = max(memory.stabilityFast, S_MIN)
        val d = clamp(memory.difficulty, D_MIN, D_MAX)

        val decay1 = -clamp(w[23] * sFast.pow(w[33] - 0.3), 0.01, 0.95)
        val factor1 = exp(min(ln(w[25]) / decay1, 60.0)) - 1.0
        val base1 = 1.0 + factor1 * (elapsed / sFast)
        val r1 = base1.pow(decay1)
        val dr1 = decay1 * base1.pow(decay1 - 1.0) * factor1 / sFast

        val decay2 = -clamp(w[24], 0.01, 0.95)
        val factor2 = w[26].pow(1.0 / decay2) - 1.0
        val timescale = exp((d - 5.0) * (w[32] - 0.3))
        val base2 = 1.0 + factor2 * timescale * (elapsed / s)
        val r2 = base2.pow(decay2)
        val dr2 = decay2 * base2.pow(decay2 - 1.0) * factor2 * timescale / s

        val weight1 = w[27] * sFast.pow(-w[29])
        val weight2 = w[28] * s.pow(w[30]) * exp((d - 5.0) * (w[31] - 0.5))
        val retention = (weight1 * r1 + weight2 * r2) / (weight1 + weight2)
        val derivative = (weight1 * dr1 + weight2 * dr2) / max(weight1 + weight2, 1e-9)
        return Pair(retention * (1.0 - 2e-5) + 1e-5, derivative * (1.0 - 2e-5))
    }

    fun retrievability(t: Double, memory: Memory7): Double = curve(t, memory).first

    fun initialMemory(rating: Rating): Memory7 {
        val stability = clamp(w[rating.value - 1], S_MIN, S_MAX)
        return Memory7(
            stability = stability,
            difficulty = clamp(initialDifficulty(rating.value), D_MIN, D_MAX),
            stabilityFast = clamp(stability * 0.8, S_MIN, S_MAX),
        )
    }

    fun nextMemory(previous: Memory7, elapsedDays: Double, rating: Rating): Memory7 {
        val last = Memory7(
            stability = clamp(previous.stability, S_MIN, S_MAX),
            difficulty = clamp(previous.difficulty, D_MIN, D_MAX),
            stabilityFast = clamp(previous.stabilityFast, S_MIN, S_MAX),
        )
        val elapsed = max(elapsedDays, 0.0)
        val r = retrievability(elapsed, last)
        val slow = stabilityForSet(last.stability, last.difficulty, r, rating.value, 7)
        val rFast = fastRecall(elapsed, last.stabilityFast)
        var fast = stabilityForSet(last.stabilityFast, last.difficulty, rFast, rating.value, 15)
        if (rating == Rating.Again) fast = min(fast, slow * 0.8)
        return Memory7(
            stability = slow,
            difficulty = nextDifficulty(last.difficulty, rating.value, r),
            stabilityFast = clamp(fast, S_MIN, S_MAX),
        )
    }

    private fun bisection(memory: Memory7, desired: Double): Double {
        var low = 0.0
        var high = max(max(memory.stability, memory.stabilityFast), 1.0)
        while (retrievability(high, memory) > desired && high < S_MAX) {
            high = min(high * 2.0, S_MAX)
        }
        repeat(BISECTION_STEPS) {
            val mid = (low + high) * 0.5
            if (retrievability(mid, memory) > desired) low = mid else high = mid
        }
        return clamp((low + high) * 0.5, 0.0, S_MAX)
    }

    /** Fractional days until recall falls to [desiredRetention] (upstream's 7-step Newton solve). */
    fun interval(memory: Memory7, desiredRetention: Double): Double {
        val desired = clamp(desiredRetention, DR_MIN, DR_MAX)
        if (desired >= DR_MAX) return 0.0
        val state = Memory7(
            stability = clamp(memory.stability, S_MIN, S_MAX),
            difficulty = clamp(memory.difficulty, D_MIN, D_MAX),
            stabilityFast = clamp(memory.stabilityFast, S_MIN, S_MAX),
        )
        val minLogT = ln(MIN_T)
        val maxLogT = ln(S_MAX)
        var logT = ln(max(max(state.stability, state.stabilityFast), MIN_T))
        repeat(NEWTON_STEPS) {
            logT = clamp(logT, minLogT, maxLogT)
            val t = clamp(exp(logT), MIN_T, S_MAX)
            val (recall, derivative) = curve(t, state)
            val slope = min(derivative * t, -1e-12)
            logT -= clamp((recall - desired) / slope, -4.0, 4.0)
            if (!logT.isFinite()) return bisection(state, desired)
        }
        val interval = clamp(exp(logT), 0.0, S_MAX)
        val recall = retrievability(interval, state)
        return if (recall.isFinite() && abs(recall - desired) <= 1e-3) interval else bisection(state, desired)
    }
}
