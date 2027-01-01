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

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AccessWalk.Companion.IMPORTING
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import java.util.concurrent.ConcurrentHashMap

/**
 * Appends the streams of one 9.x instance to the V10 log, as the full import and the tail ([EventStreamImporter])
 * read them, converted by [converter]; [logOf] gives the log of a V10 context, and [source] the rest of an instance
 * read in part.
 *
 * **Idempotence.** Every append can meet a stream an earlier run imported; the log's unique keys tell it
 * (step 3), and nothing is written twice:
 * - the request is already committed for the same instance and version: the stream is there, skipped;
 * - the request is committed for another instance of the type: 9.x keys requests by instance, V10 by tenant within the
 *   type, so the stream is imported under the request id `<requestId>#<9.x stream id>`, or, where a stream holds that
 *   one too, under the first of `<requestId>#<9.x stream id>#2`, `#3` and so on that none holds. A run again over the
 *   same log meets the same ones taken, and so finds the stream under the id it has there;
 * - the version is taken: the log's streams at it and at the instance's last version there must be the 9.x streams, by
 *   command id, and the instance resumes after the last; a different stream means V10 has been written beyond 9.x, and
 *   the import stops;
 * - the log is behind (the tail met a stream whose predecessors it has not read yet): the missing streams are read
 *   from 9.x first.
 *
 * **The cut-over.** Each stream the log then holds of the import's, appended or found, is told to [cutover] by its
 * position ([CutoverRecorder.imported]): an append's outcome gives it; for the streams an earlier run appended, one
 * read of the log gives the last one's of each batch of an instance, whose position in its partition is past the
 * others'.
 */
internal class InstanceAppends(
    private val source: NineXEventSource,
    private val logOf: suspend (String) -> EventLog,
    private val converter: StreamConverter,
    private val options: ImportOptions,
    private val cutover: CutoverRecorder? = null,
) {
    /** The types whose walk this import claimed, or found claimed, once their first streams were in. */
    private val importing = ConcurrentHashMap.newKeySet<AggregateType>()

    /**
     * [instances] in groups of whole instances, about [ImportOptions.concurrency] of them, each of at most
     * [MAX_GROUP_STREAMS] streams but for an instance that holds more alone.
     */
    fun groupsOf(instances: List<NineXInstance>): List<List<NineXInstance>> {
        val streams = instances.sumOf { it.streams.size }
        val size = ((streams + options.concurrency - 1) / options.concurrency).coerceIn(1, MAX_GROUP_STREAMS)
        val groups = mutableListOf<List<NineXInstance>>()
        var group = mutableListOf<NineXInstance>()
        var held = 0
        for (instance in instances) {
            if (group.isNotEmpty() && held + instance.streams.size > size) {
                groups += group
                group = mutableListOf()
                held = 0
            }
            group += instance
            held += instance.streams.size
        }
        if (group.isNotEmpty()) {
            groups += group
        }
        return groups
    }

    /**
     * Imports [instances] as their page read them, with one call of the log for the streams read (group commit,
     * [EventLog.appendAll]): each instance's streams the log committed are imported; from its first stream it did not
     * commit, which the log answers as [EventLog.append] would, the instance goes on as [importInstance] does, one
     * stream at a time, so that stream's outcome is settled as it always was (already there, a request id another
     * instance holds, a version taken, an unknown outcome tried again); then the rest of an instance read in part.
     */
    suspend fun importGroup(plan: AggregatePlan, instances: List<NineXInstance>, stats: ImportStats) {
        val records = instances.map { instance ->
            instance.streams.mapIndexed { index, stream ->
                if (stream.version != index + 1) {
                    throw MigrationException(
                        "9.x stream ${stream.id} of ${plan.source}/${instance.id} is version ${stream.version} " +
                            "where ${index + 1} was expected: the 9.x history has a gap.",
                    )
                }
                stats.timed(stats.convert) { converter.convert(stream) }
            }
        }
        val outcomes = stats.timed(stats.append) {
            logOf(plan.target.context).appendAll(records.flatten().map { Append.of(it) })
        }
        // The group's first stream surely was not appended: the log cannot take its type, which is the whole group's,
        // or could not be reached, or cancelled it before anything committed. The import fails with the cause before it
        // claims the type's walk; run again, it takes up what the log holds. Behind a first stream with any other
        // outcome, an unwritable one stops nothing here: what committed is counted, and its instance goes on one stream
        // at a time, which meets the cause itself while it lasts.
        (outcomes.firstOrNull() as? AppendOutcome.Unwritable)?.let { throw it.cause }
        claimImport(plan.target)
        var at = 0
        instances.forEachIndexed { index, instance ->
            val converted = records[index]
            val appended = outcomes.subList(at, at + converted.size).takeWhile { it is AppendOutcome.Committed }
            val committed = appended.size
            at += converted.size
            converted.take(committed).forEach(stats::imported)
            (appended.lastOrNull() as AppendOutcome.Committed?)?.let { imported(plan, it.position) }
            val next = if (committed == converted.size) {
                committed + 1
            } else {
                importBatch(plan, instance.id, committed + 1, instance.streams.drop(committed), stats)
            }
            if (!instance.complete || next != instance.streams.size + 1) {
                importInstance(plan, instance.id, next, stats)
            }
        }
    }

    /**
     * Imports [instance] as its page read it in a dry run, which appends nothing, so its batch always ends after the
     * streams read: those, then the rest from 9.x when the page read it in part. An import that appends goes by groups
     * ([importGroup]).
     */
    suspend fun importInstance(plan: AggregatePlan, instance: NineXInstance, stats: ImportStats) {
        val next = importBatch(plan, instance.id, 1, instance.streams, stats)
        if (!instance.complete) {
            importInstance(plan, instance.id, next, stats)
        }
    }

    /** Imports [id]'s streams from [fromVersion] on, and returns the last version the log then holds of it. */
    suspend fun importInstance(
        plan: AggregatePlan,
        id: NineXAggregateId,
        fromVersion: Int,
        stats: ImportStats
    ): Int {
        var next = fromVersion
        while (true) {
            val batch = stats.timed(stats.read) {
                blocking { source.streams(plan.source, id, next, options.streamBatch) }
            }
            if (batch.isEmpty()) {
                return next - 1
            }
            next = importBatch(plan, id, next, batch, stats)
        }
    }

    /**
     * Imports [batch], [id]'s streams from [fromVersion] on in version order, and returns the version its import goes
     * on from: the one after the batch, or the one the log made it resume from.
     */
    private suspend fun importBatch(
        plan: AggregatePlan,
        id: NineXAggregateId,
        fromVersion: Int,
        batch: List<NineXStream>,
        stats: ImportStats,
    ): Int {
        var next = fromVersion
        // The batch's last stream an earlier run appended, when none this run appended comes after it.
        var held: EventStreamRecord? = null
        for (stream in batch) {
            if (stream.version != next) {
                throw MigrationException(
                    "9.x stream ${stream.id} of ${plan.source}/$id is version ${stream.version} where $next was " +
                        "expected: the 9.x history has a gap.",
                )
            }
            val record = stats.timed(stats.convert) { converter.convert(stream) }
            if (options.dryRun) {
                stats.imported(record)
                next++
                continue
            }
            when (val appended = stats.timed(stats.append) { append(plan, record, stream, stats) }) {
                Appended.Committed -> held = null
                Appended.Held -> held = record
                // verified() noted the stream the instance resumes after, past any held one; a log behind holds none.
                is Appended.ResumeAt -> return appended.version
            }
            next++
        }
        held?.let { heldRecord(plan, it) }
        return next
    }

    /** How [append] settled one stream. */
    private sealed interface Appended {
        /** This run appended it. */
        data object Committed : Appended

        /** An earlier run had: the log holds it, by the same command at the same version. */
        data object Held : Appended

        /** The log holds the instance otherwise, and its import goes on from [version]. */
        class ResumeAt(val version: Int) : Appended
    }

    /**
     * Appends [record], converted from [stream]: whether the log now holds it (appended, or already there), or the
     * version the instance's import resumes from.
     */
    @Suppress("CyclomaticComplexMethod") // One branch per append outcome, each settled where it is read.
    private suspend fun append(
        plan: AggregatePlan,
        record: EventStreamRecord,
        stream: NineXStream,
        stats: ImportStats,
    ): Appended {
        val log = logOf(record.ref.type.context)
        var attempt = record
        // The streams that hold the request ids tried, once one does.
        var seenHolders: MutableSet<Pair<AggregateRef, Int>>? = null
        var unknowns = 0
        while (true) {
            when (val outcome = log.append(attempt)) {
                is AppendOutcome.Committed -> {
                    stats.imported(attempt)
                    if (attempt !== record) {
                        stats.rewritten.incrementAndGet()
                    }
                    imported(plan, outcome.position)
                    // The tail may bring a type's first streams in: a type 9.x had none of at the full import.
                    claimImport(plan.target)
                    return Appended.Committed
                }

                is AppendOutcome.AlreadyCommitted -> {
                    if (holds(outcome.existing, attempt, stream)) {
                        stats.skipped.incrementAndGet()
                        return Appended.Held
                    }
                    val holders = seenHolders ?: HashSet<Pair<AggregateRef, Int>>().also { seenHolders = it }
                    attempt = rewritten(record, attempt, outcome.existing, stream, holders)
                }

                is AppendOutcome.Conflict -> {
                    val current = outcome.currentVersion
                    when {
                        current >= attempt.version ->
                            return Appended.ResumeAt(verified(plan, stream, log, attempt, current, stats))

                        current < attempt.version - 1 -> return Appended.ResumeAt(current + 1)
                        else -> unknowns = retry(unknowns, stream, IllegalStateException("conflict at $current"))
                    }
                }

                is AppendOutcome.Unknown -> unknowns = retry(unknowns, stream, outcome.cause)
                is AppendOutcome.Rejected, is AppendOutcome.Voided -> throw refusal(outcome, attempt, stream)

                // Surely not appended, and not for its value: the import fails with the cause, and may be run again.
                is AppendOutcome.Unwritable -> throw outcome.cause
            }
        }
    }

    /**
     * Why the log refused [attempt] of [stream] for good, [outcome]: a value it cannot store ([AppendOutcome.Rejected]),
     * or its request voided ([AppendOutcome.Voided]), which only a V10 kernel does, taking over the request's key, so
     * V10 has been written to since the import began.
     */
    private fun refusal(outcome: AppendOutcome, attempt: EventStreamRecord, stream: NineXStream): MigrationException =
        if (outcome is AppendOutcome.Rejected) {
            MigrationException(
                "9.x stream ${stream.id}: the log refuses ${attempt.ref} v${attempt.version}: ${outcome.cause.message}",
            ).apply { initCause(outcome.cause) }
        } else {
            MigrationException(
                "The V10 log voided request ${attempt.requestId} of ${attempt.ref}, which the 9.x stream ${stream.id} " +
                    "carries: V10 has been written to since the import began, so the import stops.",
            )
        }

    /**
     * Whether [existing], for which the log holds [attempt]'s request id, is [attempt]'s version of its instance, by the
     * same command: [stream] is then already imported. Another command there stops the import. It compares `commandId`
     * and not `appendId`: cutting over again after an `export` rollback into the same V10 store meets streams V10 wrote
     * itself, which hold a random append id, while the import derives a different one from their exported 9.x copy.
     */
    private fun holds(existing: EventStreamRecord, attempt: EventStreamRecord, stream: NineXStream): Boolean {
        if (existing.ref != attempt.ref || existing.version != attempt.version) {
            return false
        }
        // The request id is a retry key, not the stream's identity: the version is this 9.x stream's only when its
        // command is, as verified() requires of a version the log already holds.
        if (existing.commandId != attempt.commandId) {
            throw MigrationException(
                "${attempt.ref} v${attempt.version} in the V10 log is command ${existing.commandId}, not the 9.x " +
                    "stream ${stream.id}'s ${attempt.commandId}: V10 has been written to since the import began, " +
                    "so the import stops.",
            )
        }
        return true
    }

    /**
     * [record] under the next request id of its own, as the log holds [attempt]'s for [existing], another stream;
     * [holders] are the streams that hold the ids tried before. A stream holds one id, so each one tried is another
     * stream's of the log, and one of them is free in the end. A log that answers with a stream that does not hold the
     * id it was asked for, or with one it gave for another id already, could do so for ever: it stops the import.
     */
    private fun rewritten(
        record: EventStreamRecord,
        attempt: EventStreamRecord,
        existing: EventStreamRecord,
        stream: NineXStream,
        holders: MutableSet<Pair<AggregateRef, Int>>,
    ): EventStreamRecord {
        if (existing.requestId != attempt.requestId || !holders.add(existing.ref to existing.version)) {
            throw MigrationException(
                "9.x stream ${stream.id}: the request id ${attempt.requestId} is committed for ${existing.ref} " +
                    "v${existing.version}.",
            )
        }
        val own = "${record.requestId}#${stream.id}"
        return record.copyWith(requestId = if (holders.size == 1) own else "$own#${holders.size}")
    }

    /**
     * The log already holds [record]'s instance up to [current]: checks that its streams at [current] and at [record]'s
     * own version are the 9.x ones, and returns the version after [current].
     */
    private suspend fun verified(
        plan: AggregatePlan,
        stream: NineXStream,
        log: EventLog,
        record: EventStreamRecord,
        current: Int,
        stats: ImportStats,
    ): Int {
        val inLog = log.readEntries(record.ref, current, current).first()
        val inNineX = blocking { source.streams(plan.source, stream.aggregateId, current, 1) }
            .firstOrNull { it.version == current }
        if (inNineX == null || inLog.stream.commandId != inNineX.commandId) {
            throw MigrationException(
                "${record.ref} v$current in the V10 log is not the 9.x stream there (${inNineX?.id ?: "none"}): V10 " +
                    "has been written to since the import began, so the import stops.",
            )
        }
        if (current > record.version) {
            val atVersion = log.readEntries(record.ref, record.version, record.version).firstOrNull()
            if (atVersion == null || atVersion.stream.commandId != record.commandId) {
                throw MigrationException(
                    "${record.ref} v${record.version} in the V10 log is not the 9.x stream ${stream.id}: V10 has been " +
                        "written to since the import began, so the import stops.",
                )
            }
        }
        imported(plan, inLog.position)
        stats.skipped.addAndGet((current - record.version + 1).toLong())
        return current + 1
    }

    /** Tells [cutover] that [plan]'s log holds an imported stream at [position]. */
    private fun imported(plan: AggregatePlan, position: LogPosition) {
        cutover?.imported(plan.target.context, position)
    }

    /** Tells [cutover] where the log holds [record], which an earlier run appended: one read of the log. */
    private suspend fun heldRecord(plan: AggregatePlan, record: EventStreamRecord) {
        if (cutover != null) {
            logOf(record.ref.type.context).positionOf(record.ref, record.version)?.let { imported(plan, it) }
        }
    }

    private fun retry(unknowns: Int, stream: NineXStream, cause: Throwable): Int {
        if (unknowns >= options.maxUnknownRetries) {
            // The store's failure as its cause: an outcome unknown since the store did not answer is retried by a Job.
            throw MigrationException("9.x stream ${stream.id}: the append's outcome stayed unknown: $cause")
                .apply { initCause(cause) }
        }
        return unknowns + 1
    }

    /**
     * Claims [type]'s access walk as this import's ([IMPORTING]) once its first streams are in, which carry no
     * attributes, by the full import's group commit or by any append of one stream, as the tail's are: a type 9.x had
     * no streams of at the full import reaches the log through the tail alone. It claims when none is recorded, or in
     * place of one that stamped nothing, such as the walk a node's creation of the type's store records (a node on
     * standby creates them as it starts). The nodes take the import's walk over as any unfinished one, unless the
     * snapshot step stamps the history and completes it. A walk that stamped aggregates is left as it is.
     */
    private suspend fun claimImport(type: AggregateType) {
        if (!importing.add(type)) {
            return
        }
        val walks = logOf(type.context)?.accessWalks ?: return
        if (!walks.holds(type)) {
            return
        }
        if (!walks.replace(type, null, AccessWalk.first(IMPORTING, emptyMap()))) {
            walks.walk(type)?.takeIf { it.completed && it.walked == 0L && it.schema != IMPORTING }
                ?.let { walks.replace(type, it, it.claimed(IMPORTING, emptyMap())) }
        }
    }
}

/** The streams of one group commit at most: as many as one PostgreSQL statement of the log takes. */
private const val MAX_GROUP_STREAMS = 1000
