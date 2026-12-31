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
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.lastOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import me.ahoo.wow.spi.log.EventLog
import java.time.Instant

/**
 * How [ImportCoverage] runs: [pageSize] streams read at once, [concurrency] instances looked up in the log at a time;
 * [lookbackMillis] is the tail's, read again before where the last check ended; [marginMillis] is how far before the
 * tail's checkpoint the check ends (the final pass's look-back); [restart] checks again from the full import's start;
 * [maxTailAgeMillis] is how recent the tail's last pass must be for it to follow 9.x still, as the final pass asks.
 */
internal data class CoverageOptions(
    val pageSize: Int = 500,
    val concurrency: Int = 8,
    val lookbackMillis: Long = 300_000,
    val marginMillis: Long = 60_000,
    val restart: Boolean = false,
    val maxTailAgeMillis: Long = 600_000,
) {
    init {
        require(pageSize in 1..ImportOptions.MAX_PAGE_SIZE) {
            "A page holds 1 to ${ImportOptions.MAX_PAGE_SIZE} streams, not $pageSize."
        }
        require(concurrency >= 1) { "At least one instance at a time." }
        require(lookbackMillis >= 0) { "The look-back window is never negative." }
        require(marginMillis >= 0) { "The margin is never negative." }
    }
}

/**
 * What the check of [aggregate]'s import found: the streams 9.x committed from [from] to [to] (commit times; null
 * when there was nothing to check, for the reason [unchecked]), of [instances] instances, of which [missing] have their
 * latest stream there missing from the log.
 */
internal data class CoverageReport(
    val aggregate: NineXAggregate,
    val from: Long? = null,
    val to: Long? = null,
    val streams: Long = 0,
    val instances: Long = 0,
    val missing: Long = 0,
    val unchecked: String? = null,
) {
    val passed: Boolean
        get() = missing == 0L

    fun render(): String = when {
        unchecked != null -> "$aggregate imported streams not checked: $unchecked"
        else ->
            "$aggregate imported streams checked: $streams streams 9.x committed from ${Instant.ofEpochMilli(from!!)} " +
                "to ${Instant.ofEpochMilli(to!!)}, of $instances instances; " +
                if (passed) "the log holds the latest of each" else "$missing of them are missing from the log"
    }
}

/**
 * The check `compare` makes of the import itself: the log holds every stream 9.x committed since the full import of
 * an aggregate started, by version and command.
 *
 * The state comparison ([StateComparison]) rebuilds V10 at each 9.x snapshot's version, so it cannot see a stream
 * missing after the instance's latest 9.x snapshot: with 9.x's `version_offset` snapshot strategy, before 9.x writes
 * the snapshot, or for an instance without one. This check reads the streams themselves, by commit time on the tail's
 * index, from the full import's start (less the tail's look-back) to [CoverageOptions.marginMillis] before the tail's
 * checkpoint: what the tail has gone past for good, which during the dual run excludes the streams it may still be
 * reading. For each instance of a page it looks up the latest stream in the log (one read, as the tail's duplicate
 * check), and reports each one missing as a `MISSING` line.
 *
 * Its position is kept in its own checkpoint ([CoverageCheckpoint]) when nothing is missing, so the
 * next check reads only what 9.x committed since, less the look-back: the cut-over's `compare` costs what the dual
 * run's writes cost since the last one. A check that finds a stream missing reads the same streams again next time.
 * An aggregate no tail follows, as none ran or its last pass ended more than [CoverageOptions.maxTailAgeMillis] ago, is
 * checked up to the last stream 9.x holds, in one read of the store that needs no index, and keeps no position: 9.x may
 * have served on or again since (#10402).
 */
internal class ImportCoverage(
    private val source: NineXEventSource,
    private val plan: MigrationPlan,
    private val logOf: suspend (String) -> EventLog,
    private val checkpoints: CheckpointRepository,
    private val options: CoverageOptions = CoverageOptions(),
    private val report: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val running: () -> Boolean = { true },
) {
    /** Checks that the log holds the streams 9.x committed to [aggregate] since its full import started. */
    suspend fun check(aggregate: NineXAggregate): CoverageReport {
        val saved = checkpoints.load()
        val checkpoint = checkNotNull(saved.of(aggregate)) { "compare needs the import first" }
        val now = clock()
        // A coverage position later than the clock came from an earlier version that followed a future-stamped tail.
        val checked = saved.coverageOf(aggregate)?.checkedTo?.takeUnless { options.restart || it > now }
        val from = (checked ?: checkpoint.startedAt) - options.lookbackMillis
        val tailedAt = checkpoint.tailedAt ?: 0
        val tailedTo = checkpoint.tailedTo?.takeIf { it <= tailedAt }
        if (tailedTo == null || now - tailedAt > options.maxTailAgeMillis) {
            return checkToEnd(aggregate, from)
        }
        val to = tailedTo - options.marginMillis
        if (to < from) {
            val unchecked = "the tail's checkpoint is within ${options.marginMillis} ms of where the check starts"
            return CoverageReport(aggregate, unchecked = unchecked).also { report(it.render()) }
        }
        val log = logOf(plan.of(aggregate).target.context)
        val (streams, latest) = collectLatest(aggregate, from, to)
        val missing = checkLatest(aggregate, log, from, latest.values)
        if (missing.isEmpty()) {
            checkpoints.update { it.with(aggregate, CoverageCheckpoint(to)) }
        }
        return CoverageReport(
            aggregate,
            from,
            to,
            streams,
            latest.size.toLong(),
            missing.size.toLong(),
        ).also { report(it.render()) }
    }

    /** Checks that the log holds every stream 9.x committed to [aggregate] since [from]. */
    private suspend fun checkToEnd(aggregate: NineXAggregate, from: Long): CoverageReport {
        val changed = blocking { source.changedSince(aggregate, from, plan.excludedIds(aggregate)) }.values
        val latest = changed.map { it.latest }
        val missing = checkLatest(aggregate, logOf(plan.of(aggregate).target.context), from, latest)
        return CoverageReport(
            aggregate,
            from,
            maxOf(from, latest.maxOfOrNull { it.createTime } ?: from),
            changed.sumOf { it.streams },
            latest.size.toLong(),
            missing.size.toLong(),
        ).also { report(it.render()) }
    }

    /**
     * Collects the latest stream of each non-excluded instance across every page in `[from, to]`, by its keys
     * ([LatestStream]): a page's streams, their events' bodies with them, are let go once it is read (#9851).
     */
    private suspend fun collectLatest(
        aggregate: NineXAggregate,
        from: Long,
        to: Long,
    ): Pair<Long, Map<NineXAggregateId, LatestStream>> {
        val excluded = plan.excludedIds(aggregate)
        val latest = LinkedHashMap<NineXAggregateId, LatestStream>()
        fun keep(stream: NineXStream) {
            val held = latest[stream.aggregateId]
            if (held == null || stream.version >= held.version) {
                latest[stream.aggregateId] = LatestStream(stream)
            }
        }
        val unplaced = blocking { source.unplaced(aggregate, options.pageSize, excluded) }
            .filter { it.createTime <= to }.associateBy { it.id }
        unplaced.values.forEach(::keep)
        var streams = unplaced.size.toLong()
        var after: NineXPosition? = null
        while (true) {
            val read = blocking { source.committedSince(aggregate, from, after, options.pageSize, null, excluded) }
            val page = read.takeWhile { it.createTime <= to }
            if (page.isEmpty()) {
                break
            }
            streams += page.count { it.id !in unplaced }
            page.forEach(::keep)
            if (page.size < read.size || read.size < options.pageSize) {
                break
            }
            after = page.last().position
            stopIfAsked(running) {
                "the check of $aggregate's imported streams at ${Instant.ofEpochMilli(after.createTime)}: it records " +
                    "where it read only once it completes, so the next compare checks them again from " +
                    Instant.ofEpochMilli(from)
            }
        }
        return streams to latest
    }

    /** Checks each instance's latest stream in [latest] against [log] in page-sized batches, honouring [running]. */
    private suspend fun checkLatest(
        aggregate: NineXAggregate,
        log: EventLog,
        from: Long,
        latest: Collection<LatestStream>,
    ): Set<NineXAggregateId> {
        val missing = HashSet<NineXAggregateId>()
        val batches = latest.chunked(options.pageSize)
        batches.forEachIndexed { index, batch ->
            missingOf(aggregate, log, batch).forEach { (id, line) ->
                report(line)
                missing += id
            }
            if (index + 1 < batches.size) {
                stopIfAsked(running) {
                    "checking the latest streams of $aggregate in the log: it records where it read only once it " +
                        "completes, so the next compare checks them again from ${Instant.ofEpochMilli(from)}"
                }
            }
        }
        return missing
    }

    /**
     * The `MISSING` line of each of [latest] the log does not hold, by its instance, [ImportCoverage]'s concurrency at
     * a time.
     */
    private suspend fun missingOf(
        aggregate: NineXAggregate,
        log: EventLog,
        latest: List<LatestStream>,
    ): List<Pair<NineXAggregateId, String>> {
        val target = plan.of(aggregate).target
        val permits = Semaphore(options.concurrency)
        return coroutineScope {
            latest.map { stream ->
                async {
                    permits.withPermit {
                        val ref = target.ref(stream.aggregateId.tenantId, stream.aggregateId.id)
                        val held = log.read(ref, stream.version, stream.version).firstOrNull()
                        when {
                            held?.commandId == stream.commandId -> null
                            held != null -> "another command, ${held.commandId}, at v${stream.version}"
                            else -> log.read(ref, 1, stream.version).lastOrNull()?.let { "v${it.version}" }
                                ?: "none of its versions"
                        }?.let { holds ->
                            stream.aggregateId to "MISSING $aggregate ${stream.aggregateId} v${stream.version}: 9.x " +
                                "stream ${stream.id} (command ${stream.commandId}), committed at " +
                                "${Instant.ofEpochMilli(stream.createTime)}, is not in the log, which holds $holds"
                        }
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }
}

/**
 * What the coverage check keeps of an instance's latest 9.x stream ([ImportCoverage]): its keys, which the log is asked
 * by and a `MISSING` line names, without its events.
 */
internal data class LatestStream(
    val id: String,
    val aggregateId: NineXAggregateId,
    val commandId: String,
    val version: Int,
    val createTime: Long,
) {
    constructor(stream: NineXStream) : this(
        stream.id,
        stream.aggregateId,
        stream.commandId,
        stream.version,
        stream.createTime,
    )
}
