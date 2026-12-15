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

package me.ahoo.wow.benchmark.transfer.raw

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * One write or read a raw run measures (RawStoreBench): its [name], the [unit] its figures are per (a `row` or an
 * `update` of a snapshot, a `command` of Wow's, a `read`), how many units one flush asks for ([flushUnits]), and what
 * it prices ([prices]: today's shape, a candidate, or a reference); and with a [ceiling], that it is the shape Wow's
 * node gives the store (WowShape), whose best candidate step is that ceiling: [COMMITTED], a command answered at its
 * append (Wow's E1), or [SNAPSHOT], once its snapshot was written too (the default wait's).
 */
data class RawCase(
    val name: String,
    val unit: String,
    val flushUnits: Int,
    val prices: String,
    val ceiling: String? = null,
) {
    /** Whether it is a shape Wow's node gives the store. */
    val wowShape: Boolean get() = ceiling != null

    companion object {
        const val COMMITTED = "committed"
        const val SNAPSHOT = "snapshot"
    }
}

/** What one flush did: the [written] units the store took, and the [refused] ones it did not (a guard, a key). */
data class Flushed(val written: Int, val refused: Int = 0)

/** `usage_usec` of a cgroup v2 `cpu.stat`; null when the text has none. */
fun cgroupUsageMicros(cpuStat: String): Long? =
    cpuStat.lineSequence().map { it.trim().split(' ') }.firstOrNull { it.firstOrNull() == "usage_usec" }
        ?.getOrNull(1)?.toLongOrNull()

/** The [percentile] (0 to 100) of [values], sorted in place; 0 when there are none. */
fun percentile(values: LongArray, percentile: Double): Long {
    if (values.isEmpty()) return 0
    values.sort()
    val rank = (percentile / PERCENT * values.size).toInt().coerceIn(0, values.size - 1)
    return values[rank]
}

/** The groups of [units] a statement or call each: groups of at most [perGroup], in order. */
fun groupsOf(units: Int, perGroup: Int): List<Int> {
    require(units >= 1 && perGroup >= 1) { "A flush holds a unit, a group one." }
    return List((units + perGroup - 1) / perGroup) { minOf(perGroup, units - it * perGroup) }
}

/**
 * The store container's CPU, from its cgroup (`docker exec <container> cat /sys/fs/cgroup/cpu.stat`); null without
 * one, and when the read fails or does not answer within [DOCKER_SECONDS] ([execute]).
 */
class ContainerCpu(private val container: String?) {
    fun micros(): Long? {
        container ?: return null
        return execute("docker", "exec", container, "cat", "/sys/fs/cgroup/cpu.stat", timeoutSeconds = DOCKER_SECONDS)
            ?.let(::cgroupUsageMicros)
    }
}

/** One worker of a step: what it does once a flush, and its close. */
interface RawWorker : AutoCloseable {
    fun flush(): Flushed
}

/**
 * A step's result: its case, its connections (and MongoDB's [pool]), and what it did and cost per unit written:
 * [storeCpuMsPerUnit] from the store container's cgroup, [perUnit] the store's own counters' growth per unit,
 * [ratios] those read as a share. A step with any [failures] or [refused] writes is not read ([read]); a paced step
 * counts its flushes that started [late].
 */
data class RawStep(
    val case: RawCase,
    val connections: Int,
    val rate: Double?,
    val seconds: Double,
    val units: Long,
    val flushes: Long,
    val failures: Long,
    val refused: Long,
    val late: Long,
    val p50FlushMs: Double,
    val p99FlushMs: Double,
    val storeCpuMsPerUnit: Double?,
    val perUnit: Map<String, Double>,
    val ratios: Map<String, Double> = emptyMap(),
    val pool: Int? = null,
) {
    val unitsPerSecond: Double get() = if (seconds > 0) units / seconds else 0.0

    /** Whether the step's figures stand: every write it asked for was taken, and none failed. */
    val read: Boolean get() = failures == 0L && refused == 0L && units > 0
}

/** One calibration check: [metric] per command of Wow's own run against the clone's, within its own [bound]. */
data class RawCheck(val metric: String, val wow: Double?, val raw: Double?, val bound: Bound) {
    /** A bound: a ratio within [share] of 1, or a difference within [absolute]. */
    data class Bound(val share: Double? = null, val absolute: Double? = null)

    val passed: Boolean
        get() = when {
            wow == null || raw == null -> false
            bound.absolute != null -> kotlin.math.abs(raw - wow) <= bound.absolute
            else -> wow > 0 && kotlin.math.abs(raw / wow - 1) <= (bound.share ?: 0.0)
        }

    fun toMap(): Map<String, Any?> = mapOf(
        "metric" to metric,
        "wowPerCommand" to wow,
        "rawPerCommand" to raw,
        "share" to bound.share,
        "absolute" to bound.absolute,
        "passed" to passed,
    )
}

/**
 * The check that the clone writes what Wow writes: each of [checks] per command of Wow's own run on this store (the
 * domain's commands in this JVM) against the clone's calibration step, on the same rows in the same state; it passes
 * when every check does and the step was [read] (every write it asked for taken). [apart] are reported beside them,
 * unbounded, and every counter of both ([wowCounters], [rawCounters]), so a gap shows where it is. A run that fails it
 * says so at its head, and none of its cases is read.
 */
data class RawCalibration(
    val checks: List<RawCheck>,
    val apart: List<RawCheck> = emptyList(),
    val wowCounters: Map<String, Double> = emptyMap(),
    val rawCounters: Map<String, Double> = emptyMap(),
    val read: Boolean = true,
) {
    val passed: Boolean get() = read && checks.isNotEmpty() && checks.all { it.passed }

    fun toMap(): Map<String, Any?> = mapOf(
        "passed" to passed,
        "read" to read,
        "checks" to checks.map { it.toMap() },
        "apart" to apart.map { it.toMap() - "passed" },
        "wowPerCommandAll" to wowCounters,
        "rawPerCommandAll" to rawCounters,
    )
}

/** How a step runs: [timing]'s warm-up and measured seconds, and with [rate], that many units a second in all. */
data class Pace(val timing: Pair<Int, Int>, val rate: Double? = null)

/**
 * Runs [connections] workers ([worker] by index, each with its own connection) of [case]: [pace]'s warm-up unmeasured,
 * then its measured seconds, as fast as they go or at its rate. The store container's CPU ([cpu]) and the store's own
 * counters ([counters]) are read at the window's edges with every worker paused between flushes, so the units counted
 * and the counters' growth cover the same writes. What the step reads of the store at an edge ([edge], named `Before`
 * and `After`: a layout scan on PostgreSQL) is read in the same pauses, before the opening reads and after the closing
 * ones, so neither the window nor the CPU's and counters' growth holds it (a pause holds the workers: Wow's shape's
 * writers, behind its callers, may still be saving then); [watch] samples between the pauses, over the window, and so
 * must be cheap. With a rate, a flush's latency starts at its scheduled time, and a flush that started
 * more than [LATE_NANOS] after it counts as late.
 */
fun runStep(
    case: RawCase,
    connections: Int,
    pace: Pace,
    cpu: ContainerCpu,
    counters: () -> Map<String, Double>,
    ratios: (Map<String, Double>) -> Map<String, Double> = { emptyMap() },
    records: (Map<String, Double>, Map<String, Double>) -> Map<String, Double> = { _, _ -> emptyMap() },
    watch: () -> () -> Map<String, Double> = { { emptyMap() } },
    edge: (String) -> Map<String, Double> = { emptyMap() },
    worker: (Int) -> RawWorker,
): RawStep {
    val (warmUpSeconds, seconds) = pace.timing
    val guard = Watchdog("${case.name} at $connections", Watchdog.limitOf(warmUpSeconds + seconds))
    val tally = Tally(connections, pace.rate?.let { (case.flushUnits * NANOS_PER_SECOND / it).toLong() })
    val workers = ArrayList<RawWorker>(connections)
    val threads = ArrayList<Thread>(connections)
    try {
        repeat(connections) { index -> workers += worker(index) }
        threads += tally.start(workers)
        Thread.sleep(warmUpSeconds * MILLIS)
        // The window opens as the pause ends and closes as the next one begins: its reads are outside it, and the
        // edge reads outside the CPU's and the counters' reads too.
        var edgeBefore: Map<String, Double> = emptyMap()
        val (cpuBefore, before, startedAt) = tally.paused {
            edgeBefore = edge(EDGE_BEFORE)
            val read = cpu.micros() to counters()
            tally.measuring.set(true)
            Triple(read.first, read.second, System.nanoTime())
        }
        val watched = watch()
        Thread.sleep(seconds * MILLIS)
        val diagnostics = watched()
        var edgeAfter: Map<String, Double> = emptyMap()
        val (endedAt, cpuAfter, after) = tally.paused {
            val ended = System.nanoTime()
            tally.measuring.set(false)
            val read = Triple(ended, cpu.micros(), counters())
            edgeAfter = edge(EDGE_AFTER)
            read
        }
        val elapsed = (endedAt - startedAt) / NANOS_PER_SECOND
        val units = tally.counted.sum()
        if (units == 0L) {
            tally.failure.get()?.let { throw IllegalStateException("${case.name} at $connections did nothing", it) }
        }
        val growth = growthOf(before, after) + records(before, after)
        val latencies = tally.latencies()
        return RawStep(
            case = case,
            connections = connections,
            rate = pace.rate,
            seconds = elapsed,
            units = units,
            flushes = tally.flushed.sum(),
            failures = tally.failed.sum(),
            refused = tally.refused.sum(),
            late = tally.late.sum(),
            p50FlushMs = percentile(latencies.copyOf(), P50) / NANOS_PER_MILLI,
            p99FlushMs = percentile(latencies, P99) / NANOS_PER_MILLI,
            storeCpuMsPerUnit = perUnit(cpuBefore, cpuAfter, units),
            perUnit = growth.mapValues { (_, delta) -> if (units > 0) delta / units else 0.0 },
            ratios = ratios(growth) + diagnostics + edgeBefore + edgeAfter,
        )
    } finally {
        tally.stop(threads)
        workers.forEach { it.close() }
        guard.cancel()
    }
}

/**
 * A step's watchdog: unless cancelled within [limitSeconds] (limitOf a step's own length), it says which step ([name])
 * printed nothing for that long and ends the program with EXIT_HUNG ([halt]), so a step that hangs (a store read that
 * does not return, a worker that never stops) costs minutes and names itself, rather than the job's whole timeout and
 * a log that ends at the step before.
 */
class Watchdog(
    private val name: String,
    private val limitSeconds: Long,
    private val halt: (Int) -> Unit = Runtime.getRuntime()::halt,
) {
    private val thread = Thread.ofPlatform().daemon().name("raw-watchdog").start {
        try {
            Thread.sleep(limitSeconds * MILLIS)
            System.err.println("raw: $name printed nothing for $limitSeconds s, past its limit: it hung")
            System.err.flush()
            halt(EXIT_HUNG)
        } catch (_: InterruptedException) {
            // Cancelled: the step ended in time.
        }
    }

    /** The step ended: the watchdog stands down. */
    fun cancel() = thread.interrupt()

    companion object {
        const val GUARD_FACTOR = 4L
        const val GUARD_MARGIN_SECONDS = 60L

        /** A step's limit: GUARD_FACTOR times its own [seconds], warm-up and measured, and GUARD_MARGIN_SECONDS. */
        fun limitOf(seconds: Int): Long = GUARD_FACTOR * seconds + GUARD_MARGIN_SECONDS

        /** The program's exit when a step hung, apart from a failure's. */
        const val EXIT_HUNG = 4
    }
}

/** Each counter's growth between two reads, the WAL's position left out (PostgresCounters.WAL_POSITION). */
fun growthOf(before: Map<String, Double>, after: Map<String, Double>): Map<String, Double> =
    (after - PostgresCounters.WAL_POSITION).mapValues { (key, value) -> value - (before[key] ?: 0.0) }

/** The container's CPU per unit in milliseconds, from its micros at the window's edges; null without them. */
private fun perUnit(before: Long?, after: Long?, units: Long): Double? =
    if (before != null && after != null && units > 0) (after - before) / MICROS_PER_MILLI / units else null

/**
 * What a step's workers did, inside the window only: each one's units written and refused, flushes, failures, late
 * starts and flush latencies. With [interval], the flushes are paced so that between them the workers start one every
 * [interval] nanoseconds, each timed from when it was due.
 */
private class Tally(connections: Int, private val interval: Long?) {
    val measuring = AtomicBoolean(false)
    val stopping = AtomicBoolean(false)
    val counted = LongArray(connections)
    val refused = LongArray(connections)
    val flushed = LongArray(connections)
    val failed = LongArray(connections)
    val late = LongArray(connections)
    val failure = AtomicReference<Throwable?>(null)
    private val times = List(connections) { LongList() }
    private val schedule = interval?.let(::PacedSchedule)
    private val gate = ReentrantReadWriteLock()

    /** Starts the paced schedule and one platform thread per worker, once all workers are open. */
    fun start(workers: List<RawWorker>): List<Thread> {
        schedule?.start()
        return workers.mapIndexed { index, worker ->
            Thread.ofPlatform().name("raw-$index").start { loop(index, worker) }
        }
    }

    /** Signals every worker to stop, wakes any parked on its turn, and joins them. */
    fun stop(threads: List<Thread>) {
        stopping.set(true)
        threads.forEach(LockSupport::unpark)
        threads.forEach(Thread::join)
    }

    /**
     * Runs [block] with every worker between flushes: no flush is in flight, and none starts until it returns. A paced
     * schedule stays in unpaused time (`next` is not shifted); every turn adds the total pause duration to its claimed
     * time, so pauses move both already-claimed and future turns atomically without making any flush late or early.
     */
    fun <T> paused(block: () -> T): T = gate.write {
        val started = System.nanoTime()
        try {
            block()
        } finally {
            schedule?.recordPause(System.nanoTime() - started)
        }
    }

    /** Worker [index]'s loop: flush until the step stops, counting what lands inside the window. */
    fun loop(index: Int, worker: RawWorker) {
        while (!stopping.get()) {
            val turn = schedule?.claim()
            while (turn == null || turn.await(stopping::get)) {
                if (runTurn(index, worker, turn)) break
            }
        }
    }

    /** Runs one flush under the read gate once [turn] is due; returns false if a pause moved `due` ahead of now. */
    private fun runTurn(index: Int, worker: RawWorker, turn: PacedSchedule.Turn?): Boolean = gate.read {
        if (stopping.get()) return@read true
        val due = turn?.due()
        val started = System.nanoTime()
        // A pause may have moved `due` forward while this worker was waiting for `gate.read`;
        // release the lock and wait out the rest of the pause instead of running early.
        if (due != null && started < due) return@read false
        val done = try {
            worker.flush()
        } catch (error: Exception) {
            if (measuring.get()) failed[index]++
            failure.compareAndSet(null, error)
            null
        }
        if (measuring.get() && done != null) count(index, done, due, started)
        true
    }

    private fun count(index: Int, done: Flushed, due: Long?, started: Long) {
        counted[index] += done.written.toLong()
        refused[index] += done.refused.toLong()
        flushed[index]++
        if (due != null && PacedSchedule.isLate(due, started)) late[index]++
        times[index].add(System.nanoTime() - (due ?: started))
    }

    /** Every worker's flush latencies, in nanoseconds. */
    fun latencies(): LongArray = LongArray(times.sumOf { it.size }).also { array ->
        var at = 0
        times.forEach { list -> for (i in 0 until list.size) array[at++] = list[i] }
    }
}

/**
 * A paced step's schedule: claims turns spaced by [interval] nanoseconds in unpaused time and shifts every turn's
 * [Turn.due] atomically by recorded pauses. Injectable [clock] and [park] let unit tests verify pause shifting,
 * halving wake-ups and lateness deterministically without OS timer jitter.
 */
internal class PacedSchedule(
    private val interval: Long,
    private val clock: () -> Long = System::nanoTime,
    private val park: (Long) -> Unit = LockSupport::parkNanos,
    private val onSpin: () -> Unit = Thread::onSpinWait,
) {
    private val next = AtomicLong(clock())
    private val pausedNanos = AtomicLong()

    /** Resets the schedule origin once workers are open so setup time is never charged as lateness. */
    fun start() {
        next.set(clock())
    }

    /** Records a pause of [durationNanos], shifting both claimed and future turns atomically. */
    fun recordPause(durationNanos: Long) {
        pausedNanos.addAndGet(durationNanos)
    }

    /** Claims the next turn in unpaused time. */
    fun claim(): Turn = Turn(next.addAndGet(interval))

    /** A paced flush's turn: its [claimed] unpaused time, moved on by every pause ([pausedNanos]). */
    inner class Turn(private val claimed: Long) {
        fun due(): Long = claimed + pausedNanos.get()

        /**
         * Waits until the turn is due, however far pauses meanwhile move it; returns false once [stopping] is true.
         *
         * Continuously halves `LockSupport.parkNanos(wait / 2)` all the way down to [SPIN_NANOS] so OS timer
         * coalescing shrinks geometrically as the deadline approaches rather than overshooting [LATE_NANOS] on
         * a single park near the due time.
         */
        fun await(stopping: () -> Boolean = { false }): Boolean {
            while (!stopping()) {
                val wait = due() - clock()
                if (wait <= 0) return true
                if (wait > SPIN_NANOS) park(wait / 2) else onSpin()
            }
            return false
        }
    }

    companion object {
        internal const val SPIN_NANOS: Long = 250_000L

        /** Whether a flush that started at [started] was more than [LATE_NANOS] past its [due] time. */
        fun isLate(due: Long, started: Long): Boolean = started - due > LATE_NANOS
    }
}

/** A growable list of longs, a worker's flush latencies. */
class LongList {
    private var values = LongArray(INITIAL)
    var size = 0
        private set

    fun add(value: Long) {
        if (size == values.size) values = values.copyOf(size * 2)
        values[size++] = value
    }

    operator fun get(index: Int): Long = values[index]
}

/**
 * Today's flush on either store: [logBatch] of [owned]'s commands appended in one group ([append]), their snapshots
 * kept with the worker's earlier ones and saved [snapshotBatch] a call ([save]), as Wow's writer saves them: behind its
 * appends and across them, so a save may wait for several appends or follow one with several. A command counts once
 * its snapshot was written, which is after its append.
 */
fun savedBehind(
    owned: Aggregates,
    logBatch: Int,
    snapshotBatch: Int,
    append: (List<Aggregates.Command>) -> Flushed,
    save: (List<Aggregates.Command>) -> Flushed,
): Flushed {
    val commands = owned.take(logBatch)
    val appended = append(commands)
    owned.unsaved += commands.take(appended.written)
    var saved = Flushed(0)
    while (owned.unsaved.size >= snapshotBatch) {
        val batch = owned.unsaved.subList(0, snapshotBatch)
        saved += save(batch.toList())
        batch.clear()
    }
    return Flushed(saved.written, appended.refused + saved.refused)
}

/**
 * The aggregates one worker of a case writes: every [of]-th of [versions]' aggregates, by [index], taken in turn so a
 * flush holds distinct aggregates. Their versions are the case's ([versions], by aggregate), carried from one step to
 * the next, so a later step goes on from the versions an earlier one wrote.
 */
class Aggregates(private val versions: IntArray, index: Int, of: Int) {
    /** A command of aggregate number [number]: its [id] and the [version] it writes. */
    data class Command(val number: Int, val version: Int) {
        val id: String get() = idOf(number)
    }

    companion object {
        const val ID_PREFIX = "acc-"
        const val ID_DIGITS = 7

        /** Aggregate number [number]'s id, of the load generator's form (`acc-`, seven digits), as Wow's run has. */
        fun idOf(number: Int): String = ID_PREFIX + number.toString().padStart(ID_DIGITS, '0')
    }

    private val owned = (index until versions.size step of).toList()
    private var next = 0

    /** Commands this worker appended whose snapshots wait for a save of their case's size (savedBehind). */
    internal val unsaved = ArrayList<Command>()

    init {
        require(owned.isNotEmpty()) { "Worker $index of $of owns none of ${versions.size} aggregates." }
    }

    /** The next aggregate, at the version it is at. */
    fun next(): Command = owned[next++ % owned.size].let { Command(it, versions[it]) }

    /** The next [n] aggregates, each moved one version higher. */
    fun take(n: Int): List<Command> = List(n) {
        val number = owned[next++ % owned.size]
        versions[number]++
        Command(number, versions[number])
    }
}

/** raw.json's text: the [calibration] first, then the run's [settings] and the [store]'s, then each step. */
fun rawJson(
    calibration: RawCalibration,
    settings: Map<String, Any?>,
    store: Map<String, Any?>,
    steps: List<RawStep>,
): String {
    val rows = steps.map { step ->
        mapOf(
            "case" to step.case.name,
            "unit" to step.case.unit,
            "prices" to step.case.prices,
            "wowShape" to step.case.wowShape,
            "ceiling" to step.case.ceiling,
            "connections" to step.connections,
            "pool" to step.pool,
            "rate" to step.rate,
            "seconds" to step.seconds,
            "units" to step.units,
            "flushes" to step.flushes,
            "failures" to step.failures,
            "refused" to step.refused,
            "late" to step.late,
            "read" to step.read,
            "unitsPerSecond" to step.unitsPerSecond,
            "p50FlushMs" to step.p50FlushMs,
            "p99FlushMs" to step.p99FlushMs,
            "storeCpuMsPerUnit" to step.storeCpuMsPerUnit,
            "perUnit" to step.perUnit,
            "ratios" to step.ratios,
        )
    }
    return jsonOf(
        mapOf("schema" to "wow-e2e-bench/raw/1", "calibration" to calibration.toMap()) + settings +
            mapOf(
                "store" to store,
                "ceilings" to ceilingsOf(steps, calibration.passed).mapValues { (_, step) -> ceilingMap(step) },
                "steps" to rows,
            ),
    )
}

/**
 * The ceilings a figure of Wow's is compared with, by what it is compared with ([RawCase.ceiling]): of each, the
 * candidate step that did the most commands a second. A candidate is a step of Wow's own shape, unpaced and read, with
 * no snapshot its writers failed; a committed one only when its window's saves kept up with its appends (at least
 * [WowShape.SAVES_KEPT] of them). None from an uncalibrated run ([calibrated]).
 */
fun ceilingsOf(steps: List<RawStep>, calibrated: Boolean): Map<String, RawStep> {
    if (!calibrated) return emptyMap()
    return steps.filter { step ->
        step.case.ceiling != null && step.read && step.rate == null &&
            (step.perUnit[WowShape.SHAPE_SAVE_FAILED] ?: 0.0) == 0.0 &&
            (step.case.ceiling != RawCase.COMMITTED || (step.ratios[WowShape.SAVES_PER_APPEND] ?: 0.0) >= WowShape.SAVES_KEPT)
    }.groupBy { it.case.ceiling!! }.mapValues { (_, candidates) -> candidates.maxBy { it.unitsPerSecond } }
}

private fun ceilingMap(step: RawStep): Map<String, Any?> = mapOf(
    "case" to step.case.name,
    "connections" to step.connections,
    "unitsPerSecond" to step.unitsPerSecond,
)

/** [value] as JSON text: maps, lists, numbers (a non-finite one null), booleans, null and strings. */
fun jsonOf(value: Any?): String = when (value) {
    null -> "null"
    is Double -> if (value.isFinite()) value.toString() else "null"
    is Number, is Boolean -> value.toString()
    is Map<*, *> -> value.entries.joinToString(",", "{", "}") { (k, v) -> "${jsonOf(k.toString())}:${jsonOf(v)}" }
    is List<*> -> value.joinToString(",", "[", "]") { jsonOf(it) }
    else -> "\"" + value.toString().replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
}

/** The name of a window's opening edge, as its edge reads are told it. */
const val EDGE_BEFORE = "Before"

/** The name of a window's closing edge, as its edge reads are told it. */
const val EDGE_AFTER = "After"

/** How late a paced flush may start before it counts as late. */
const val LATE_NANOS: Long = 1_000_000L

private const val PERCENT = 100.0
private const val P50 = 50.0
private const val P99 = 99.0
private const val MILLIS = 1_000L
private const val NANOS_PER_SECOND = 1_000_000_000.0
private const val NANOS_PER_MILLI = 1_000_000.0
private const val MICROS_PER_MILLI = 1_000.0
private const val DOCKER_SECONDS = 10L
private const val INITIAL = 1_024
