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

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.LogEntry
import java.time.Instant
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * How [EventStreamExporter] runs: [pageSize] log entries of a partition are read between two checkpoints,
 * [concurrency] partitions at a time; [dryRun] scans and writes nothing; [restart] exports from each partition's first
 * entry again (what 9.x already holds is skipped).
 */
internal data class ExportOptions(
    val pageSize: Int = 500,
    val concurrency: Int = 8,
    val dryRun: Boolean = false,
    val restart: Boolean = false,
) {
    init {
        require(pageSize in 1..ImportOptions.MAX_PAGE_SIZE) {
            "A page holds 1 to ${ImportOptions.MAX_PAGE_SIZE} entries, not $pageSize."
        }
        require(concurrency >= 1) { "At least one partition at a time." }
    }
}

/**
 * What the scan of a V10 [context]'s log found, up to the [heads] of its partitions when it started: the [streams]
 * of each aggregate type in the log (including `<context>.schedule`, which stays in V10), how many of them 9.x does
 * not hold yet ([missing]), and why some of those cannot go back ([problems], each with the number of streams it
 * stops, and the earliest commit time among them in [firstRefused]).
 *
 * Nor can the [conflicted] streams, whose 9.x key another stream has, one 9.x holds or one that would go back too;
 * [conflicts] names the first of each kind ([MappingCheck.LISTED]). [sharedIds] says that the other stream is another
 * instance's, of another tenant or context or one the map excludes, not what 9.x wrote after the cut-over.
 */
internal data class ExportScan(
    val context: String,
    val heads: Map<Int, Long>,
    val streams: Map<AggregateType, Long>,
    val missing: Long,
    val problems: Map<String, Long>,
    val conflicts: List<String>,
    val firstRefused: Map<String, Long> = emptyMap(),
    val conflicted: Long = conflicts.size.toLong(),
    val sharedIds: Boolean = false,
) {
    /** Whether every stream 9.x lacks can go back. */
    val passed: Boolean
        get() = problems.isEmpty() && conflicted == 0L

    /**
     * When the rollback by export stopped being possible: the commit time of the first stream V10 wrote that 9.x
     * cannot read; null while every such stream can go back.
     */
    val closedAt: Long?
        get() = firstRefused.values.minOrNull()

    /** The rollback the scan allows, for the operator. */
    val verdict: String
        get() = when {
            closedAt != null ->
                "VERDICT $context: no rollback by export: the window closed at " +
                    "${Instant.ofEpochMilli(checkNotNull(closedAt))}, when V10 first committed a type 9.x cannot read"
            sharedIds ->
                "VERDICT $context: no rollback by export: 9.x keeps one instance of an aggregate name and id, whatever " +
                    "its tenant or context, and V10 wrote others"
            conflicted > 0 -> "VERDICT $context: no rollback by export: 9.x was written after the cut-over"
            missing == 0L -> "VERDICT $context: roll back by switching back: 9.x holds every stream V10 holds"
            else -> "VERDICT $context: roll back by export: $missing streams go back to 9.x"
        }

    fun render(): String = buildString {
        val schedule = ScheduleJobs.typeOf(context)
        append("$context: ${streams.values.sum()} streams up to the heads, $missing not in 9.x")
        streams.forEach { (type, count) ->
            append("\n  $type: $count streams")
            if (type == schedule) append(" (stay in V10)")
        }
        problems.forEach { (problem, count) ->
            val first = firstRefused[problem]?.let { ", the first committed at ${Instant.ofEpochMilli(it)}" }.orEmpty()
            append("\n  REFUSED $problem ($count streams$first)")
        }
        conflicts.forEach { append("\n  CONFLICT $it") }
        if (conflicted > conflicts.size) append("\n  CONFLICT $conflicted streams in all")
        append("\n").append(verdict)
    }
}

/** The export of a V10 [context] so far: the streams written to 9.x ([exported]) and those it already held. */
internal data class ExportProgress(
    val context: String,
    val exported: Long,
    val already: Long,
    val elapsedMillis: Long,
    val done: Boolean,
) {
    fun render(): String =
        "$context${if (done) " done" else ""}: $exported streams exported to 9.x, $already already there, " +
            "${"%.1f".format(Locale.ROOT, (exported + already) * MILLIS_PER_SECOND / elapsedMillis.coerceAtLeast(1))} streams/s"

    private companion object {
        const val MILLIS_PER_SECOND = 1000.0
    }
}

/** The streams of a 9.x [aggregate] once the export is done: as many as V10 holds of its type, or not. */
internal data class ExportCount(
    val aggregate: NineXAggregate,
    val type: AggregateType,
    val v10: Long,
    val nineX: Long
) {
    val passed: Boolean
        get() = v10 == nineX

    fun render(): String =
        "${if (passed) "EQUAL" else "DIFFERS"} $aggregate <- $type: V10 $v10 streams, 9.x $nineX streams"
}

/** Why 9.x cannot take a stream it holds another one for, as [line] says; [sharedId] when that is another instance's. */
private class Conflict(val line: String, val sharedId: Boolean)

/** The conflicts of a scan so far: how many, whether one is of a shared id, and the first lines by name. */
private class Conflicts(val streams: Long = 0, val sharedIds: Boolean = false, val lines: List<String> = emptyList()) {
    operator fun plus(conflict: Conflict): Conflicts = Conflicts(
        streams + 1,
        sharedIds || conflict.sharedId,
        if (lines.size == MappingCheck.LISTED && conflict.line >= lines.last()) {
            lines
        } else {
            (lines + conflict.line).sorted().take(MappingCheck.LISTED)
        },
    )
}

/**
 * Exports what V10 wrote after the cut-over back to the 9.x store, for a rollback after V10 has written:
 * every stream of a mapped aggregate type that 9.x does not hold, converted back by the map ([StreamReverter]).
 *
 * - **Scan** ([scan]): every partition of each context's log, up to the head each had when the scan started, is read
 *   and each stream looked up in 9.x by its instance and version: one 9.x holds is skipped; one it holds otherwise (a
 *   different command, tenant or context), or at an id the map excludes, is a conflict; one it lacks must go back, and
 *   a V10-only type in it (an aggregate no 9.x aggregate maps to, other than `<context>.schedule` which holds no fact
 *   of 9.x and stays in V10, or an event at a revision or name the map does not reach) or an event 9.x would read back
 *   otherwise ([StreamReverter]) refuses the export. So do two streams 9.x lacks and could
 *   hold one of alone ([PendingStreamKeys]): of one 9.x aggregate name, id and version, in two tenants or contexts, and
 *   so in partitions read apart. Nothing is written; the scan also counts each type's streams for [verify].
 * - **Export** ([export]): the partitions again, from each one's checkpoint up to the scan's heads, the streams 9.x
 *   lacks written to it a page at a time. It is idempotent: a stream 9.x already holds is skipped, so a stopped run
 *   resumes, and a run again writes nothing.
 * - **Verify** ([verify]): each 9.x aggregate holds as many streams as V10 holds of its type, over the instances the
 *   migration carries: an instance the map excludes stays in 9.x as it was and is not counted.
 *
 * V10 must have stopped writing: what it commits after the scan is not exported. Only events go back: a reservation
 * or a parked entry V10 made after the cut-over has no 9.x form here, and neither does a projection's view. 9.x then
 * reads each instance from its last snapshot on, so its snapshots, older than the exported streams, still hold.
 */
internal class EventStreamExporter(
    private val plan: MigrationPlan,
    private val logOf: suspend (String) -> EventLog,
    private val target: NineXEventTarget,
    private val checkpoints: CheckpointRepository,
    private val options: ExportOptions = ExportOptions(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val progress: (ExportProgress) -> Unit = {},
    private val running: () -> Boolean = { true },
    /** Opens what one scan keeps the keys of the streams 9.x lacks in. */
    private val keys: () -> PendingStreamKeys = { PendingStreamKeys() },
) {
    private val reverter = StreamReverter(plan, target::revisionsOf)

    /** The 9.x aggregates the map excludes instances of ([MigrationPlan.excludes]), mapped or not, by their name. */
    private val excluding: Map<String, List<NineXAggregate>> =
        plan.map.excluded.mapNotNull { it.excludedStream()?.first }.distinct().groupBy { it.name }

    /** Scans [context] alone, as [scan] does each of several: an id it shares with another context's is not found. */
    suspend fun scan(context: String): ExportScan = scan(setOf(context)).single()

    /**
     * Scans the logs of [contexts], one after another, up to their heads now: what the export would write of each, and
     * what stops it, the ids that streams of any two of them share included.
     */
    suspend fun scan(contexts: Set<String>): List<ExportScan> {
        val names = contexts.toList()
        val proceed = {
            stopIfAsked(running) {
                "comparing the ids of the streams 9.x lacks in $names: a scan records no checkpoint, so the next " +
                    "export scans from the first again"
            }
        }
        return blockingUse(keys) { pending ->
            val scans = names.mapIndexed { number, context ->
                scan(context) { name, missing ->
                    val streams = missing.map { keyOf(it) to PendingStream(number, it.position) }
                    pending.add(name, streams, proceed)
                }
            }
            val shared = pending.shared(MappingCheck.LISTED, proceed)
            scans.mapIndexed { number, scan ->
                val found = shared[number] ?: return@mapIndexed scan
                scan.copy(
                    conflicts = scan.conflicts + found.named.map { sharedLine(names, it) }.sorted(),
                    conflicted = scan.conflicted + found.streams,
                    sharedIds = true,
                )
            }
        }
    }

    /** Names the two streams of [shared], read again from the logs of [contexts]: their keys hold no id. */
    private suspend fun sharedLine(contexts: List<String>, shared: Pair<PendingStream, PendingStream>): String {
        val (stream, other) = shared.toList().map { (context, position) ->
            logOf(contexts[context]).tail(position.partition, position.sequence - 1).first().stream
        }
        return "${stream.ref} v${stream.version} and ${other.ref} v${other.version} are both V10's, and 9.x keeps one " +
            "stream of an aggregate name, id and version, whatever its tenant or context"
    }

    /** Scans the log of [context]; [keep] gets the streams 9.x lacks, each page's by the name of their 9.x aggregate. */
    private suspend fun scan(context: String, keep: suspend (String, List<LogEntry>) -> Unit): ExportScan {
        val log = logOf(context)
        val heads = (0 until log.partitions).mapNotNull { partition ->
            log.head(
                partition
            )?.let { partition to it }
        }.toMap()
        val streams = ConcurrentHashMap<AggregateType, AtomicLong>()
        val missing = AtomicLong()
        val problems = ConcurrentHashMap<String, AtomicLong>()
        val firstRefused = ConcurrentHashMap<String, Long>()
        val conflicts = AtomicReference(Conflicts())
        forEachPartition(heads) { partition, head ->
            walk(log, partition, null, head) { page ->
                val missingOf = missingOf(context, page) { conflict -> conflicts.updateAndGet { it + conflict } }
                val byName = missingOf.groupBy { reverter.aggregateOf(it.stream.ref.type)?.source?.name }
                // One with no 9.x aggregate has no 9.x key.
                byName.forEach { (name, entries) -> if (name != null) keep(name, entries) }
                page.forEach { streams.computeIfAbsent(it.stream.ref.type) { AtomicLong() }.incrementAndGet() }
                missing.addAndGet(missingOf.size.toLong())
                // It reads 9.x's revisions of an event the map names none of (NineXEventTarget.revisionsOf).
                blocking {
                    missingOf.forEach { entry ->
                        reverter.problemsOf(entry.stream).forEach { problem ->
                            problems.computeIfAbsent(problem) { AtomicLong() }.incrementAndGet()
                            firstRefused.merge(problem, entry.stream.commitTime, ::minOf)
                        }
                    }
                }
                stopIfAsked(running) {
                    "scanning $context at sequence ${page.last().position.sequence} of partition $partition: " +
                        "a scan records no checkpoint, so the next export scans from the first again"
                }
            }
        }
        val held = conflicts.get()
        return ExportScan(
            context = context,
            heads = heads,
            streams = streams.mapValues { it.value.get() }.toSortedMap(compareBy { it.toString() }),
            missing = missing.get(),
            problems = problems.mapValues { it.value.get() }.toSortedMap(),
            conflicts = held.lines,
            firstRefused = firstRefused.toSortedMap(),
            conflicted = held.streams,
            sharedIds = held.sharedIds,
        )
    }

    /** The key 9.x would hold [entry]'s stream at. */
    private fun keyOf(entry: LogEntry) = NineXStreamKey(entry.stream.ref.id, entry.stream.version)

    /** Writes to 9.x the streams of [scan]'s context it lacks, up to the scan's heads; [scan] must have passed. */
    suspend fun export(scan: ExportScan): ExportProgress {
        check(scan.passed) { "The export scan of ${scan.context} did not pass." }
        val context = scan.context
        val log = logOf(context)
        val startedAt = clock()
        val start = (checkpoints.load().exportOf(context) ?: ExportCheckpoint())
            .let { if (options.restart) ExportCheckpoint() else it }
        save(context) { start }
        val exported = AtomicLong()
        val already = AtomicLong()
        fun report(done: Boolean) = ExportProgress(
            context,
            start.exported + exported.get(),
            start.already + already.get(),
            clock() - startedAt,
            done,
        )
        forEachPartition(scan.heads) { partition, head ->
            walk(log, partition, start.partitions[partition], head) { page ->
                val considered = page.filterNot { staysInV10(context, it) }
                val missing = missingOf(context, considered) {
                    throw MigrationException("${it.line}: 9.x was written since the scan.")
                }
                already.addAndGet((considered.size - missing.size).toLong())
                val written = write(missing)
                exported.addAndGet(written.toLong())
                already.addAndGet((missing.size - written).toLong())
                save(context) { checkpoint ->
                    checkpoint.copy(
                        partitions = checkpoint.partitions + (partition to page.last().position.sequence),
                        exported = checkpoint.exported + written,
                        already = checkpoint.already + considered.size - written,
                    )
                }
                progress(report(done = false))
                stopIfAsked(running) {
                    "$context exported up to the sequence ${page.last().position.sequence} of partition $partition, " +
                        resumes("export", options.restart)
                }
            }
        }
        return report(done = true).also(progress)
    }

    /**
     * Each 9.x aggregate mapped into [scan]'s context, with its stream count now, the instances the map excludes
     * ([MigrationPlan.excludes]) left out, and V10's at the scan. V10 holds none of those: the import passed over them,
     * and a stream V10 wrote at one of their ids is a conflict, at any version.
     */
    suspend fun verify(scan: ExportScan): List<ExportCount> = plan.aggregates.values
        .filter { it.target.context == scan.context }
        .map { aggregate ->
            stopIfAsked(running) {
                "verifying ${scan.context} before ${aggregate.source}: the streams are already exported, so the next " +
                    "export skips what 9.x holds and verifies the counts again"
            }
            val nineX = blocking { target.count(aggregate.source, plan.excludedIds(aggregate.source)) }
            ExportCount(aggregate.source, aggregate.target, scan.streams[aggregate.target] ?: 0, nineX)
        }

    /** Writes [entries] to 9.x; returns how many it wrote, those 9.x now holds otherwise failing the export. */
    private suspend fun write(entries: List<LogEntry>): Int = entries.groupBy {
        checkNotNull(
            reverter.aggregateOf(it.stream.ref.type)
        )
    }
        .entries.sumOf { (aggregate, ofAggregate) ->
            // A revert reads 9.x's revisions of an event the map names none of (NineXEventTarget.revisionsOf).
            val streams = blocking { ofAggregate.map { reverter.revert(it.stream) } }
            val held = blocking { target.insert(aggregate.source, streams) }
            if (held.isNotEmpty()) {
                // Written by a run stopped before its checkpoint, or by 9.x since the scan: only the former is fine.
                val stored = blocking { target.stored(aggregate.source, held) }
                ofAggregate.filter { keyOf(it) in held }.forEach { entry ->
                    conflictOf(aggregate, entry, stored[keyOf(entry)])?.let {
                        throw MigrationException("${it.line}: 9.x was written since the scan.")
                    }
                }
            }
            streams.size - held.size
        }

    /**
     * The entries of [page] whose streams 9.x does not hold; [conflict] gets each 9.x holds otherwise, and each at an id
     * the map excludes ([excludedBeside]), whatever 9.x holds at its version: 9.x kept that instance, maybe without its
     * first versions, and V10, which imported none of it, took its id anew. Entries of [ScheduleJobs.typeOf] hold no
     * fact of 9.x and stay in V10, so they are passed over. Any other entry of a type no single 9.x aggregate maps to
     * is missing: it has no 9.x form to be found in.
     */
    private suspend fun missingOf(
        context: String,
        page: List<LogEntry>,
        conflict: (Conflict) -> Unit,
    ): List<LogEntry> = page.filterNot { staysInV10(context, it) }
        .groupBy { reverter.aggregateOf(it.stream.ref.type) }
        .flatMap { (aggregate, entries) ->
            if (aggregate == null) {
                return@flatMap entries
            }
            val carried = entries.filter { entry ->
                val excluded = excludedBeside(aggregate, entry)
                excluded?.let(conflict)
                excluded == null
            }
            val stored = blocking { target.stored(aggregate.source, carried.map(::keyOf)) }
            carried.filter { entry ->
                val held = stored[keyOf(entry)]
                held?.let { conflictOf(aggregate, entry, it) }?.let(conflict)
                held == null
            }
        }

    /**
     * The conflict of [entry]'s stream with an instance the map excludes, of its own 9.x [aggregate] or of another of
     * the name, which 9.x keeps in the same collection; null when there is none.
     */
    private fun excludedBeside(aggregate: AggregatePlan, entry: LogEntry): Conflict? {
        val by = excluding[aggregate.source.name].orEmpty().filter { plan.excludes(it, entry.stream.ref.id) }
        val why = when {
            by.isEmpty() -> return null
            aggregate.source in by -> "is excluded by the map and cannot be exported to 9.x"
            else -> "has an id the map excludes of ${by.first()}, which 9.x keeps in the same collection"
        }
        return Conflict("${entry.stream.ref} v${entry.stream.version} $why", sharedId = true)
    }

    /** Whether [entry] belongs to [context]'s built-in schedule aggregate, which holds no fact of 9.x and stays in V10. */
    private fun staysInV10(context: String, entry: LogEntry): Boolean =
        entry.stream.ref.type == ScheduleJobs.typeOf(context)

    /**
     * Why [held], what 9.x holds at the key of [entry]'s stream of [aggregate], is not that stream; null when it is. It
     * is another instance's when its tenant or context is another.
     */
    private fun conflictOf(aggregate: AggregatePlan, entry: LogEntry, held: NineXStoredStream?): Conflict? {
        val stream = entry.stream
        if (held == null) {
            return Conflict("${stream.ref} v${stream.version} is not in 9.x", sharedId = false)
        }
        val otherContext = held.context?.takeIf { it != aggregate.source.context }
        val otherInstance = otherContext != null || held.tenantId != stream.ref.tenantId
        if (!otherInstance && held.commandId == stream.commandId) {
            return null
        }
        val where = "of tenant ${held.tenantId}" + otherContext?.let { ", of the context $it" }.orEmpty()
        return Conflict(
            "${stream.ref} v${stream.version} is command ${stream.commandId} in V10 and command ${held.commandId} " +
                "$where in 9.x",
            sharedId = otherInstance,
        )
    }

    private suspend fun forEachPartition(heads: Map<Int, Long>, block: suspend (Int, Long) -> Unit) {
        val permits = Semaphore(options.concurrency)
        coroutineScope {
            heads.map { (partition, head) -> async { permits.withPermit { block(partition, head) } } }.awaitAll()
        }
    }

    /** Reads [partition] after [after] up to [head] a page at a time. */
    private suspend fun walk(
        log: EventLog,
        partition: Int,
        after: Long?,
        head: Long,
        page: suspend (List<LogEntry>) -> Unit,
    ) {
        if (after != null && after >= head) {
            return
        }
        val buffer = ArrayList<LogEntry>(options.pageSize)
        log.tail(partition, after).transformWhile { entry ->
            emit(entry)
            entry.position.sequence < head
        }.collect { entry ->
            buffer += entry
            if (buffer.size == options.pageSize) {
                page(buffer.toList())
                buffer.clear()
            }
        }
        if (buffer.isNotEmpty()) {
            page(buffer.toList())
        }
    }

    private suspend fun save(context: String, change: (ExportCheckpoint) -> ExportCheckpoint) {
        if (!options.dryRun) {
            checkpoints.update { it.withExport(context, change(it.exportOf(context) ?: ExportCheckpoint())) }
        }
    }
}
