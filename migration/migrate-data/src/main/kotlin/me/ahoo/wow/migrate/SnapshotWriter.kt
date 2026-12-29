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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.runtime.access.AccessSchema
import me.ahoo.wow.runtime.access.AccessStampOptions
import me.ahoo.wow.runtime.access.stampAllIn
import me.ahoo.wow.runtime.snapshot.snapshotAccess
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalk.Companion.IMPORTING
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.subscription.CheckpointStore
import java.util.concurrent.atomic.AtomicLong

/**
 * Writes the V10 snapshot of every imported instance (step 5), so the V10 service loads the aggregates
 * without replaying their logs from the first stream: each instance's V10 log replayed through the aggregate's V10
 * model ([Kernel.replayed]), written as the snapshot of the log's last version into the context's snapshot store, on
 * the same backend as the log. The snapshot is the one the V10 snapshot subscription would write: the state, the
 * scope, the deleted mark and schedules, the commit times and the operators of the first and the last stream.
 *
 * - **Stamped.** The instance's streams get the access attributes of the state it rebuilt, as of the log's last version
 *   ([AccessStamps.stamp]), as the V10 nodes' access walk would stamp them, so an events query under an access policy
 *   reads the imported history once V10 serves. The stamps of a page of instances are written together
 *   ([AccessStamps.stampAll]); a catch-up writes every changed instance at once, as before, and their stamps together a
 *   page's worth at a time, as they come. A stream stamped as of a later version keeps its attributes, and one
 *   appended since is stamped by the next catch-up. A type every 9.x aggregate mapped to it stamped without a failure
 *   has its walk recorded as completed ([recordWalks]): the nodes do not walk it again when they start or are
 *   activated.
 * - **Incomplete where a field is not read.** A state computed without a field of its events, as no class of the model
 *   reads it, is written all the same, pending a rebuild, and the run warns of it ([IncompleteSnapshots]). For a type
 *   that declares access attributes, none are derived of it or stamped ([snapshotAccess]), and the walk stays open.
 * - **Idempotent.** [SnapshotStore.save] writes no snapshot of a version the store already holds, so a run again
 *   skips them; a snapshot written since at a higher version stays.
 * - **Checkpointed.** Instances are walked as the import walks them ([NineXEventSource.aggregateIds]), a page of
 *   [ImportOptions.pageSize] at a time, [ImportOptions.concurrency] at a time, and the checkpoint
 *   ([SnapshotCheckpoint]) moves after each page; [ImportOptions.restart] walks every instance again. An instance the
 *   map excludes ([MigrationPlan.excludes]) has no history in the V10 log, and is passed over.
 * - **Caught up.** A walk records where the V10 log has settled, by partition ([EventLog.frontier]), before its first
 *   instance: an append in flight may still land below a head (#8429). Once it has completed, a run catches up instead:
 *   it reads the log's entries after them, up to the heads it reads first, writes the snapshot of each instance of the
 *   aggregate they hold, as the walk does, and records the heads it read through, below which nothing lands any more.
 *   So the snapshots written during the dual-run need, at the cut-over, only the instances the log changed since. An
 *   instance whose log did not change has the history its snapshot was written from: the log only grows. A model
 *   change between two runs is not covered, by the walk as by the catch-up, as [SnapshotStore.save] never writes again
 *   a version the store holds. A snapshot is a cache of the log ([SnapshotStore]): one an
 *   append in flight leaves behind (MongoDB's head may count a sequence above one still landing) only makes
 *   the host replay that instance's log after it.
 * - **Every failure reported, and written first next time.** An instance whose state does not rebuild, an event its
 *   model does not read or an instance missing from the log, which 9.x wrote after the import and the tail brings in,
 *   is [report]ed with the reason, and the walk goes on. A walk that met any completes all the same, keeping its heads,
 *   and records each one ([SnapshotCheckpoint.failedInstances], up to [MAX_FAILED]): its outcome names them
 *   ([SnapshotProgress.failed]), and the next run writes them first, each once, then catches up from the heads. One
 *   that fails again stays recorded, and so does one the catch-up fails. Past [MAX_FAILED] the walk records none, and
 *   the next run walks every instance again from the same heads.
 * - **Claimed.** Each snapshot carries its table's claim epoch ([SnapshotTableClaims.resolveEpoch]), claimed on the
 *   first run when V10 has not committed past `ImportCutover`, bumped when the classpath/manifest fingerprint changed,
 *   and marked rebuilding when a page leaves pending or mismatched rows ([SnapshotTableClaims.markPending], #11482).
 *
 * The full import of the aggregate must be complete. The host's snapshot subscription still reads the log from its
 * beginning, and the table answers `rebuilding` until it has: it finds each snapshot written and passes over it.
 */
internal class SnapshotWriter(
    private val source: NineXEventSource,
    private val plan: MigrationPlan,
    private val models: MigrationModels,
    private val logOf: suspend (String) -> EventLog,
    private val storeOf: suspend (String) -> SnapshotStore,
    private val checkpoints: CheckpointRepository,
    private val options: ImportOptions = ImportOptions(),
    private val progress: (SnapshotProgress) -> Unit = {},
    private val codec: EventCodec = EventCodec(),
    private val report: (String) -> Unit = {},
    /** The most streams one stamp of an instance's history writes. */
    private val batch: Int = AccessStampOptions.DEFAULT_STAMP_BATCH,
    private val running: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
    private val fingerprint: String? = null,
    private val checkpointStore: (suspend () -> CheckpointStore)? = null,
) {
    /** V10 types whose claim epoch was already bumped in this run after a fingerprint change. */
    private val reclaimed = HashSet<AggregateType>()

    /** Writes the snapshots of [aggregate]'s instances not yet written, and marks its snapshot writing complete. */
    suspend fun writeAll(aggregate: NineXAggregate): SnapshotProgress {
        val aggregatePlan = plan.of(aggregate)
        if (checkpoints.load().of(aggregate)?.completed != true) {
            throw MigrationException(
                "The full import of $aggregate has not completed: run the import before writing snapshots.",
            )
        }
        val startedAt = clock()
        val stats = PhaseStats()
        val log = logOf(aggregatePlan.target.context)
        val store = storeOf(aggregatePlan.target.context)
        val model = models.of(aggregatePlan)
        val recorded = checkpoints.load()
        val saved = recorded.snapshotsOf(aggregate)?.takeUnless { options.restart }
        val walked = saved?.takeIf { it.completed && it.failedInstances != null }
        val snapshotEpoch = SnapshotTableClaims.resolveEpoch(
            SnapshotTableClaims.ClaimInput(
                store, log, model, plan, recorded, fingerprint, reclaimed, checkpointStore, report,
            ),
        )
        val target = Target(aggregate, aggregatePlan, model, log, store, stampEpochOf(log, model), snapshotEpoch)
        try {
            if (walked != null) {
                // A catch-up records where it stands once, at its end: it stops there.
                return catchUp(target, walked, walked.heads, startedAt, stats).also(progress).also { caught ->
                    stopIfAsked(running) { "$aggregate's snapshots caught up and recorded: ${caughtUpNext(caught)}" }
                }
            }
            return walkAll(target, saved, startedAt, stats)
        } finally {
            // A run that stops half-way warns too: the next one goes on after the pages this one wrote.
            target.incomplete.warning(aggregate, model.type, model.accessAttributes.isNotEmpty())?.let(report)
        }
    }

    private suspend fun walkAll(
        target: Target,
        saved: SnapshotCheckpoint?,
        startedAt: Long,
        stats: PhaseStats,
    ): SnapshotProgress {
        val aggregate = target.aggregate
        val total = blocking { source.countInstances(aggregate) }
        var handledInRun = 0L
        var checkpoint = walkFrom(aggregate, saved)
            ?: target.log.frontiers().let { SnapshotCheckpoint(heads = it, fingerprint = fingerprint) }
        val permits = Semaphore(options.concurrency)
        while (!checkpoint.completed) {
            val page = timedPhase(stats.ids) {
                blocking { source.aggregateIds(aggregate, checkpoint.after, options.pageSize) }
            }
            if (page.isEmpty()) {
                // Completed with its failures recorded, if any: the next run writes them first, then catches up.
                checkpoint = checkpoint.copy(completed = true, fingerprint = fingerprint ?: checkpoint.fingerprint)
                timedPhase(stats.checkpoint) { checkpoints.update { it.with(aggregate, checkpoint) } }
            } else {
                val ids = page.filterNot { plan.excludes(aggregate, it.id) }
                val written = writePage(target, ids, permits, stats).also(target.incomplete::add)
                val failed = ids.filterIndexed { index, _ -> written[index] == null }
                handledInRun += ids.size
                checkpoint = checkpoint.copy(
                    after = page.last(),
                    written = checkpoint.written + written.count { it?.saved == true },
                    skipped = checkpoint.skipped + written.count { it?.saved == false },
                    failed = checkpoint.failed + failed.size,
                    failedInstances = checkpoint.failedInstances.recording(failed),
                    fingerprint = fingerprint ?: checkpoint.fingerprint,
                )
                timedPhase(stats.checkpoint) { checkpoints.update { it.with(aggregate, checkpoint) } }
                progress(progressOf(target, checkpoint, clock() - startedAt, total, handledInRun, stats.phases()))
                stopIfAsked(running) {
                    "$aggregate's snapshots written up to ${checkpoint.after?.id}, " +
                        resumes("snapshot run", options.restart)
                }
            }
        }
        return progressOf(
            target,
            checkpoint,
            clock() - startedAt,
            total,
            handledInRun,
            stats.phases(),
        ).also(progress)
    }

    /**
     * Where a walk of [aggregate] starts from [saved], its checkpoint: where a walk stopped half-way stands; the heads of
     * a completed walk that failed too many instances to record them, which is walked again; none for a new walk.
     */
    private fun walkFrom(aggregate: NineXAggregate, saved: SnapshotCheckpoint?): SnapshotCheckpoint? {
        if (saved?.completed != true) {
            return saved
        }
        report(
            "$aggregate: the last walk could not write the snapshots of more than $MAX_FAILED instances, too many " +
                "to record, or $NUL_UNRECORDED, so every instance is walked again; the catch-up then starts where that walk started.",
        )
        return SnapshotCheckpoint(heads = saved.heads, fingerprint = fingerprint ?: saved.fingerprint)
    }

    /**
     * Writes the snapshots of the instances an earlier run of [target] could not write, [checkpoint]'s
     * [SnapshotCheckpoint.failedInstances], then those of the instances the V10 log holds entries of after [recorded],
     * [checkpoint]'s heads, up to the heads read before any write, but those just written, each once,
     * [ImportOptions.concurrency] at a time; then records those heads and the instances that failed, which the next run
     * writes first. Past [MAX_FAILED] failed it records none and leaves the heads where they were: the next run walks
     * every instance again.
     */
    private suspend fun catchUp(
        target: Target,
        checkpoint: SnapshotCheckpoint,
        recorded: Map<Int, Long>,
        startedAt: Long,
        stats: PhaseStats,
    ): SnapshotProgress {
        val retried = checkpoint.failedInstances.orEmpty()
        // Before any write: an entry the tail appends while the run writes is after these heads, so the next run reads
        // it, a retried instance's too, which the changed instances below leave out.
        val heads = timedPhase(stats.ids) { target.log.heads() }
        val permits = Semaphore(options.concurrency)
        // Every instance of a step at once, as before the stamps; theirs are written together a page's worth at a time.
        val stamps = StampBuffer(target, stats)
        val rewritten = writeEach(target, retried, permits, stamps, stats)
        val changed = timedPhase(stats.ids) {
            target.log.changedSince(target.plan.target, recorded, heads)
                .map { NineXAggregateId(it.id, it.tenantId) }
                .filterNot { plan.excludes(target.aggregate, it.id) || it in retried }
        }
        val ids = retried + changed
        val written = (rewritten + writeEach(target, changed, permits, stamps, stats)).also(target.incomplete::add)
        stamps.flush()
        timedPhase(stats.save) {
            SnapshotTableClaims.markPending(target.store, target.model.type, target.snapshotEpoch, written)
        }
        val failed = ids.filterIndexed { index, _ -> written[index] == null }
        val failedInstances = emptyList<NineXAggregateId>().recording(failed)
        val writtenCount = written.count { it?.saved == true }.toLong()
        val skippedCount = written.count { it?.saved == false }.toLong()
        timedPhase(stats.checkpoint) {
            checkpoints.update {
                it.with(
                    target.aggregate,
                    checkpoint.copy(
                        written = checkpoint.written + writtenCount,
                        skipped = checkpoint.skipped + skippedCount,
                        failed = failed.size.toLong(),
                        heads = if (failedInstances != null) heads else recorded,
                        failedInstances = failedInstances,
                        fingerprint = fingerprint ?: checkpoint.fingerprint,
                    ),
                )
            }
        }
        return SnapshotProgress(
            aggregate = target.aggregate,
            written = writtenCount,
            skipped = skippedCount,
            done = true,
            failed = failed.size.toLong(),
            caughtUp = true,
            failedInstances = failedInstances,
            retried = retried.size.toLong(),
            elapsedMillis = clock() - startedAt,
            total = ids.size.toLong(),
            handledInRun = ids.size.toLong(),
            phases = stats.phases(),
            incomplete = target.incomplete.count,
        )
    }

    /** Writes the snapshots of [ids], instances of [target], [permits] at a time, their stamps through [stamps]. */
    private suspend fun writeEach(
        target: Target,
        ids: List<NineXAggregateId>,
        permits: Semaphore,
        stamps: StampBuffer,
        stats: PhaseStats,
    ): List<Written?> = coroutineScope {
        ids.map { id ->
            async {
                permits.withPermit { write(target, id, stats) }?.also { it.stamp?.let { stamp -> stamps.add(stamp) } }
            }
        }.awaitAll()
    }

    /**
     * Writes the snapshots of [ids], instances of [target], [permits] at a time, then stamps their histories together,
     * at most [batch] streams a write ([stampAllIn]), and marks the table when a rebuild is to rewrite one of them
     * ([markPending]); what [write] gave each.
     */
    private suspend fun writePage(
        target: Target,
        ids: List<NineXAggregateId>,
        permits: Semaphore,
        stats: PhaseStats,
    ): List<Written?> {
        val written = coroutineScope {
            ids.map { id -> async { permits.withPermit { write(target, id, stats) } } }.awaitAll()
        }
        timedPhase(stats.stamp) { target.stamps?.stampAllIn(written.mapNotNull { it?.stamp }, batch) }
        timedPhase(stats.save) {
            SnapshotTableClaims.markPending(target.store, target.model.type, target.snapshotEpoch, written)
        }
        return written
    }

    /**
     * The stamps of a catch-up's instances as they are written, written together each time [ImportOptions.pageSize] of
     * them are held, and the rest by [flush].
     */
    private inner class StampBuffer(private val target: Target, private val stats: PhaseStats) {
        private val lock = Mutex()
        private val held = ArrayList<AccessStamp>()

        suspend fun add(stamp: AccessStamp) {
            val full = lock.withLock {
                held += stamp
                if (held.size < options.pageSize) null else held.toList().also { held.clear() }
            }
            full?.let { timedPhase(stats.stamp) { target.stamps?.stampAllIn(it, batch) } }
        }

        suspend fun flush() {
            val rest = lock.withLock { held.toList().also { held.clear() } }
            timedPhase(stats.stamp) { target.stamps?.stampAllIn(rest, batch) }
        }
    }

    /**
     * An instance's snapshot [saved] (false: the store held it already), whether the store left it [pending] for a
     * rebuild, the [stamp] of its history, none when every stream holds its attributes already or its state derives
     * none, and the names of the fields of its events its state was computed without ([leftOut]).
     */
    internal class Written(
        val saved: Boolean,
        val pending: Boolean,
        val stamp: AccessStamp?,
        val leftOut: Set<String> = emptySet(),
    )

    /**
     * Writes the snapshot of the instance [id] of [target], and gives the stamp of its history with the attributes of
     * its state as of its last version; null when its state does not rebuild, which is [report]ed. The stamp starts at
     * the first stream that does not hold those attributes: a catch-up stamps what the tail appended since, not again
     * what an earlier run stamped with the same attributes. A stream it passes over keeps an earlier version's stamp of
     * the same attributes, which a stamp as of a version between could only write again. Where the type declares access
     * attributes, a state computed without a field of its events derives none ([snapshotAccess]) and stamps no stream.
     */
    private suspend fun write(target: Target, id: NineXAggregateId, stats: PhaseStats): Written? {
        // Named by its 9.x id until its V10 ref is built.
        var subject = "the 9.x instance ${target.aggregate}/$id"
        // Its V10 ref and its replay, whatever fails in them (an id V10 does not address, an event the model does not
        // read, an evolve function that fails), and a snapshot the store refuses, such as one beyond its size limit,
        // are the instance's: the walk goes on past it.
        return orFailed({ subject }, report) {
            val ref = instance { target.plan.target.ref(id.tenantId, id.id) }
            subject = "$ref, $subject"
            written(target, ref, subject, stats)
        }
    }

    /** [write] of the instance [ref], named [subject] in what it reports. */
    private suspend fun written(target: Target, ref: AggregateRef, subject: String, stats: PhaseStats): Written? {
        val streams = timedPhase(stats.read) { record { target.log.read(ref).toList() } }
        val (snapshot, stamp, leftOut) = timedPhase(stats.replay) {
            val state = instance { target.kernel.replayed(target.model, ref, streams) }
            if (state == null) {
                // The full import completed, so 9.x wrote the instance after it.
                report(
                    "FAILED $subject has no complete history in the V10 log: 9.x wrote it after the import, so run the " +
                        "tail (tail --once), then snapshot again.",
                )
                return null
            }
            val first = streams.first()
            val last = streams.last()
            instance {
                val derivable = state.leftOut.isEmpty() || target.model.accessAttributes.isEmpty()
                val access = target.model.snapshotAccess(last, state.leftOut) {
                    codec.accessOf(target.model, state.state)
                }
                val stamp = if (derivable) {
                    val current = AccessValues.ofStream(access, state.scope)
                    streams.firstOrNull { it.access != current || it.accessEpoch < target.stampEpoch }?.let {
                        AccessStamp(ref, current, last.version, epoch = target.stampEpoch, it.version, last.version + 1)
                    }
                } else {
                    null
                }
                val snapshot = codec.snapshotOf(
                    target.model,
                    ref,
                    codec.stateText(state.state),
                    last.version,
                    state.scope,
                    first.commitTime,
                    last.commitTime,
                    state.deleted,
                    last.operator,
                    first.operator,
                    state.schedules,
                    access,
                    state.leftOut,
                    epoch = target.snapshotEpoch,
                )
                Triple(snapshot, stamp, state.leftOut)
            }
        }
        val outcome = timedPhase(stats.save) { record { target.store.save(snapshot) } }
        val pending = outcome === SnapshotSaveOutcome.WrittenPending || outcome === SnapshotSaveOutcome.RefusedPending
        return Written(outcome.written, pending, stamp, leftOut)
    }

    /**
     * Records the access walk of each V10 type whose every 9.x aggregate's snapshots [progress] holds as done without a
     * failure, as completed for the type's access schema ([AccessSchema]), so the V10 nodes find it walked: [writePage]
     * stamped each instance's history. It records no heads, so a stream without attributes, one those stamps did not
     * reach (an append in flight can land on MongoDB below the head a walk read) or one appended since, is the built-in
     * subscription `wow.access`'s, which stamps its aggregate when it reads it. A walk already recorded but the import's
     * own ([IMPORTING]) is left as it is, and a node whose model has another access schema walks the type again. No
     * walk completes for a type of which a snapshot does not have the access attributes of its whole state yet
     * ([openBecause]): the V10 nodes walk it; when an earlier clean run already completed the walk for this schema, a
     * warning states that unstamped streams remain for `wow.access` once nodes read every field. When this run wrote
     * no incomplete snapshot itself but pending snapshots from an earlier run remain, a warning reports that the table
     * stays rebuilding until V10 nodes rewrite them.
     */
    suspend fun recordWalks(progress: List<SnapshotProgress>) {
        val clean = progress.filter { it.done && it.failed == 0L }.associateBy { it.aggregate }
        plan.aggregates.keys.groupBy { plan.of(it).target }.forEach { (type, aggregates) ->
            if (aggregates.all { it in clean }) {
                recordWalk(type, aggregates.map { clean.getValue(it) })
            }
        }
    }

    private suspend fun recordWalk(type: AggregateType, done: List<SnapshotProgress>) {
        val model = models.of(type)
        val incomplete = done.sumOf { it.incomplete }
        val hasPending = incomplete > 0L || SnapshotTableClaims.hasPending(storeOf(type.context), type)
        IncompleteSnapshots.pendingWarning(type, model.accessAttributes.isNotEmpty(), incomplete, hasPending)
            ?.let(report)
        val walks = logOf(type.context).accessWalks ?: return
        if (!walks.holds(type)) {
            return
        }
        val schema = AccessSchema.of(model)
        val walked = done.sumOf { it.written + it.skipped }
        // In place of the walk the import claimed ([IMPORTING]), or of none.
        val current = walks.walk(type)
        if (withholdWalkCompletion(type, current, schema, openBecause(model, incomplete, hasPending))) {
            return
        }
        val next = when {
            current == null -> AccessWalk.first(schema, emptyMap(), completed = true).copy(walked = walked)
            current.schema == IMPORTING -> current.claimed(schema, emptyMap(), completed = true).copy(walked = walked)
            else -> null
        }
        if (next != null && walks.replace(type, current, next)) {
            report(
                "$type: its access walk is recorded as completed for the schema [$schema]: $walked instances stamped."
            )
            return
        }
        val recorded = walks.walk(type) ?: return
        if (recorded.schema != schema && recorded.schema != IMPORTING) {
            report(
                "$type: the log records its access walk for the schema [${recorded.schema}], not this model's " +
                    "[$schema]: it is left as it is, and the V10 nodes of this model walk the type again.",
            )
        }
    }

    private fun withholdWalkCompletion(
        type: AggregateType,
        current: AccessWalk?,
        schema: String,
        openReason: String?,
    ): Boolean {
        if (openReason == null) return false
        if (current == null || current.schema == IMPORTING) {
            report("$type: its access walk is left open for the V10 nodes, as $openReason.")
            return true
        }
        if (current.schema == schema) {
            report(
                "WARNING $type: its access walk was already recorded as completed for the schema [$schema], so it " +
                    "stays completed, even though $openReason: unstamped streams are left to the wow.access " +
                    "subscription once V10 nodes read every field.",
            )
            return true
        }
        return false
    }

    /**
     * Why the access walk of [model]'s type is not to complete: this run computed [incomplete] of its snapshots without
     * a field of their events, or a run left one to a rebuild, so not every one has the access attributes of its whole
     * state. Null when every one has, or the model declares none: the owner and the space need no field.
     */
    private fun openBecause(model: AggregateModel<Any>, incomplete: Long, hasPending: Boolean): String? = when {
        model.accessAttributes.isEmpty() -> null
        incomplete > 0 -> "$incomplete of its snapshots were computed without fields that no class of its model reads"
        hasPending -> "its snapshot table holds snapshots that a rebuild is still to write again"
        else -> null
    }

    /**
     * The epoch the type's access walk will complete at (or already completed at): `1` when no walk is recorded yet,
     * `current.epoch + 1` when replacing [IMPORTING], `current.epoch` when already recorded for this model's access
     * schema, or `0` when another access schema owns the walk (never stamping at a foreign schema's epoch).
     */
    private suspend fun stampEpochOf(log: EventLog, model: AggregateModel<*>): Int {
        val walks = log.accessWalks ?: return 0
        val current = walks.walk(model.type) ?: return 1
        return when (current.schema) {
            IMPORTING -> current.epoch + 1
            AccessSchema.of(model) -> current.epoch
            else -> 0
        }
    }

    /** Where the snapshots of the 9.x [aggregate] are rebuilt from and written to. */
    private inner class Target(
        val aggregate: NineXAggregate,
        val plan: AggregatePlan,
        val model: AggregateModel<Any>,
        val log: EventLog,
        val store: SnapshotStore,
        val stampEpoch: Int,
        val snapshotEpoch: Int,
    ) {
        val kernel = Kernel(log, codec)

        /** Where the log's history is stamped; none for a log that keeps no access attributes. */
        val stamps: AccessStamps? = log.accessWalks

        /** The snapshots this run computed without a field of their events. */
        val incomplete = IncompleteSnapshots()
    }

    private fun progressOf(
        target: Target,
        checkpoint: SnapshotCheckpoint,
        elapsedMillis: Long,
        total: Long?,
        handledInRun: Long,
        phases: SnapshotPhases,
    ) = SnapshotProgress(
        aggregate = target.aggregate,
        written = checkpoint.written,
        skipped = checkpoint.skipped,
        done = checkpoint.completed,
        failed = checkpoint.failed,
        failedInstances = checkpoint.failedInstances,
        elapsedMillis = elapsedMillis,
        total = total,
        handledInRun = handledInRun,
        phases = phases,
        incomplete = target.incomplete.count,
    )

    private class PhaseStats {
        val ids = AtomicLong()
        val read = AtomicLong()
        val replay = AtomicLong()
        val save = AtomicLong()
        val stamp = AtomicLong()
        val checkpoint = AtomicLong()

        fun phases(): SnapshotPhases = SnapshotPhases(
            idsMillis = ids.get() / NANOS_PER_MILLI,
            readMillis = read.get() / NANOS_PER_MILLI,
            replayMillis = replay.get() / NANOS_PER_MILLI,
            saveMillis = save.get() / NANOS_PER_MILLI,
            stampMillis = stamp.get() / NANOS_PER_MILLI,
            checkpointMillis = checkpoint.get() / NANOS_PER_MILLI,
        )
    }

    companion object {
        /** The failed instances a checkpoint records at most, as a comparison records its differing ones. */
        const val MAX_FAILED: Int = StateComparison.MAX_RECORDED
    }
}
