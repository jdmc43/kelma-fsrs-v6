package tech.kelma.fsrs

import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO

enum class State {
    Learning,
    Review,
    Relearning,
}

enum class Rating(val value: Int) {
    Again(1),
    Hard(2),
    Good(3),
    Easy(4),
    ;

    companion object {
        fun fromValue(value: Int): Rating =
            entries.firstOrNull { it.value == value }
                ?: throw IllegalArgumentException("Invalid FSRS rating: $value")
    }
}

data class Card(
    val id: Long,
    val state: State,
    val step: Int?,
    val stability: Double?,
    val difficulty: Double?,
    val dueAtMillis: Long,
    val lastReviewAtMillis: Long?,
    /** FSRS-7's fast memory trace. FSRS-6 never sets it. */
    val stabilityFast: Double? = null,
    /**
     * The Agains of the card's current learning or relearning run given while spaced retries were on
     * (kelma-fsrs7-policy v5); 0 otherwise, and whenever the card is a Review.
     */
    val againsInRun: Int = 0,
) {
    companion object {
        fun new(id: Long, dueAtMillis: Long): Card = Card(
            id = id,
            state = State.Learning,
            step = 0,
            stability = null,
            difficulty = null,
            dueAtMillis = dueAtMillis,
            lastReviewAtMillis = null,
        )
    }
}

data class ReviewEvent(
    val id: Long,
    val cardId: Long,
    val rating: Rating,
    val reviewedAtMillis: Long,
    val duration: Duration = ZERO,
)

data class ReviewResult(
    val card: Card,
    val event: ReviewEvent,
)

/** A deterministic scheduler that can review and replay cards (FSRS-6 or FSRS-7). */
interface CardScheduler {
    fun review(card: Card, rating: Rating, reviewedAtMillis: Long): Card

    fun retrievability(card: Card, atMillis: Long): Double
}

class InvalidConfigurationException(message: String) : IllegalArgumentException(message)

class ReviewCollisionException(val reviewId: Long) :
    IllegalArgumentException("Conflicting immutable reviews reuse ID $reviewId")
