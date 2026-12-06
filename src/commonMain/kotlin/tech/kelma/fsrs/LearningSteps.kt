package tech.kelma.fsrs

import kotlin.time.Duration

/** Where [learningStep] sends a card that stays in its steps: the next [step], due after [delay]. */
internal data class LearningStep(val step: Int, val delay: Duration)

/**
 * Moves a card through Anki-style learning (or relearning) steps: from [step], the rating gives the next step and
 * its delay, or null when the card graduates. Again restarts the steps; Hard repeats the step (on the first step:
 * halfway to the second, or 1.5 times a lone step); Good moves on; Easy graduates. A step past the end of the list
 * (the steps were shortened) graduates unless the answer is Again. FSRS-6 and FSRS-7 (kelma-fsrs7-policy v3)
 * share it.
 */
internal fun learningStep(step: Int, rating: Rating, steps: List<Duration>): LearningStep? {
    if (steps.isEmpty() || (step >= steps.size && rating != Rating.Again)) return null
    return when (rating) {
        Rating.Again -> LearningStep(0, steps[0])
        Rating.Hard -> when {
            step > 0 -> LearningStep(step, steps[step])
            steps.size == 1 -> LearningStep(0, steps[0] * 3 / 2)
            else -> LearningStep(0, (steps[0] + steps[1]) / 2)
        }
        Rating.Good -> if (step + 1 >= steps.size) null else LearningStep(step + 1, steps[step + 1])
        Rating.Easy -> null
    }
}
