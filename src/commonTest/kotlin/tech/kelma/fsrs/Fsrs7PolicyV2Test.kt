package tech.kelma.fsrs

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** kelma-fsrs7-policy v2: the shared switch-rule vectors (KelmaSync tools/fsrs7_policy_vectors). */
class Fsrs7PolicyV2Test {
    private val fixture: PolicyV2Fixture by lazy {
        Json { ignoreUnknownKeys = true }.decodeFromString(PolicyV2Fixture.serializer(), Fsrs7PolicyV2FixtureJson)
    }

    @Test
    fun fixtureIsPinned() {
        assertEquals(Fsrs7PolicyV2FixtureSha256, sha256Hex(Fsrs7PolicyV2FixtureJson))
        assertEquals("kelma-fsrs7-policy", fixture.policy.name)
        assertEquals(Fsrs7PolicyVersion, fixture.policy.version)
        assertEquals(Fsrs7FixtureSha256, fixture.basedOn.sha256)
        assertEquals(fixture.caseCount, fixture.cases.size)
        assertTrue(fixture.cases.size >= 500)
    }

    @Test
    fun answersBeforeTheSwitchNeverLeaveACardShortTerm() {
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
                assertClose(expected.memory.stability, card.stability!!, "$name stability")
                assertClose(expected.memory.difficulty, card.difficulty!!, "$name difficulty")
                assertClose(expected.memory.stabilityFast, card.stabilityFast!!, "$name stabilityFast")
                assertEquals(expected.state, card.state.name, "$name state")
                assertEquals(expected.dueAtMillis, card.dueAtMillis, "$name due")
                if (expected.beforeSwitch) {
                    assertEquals(State.Review, card.state, "$name before the switch")
                    if (card.dueAtMillis - results[index].event.reviewedAtMillis == Scheduler7.MillisPerDay) converted++
                }
            }
        }
        assertTrue(converted > 0, "the vectors exercise the switch rule")
    }

    private fun assertClose(expected: Double, actual: Double, message: String) {
        val tolerance = max(fixture.tolerance.absolute, abs(expected) * fixture.tolerance.relative)
        assertTrue(actual.isFinite() && abs(actual - expected) <= tolerance, "$message: $actual vs fsrs-rs $expected")
    }
}

@Serializable
private data class PolicyV2Fixture(
    val policy: PolicyV2Name,
    val basedOn: PolicyV2Source,
    val tolerance: PolicyV2Tolerance,
    val configurations: List<PolicyV2Config>,
    val caseCount: Int,
    val cases: List<PolicyV2Case>,
)

@Serializable
private data class PolicyV2Name(val name: String, val version: Int)

@Serializable
private data class PolicyV2Source(val file: String, val sha256: String)

@Serializable
private data class PolicyV2Tolerance(val relative: Double, val absolute: Double)

@Serializable
private data class PolicyV2Config(
    val id: String,
    val parameters: List<Double>,
    val desiredRetention: Double,
    val maximumInterval: Int,
    val learningStepsSeconds: List<Long>,
    val relearningStepsSeconds: List<Long>,
)

@Serializable
private data class PolicyV2Memory(val stability: Double, val difficulty: Double, val stabilityFast: Double)

@Serializable
private data class PolicyV2Review(val reviewId: Long, val reviewedAtMillis: Long, val rating: String)

@Serializable
private data class PolicyV2Step(
    val reviewId: Long,
    val beforeSwitch: Boolean,
    val memory: PolicyV2Memory,
    val state: String,
    val dueAtMillis: Long,
)

@Serializable
private data class PolicyV2Case(
    val name: String,
    val configurationId: String,
    val cardId: Long,
    val switchedAtMillis: Long,
    val reviews: List<PolicyV2Review>,
    val expected: List<PolicyV2Step>,
)
