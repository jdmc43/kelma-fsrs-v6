package tech.kelma.fsrs

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class Fsrs7ParityTest {
    private val fixture: Fsrs7Fixture by lazy {
        Json { ignoreUnknownKeys = true }.decodeFromString(Fsrs7Fixture.serializer(), Fsrs7FixtureJson)
    }

    private val schedulers: Map<String, Scheduler7> by lazy {
        fixture.configurations.associate { input ->
            input.id to Scheduler7(
                Fsrs7Config(
                    parameters = input.parameters,
                    desiredRetention = input.desiredRetention,
                    learningSteps = input.learningStepsSeconds.map { it.seconds },
                    relearningSteps = input.relearningStepsSeconds.map { it.seconds },
                    maximumIntervalDays = input.maximumInterval,
                    // The fsrs-rs trajectories pin policy v1 (v2 without a switch time).
                    policyVersion = 1,
                ),
            )
        }
    }

    @Test
    fun fixtureIsPinned() {
        assertEquals(Fsrs7FixtureSha256, sha256Hex(Fsrs7FixtureJson))
        assertEquals(1, fixture.schemaVersion)
        assertEquals("fsrs", fixture.oracle.`package`)
        assertEquals("7.0.0", fixture.oracle.packageVersion)
        assertEquals("47b8a16fd7c670ba25c5a06dfd46609d8d212046", fixture.oracle.releaseCommit)
        assertEquals("BSD-3-Clause", fixture.oracle.license)
        assertEquals("kelma-fsrs7-policy", fixture.policy.name)
        assertEquals(1, fixture.policy.version, "v1 is v2 without a switch time")
        assertEquals(fixture.caseCount, fixture.cases.size)
        assertTrue(fixture.cases.size >= 200 && fixture.modelCases.size >= 400)
        assertEquals(DefaultParameters7, fixture.defaultParameters)
    }

    @Test
    fun modelMatchesFsrsRs() {
        val ratings = mapOf("again" to Rating.Again, "hard" to Rating.Hard, "good" to Rating.Good, "easy" to Rating.Easy)
        fixture.modelCases.forEach { testCase ->
            val scheduler = schedulers.getValue(testCase.configurationId)
            val model = Fsrs7Model(scheduler.config.parameters)
            val previous = testCase.memory?.toMemory()
            if (previous != null && testCase.retrievability != null) {
                assertClose(testCase.retrievability, model.retrievability(testCase.elapsedDays, previous), "${testCase.name} R")
            }
            testCase.next.forEach { (label, expected) ->
                val rating = ratings.getValue(label)
                val memory = previous?.let { model.nextMemory(it, testCase.elapsedDays, rating) }
                    ?: model.initialMemory(rating)
                assertMemory(expected.memory, memory, "${testCase.name}/$label")
                assertClose(expected.intervalDays, scheduler.intervalDays(memory), "${testCase.name}/$label interval")
            }
        }
    }

    @Test
    fun schedulerMatchesEveryTrajectory() {
        fixture.cases.forEach { testCase ->
            val scheduler = schedulers.getValue(testCase.configurationId)
            val events = testCase.reviews.map {
                ReviewEvent(it.reviewId, testCase.cardId, Rating.valueOf(it.rating), it.reviewedAtMillis)
            }
            val initial = Card.new(testCase.cardId, events.first().reviewedAtMillis)
            val results = scheduler.replay(initial, events)
            assertEquals(testCase.expected.size, results.size, testCase.name)
            var previous = initial
            testCase.expected.forEachIndexed { index, expected ->
                val card = results[index].card
                val name = "${testCase.name}#$index"
                assertEquals(expected.reviewId, results[index].event.id, name)
                expected.retrievabilityBefore?.let {
                    assertClose(it, scheduler.retrievability(previous, results[index].event.reviewedAtMillis), "$name R before")
                }
                val memory = Memory7(card.stability!!, card.difficulty!!, card.stabilityFast!!)
                assertMemory(expected.memory, memory, name)
                assertClose(expected.intervalDays, scheduler.intervalDays(memory), "$name interval")
                assertEquals(expected.state, card.state.name, "$name state")
                assertEquals(expected.dueAtMillis, card.dueAtMillis, "$name due")
                previous = card
            }
        }
    }

    @Test
    fun rejectsInvalidParameters() {
        assertFailsWith<InvalidConfigurationException> { validateParameters7(DefaultParameters7.take(33)) }
        assertFailsWith<InvalidConfigurationException> {
            validateParameters7(DefaultParameters7.toMutableList().also { it[1] = 0.05 })
        }
        assertFailsWith<InvalidConfigurationException> {
            Scheduler7(Fsrs7Config.default().copy(desiredRetention = 1.5))
        }
    }

    private fun assertClose(expected: Double, actual: Double, message: String) {
        val tolerance = max(fixture.tolerance.absolute, abs(expected) * fixture.tolerance.relative)
        assertTrue(actual.isFinite() && abs(actual - expected) <= tolerance, "$message: $actual vs fsrs-rs $expected")
    }

    private fun assertMemory(expected: FixtureMemory, actual: Memory7, message: String) {
        assertClose(expected.stability, actual.stability, "$message stability")
        assertClose(expected.difficulty, actual.difficulty, "$message difficulty")
        assertClose(expected.stabilityFast, actual.stabilityFast, "$message stabilityFast")
    }
}

@Serializable
private data class Fsrs7Fixture(
    val schemaVersion: Int,
    val oracle: Fsrs7Oracle,
    val policy: Fsrs7Policy,
    val tolerance: Fsrs7Tolerance,
    val defaultParameters: List<Double>,
    val configurations: List<Fsrs7FixtureConfig>,
    val modelCases: List<Fsrs7ModelCase>,
    val caseCount: Int,
    val cases: List<Fsrs7Case>,
)

@Serializable
private data class Fsrs7Oracle(val `package`: String, val packageVersion: String, val releaseCommit: String, val license: String)

@Serializable
private data class Fsrs7Policy(val name: String, val version: Int)

@Serializable
private data class Fsrs7Tolerance(val relative: Double, val absolute: Double)

@Serializable
private data class Fsrs7FixtureConfig(
    val id: String,
    val parameters: List<Double>,
    val desiredRetention: Double,
    val maximumInterval: Int,
    val learningStepsSeconds: List<Long>,
    val relearningStepsSeconds: List<Long>,
)

@Serializable
private data class FixtureMemory(val stability: Double, val difficulty: Double, val stabilityFast: Double) {
    fun toMemory() = Memory7(stability, difficulty, stabilityFast)
}

@Serializable
private data class Fsrs7Outcome(val memory: FixtureMemory, val intervalDays: Double)

@Serializable
private data class Fsrs7ModelCase(
    val name: String,
    val configurationId: String,
    val memory: FixtureMemory?,
    val elapsedDays: Double,
    val retrievability: Double?,
    val next: Map<String, Fsrs7Outcome>,
)

@Serializable
private data class Fsrs7Review(val reviewId: Long, val reviewedAtMillis: Long, val rating: String)

@Serializable
private data class Fsrs7Step(
    val reviewId: Long,
    val retrievabilityBefore: Double?,
    val memory: FixtureMemory,
    val intervalDays: Double,
    val state: String,
    val dueAtMillis: Long,
)

@Serializable
private data class Fsrs7Case(
    val name: String,
    val configurationId: String,
    val cardId: Long,
    val reviews: List<Fsrs7Review>,
    val expected: List<Fsrs7Step>,
)
