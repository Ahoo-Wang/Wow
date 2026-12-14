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

package me.ahoo.wow.migrate

import me.ahoo.wow.spi.log.EventStreamRecord
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Where an import's workers spent their time, each phase summed over the instances imported at once
 * ([ImportOptions.concurrency]), so that one can exceed the import's own time: reading the 9.x store ([readMillis]:
 * the pages of instances and their streams), converting the streams ([convertMillis]), appending them to the V10 log
 * ([appendMillis], with the checks of what the log already holds and the retries), and saving the checkpoints
 * ([checkpointMillis]).
 */
internal data class ImportPhases(
    val readMillis: Long = 0,
    val convertMillis: Long = 0,
    val appendMillis: Long = 0,
    val checkpointMillis: Long = 0,
) {
    fun render(): String =
        "worker time: read 9.x ${seconds(readMillis)}, convert ${seconds(convertMillis)}, " +
            "append ${seconds(appendMillis)}, checkpoints ${seconds(checkpointMillis)}"
}

/**
 * The throughput of an import or a tail pass of [aggregate] so far (monitoring during the migration):
 * the [instances] walked, the streams [imported] and [skipped] (already in the log, from an earlier run), the
 * [events] imported, the request ids [rewritten] because another instance of the type holds them, and the instances
 * [excluded] by the map ([Exclusion.stream]), whose streams the full import passes over. Once [done], it also gives its
 * time and where the time went ([phases]).
 */
internal data class ImportProgress(
    val aggregate: NineXAggregate,
    val instances: Long,
    val imported: Long,
    val skipped: Long,
    val events: Long,
    val rewritten: Long,
    val elapsedMillis: Long,
    val done: Boolean,
    val excluded: Long = 0,
    val phases: ImportPhases = ImportPhases(),
    /** The streams whose owner the import filled with their id ([MissingOwner]). */
    val filled: Long = 0,
) {
    /** The streams handled per second. */
    val streamsPerSecond: Double
        get() = (imported + skipped) * MILLIS_PER_SECOND / elapsedMillis.coerceAtLeast(1)

    fun render(): String =
        "$aggregate${if (done) " done" else ""}: $instances instances, $imported streams imported, $skipped skipped, " +
            "$events events, $rewritten request ids rewritten, ${if (excluded > 0) "$excluded excluded, " else ""}" +
            (if (filled > 0) "$filled owners filled with their id, " else "") +
            "${"%.1f".format(Locale.ROOT, streamsPerSecond)} streams/s" +
            if (done) " in ${seconds(elapsedMillis)}; ${phases.render()}" else ""

    private companion object {
        const val MILLIS_PER_SECOND = 1000.0
    }
}

/** [millis] in seconds, to the tenth. */
internal fun seconds(millis: Long): String = "%.1f s".format(Locale.ROOT, millis / MILLIS_PER_SECOND)

/** Items handled per second over [elapsedMillis], clamped to at least 1 ms so a fast step never divides by zero. */
internal fun ratePerSecond(items: Long, elapsedMillis: Long): Double =
    items * MILLIS_PER_SECOND / elapsedMillis.coerceAtLeast(1)

/** [rate] formatted as `<n.n> <unit>/s` with [Locale.ROOT]. */
internal fun formatRate(rate: Double, unit: String): String = "${"%.1f".format(Locale.ROOT, rate)} $unit/s"

/**
 * Formats [etaSeconds] concisely for progress lines: `45s`, `3m 12s`, or `2h 15m`.
 */
internal fun formatEtaDuration(etaSeconds: Long): String {
    val clamped = etaSeconds.coerceAtLeast(0)
    return when {
        clamped < SECONDS_PER_MINUTE -> "${clamped}s"
        clamped < SECONDS_PER_HOUR -> "${clamped / SECONDS_PER_MINUTE}m ${clamped % SECONDS_PER_MINUTE}s"
        else -> "${clamped / SECONDS_PER_HOUR}h ${(clamped % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE}m"
    }
}

/**
 * Appends ` (<pct>% of <total>[, ETA <duration>])` to this [StringBuilder] when [total] is known and positive.
 */
internal fun StringBuilder.appendProgressEta(doneCount: Long, total: Long?, rate: Double) {
    if (total == null || total <= 0L) {
        return
    }
    val pct = (doneCount * PERCENT / total).coerceIn(0.0, PERCENT)
    append(" (${"%.1f".format(Locale.ROOT, pct)}% of $total")
    val remaining = (total - doneCount).coerceAtLeast(0L)
    if (remaining > 0L && rate > 0.0) {
        append(", ETA ${formatEtaDuration((remaining / rate).toLong())}")
    }
    append(')')
}

/**
 * Runs [block], adding its elapsed nanoseconds to [phase]. Inline so [block] suspends or blocks in its caller's
 * context and allocates no lambda on hot paths.
 */
internal inline fun <T> timedPhase(phase: AtomicLong, block: () -> T): T {
    val started = System.nanoTime()
    try {
        return block()
    } finally {
        phase.addAndGet(System.nanoTime() - started)
    }
}

/**
 * What one import or tail pass of [aggregate] counted since [startedAt]: what it walked, imported, skipped and
 * rewrote, and the time its workers spent in each phase ([timed]); [report] reads them as its [ImportProgress].
 */
internal class ImportStats(val aggregate: NineXAggregate, val startedAt: Long, private val clock: () -> Long) {
    val instances = AtomicLong()
    val imported = AtomicLong()
    val skipped = AtomicLong()
    val events = AtomicLong()
    val rewritten = AtomicLong()
    val excluded = AtomicLong()
    val filled = AtomicLong()
    val read = AtomicLong()
    val convert = AtomicLong()
    val append = AtomicLong()
    val checkpoint = AtomicLong()

    /**
     * Runs [block], adding its time to [phase]. Inline, so the block suspends or blocks in its caller's context,
     * as each phase's does, and no lambda is allocated per stream.
     */
    inline fun <T> timed(phase: AtomicLong, block: () -> T): T = timedPhase(phase, block)

    fun imported(record: EventStreamRecord) {
        imported.incrementAndGet()
        events.addAndGet(record.events.size.toLong())
        if (FILLED_OWNER_HEADER in record.headers) {
            filled.incrementAndGet()
        }
    }

    fun report(done: Boolean): ImportProgress = ImportProgress(
        aggregate = aggregate,
        instances = instances.get(),
        imported = imported.get(),
        skipped = skipped.get(),
        events = events.get(),
        rewritten = rewritten.get(),
        elapsedMillis = clock() - startedAt,
        done = done,
        excluded = excluded.get(),
        filled = filled.get(),
        phases = ImportPhases(
            readMillis = read.get() / NANOS_PER_MILLI,
            convertMillis = convert.get() / NANOS_PER_MILLI,
            appendMillis = append.get() / NANOS_PER_MILLI,
            checkpointMillis = checkpoint.get() / NANOS_PER_MILLI,
        ),
    )
}

internal const val NANOS_PER_MILLI = 1_000_000L
private const val MILLIS_PER_SECOND = 1000.0
private const val PERCENT = 100.0
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3600L
