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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CachedState
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventLog
import tools.jackson.databind.JsonNode
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * The options of a comparison: [pageSize] snapshots per page, [concurrency] of them at a time, [sample] the percentage
 * of the instances compared (100 for all), and [restart] to compare again from the first instance. [fingerprint] is
 * what the result depends on ([ComparisonFingerprint]); [lookbackMillis] how far before the last comparison started
 * a comparison again reads what 9.x wrote: 9.x nodes' clocks differ from the tool's.
 */
internal data class CompareOptions(
    val pageSize: Int = 500,
    val concurrency: Int = 8,
    val sample: Int = ALL,
    val restart: Boolean = false,
    val fingerprint: String = "",
    val lookbackMillis: Long = 60_000,
) {
    init {
        require(pageSize >= 1) { "A page holds at least one snapshot." }
        require(concurrency >= 1) { "At least one snapshot at a time." }
        require(sample in 1..ALL) { "A sample is 1 to 100 percent of the instances, not $sample." }
        require(lookbackMillis >= 0) { "The look-back window is never negative." }
    }

    /**
     * Whether the instance [id] is in the sample: by the hash of its tenant and id, so every run samples the same
     * instances.
     */
    fun sampled(id: NineXAggregateId): Boolean = sample == ALL || Math.floorMod(id.toString().hashCode(), ALL) < sample

    companion object {
        const val ALL: Int = 100
    }
}

/**
 * Where [StateComparison]'s workers spent their time across a run (#7955): reading 9.x snapshots or change lists
 * ([readNineXMillis]), reading V10 log streams ([readLogMillis]), replaying and diffing states ([compareMillis]), and
 * saving checkpoints ([checkpointMillis]).
 */
internal data class ComparePhases(
    val readNineXMillis: Long = 0,
    val readLogMillis: Long = 0,
    val compareMillis: Long = 0,
    val checkpointMillis: Long = 0,
) {
    fun render(): String =
        "worker time: read 9.x ${seconds(readNineXMillis)}, read log ${seconds(readLogMillis)}, " +
            "compare ${seconds(compareMillis)}, checkpoints ${seconds(checkpointMillis)}"
}

/**
 * The comparison of one 9.x aggregate so far: of its [instances] in the 9.x store, [snapshots] have a 9.x snapshot,
 * [compared] of those were compared (the sample less the [failed], which do not compare: [orFailed]) and [differing]
 * differ, by the [kinds] of difference ([FieldDifference.kind]) with the number of instances that have each. A
 * comparison again gives [changed], the instances changed on either side since the last comparison or found differing
 * or failed then, of which [recompared] had a snapshot in the sample and were compared; [differing], [kinds] and
 * [failed] are then those of every instance. Reports rate ([itemsPerSecond]), share done and ETA when [total] is
 * known, and elapsed time plus [phases] once [done] (#7955).
 */
internal data class ComparisonReport(
    val aggregate: NineXAggregate,
    val instances: Long,
    val snapshots: Long,
    val compared: Long,
    val differing: Long,
    val kinds: Map<String, Long>,
    val done: Boolean,
    val changed: Long? = null,
    val recompared: Long = 0,
    val failed: Long = 0,
    val elapsedMillis: Long = 0,
    val total: Long? = null,
    val handledInRun: Long = if (changed != null) recompared else snapshots,
    val phases: ComparePhases = ComparePhases(),
) {
    /** Whether every instance compared equals its 9.x snapshot. */
    val passed: Boolean get() = differing == 0L

    /** Snapshots (or changed instances in an incremental comparison) handled per second in this run. */
    val itemsPerSecond: Double get() = ratePerSecond(handledInRun, elapsedMillis)

    fun render(): String = buildString {
        if (changed != null) {
            val verb = if (done) "compared again" else "comparing again"
            append("$aggregate $verb: $changed instances changed since the last comparison or differing ")
            append("or failed then, $recompared compared; $differing differ in all")
        } else {
            append("$aggregate${if (done) " compared" else ""}: $snapshots of $instances instances have a 9.x snapshot")
            append(" (${"%.1f".format(Locale.ROOT, snapshots * PERCENT / instances.coerceAtLeast(1))}%), ")
            append("$compared compared, $differing differ")
        }
        if (failed > 0) {
            append(", $failed failed")
        }
        if (kinds.isNotEmpty()) {
            append("; differing fields: ")
            append(kinds.entries.sortedBy { it.key }.joinToString(", ") { "${it.key} (${it.value})" })
        }
        val unit = if (changed != null) "instances" else "snapshots"
        val rate = itemsPerSecond
        append(", ${formatRate(rate, unit)}")
        if (done) {
            append(" in ${seconds(elapsedMillis)}; ${phases.render()}")
        } else {
            val count = if (changed != null) handledInRun else snapshots
            appendProgressEta(count, total ?: changed, rate)
        }
    }

    private companion object {
        const val PERCENT = 100.0
    }
}

/**
 * The state comparison (step 4): each 9.x snapshot of a migrated aggregate against the V10 state rebuilt
 * from the imported log at the snapshot's version, through the aggregate's V10 model.
 *
 * - **What is compared.** The state, by [StateDiff], the 9.x state read through the aggregate's
 *   [AggregateMapping.state]; the deleted mark (`$deleted`); the owner and the space (`$ownerId`, `$spaceId`), the
 *   9.x ones narrowed by the V10 ownership and a missing owner filled as the import holds them
 *   ([AggregatePlan.importedScope]). A version the V10 log does not hold is the
 *   difference `$version`. The 9.x tags the map maps to access attributes ([AggregateMapping.tags]): each against the
 *   attribute V10 derives from the rebuilt state (`$access.<attribute>`), both sides in the stored form.
 * - **Report.** Each instance that differs is printed with its aggregate id, version and fields
 *   ([ComparisonReport.render] sums them up); the share of instances with a snapshot is reported, since an instance
 *   without one cannot be compared.
 * - **Paging and checkpoints.** Snapshots are read [CompareOptions.pageSize] at a time in aggregate id order, compared
 *   [CompareOptions.concurrency] at a time, and the checkpoint ([CompareCheckpoint]) moves after each page, its
 *   counts kept, so a stopped comparison resumes and still reports what it found before. The run's stop signal
 *   ([running]) stops it there.
 * - **Again, only what changed.** A full comparison records, before its first snapshot, where the V10 log has settled
 *   ([EventLog.frontier]), the tool's clock, and the [CompareOptions.fingerprint]; as it goes, the instances that
 *   differ. Once it has completed, `compare` compares again only: the 9.x snapshots taken since, less [CompareOptions.lookbackMillis]
 *   ([NineXSnapshotSource.takenSince]); the instances 9.x committed streams of since, on the commit-time index
 *   ([NineXEventSource.committedSince]); those the V10 log holds entries of after the heads ([changedSince]); and those
 *   found differing. Every other instance compares as it did: one comparison reads the instance's 9.x snapshot, its V10
 *   log up to that version, which only grows, and what the fingerprint holds. Its result then stands for every
 *   instance, and it records where it started, as the full comparison did. It compares the instances in id order, a
 *   page at a time, recording after each where it stands ([AgainCheckpoint]), so one stopped half-way resumes from
 *   there; while more than [MAX_RECORDED] differ or fail it records only at its end. It compares in full instead, saying why,
 *   when the fingerprint changed, more than [MAX_RECORDED]
 *   instances differed, or the 9.x store lacks the commit-time index ([CommitTimeIndexed]).
 *   A comparison stopped half-way resumes only on the inputs it started with; one on another sample, or stopped on
 *   other inputs, starts again from the first instance, saying why ([droppedBecause]).
 * - **An instance that does not compare** goes by the rule of every command ([orFailed]): a V10 state that does not
 *   rebuild, a state that does not compare, or a 9.x snapshot that does not read is printed as `FAILED` with the
 *   reason, counted apart and recorded ([CompareCheckpoint.failedInstances]), and the comparison goes on; the next
 *   one compares it again, and past [MAX_RECORDED] compares in full. A page holding a snapshot that does not read is
 *   read one snapshot at a time, by the ids of the snapshot collection ([pageAfter]). A failure that is not the
 *   instance's ends the run, naming it.
 *
 * The full import of the aggregate must be complete. Nothing is written but the checkpoint.
 */
internal class StateComparison(
    private val snapshots: NineXSnapshotSource,
    private val events: NineXEventSource,
    private val plan: MigrationPlan,
    private val models: MigrationModels,
    private val logOf: suspend (String) -> EventLog,
    private val checkpoints: CheckpointRepository,
    private val options: CompareOptions = CompareOptions(),
    private val report: (String) -> Unit = {},
    private val codec: EventCodec = EventCodec(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val running: () -> Boolean = { true },
) {
    /**
     * Compares the 9.x snapshots of [aggregate] not yet compared, or, once a full comparison has completed, those changed
     * since; the report of every instance.
     */
    suspend fun compare(aggregate: NineXAggregate): ComparisonReport {
        val aggregatePlan = plan.of(aggregate)
        if (checkpoints.load().of(aggregate)?.completed != true) {
            throw MigrationException("The full import of $aggregate has not completed: run the import before compare.")
        }
        val startedAt = clock()
        val stats = PhaseStats()
        val log = logOf(aggregatePlan.target.context)
        val target = Target(aggregatePlan, models.of(aggregatePlan), Kernel(log, codec), log)
        val instances = blocking { snapshots.instances(aggregate) }
        val saved = checkpoints.load().comparisonOf(aggregate)?.takeUnless { options.restart }?.let { saved ->
            val dropped = droppedBecause(saved) ?: return@let saved
            report("$aggregate is compared in full again from the first instance: $dropped.")
            null
        }
        if (saved?.completed == true) {
            againFrom(aggregate, saved)?.let { from ->
                again(target, instances, saved, from, startedAt, stats)?.let { return it.also { report(it.render()) } }
            }
        }
        val total = blocking { snapshots.count(aggregate) }
        var handledInRun = 0L
        var checkpoint = saved?.takeUnless { it.completed } ?: started(log).let { since ->
            CompareCheckpoint(sample = options.sample, since = since, differs = emptyMap())
        }
        val permits = Semaphore(options.concurrency)
        while (!checkpoint.completed) {
            val page = timedPhase(stats.readNineX) { pageAfter(aggregate, checkpoint.after) }
            checkpoint = if (page.last == null) {
                checkpoint.copy(completed = true)
            } else {
                handledInRun += page.reads.size
                comparedPage(target, page, permits, checkpoint, stats)
            }
            timedPhase(stats.checkpoint) { checkpoints.update { it.with(aggregate, checkpoint) } }
            if (!checkpoint.completed) {
                report(
                    reportOf(aggregate, instances, checkpoint, clock() - startedAt, total, handledInRun, stats.phases())
                        .render(),
                )
                stopIfAsked(running) {
                    "$aggregate compared up to ${checkpoint.after}, ${resumes("compare", options.restart)}"
                }
            }
        }
        return reportOf(aggregate, instances, checkpoint, clock() - startedAt, total, handledInRun, stats.phases())
            .also { report(it.render()) }
    }

    /** [checkpoint] moved past [page], its snapshots in the sample compared [CompareOptions.concurrency] at a time. */
    private suspend fun comparedPage(
        target: Target,
        page: Page,
        permits: Semaphore,
        checkpoint: CompareCheckpoint,
        stats: PhaseStats,
    ): CompareCheckpoint {
        // An instance the map excludes has no V10 state to compare.
        val sampled = page.reads.filter {
            !plan.excludes(target.plan.source, it.id.id) && options.sampled(it.id)
        }
        val outcomes = coroutineScope {
            sampled.map { read ->
                async { permits.withPermit { read.id.id to compare(target, read, stats) } }
            }.awaitAll()
        }
        val failed = outcomes.filter { it.second == null }.map { it.first }
        val differences = outcomes.mapNotNull { (id, found) -> found?.takeIf { it.isNotEmpty() }?.let { id to it } }
        val kinds = differences.flatMap { (_, found) -> kindsOf(found) }
            .fold(checkpoint.kinds) { counts, kind -> counts + (kind to (counts[kind] ?: 0) + 1) }
        return checkpoint.copy(
            after = page.last,
            snapshots = checkpoint.snapshots + page.reads.size,
            compared = checkpoint.compared + sampled.size - failed.size,
            differing = checkpoint.differing + differences.size,
            kinds = kinds,
            differs = checkpoint.differs?.plus(differences.associate { (id, found) -> id to kindsOf(found) })
                ?.takeIf { it.size <= MAX_RECORDED },
            failed = checkpoint.failed + failed.size,
            failedInstances = checkpoint.failedInstances.recording(failed),
        )
    }

    /**
     * The walk's page of [aggregate] after [after]: its next [CompareOptions.pageSize] 9.x snapshots. When one of them
     * does not read, the same snapshots read one by one, by the ids of the snapshot collection alone
     * ([NineXSnapshotSource.ids]), so that one that does not read fails alone ([compare]): each id once, as a snapshot
     * is keyed by its id, and only ids after [after]'s.
     */
    private suspend fun pageAfter(aggregate: NineXAggregate, after: NineXAggregateId?): Page = try {
        val page = blocking { snapshots.snapshots(aggregate, after, options.pageSize) }
        Page(page.map { Read(it.aggregateId, Result.success(it)) }, page.lastOrNull()?.aggregateId)
    } catch (unreadable: MigrationException) {
        val ids = blocking { snapshots.ids(aggregate, after, options.pageSize) }
        if (ids.isEmpty()) {
            throw unreadable
        }
        Page(ids.mapNotNull { read(aggregate, it) }, ids.last())
    }

    /**
     * What the 9.x store holds of [aggregate]'s instance [id]: its snapshot, or why it does not read (a
     * [MigrationException], the instance's); null when none. Any other failure of the read is the run's ([orFailed]).
     */
    private suspend fun read(aggregate: NineXAggregate, id: NineXAggregateId): Read? =
        orFailed({ "the 9.x snapshot ${id.id} of $aggregate" }, report) {
            try {
                blocking { snapshots.snapshot(aggregate, id.id) }?.let { Read(it.aggregateId, Result.success(it)) }
            } catch (unreadable: MigrationException) {
                Read(id, Result.failure(unreadable))
            }
        }

    /**
     * Where the completed comparison [saved] of [aggregate] compares again from, with the instances it found differing;
     * or null when it compares in full, which is reported with the reason.
     */
    private suspend fun againFrom(aggregate: NineXAggregate, saved: CompareCheckpoint): AgainFrom? {
        val since = saved.since
        val recorded = saved.differs
        val failed = saved.failedInstances
        val inFull = when {
            since.fingerprint != options.fingerprint -> "$INPUTS_CHANGED since the last comparison"

            recorded == null -> "more than $MAX_RECORDED instances differed, too many to record"
            failed == null -> "more than $MAX_RECORDED instances failed, too many to record, or $NUL_UNRECORDED"

            unindexed(aggregate) ->
                "the 9.x store has no commit-time index to read what 9.x committed since (the tail creates it)"

            else -> return AgainFrom(since, recorded, failed)
        }
        report("$aggregate is compared in full again: $inFull.")
        return null
    }

    /**
     * Why the saved comparison [saved] does not stand for this one, which then starts again from the first instance;
     * null when it does. Another sample drops it whether it completed or not. One stopped half-way stands only for the
     * inputs it started with, its fingerprint. What a completed one stands for, [againFrom] says.
     */
    private fun droppedBecause(saved: CompareCheckpoint): String? {
        val since = saved.since
        return when {
            saved.sample != options.sample -> "the sample changed from ${saved.sample}% to ${options.sample}%"
            saved.completed -> null
            since.fingerprint != options.fingerprint -> "$INPUTS_CHANGED since it stopped"
            else -> null
        }
    }

    /** Whether the 9.x store lacks the commit-time index [aggregate]'s comparison again reads what 9.x committed by. */
    private suspend fun unindexed(aggregate: NineXAggregate): Boolean = blocking {
        (events as? CommitTimeIndexed)?.missingCommitTimeIndexes(listOf(aggregate)).orEmpty().isNotEmpty()
    }

    /** Where a comparison on [log] starts: its frontiers, then the tool's clock, and the options' fingerprint. */
    private suspend fun started(log: EventLog): ComparisonStart =
        log.frontiers().let { heads -> ComparisonStart(heads, clock(), options.fingerprint) }

    /**
     * Compares again the instances of [saved]'s aggregate changed on either side since it started ([AgainFrom.since]),
     * those it found differing and those that failed, a page at a time in id order, recording after each where it
     * stands ([AgainCheckpoint]: a comparison again stopped half-way resumes from there, with where it started); then
     * records where this comparison started, what differs now and what fails; null, which is reported, when a 9.x
     * snapshot taken since does not read, and it compares in full.
     */
    private suspend fun again(
        target: Target,
        instances: Long,
        saved: CompareCheckpoint,
        from: AgainFrom,
        startedAt: Long,
        stats: PhaseStats,
    ): ComparisonReport? {
        val aggregate = target.plan.source
        val resumed = saved.again
        val start = resumed?.start ?: started(target.log)
        val since = from.since.at - options.lookbackMillis
        val taken = try {
            timedPhase(stats.readNineX) { takenSince(aggregate, since) }
        } catch (unreadable: MigrationException) {
            report(
                "$aggregate is compared in full again: a 9.x snapshot taken since does not read: " +
                    reasonOf(unreadable),
            )
            return null
        }
        val changed = timedPhase(stats.readNineX) { changedOf(target, taken, since, from) }
        var at = resumed ?: AgainCheckpoint(start, differs = from.differs, failed = from.failed)
        val pages = changed.filter { id -> at.after.let { it == null || id > it } }.chunked(options.pageSize)
        var handledInRun = 0L
        // Where a run stopped resumes: the last page recorded, none past MAX_RECORDED differing or failed instances.
        var recorded = resumed?.after
        pages.forEachIndexed { index, page ->
            at = comparedAgain(target, page, at, stats)
            handledInRun += page.size
            if (index < pages.lastIndex) {
                if (at.recordable()) {
                    timedPhase(stats.checkpoint) { checkpoints.update { it.with(aggregate, saved.copy(again = at)) } }
                    recorded = at.after
                }
                report(
                    againReport(
                        aggregate,
                        instances,
                        saved,
                        changed.size.toLong(),
                        at,
                        done = false,
                        clock() - startedAt,
                        handledInRun,
                        stats,
                    ).render(),
                )
                stopIfAsked(running) { againStopped(aggregate, at.after, recorded) }
            }
        }
        return completeAgain(
            aggregate,
            instances,
            saved,
            changed.size.toLong(),
            at,
            start,
            clock() - startedAt,
            handledInRun,
            stats,
        )
    }

    @Suppress("LongParameterList")
    private suspend fun completeAgain(
        aggregate: NineXAggregate,
        instances: Long,
        saved: CompareCheckpoint,
        changed: Long,
        at: AgainCheckpoint,
        start: ComparisonStart,
        elapsedMillis: Long,
        handledInRun: Long,
        stats: PhaseStats,
    ): ComparisonReport {
        val updated = saved.copy(
            differing = at.differs.size.toLong(),
            kinds = kindsCountOf(at.differs),
            since = start,
            differs = at.differs.takeIf { found -> found.size <= MAX_RECORDED },
            failed = at.failed.size.toLong(),
            failedInstances = emptyList<String>().recording(at.failed),
            again = null,
        )
        timedPhase(stats.checkpoint) { checkpoints.update { it.with(aggregate, updated) } }
        return againReport(aggregate, instances, saved, changed, at, true, elapsedMillis, handledInRun, stats)
    }

    private fun kindsCountOf(differs: Map<String, List<String>>): Map<String, Long> =
        differs.values.flatten().groupingBy { it }.eachCount().mapValues { it.value.toLong() }

    @Suppress("LongParameterList")
    private fun againReport(
        aggregate: NineXAggregate,
        instances: Long,
        saved: CompareCheckpoint,
        changed: Long,
        at: AgainCheckpoint,
        done: Boolean,
        elapsedMillis: Long,
        handledInRun: Long,
        stats: PhaseStats,
    ): ComparisonReport = ComparisonReport(
        aggregate = aggregate,
        instances = instances,
        snapshots = saved.snapshots,
        compared = saved.compared,
        differing = at.differs.size.toLong(),
        kinds = kindsCountOf(at.differs),
        done = done,
        changed = changed,
        recompared = at.recompared,
        failed = at.failed.size.toLong(),
        elapsedMillis = elapsedMillis,
        total = changed,
        handledInRun = handledInRun,
        phases = stats.phases(),
    )

    /**
     * The ids, in order, of [target]'s instances a comparison again from [from] compares: those [taken] or committed in
     * 9.x since [since], those the log changed after [from]'s start up to its heads now, and those found differing or
     * failed; less those the map excludes.
     */
    private suspend fun changedOf(
        target: Target,
        taken: Set<String>,
        since: Long,
        from: AgainFrom,
    ): List<String> {
        val aggregate = target.plan.source
        val ids = LinkedHashSet(taken)
        ids += committedSince(aggregate, since)
        // Up to the heads now, read through: the start records frontiers, below which nothing lands later (#8429).
        target.log.changedSince(target.plan.target, from.since.heads, target.log.heads()).forEach { ids += it.id }
        ids += from.differs.keys
        ids += from.failed
        return ids.filterNot { plan.excludes(aggregate, it) }.sorted()
    }

    /**
     * [at] moved past [page], its instances compared again, [CompareOptions.concurrency] at a time, what they differ in
     * or fail kept: each by its 9.x snapshot, read now, a page at a time, so nothing of a snapshot outlives its page
     * (#9851). One without a 9.x snapshot, or out of the sample, is left out; one whose snapshot does not read has no
     * tenant to sample it by, and is named whatever the sample.
     */
    private suspend fun comparedAgain(
        target: Target,
        page: List<String>,
        at: AgainCheckpoint,
        stats: PhaseStats,
    ): AgainCheckpoint {
        val permits = Semaphore(options.concurrency)
        val compared = coroutineScope {
            page.map { id ->
                async {
                    permits.withPermit {
                        val read = timedPhase(stats.readNineX) { read(target.plan.source, NineXAggregateId(id, "")) }
                        read?.takeIf { it.snapshot.isFailure || options.sampled(it.id) }
                            ?.let { id to compare(target, it, stats) }
                    }
                }
            }.awaitAll()
        }.filterNotNull()
        return at.copy(
            after = page.last(),
            recompared = at.recompared + compared.size,
            differs = at.differs - page.toSet() + compared.mapNotNull { (id, found) ->
                found?.takeIf { it.isNotEmpty() }?.let { id to kindsOf(it) }
            },
            failed = at.failed - page.toSet() + compared.filter { it.second == null }.map { it.first },
        )
    }

    /**
     * The aggregate ids of [aggregate]'s 9.x snapshots taken at or after [from], but those the map excludes: the ids
     * alone, each page's snapshots let go once read, and read again by id when compared ([comparedAgain], #9851).
     */
    private suspend fun takenSince(aggregate: NineXAggregate, from: Long): Set<String> {
        val taken = LinkedHashSet<String>()
        val excluded = plan.excludedIds(aggregate)
        var after: String? = null
        while (true) {
            val page = blocking { snapshots.takenSince(aggregate, from, after, options.pageSize, excluded) }
            if (page.isEmpty()) return taken
            page.forEach { taken += it.aggregateId.id }
            after = page.last().aggregateId.id
        }
    }

    /** The ids of [aggregate]'s instances 9.x committed streams of at or after [from]. */
    private suspend fun committedSince(aggregate: NineXAggregate, from: Long): Set<String> {
        val ids = LinkedHashSet<String>()
        var after: NineXPosition? = null
        while (true) {
            val page = blocking { events.committedSince(aggregate, from, after, options.pageSize) }
            if (page.isEmpty()) {
                return ids
            }
            page.forEach { ids += it.aggregateId.id }
            after = page.last().let { NineXPosition(it.createTime, it.id) }
        }
    }

    private fun kindsOf(differences: List<FieldDifference>): List<String> = differences.map { it.kind }.distinct()

    /**
     * The differences of [read]'s snapshot from the V10 state at its version, empty when equal; null when the instance
     * fails ([orFailed]): its 9.x snapshot does not read, its V10 state does not rebuild (an event the model does not
     * read, or a sourcing or an upgrade function that fails, as the kernel reports it), the state does not compare, its
     * 9.x id has no V10 ref (a blank tenant), or the V10 log refuses its record. That is [report]ed and leaves the
     * instance not compared, as the snapshot writing answers it. Any other failure of the log ends the run, naming the
     * instance.
     */
    private suspend fun compare(target: Target, read: Read, stats: PhaseStats): List<FieldDifference>? {
        val snapshot = read.snapshot.getOrElse { unreadable ->
            // Named by its aggregate id alone, which keys a 9.x snapshot: a comparison again reads it by that id.
            report("FAILED the 9.x snapshot ${read.id.id} of ${target.plan.source}: ${reasonOf(unreadable)}")
            return null
        }
        // Named by its 9.x id until its V10 ref is built.
        var subject = "the 9.x instance ${snapshot.aggregate}/${snapshot.aggregateId} v${snapshot.version}"
        return orFailed({ subject }, report) {
            val ref = instance { target.plan.target.ref(snapshot.aggregateId.tenantId, snapshot.aggregateId.id) }
            subject = "$ref, $subject"
            differencesAt(target, ref, snapshot, stats)
        }
    }

    /** [compare] of [snapshot], the instance [ref]. */
    private suspend fun differencesAt(
        target: Target,
        ref: AggregateRef,
        snapshot: NineXSnapshot,
        stats: PhaseStats,
    ): List<FieldDifference> {
        val streams = timedPhase(stats.readLog) { record { target.log.read(ref, 1, snapshot.version).toList() } }
        val differences = timedPhase(stats.compare) {
            instance {
                val rebuilt = streams.takeIf { it.lastOrNull()?.version == snapshot.version }
                    ?.let { target.kernel.replayed(target.model, ref, it) }
                if (rebuilt == null) {
                    listOf(FieldDifference(VERSION, node(snapshot.version), streams.lastOrNull()?.version?.let(::node)))
                } else {
                    differencesOf(target.plan, snapshot, rebuilt) + accessDifferences(target, snapshot, rebuilt)
                }
            }
        }
        if (differences.isNotEmpty()) {
            report(
                "DIFFERS ${snapshot.aggregate} ${snapshot.aggregateId} v${snapshot.version}: " +
                    differences.joinToString("; ") { it.render() },
            )
        }
        return differences
    }

    private fun differencesOf(plan: AggregatePlan, snapshot: NineXSnapshot, rebuilt: CachedState): List<FieldDifference> {
        // The owner as the import holds it: filled with the id when the map fills a missing one.
        val recorded =
            plan.ownership.scopeOf(Scope(snapshot.ownerId.ifBlank { null }, snapshot.spaceId.ifBlank { null }))
        val scope = plan.importedScope(snapshot.aggregateId.id, recorded)
        val metadata = listOf(
            Triple(DELETED, node(snapshot.deleted), node(rebuilt.deleted)),
            Triple(OWNER_ID, node(scope.ownerId), node(rebuilt.scope.ownerId)),
            Triple(SPACE_ID, node(scope.spaceId), node(rebuilt.scope.spaceId)),
        ).filter { (_, nineX, v10) -> nineX != v10 }.map { (path, nineX, v10) ->
            FieldDifference(path, nineX.takeUnless { it.isNull }, v10.takeUnless { it.isNull })
        }
        // A 9.x tag became an access attribute, a field of the V10 state 9.x held as metadata: $access compares it.
        val attributes = plan.mapping.tags.mapNotNull { it.to }
        val state = plan.mapping.state.let { it.copy(ignore = it.ignore + attributes) }
        return metadata + StateDiff.diff(snapshot.state, codec.stateTree(rebuilt.state), state)
    }

    /**
     * The differences of [snapshot]'s 9.x tags from [rebuilt]'s access attributes (`$access.<attribute>`), for the keys
     * [AggregateMapping.tags] maps: each side the same way, the 9.x values converted as the import converts them
     * ([TagValues]), then both in the stored form ([AccessValues]), so the order of a multiple attribute's values, or a
     * key 9.x left absent where V10 holds none, is no difference. An attribute the Manifest does not declare is the
     * check's problem, not compared.
     */
    private fun accessDifferences(
        target: Target,
        snapshot: NineXSnapshot,
        rebuilt: CachedState
    ): List<FieldDifference> {
        val tags = target.plan.mapping.tags.filter { it.to != null }
        if (tags.isEmpty()) {
            return emptyList()
        }
        val v10 = AccessValues.normalized(target.model.accessOf(rebuilt.state))
        return tags.mapNotNull { tag ->
            val name = tag.to!!
            val attribute = target.plan.accessOf(name) ?: return@mapNotNull null
            val values = snapshot.tags[tag.key]
            val nineX = try {
                AccessValues.normalized(mapOf(name to TagValues.valueOf(attribute, values)))[name]
            } catch (_: TagValueException) {
                values
            }
            FieldDifference("$ACCESS.$name", nineX?.let(::node), v10[name]?.let(::node)).takeIf { nineX != v10[name] }
        }
    }

    private fun reportOf(
        aggregate: NineXAggregate,
        instances: Long,
        checkpoint: CompareCheckpoint,
        elapsedMillis: Long,
        total: Long?,
        handledInRun: Long,
        phases: ComparePhases,
    ) = ComparisonReport(
        aggregate = aggregate,
        instances = instances,
        snapshots = checkpoint.snapshots,
        compared = checkpoint.compared,
        differing = checkpoint.differing,
        kinds = checkpoint.kinds,
        done = checkpoint.completed,
        failed = checkpoint.failed,
        elapsedMillis = elapsedMillis,
        total = total,
        handledInRun = handledInRun,
        phases = phases,
    )

    private class PhaseStats {
        val readNineX = AtomicLong()
        val readLog = AtomicLong()
        val compare = AtomicLong()
        val checkpoint = AtomicLong()

        fun phases(): ComparePhases = ComparePhases(
            readNineXMillis = readNineX.get() / NANOS_PER_MILLI,
            readLogMillis = readLog.get() / NANOS_PER_MILLI,
            compareMillis = compare.get() / NANOS_PER_MILLI,
            checkpointMillis = checkpoint.get() / NANOS_PER_MILLI,
        )
    }

    private fun node(value: Any?): JsonNode =
        value?.let { WowJson.mapper.valueToTree<JsonNode>(it) } ?: WowJson.mapper.nodeFactory.nullNode()

    /** What one aggregate's states are rebuilt from and compared with: its plan, its V10 model and its log. */
    private class Target(val plan: AggregatePlan, val model: AggregateModel<Any>, val kernel: Kernel, val log: EventLog)

    /** What a page of the walk read of each instance it holds, [reads], and the last instance it ends at. */
    private class Page(val reads: List<Read>, val last: NineXAggregateId?)

    /** The 9.x snapshot of the instance [id], or why it does not read. */
    private class Read(val id: NineXAggregateId, val snapshot: Result<NineXSnapshot>)

    /** Where a completed comparison compares again from ([since]), with the instances it found differing and failed. */
    private class AgainFrom(
        val since: ComparisonStart,
        val differs: Map<String, List<String>>,
        val failed: List<String>,
    )

    companion object {
        /**
         * The most differing instances a comparison records, by id, to compare them again: the checkpoint is written
         * after every page, so a comparison that finds more compares in full the next time.
         */
        const val MAX_RECORDED: Int = 1000
        private const val VERSION = "\$version"
        private const val DELETED = "\$deleted"
        private const val OWNER_ID = "\$ownerId"
        private const val SPACE_ID = "\$spaceId"
        const val ACCESS = "\$access"

        /** What a comparison's fingerprint holds, the inputs whose change makes an earlier result not stand. */
        private const val INPUTS_CHANGED =
            "the map, a Manifest, the classpath (the V10 models), the sample, the time zone or the tool changed"
    }
}
