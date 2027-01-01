/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.timer.TestClock
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.EnumMap
import java.util.EnumSet
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The retries of one parked aggregate of the context's log, over random histories of it: versions committed, lost by the
 * log and given back, a handler and what comes after a retry that fail and are mended, late rejections, skips and
 * retries, one after another. [ParkedRetryModel] keeps what is still owed and what was skipped, and holds the runtime to
 * it after every step:
 *
 * - a retry ends the parking only once every version owed was handled, and the subscription did what comes after a retry
 *   after the last of them. One that stops where the log lost a version did that too, or is parked at the last version
 *   it handled, for the next one to do it;
 * - what an operator skipped is not handled again, and no rejection of it is accepted;
 * - a parking never says of a version still owed that an operator skipped it;
 * - on a log that is whole, with nothing failing, a retry ends the parking.
 *
 * The seeds are fixed, and a step waits for the last to be settled, so a failure comes again with its seed; it names
 * the seed and each step. A situation the seeds never bring about would be held to nothing: [Met] counts them.
 */
class ParkedRetryModelTest {
    @Test
    fun `no history of a parked aggregate loses a version, handles a skipped one, or leaves a retry unfinished`(): Unit =
        runBlocking {
            val met = EnumMap<Met, Int>(Met::class.java)
            for (seed in (1..SEEDS) + EXTRA_SEEDS) {
                ParkedRetryModel(seed).run().forEach { met.merge(it, 1, Int::plus) }
            }

            Met.entries.forEach {
                (met[it] ?: 0).assert().describedAs("seeds that met $it, of $met").isGreaterThanOrEqualTo(FLOOR)
            }
        }

    private companion object {
        const val SEEDS = 200

        /** Fixed regression seeds beyond [SEEDS] covering displaced gap parkings (both taken and passed-over). */
        val EXTRA_SEEDS = listOf(516, 8549)

        /** How many seeds at least meet each of [Met]. */
        const val FLOOR = 5
    }
}

/** What the seeds have to bring about for what is asserted of it to say something. */
private enum class Met {
    /** A retry handled versions, then stopped where the log lost one, what comes after a retry done. */
    WORK_DONE_AT_GAP,

    /** The same, but what comes after a retry failed. */
    WORK_FAILED_AT_GAP,

    /** The log ended before a version held back behind the parking. */
    HELD_LOST_AT_TAIL,

    /** The log ended before a rejected version the parking covers, and none was held back past it. */
    COVERED_LOST_AT_TAIL,

    /** A retry read a version that was skipped while the log had lost it, so that no range of sequences names it. */
    SKIPPED_ONCE_LOST,

    /** A retry stopped at a skipped version the log lost, and the next one read it again. */
    SKIPPED_RESTORED,

    /** An earlier version was rejected while a skipped one, lost by the log, parked the aggregate. */
    SKIPPED_DISPLACED,

    /** A retry read a rejected version again that the log had lost, in the range of what was skipped around it. */
    REJECTED_RESTORED,

    /** A rejection of a skipped version was refused. */
    REJECTION_REFUSED,

    /** A retry ended the parking of a saga's aggregate, the log whole and nothing failing, before the last steps. */
    SAGA_RESOLVED,

    /** The same of a subscription no receipt parks. */
    PROJECTION_RESOLVED,
}

/**
 * What a seed heads for: two steps in three go on towards it as things stand, the others are random, since random steps
 * alone seldom come to it.
 */
private enum class Aim {
    NONE,

    /** The log loses the last version held back behind a parking. */
    LOSE_HELD,

    /** The log loses the last rejected version a parking covers. */
    LOSE_COVERED,

    /** An operator skips a version while the log has lost it, and one before it is rejected once it is back. */
    SKIP_LOST,

    /** The log loses a skipped version, which the retry of one before it meets. */
    LOSE_SKIPPED,

    /** The log loses a rejected version that lies between two skipped ones. */
    LOSE_REJECTED,
}

/** [inner], whose reads of an aggregate's history leave out the versions [lost]; its tail gives them all. */
private class HistoryLosingLog(private val inner: EventLog) : EventLog by inner {
    val lost: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    override fun readEntries(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<LogEntry> =
        inner.readEntries(ref, fromVersion, toVersion).filter { it.stream.version !in lost }

    override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? =
        if (version in lost) null else inner.positionOf(ref, version)
}

/** One random history of an aggregate, the runtime that reads it, and what each of its versions is owed. */
private class ParkedRetryModel(private val seed: Int) {
    private val random = Random(seed)

    /** Whether receipts park the aggregate, as a saga's: else nothing is rejected late, and no skipped version kept. */
    private val saga = seed % PROJECTION_EVERY != 0

    /** What the seed heads for: of a projection, only what is held back can be lost. */
    private val aim = when {
        saga -> Aim.entries[seed % Aim.entries.size]
        random.nextInt(4) > 0 -> Aim.LOSE_HELD
        else -> Aim.NONE
    }

    private val base = InMemoryEventLog(partitions = 1)
    private val log = HistoryLosingLog(base)
    private val appender = Appender(base)
    private val ledger = InMemoryFailureLedger()
    private val clock = TestClock()

    /** The versions the handler fails at. */
    private val failing: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    /** Whether what comes after a retry fails. */
    @Volatile
    private var workFails = false

    /** What ran in the step at hand, in order. */
    private val ran = CopyOnWriteArrayList<Ran>()

    /** The last version committed. All lie in one partition, alone, so a version is its sequence too. */
    private var head = 0

    /** The versions to be handled still: committed, failed or rejected since they were handled last, and not skipped. */
    private val owed = TreeSet<Int>()

    /** The versions an operator skipped: none is owed or handled again. */
    private val skipped = TreeSet<Int>()

    /** The versions handled at least once: what they sent may be rejected. */
    private val handled = TreeSet<Int>()

    private val met = EnumSet.noneOf(Met::class.java)
    private val steps = ArrayList<String>()

    private val runtime = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(
            Subscription.builtIn(
                NAME,
                SubscriptionFilter("shop", events = setOf(TAKEN)),
                if (saga) FunctionKind.SAGA else FunctionKind.PROJECT,
                { entry -> runs(entry.version, fails = entry.version in failing) },
                afterRetry = { runs(version = null, fails = workFails) },
            ),
        ),
        // No scan runs meanwhile: what retries is a step.
        testOptions(maxAttempts = 1).copyWith(parked = ParkedRetryOptions(scanInterval = 1.hours)),
        clock,
    )

    /** The handler ran for [version], or, for null, what comes after a retry did. */
    private data class Ran(val version: Int?, val succeeded: Boolean) {
        override fun toString(): String = "${version ?: "after"}${if (succeeded) "" else "!"}"
    }

    private class Broken(what: String) : IllegalStateException("$what is broken") {
        /** Thousands are logged. */
        override fun fillInStackTrace(): Throwable = this
    }

    private class Step(val name: String, val run: suspend () -> Unit)

    private fun runs(version: Int?, fails: Boolean) {
        ran += Ran(version, succeeded = !fails)
        if (fails) throw Broken(version?.let { "version $it" } ?: "what comes after a retry")
    }

    private suspend fun parked(): ParkedAggregate? = ledger.parked(ID, REF)

    /** The versions the ledger names as skipped, whose rejection parks nothing. */
    private suspend fun keptAsSkipped(): Set<Int> = ledger.row(ID, REF)?.awaited?.skippedVersions.orEmpty()

    /** Takes the steps of the seed, then the last ones ([mended]). Returns what they met. */
    suspend fun run(): Set<Met> = try {
        runtime.start(setOf(0))
        // A projection's versions are parked only as they come: it keeps more of them for later.
        repeat(if (saga) random.nextInt(2, 5) else 1) { take(committing(TAKEN)) }
        repeat(random.nextInt(MIN_STEPS, MAX_STEPS + 1)) {
            val parking = parked()
            val ahead = if (random.nextInt(3) > 0) towards(parking) else null
            take(ahead ?: drawn(possible(parking)))
        }
        mended()
        met
    } catch (failure: Throwable) {
        val kind = if (saga) "saga" else "projection"
        throw AssertionError("Seed $seed, a $kind:\n  ${steps.joinToString("\n  ")}\n${failure.message}", failure)
    } finally {
        runtime.stop()
    }

    /**
     * Everything is mended and the log whole: a retry ends the parking there is. Then the first version whose rejection
     * parks the aggregate is rejected, so that one more retry reads all that comes after it again.
     */
    private suspend fun mended() {
        val resolved = met.toSet()
        take(
            Step("mend everything") {
                log.lost.clear()
                failing.clear()
                workFails = false
            },
        )
        if (parked() != null) take(retrying)
        if (saga) {
            val kept = keptAsSkipped()
            handled.firstOrNull { it !in kept }?.let {
                take(rejected(it))
                take(retrying)
            }
        }
        // Counted of the steps before alone.
        listOf(Met.SAGA_RESOLVED, Met.PROJECTION_RESOLVED).filter { it !in resolved }.forEach { met -= it }
    }

    private suspend fun take(step: Step) {
        ran.clear()
        clock.advance(1.seconds)
        steps += step.name
        step.run()
        val parking = parked()
        steps[steps.lastIndex] = "${step.name}: ran $ran, " +
            (parking?.let { "parked at ${it.fromVersion} for ${it.reason.substringAfterLast('.')}" } ?: "not parked")
        note()
        holds(parking)
    }

    /** Takes note of what ran: each version is held to [skipped], and owed again when it failed. */
    private fun note() {
        ran.forEachIndexed { index, call ->
            if (call.version == null) {
                // The next retry starts at the last version handled, and does what comes after a retry then.
                if (!call.succeeded) owed += checkNotNull(ran[index - 1].version)
                return@forEachIndexed
            }
            skipped.contains(call.version).assert().describedAs("version ${call.version} is handled, though skipped")
                .isFalse()
            if (call.succeeded) {
                owed -= call.version
                handled += call.version
            } else {
                owed += call.version
            }
        }
    }

    /**
     * That what is owed is parked, that the next retry starts at the first of it or before, and that the parking does
     * not tell an owed version as a skipped one, which a retry passes over.
     */
    private fun holds(parking: ParkedAggregate?) {
        if (parking != null && VersionGaps.isSkippedHistoryPark(parking)) {
            owed.contains(parking.fromVersion).assert()
                .describedAs("version ${parking.fromVersion} is owed, though parked as a skipped one").isFalse()
        }
        if (parking == null) {
            owed.assert().describedAs("versions owed, though nothing parks the aggregate").isEmpty()
        } else if (owed.isNotEmpty()) {
            parking.fromVersion.assert().describedAs("the next retry starts past a version owed, of $owed")
                .isLessThanOrEqualTo(owed.first())
        }
    }

    private fun drawn(steps: List<Pair<Int, Step>>): Step {
        var left = random.nextInt(steps.sumOf { it.first })
        return steps.first { (weight, _) ->
            left -= weight
            left < 0
        }.second
    }

    /** Every kind of step there is while [parking] stands, or none does, each by its weight. */
    private fun possible(parking: ParkedAggregate?): List<Pair<Int, Step>> = buildList {
        if (head < VERSIONS) {
            add(4 to committing(TAKEN))
            add(2 to committing(PASSED_OVER))
            add(1 to broken(head + 1))
        }
        add(1 to broken(random.nextInt(1, head + 1)))
        if (failing.isNotEmpty()) add(4 to mending)
        if (workFails) {
            add(3 to Step("mend what comes after a retry") { workFails = false })
        } else {
            add(4 to Step("break what comes after a retry") { workFails = true })
        }
        (1..head).filter { it !in log.lost }.randomOrNull(random)?.let { add(3 to lost(it)) }
        log.lost.sorted().randomOrNull(random)?.let { add(2 to restored(it)) }
        if (saga) handled.randomOrNull(random)?.let { add(4 to rejected(it)) }
        if (parking != null) {
            add(2 to skipping)
            add(6 to retrying)
        }
    }

    /** The next step to what the seed heads for ([Aim]), as things stand; null when there is none. */
    private suspend fun towards(parking: ParkedAggregate?): Step? {
        val kept = keptAsSkipped()
        // Those whose rejection parks the aggregate.
        val free = handled.filter { it !in kept }
        return when (aim) {
            Aim.NONE -> null
            Aim.LOSE_HELD -> toLoseHeld(parking)
            Aim.LOSE_COVERED -> toLoseCovered(parking, free)
            Aim.SKIP_LOST -> toSkipLost(parking, kept.maxOrNull() ?: 0, free)
            Aim.LOSE_SKIPPED -> toLoseSkipped(parking, kept.maxOrNull() ?: 0, free)
            Aim.LOSE_REJECTED -> toLoseRejected(parking, kept, free)
        }
    }

    private fun toLoseHeld(parking: ParkedAggregate?): Step? {
        val from = parking?.fromVersion
        // The next version fails, and parks the aggregate; or it is held back behind the one that did.
        val next = if (from == null && head + 1 !in failing) broken(head + 1) else committing(TAKEN)
        return when {
            from == null || from == head && from in failing -> next.takeIf { head < VERSIONS }
            from in failing -> mending
            from in log.lost -> restored(from)
            from < head && head !in log.lost -> lost(head)
            else -> retrying
        }
    }

    private fun toLoseCovered(parking: ParkedAggregate?, free: List<Int>): Step? {
        val from = parking?.fromVersion ?: return free.lastOrNull()?.let(::rejected)
        val covered = parking.awaited?.coveredVersions?.maxOrNull()
        return when {
            from in log.lost -> restored(from)
            covered == null -> free.firstOrNull { it < from }?.let(::rejected) ?: retrying
            covered !in log.lost -> lost(covered)
            else -> retrying
        }
    }

    /** [last] is the last version the ledger names as skipped, 0 for none; [free] those whose rejection parks. */
    private fun toSkipLost(parking: ParkedAggregate?, last: Int, free: List<Int>): Step? {
        val from = parking?.fromVersion
        return when {
            from == null && last == 0 -> free.lastOrNull()?.let(::rejected)
            from == null -> if (last in log.lost) restored(last) else free.lastOrNull { it < last }?.let(::rejected)
            from < last -> retrying
            from in log.lost -> skipping
            else -> lost(from)
        }
    }

    private fun toLoseSkipped(parking: ParkedAggregate?, last: Int, free: List<Int>): Step? {
        val from = parking?.fromVersion
        return when {
            // Not the last one there is: what comes after it tells of its loss.
            from == null && last == 0 -> (free.dropLast(1).lastOrNull() ?: free.lastOrNull())?.let(::rejected)
            from == null -> free.lastOrNull { it < last }?.let(::rejected)
            VersionGaps.isSkippedHistoryPark(parking) -> when {
                from !in log.lost -> retrying
                random.nextBoolean() -> restored(from)
                else -> free.lastOrNull { it < from }?.let(::rejected)
            }
            last < from -> skipping
            last in log.lost -> retrying
            else -> lost(last)
        }
    }

    private fun toLoseRejected(parking: ParkedAggregate?, kept: Set<Int>, free: List<Int>): Step? {
        // Between two versions skipped, so in the one range the ledger keeps of them.
        val between = free.firstOrNull { version -> kept.any { it < version } && kept.any { it > version } }
        val from = parking?.fromVersion ?: return (between ?: free.lastOrNull())?.let(::rejected)
        return when {
            from != between -> free.firstOrNull { it < from }?.let(::rejected) ?: skipping
            from in log.lost -> if (atLoss(parking)) restored(from) else retrying
            else -> if (atLoss(parking)) retrying else lost(from)
        }
    }

    private val retrying = Step("retry", ::retry)
    private val skipping = Step("skip", ::skip)
    private val mending = Step("mend the handler") { failing.clear() }

    private fun lost(version: Int): Step = Step("lose $version") { log.lost += version }

    private fun restored(version: Int): Step = Step("restore $version") { log.lost -= version }

    private fun broken(version: Int): Step = Step("break version $version") { failing += version }

    private fun rejected(version: Int): Step = Step("reject $version") { reject(version) }

    private fun committing(event: String): Step {
        val version = head + 1
        val taken = event == TAKEN
        return Step("commit $version${if (taken) "" else ", not taken"}") {
            head = version
            if (taken) owed += version
            appender.append(REF.id, events = listOf(EventRecord(event, 1, "{}")))
            // Handled, parked, held back or passed over by then.
            eventually { runtime.positions().single().watermark == version.toLong() }
        }
    }

    /**
     * A node reads the rejection of what [version] sent, as [me.ahoo.wow.runtime.node.DerivingPark] takes it: it is
     * owed again, unless an operator skipped it.
     */
    private suspend fun reject(version: Int) {
        val before = parked()
        val rejected = ParkedAggregate.of(ID, REF, 0, version, "rejected late", failedAt = clock.millis())
        val accepted = ParkedAggregates(ledger).takeOverRejection(
            rejected,
            receipt = null,
            displacedOwed = { !VersionGaps.isSkippedHistoryPark(it) },
        ).changed
        runtime.parkedExternally(ID, 0, REF)
        if (!accepted) {
            skipped.assert().describedAs("versions skipped, a rejection of $version refused").contains(version)
            met += Met.REJECTION_REFUSED
            return
        }
        skipped.assert().describedAs("an accepted rejection of $version was not skipped").doesNotContain(version)
        owed += version
        val displaced = before?.takeIf { version < it.fromVersion } ?: return
        if (VersionGaps.isSkippedHistoryPark(displaced)) {
            if (displaced.fromVersion in skipped) met += Met.SKIPPED_DISPLACED
        } else if (displaced.fromVersion in handled) {
            owed += displaced.fromVersion
        }
    }

    /** An operator skips the parking: the version it is from, and all that is owed, which it held back or covers. */
    private suspend fun skip() {
        val from = checkNotNull(parked()).fromVersion
        runtime.skip(NAME, REF).assert().describedAs("the parking is skipped").isTrue()
        parked().assert().isNull()
        skipped += owed + from
        owed.clear()
    }

    private suspend fun retry() {
        val before = checkNotNull(parked())
        val stopsAt = lostBefore(before)
        val whole = log.lost.isEmpty() && failing.isEmpty() && !workFails
        noteRead(before, stopsAt)

        val outcome = runtime.retry(NAME, REF)

        val versions = ran.mapNotNull { it.version }
        versions.assert().describedAs("each version handled once, in order").isEqualTo(versions.distinct().sorted())
        if (whole) outcome.assert().describedAs("a retry with nothing lost or failing").isEqualTo(RetryOutcome.RESOLVED)
        val after = parked()
        if (outcome == RetryOutcome.RESOLVED) {
            // What is owed still would be told by [holds]: nothing parks it any more.
            after.assert().isNull()
            stopsAt.assert().describedAs("a version the log lost, which the retry passed").isNull()
            if (versions.isNotEmpty()) ran.last().assert().isEqualTo(Ran(version = null, succeeded = true))
            if (whole) met += if (saga) Met.SAGA_RESOLVED else Met.PROJECTION_RESOLVED
        } else {
            outcome.assert().isEqualTo(RetryOutcome.PARKED)
            stopped(before, checkNotNull(after), stopsAt)
        }
    }

    /**
     * That a retry of [before] parked the aggregate again where it must, by [after]: where the handler failed; else at
     * the version the log lost, [stopsAt], what comes after a retry done after the last version handled; or at that last
     * version, where it failed.
     */
    private fun stopped(before: ParkedAggregate, after: ParkedAggregate, stopsAt: Int?) {
        val last = ran.lastOrNull { it.version != null }
        val work = ran.lastOrNull()?.takeIf { it.version == null }
        if (last?.succeeded == false) {
            work.assert().describedAs("nothing comes after a retry whose handler failed").isNull()
            after.fromVersion.assert().isEqualTo(last.version)
            return
        }
        if (last != null) work.assert().describedAs("what comes after version ${last.version} ran").isNotNull()
        if (work?.succeeded == false) {
            after.fromVersion.assert().describedAs("the last version handled").isEqualTo(last?.version)
            if (stopsAt != null) met += Met.WORK_FAILED_AT_GAP
            return
        }
        atLoss(after).assert().describedAs("parked where the log lost a version, not for ${after.reason}").isTrue()
        after.fromVersion.assert().describedAs("the first version lost")
            .isEqualTo((before.fromVersion..head).first { it in log.lost })
        if (last != null) met += Met.WORK_DONE_AT_GAP
        if (after.fromVersion > before.fromVersion && (after.fromVersion..head).all { it in log.lost }) {
            val held = before.heldThrough ?: 0L
            met += if (held >= after.fromVersion) Met.HELD_LOST_AT_TAIL else Met.COVERED_LOST_AT_TAIL
        }
    }

    /**
     * The first version from [parking]'s on that the log lost, where a retry has to stop: null when there is none, or
     * when nothing past it tells of it, neither a version the log gives nor one that is owed.
     */
    private fun lostBefore(parking: ParkedAggregate): Int? =
        (parking.fromVersion..head).firstOrNull { it in log.lost }?.takeIf { first ->
            first == parking.fromVersion || (first..head).any { it !in log.lost || it in owed }
        }

    /** Whether a retry parked the aggregate by [parking] where the log lost a version. */
    private fun atLoss(parking: ParkedAggregate): Boolean =
        parking.reason.startsWith(LogHistoryGapException::class.java.name)

    /** Notes what a retry of [parking] that stops at [stopsAt], null for nowhere, is about to read. */
    private fun noteRead(parking: ParkedAggregate, stopsAt: Int?) {
        val from = parking.fromVersion
        val kept = parking.awaited?.skippedVersions.orEmpty()
        fun inRange(version: Int) = parking.skipped?.covers(version.toLong(), version.toLong()) == true
        if ((from until (stopsAt ?: (head + 1))).any { it in skipped && it in kept && !inRange(it) }) {
            met += Met.SKIPPED_ONCE_LOST
        }
        if (stopsAt == from || !atLoss(parking)) return
        when (from) {
            in skipped -> met += Met.SKIPPED_RESTORED
            in owed -> if (inRange(from)) met += Met.REJECTED_RESTORED
        }
    }

    private companion object {
        const val NAME = "modelled"
        val ID = SubscriptionId("shop", NAME)
        val REF = cart("x")

        /** The event the subscription takes, and one it passes over. */
        const val TAKEN = "shop.cart.Added"
        const val PASSED_OVER = "shop.cart.Removed"

        const val VERSIONS = 6
        const val MIN_STEPS = 12
        const val MAX_STEPS = 16

        /** One seed in this many is of a projection. */
        const val PROJECTION_EVERY = 5
    }
}
