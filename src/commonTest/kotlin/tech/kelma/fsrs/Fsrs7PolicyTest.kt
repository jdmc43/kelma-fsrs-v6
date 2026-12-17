package tech.kelma.fsrs

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * kelma-fsrs7-policy v2 (the switch rule), v3 (the learning steps), v4 (spreading due dates) and v5 (spaced
 * retries): the shared vectors from KelmaSync tools/fsrs7_policy_vectors.
 */
class Fsrs7PolicyTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val v2: PolicyFixture by lazy { decode(Fsrs7PolicyV2FixtureJson) }
    private val v3: PolicyFixture by lazy { decode(Fsrs7PolicyV3FixtureJson) }
    private val v4: PolicyFixture by lazy { decode(Fsrs7PolicyV4FixtureJson) }
    private val v5: PolicyFixture by lazy { decode(Fsrs7PolicyV5FixtureJson) }
    private val v6: PolicyFixture by lazy { decode(Fsrs7PolicyV6FixtureJson) }

    private fun decode(text: String): PolicyFixture = json.decodeFromString(PolicyFixture.serializer(), text)

    @Test
    fun fixturesArePinned() {
        assertEquals(Fsrs7PolicyV2FixtureSha256, sha256Hex(Fsrs7PolicyV2FixtureJson))
        assertEquals(Fsrs7PolicyV3FixtureSha256, sha256Hex(Fsrs7PolicyV3FixtureJson))
        assertEquals(Fsrs7PolicyV4FixtureSha256, sha256Hex(Fsrs7PolicyV4FixtureJson))
        assertEquals(Fsrs7PolicyV5FixtureSha256, sha256Hex(Fsrs7PolicyV5FixtureJson))
        assertEquals(Fsrs7PolicyV6FixtureSha256, sha256Hex(Fsrs7PolicyV6FixtureJson))
        listOf(v2 to 2, v3 to 3, v4 to 4, v5 to 5, v6 to Fsrs7PolicyVersion).forEach { (fixture, version) ->
            assertEquals("kelma-fsrs7-policy", fixture.policy.name)
            assertEquals(version, fixture.policy.version)
            assertEquals(Fsrs7FixtureSha256, fixture.basedOn.sha256)
            assertEquals(fixture.caseCount, fixture.cases.size)
            assertTrue(fixture.cases.size >= 500)
        }
    }

    @Test
    fun answersBeforeTheSwitchNeverLeaveACardShortTerm() {
        assertTrue(replay(v2) { _, _ -> } > 0, "the vectors exercise the switch rule")
    }

    @Test
    fun newAndForgottenCardsGoThroughTheSteps() {
        var stepped = 0
        replay(v3) { card, _ ->
            if (card.step != null) stepped++
        }
        assertTrue(stepped > 0, "the vectors exercise the learning steps")
    }

    @Test
    fun spreadingDueDatesSpreadsTheAnswersGivenSinceItWasTurnedOn() {
        var stepped = 0
        replay(v4) { card, _ -> if (card.step != null) stepped++ }
        assertTrue(stepped > 0)
    }

    @Test
    fun spacedRetriesFollowTheSharedVectors() {
        listOf(v5, v6).forEach { fixture ->
            var counted = 0
            replay(fixture) { card, _ -> if (card.againsInRun > 0) counted++ }
            assertTrue(counted > 0, "the vectors exercise the spaced retries")
        }
    }

    /**
     * A new card answered Again six times, each time when it is due. Policy v6: it comes back after 1 minute, 10
     * minutes, then every 20 minutes, and stays in learning. Policy v5 waited an hour after the third Again and ended
     * the run at the fourth. Before the setting, or under policy v4, nothing changes.
     */
    @Test
    fun repeatedAgainsWaitLongerAndTheCardStaysInItsRun() {
        val start = 1_796_000_000_000L
        val config = Fsrs7Config.default().copy(spacedRetriesSinceMillis = start)
        var card = Card.new(1, start)
        var at = start
        listOf(1.minutes, 10.minutes, 20.minutes, 20.minutes, 20.minutes).forEachIndexed { index, wait ->
            card = Scheduler7(config).review(card, Rating.Again, at)
            assertEquals(wait.inWholeMilliseconds, card.dueAtMillis - at, "Again ${index + 1}")
            assertEquals(State.Learning, card.state)
            assertEquals(index + 1, card.againsInRun)
            at = card.dueAtMillis
        }
        var old = Card.new(1, start)
        at = start
        listOf(1.minutes, 10.minutes, 60.minutes, (24 * 60).minutes).forEach { wait ->
            old = Scheduler7(config.copy(policyVersion = 5)).review(old, Rating.Again, at)
            assertEquals(wait.inWholeMilliseconds, old.dueAtMillis - at)
            at = old.dueAtMillis
        }
        assertEquals(State.Review, old.state)
        listOf(
            Fsrs7Config.default().copy(spacedRetriesSinceMillis = start + 3_600_000L),
            Fsrs7Config.default().copy(spacedRetriesSinceMillis = start, policyVersion = 4),
        ).forEach { unchangedConfig ->
            val unchanged = Scheduler7(unchangedConfig)
            var again = Card.new(1, start)
            repeat(3) { again = unchanged.review(again, Rating.Again, start) }
            assertEquals(60_000L, again.dueAtMillis - start)
            assertEquals(0, again.againsInRun)
        }
    }

    @Test
    fun theSpreadStaysInRangeLeavesShortIntervalsAloneAndDependsOnlyOnThePreviousAnswer() {
        assertEquals(2, fuzzedDays(2, 36_500, 123L))
        val seen = mutableSetOf<Int>()
        for (previous in 1_735_689_600_000L until 1_735_689_600_200L) {
            val days = fuzzedDays(30, 36_500, previous)
            assertTrue(days in 27..33, "30 days spread to $days")
            assertEquals(days, fuzzedDays(30, 36_500, previous))
            seen += days
        }
        assertTrue(seen.size >= 5)
        assertTrue(fuzzedDays(400, 365, 7L) <= 365)
    }

    @Test
    fun aCardWithoutAStepStartsTheStepsAndShortenedStepsGraduate() {
        val scheduler = Scheduler7(Fsrs7Config.default())
        val start = 1_796_000_000_000L
        val learning = scheduler.review(Card.new(1, start), Rating.Again, start).copy(step = null)
        val later = start + 60_000L
        val next = scheduler.review(learning, Rating.Good, later)
        assertEquals(State.Learning, next.state)
        assertEquals(1, next.step)
        assertEquals(later + 10.minutes.inWholeMilliseconds, next.dueAtMillis)
        assertEquals(State.Review, scheduler.review(learning.copy(step = 5), Rating.Hard, later).state)
        val again = scheduler.review(learning.copy(step = 5), Rating.Again, later)
        assertEquals(0, again.step)
        assertEquals(later + 60_000L, again.dueAtMillis)
        listOf(0, Fsrs7PolicyVersion + 1).forEach { version ->
            assertFailsWith<InvalidConfigurationException> {
                Scheduler7(Fsrs7Config.default().copy(policyVersion = version))
            }
        }
    }

    /** Replays every case under the file's policy; returns the pre-switch answers that became one-day reviews. */
    private fun replay(fixture: PolicyFixture, check: (Card, PolicyStep) -> Unit): Int {
        val configurations = fixture.configurations.associateBy { it.id }
        var converted = 0
        fixture.cases.forEach { testCase ->
            val input = configurations.getValue(testCase.configurationId)
            val scheduler = Scheduler7(
                Fsrs7Config(
                    parameters = input.parameters,
                    desiredRetention = input.desiredRetention,
                    learningSteps = input.learningStepsSeconds.map { it.seconds },
                    relearningSteps = input.relearningStepsSeconds.map { it.seconds },
                    maximumIntervalDays = input.maximumInterval,
                    switchedAtMillis = testCase.switchedAtMillis,
                    policyVersion = fixture.policy.version,
                    fuzzSinceMillis = testCase.fuzzSinceMillis,
                    spacedRetriesSinceMillis = testCase.spacedRetriesSinceMillis,
                ),
            )
            val events = testCase.reviews.map {
                ReviewEvent(it.reviewId, testCase.cardId, Rating.valueOf(it.rating), it.reviewedAtMillis)
            }
            val results = scheduler.replay(Card.new(testCase.cardId, events.first().reviewedAtMillis), events)
            assertEquals(testCase.expected.size, results.size, testCase.name)
            testCase.expected.forEachIndexed { index, expected ->
                val card = results[index].card
                val name = "${testCase.name}#$index"
                assertClose(fixture, expected.memory.stability, card.stability, "$name stability")
                assertClose(fixture, expected.memory.difficulty, card.difficulty, "$name difficulty")
                assertClose(fixture, expected.memory.stabilityFast, card.stabilityFast, "$name stabilityFast")
                assertEquals(expected.state, card.state.name, "$name state")
                assertEquals(expected.dueAtMillis, card.dueAtMillis, "$name due")
                if (fixture.policy.version >= 3) assertEquals(expected.step, card.step, "$name step")
                assertEquals(expected.againsInRun, card.againsInRun, "$name againsInRun")
                if (expected.beforeSwitch) {
                    assertEquals(State.Review, card.state, "$name before the switch")
                    if (card.dueAtMillis - results[index].event.reviewedAtMillis == Scheduler7.MillisPerDay) converted++
                }
                check(card, expected)
            }
        }
        return converted
    }

    private fun assertClose(fixture: PolicyFixture, expected: Double, actual: Double?, message: String) {
        val tolerance = max(fixture.tolerance.absolute, abs(expected) * fixture.tolerance.relative)
        val close = actual != null && actual.isFinite() && abs(actual - expected) <= tolerance
        assertTrue(close, "$message: $actual vs fsrs-rs $expected")
    }
}

@Serializable
private data class PolicyFixture(
    val policy: PolicyName,
    val basedOn: PolicySource,
    val tolerance: PolicyTolerance,
    val configurations: List<PolicyConfig>,
    val caseCount: Int,
    val cases: List<PolicyCase>,
)

@Serializable
private data class PolicyName(val name: String, val version: Int)

@Serializable
private data class PolicySource(val file: String, val sha256: String)

@Serializable
private data class PolicyTolerance(val relative: Double, val absolute: Double)

@Serializable
private data class PolicyConfig(
    val id: String,
    val parameters: List<Double>,
    val desiredRetention: Double,
    val maximumInterval: Int,
    val learningStepsSeconds: List<Long>,
    val relearningStepsSeconds: List<Long>,
)

@Serializable
private data class PolicyMemory(val stability: Double, val difficulty: Double, val stabilityFast: Double)

@Serializable
private data class PolicyReview(val reviewId: Long, val reviewedAtMillis: Long, val rating: String)

@Serializable
private data class PolicyStep(
    val reviewId: Long,
    val beforeSwitch: Boolean = false,
    val memory: PolicyMemory,
    val state: String,
    val step: Int? = null,
    val dueAtMillis: Long,
    val againsInRun: Int = 0,
)

@Serializable
private data class PolicyCase(
    val name: String,
    val configurationId: String,
    val cardId: Long,
    val switchedAtMillis: Long? = null,
    val fuzzSinceMillis: Long? = null,
    val spacedRetriesSinceMillis: Long? = null,
    val reviews: List<PolicyReview>,
    val expected: List<PolicyStep>,
)
