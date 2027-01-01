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

package me.ahoo.wow.tck.log
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.ReservationTenancy
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.log.AppendIds
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.SnapshotTail
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.log.readSnapshotTailApart
import me.ahoo.wow.spi.reservation.ReservationKey
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.tck.ExactJson
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The fixtures and hooks of the [EventLog] contract ([EventLogSpec], the class a backend's test extends): the backend's
 * hooks ([createLog], [refused], [unwritableType], [failingReadAfterWrite], [losingAnswer], [disconnectingWrite],
 * [removeEntry], [opensOneStorePerContext], [holdingLog], [createSnapshots], [snapshotTailsOf]), the streams a test
 * appends ([stream]) and the suite's constants.
 *
 * Every hook that can skip a case is abstract, [disconnectingWrite] and [removeEntry] among them: a backend answers
 * each, `null` or `false` where it has none, so that no case is skipped because a backend did not say (#8430, #11581).
 * Each skipped case names the hook in its reason. What stays `open` skips nothing: how long a case waits
 * ([tailTimeout], [holeStallWait]), and how a snapshot is read with the log's tail ([snapshotTailsOf]).
 *
 * The contract's cases come in families, one class each: [EventLogRecordCases], [EventLogAccessCases],
 * [EventLogEntryCases], [EventLogReadCases], [EventLogBatchCases], [EventLogWriterCases] and [EventLogVoidCases], then
 * [EventLogSpec] with the uniqueness and concurrency cases. They form one chain, in that order, each extending the one
 * before, because a class has one superclass and JUnit runs the cases a test class inherits. The order means nothing: every family reads only this
 * class's fixtures, hooks and constants, never a member of the family it extends, so any order would run the same
 * cases.
 *
 * The suite's constants sit here, not on [EventLogSpec] as in the query contracts, and only the families read them
 * (internal); a store's own tests read the time a tail is waited for as [tailTimeout], which a slow store may raise.
 */
@WowSpi
abstract class EventLogFixtures internal constructor() {
    /** A new, empty log of bounded context [context] with [partitions] partitions. */
    protected abstract fun createLog(context: String, partitions: Int): EventLog

    /** How long a case waits for a tail to give what was appended before it fails. */
    protected open val tailTimeout: Duration = 30.seconds

    /**
     * How long a missing-entry case waits for a tail to stay stopped at a hole: past MongoDB's 1-second stall grace
     * plus two maximum poll intervals (1 second each) and read latency, so MongoDB's missing-sequence resolver runs
     * and a subsequent poll proves it never steps over a deleted entry.
     */
    protected open val holeStallWait: Duration = 4.seconds

    /** Each test gets its own context, so a backend that keeps a log per context isolates the tests. */
    internal val context = "tck_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX)
    internal val type = AggregateType(context, "aggregate")
    internal val other = AggregateType(context, "other")

    /** A type of another bounded context than the log's: no stream of it is the log's to append. */
    internal val elsewhere = AggregateType("${context}_elsewhere", "aggregate")

    internal fun createLog(partitions: Int = DEFAULT_PARTITIONS): EventLog = createLog(context, partitions)

    /**
     * [stream] changed so that this backend refuses it ([AppendOutcome.Rejected]): a value it cannot store. Null for a
     * backend that stores every stream, which skips the cases of a refused stream.
     */
    protected abstract fun refused(stream: EventStreamRecord): EventStreamRecord?

    /**
     * This stream with [events] in place of its own, every other fact kept: what [refused] returns for a value the
     * backend cannot store in an event. The record may gain fields in a minor release; this helper keeps them.
     */
    protected fun EventStreamRecord.withEvents(events: List<EventRecord>): EventStreamRecord = copyWith(events = events)

    /**
     * A log of [context] with [partitions] partitions whose store, as it now stands, cannot take [unwritable]
     * ([AppendOutcome.Unwritable]), while still taking every other aggregate type of [context] (such as [type] when
     * [unwritable] is [other]). Null for a backend that has no per-type write refusal, or holds it in suites of its
     * own, which skips the case (#8172).
     */
    protected abstract fun unwritableType(context: String, partitions: Int, unwritable: AggregateType): EventLog?

    /**
     * A log of [context] with [partitions] partitions, on the store [createLog] opens, whose store fails once,
     * transiently, at the first read a call of `appendAll` makes after it wrote: the lookup of a stream the write
     * refused. Null for a backend whose `appendAll` reads nothing after it writes, or that holds the case in a suite of
     * its own, which skips the case.
     */
    protected abstract fun failingReadAfterWrite(context: String, partitions: Int): EventLog?

    /**
     * A log of [context] with [partitions] partitions, on the store [createLog] opens, whose next write of streams is
     * carried out and loses its answer: the statement runs, and the driver then fails as it does on a connection lost
     * before the reply. It calls [lost] as it loses the answer, so that a log whose write met no fault fails the case
     * rather than passing it for a write that was answered. Null for a backend that has no answer to lose, being in
     * memory, or that cannot reach its writes, which skips the case.
     */
    protected abstract fun losingAnswer(context: String, partitions: Int, lost: () -> Unit): EventLog?

    /**
     * A log of [context] with [partitions] partitions, on the store [createLog] opens, whose next write of streams
     * disconnects mid-flight: the connection is dropped or aborted while writing, so each stream either commits whole
     * or rolls back cleanly. It calls [disconnected] as it severs the write, so that a log whose write met no
     * disconnect fails the case rather than passing it for an ordinary write. Null for a backend that has no connection
     * to sever, being in memory, or that cannot reach its writes, which skips the case.
     */
    protected abstract fun disconnectingWrite(context: String, partitions: Int, disconnected: () -> Unit): EventLog?

    /**
     * Removes the committed [entry] directly from [log]'s underlying store, leaving a hole in its partition's sequences
     * and in its aggregate's versions, and returns `true`; or returns `false` for a backend whose store the kit cannot
     * delete from directly, which skips the missing-entry cases.
     *
     * One case settles any open sequence block ([EventLog.handedOff] followed by a trailing append) before calling
     * [removeEntry], so the hole lies in settled history. The other leaves the block open and removes an entry whose
     * aggregate has a later version, which tells every node of a block-based log such as MongoDB that the entry was
     * lost. Neither removes an aggregate's last version, or its only one, from an open block: another node cannot tell
     * that hole from an abandoned write, and seals it.
     */
    protected abstract suspend fun removeEntry(log: EventLog, entry: LogEntry): Boolean

    /**
     * Whether [createLog] called again with one context opens the same log, as another node of the service does: each
     * call another instance, with what a node keeps of its own (a block of sequences, a cache), over one store. False
     * for a backend whose every log is a store of its own: the cases that need two nodes are then skipped, and those
     * that spread their writers over the nodes there are ([writers]) run with one.
     */
    protected abstract val opensOneStorePerContext: Boolean

    /**
     * Whether the log's request key spans the aggregate type, `(tenant, request id)` within it, so that an append of a
     * request committed on another aggregate of the type meets it wherever that aggregate lies. False for a key
     * narrower than the type, unique within a partition as MongoDB's: an append in another partition does not meet it,
     * and commits ([EventLog]'s contract, #8545).
     */
    protected abstract val requestKeySpansType: Boolean

    /**
     * Another node's log of [context] with [partitions] partitions, over the store [createLog] opens, each of whose
     * writes of a stream calls [hold] on the thread that writes and waits until it returns: how the case of a writer
     * held in flight ([EventLogWriterCases]) keeps one stream uncommitted while other nodes commit theirs.
     *
     * [hold] is called after the log has taken the sequence the write will use, and before a tail can see the write.
     * A log takes it in one of two places:
     * - in the write itself, as PostgreSQL's one statement bumps the partition's counter and inserts: [hold] runs just
     *   before that write. Holding then only slows the writer and leaves no sequence open, and the case proves that
     *   the tail gives every commit once and in order;
     * - ahead of the write, as MongoDB numbers a stream from the node's block before it inserts it: [hold] runs between
     *   the two. Holding then leaves a sequence open below the other nodes' later commits, which is what the case is
     *   for: a tail must not pass it, and a frontier read meanwhile must stay below it.
     *
     * A log that takes its sequence ahead but calls [hold] before it has taken it holds nothing open: the case then
     * passes and proves nothing of that log. [hold] blocks the thread it is called on, so the log writes through a
     * client or threads of its own, never ones the other nodes' logs write through: the others commit while it holds.
     * A hold that outlasts the other nodes' appends fails the case, saying so. Null where [opensOneStorePerContext] is false (a store per log, or one
     * per test), or for a backend that cannot reach its writes, which skips the case.
     */
    protected abstract fun holdingLog(context: String, partitions: Int, hold: () -> Unit): EventLog?

    /**
     * A new, empty snapshot store of bounded context [context] that this backend's log reads with its tails:
     * one in the log's database where the backend has one. Null skips those cases.
     */
    protected abstract fun createSnapshots(context: String): SnapshotStore?

    /**
     * The one-round-trip read of [snapshots], a store of [createSnapshots], with [log]'s tails, as the backend's store
     * offers it ([me.ahoo.wow.spi.store.Store.snapshotTails]); null, the default, reads them apart.
     */
    protected open fun snapshotTailsOf(log: EventLog, snapshots: SnapshotStore): SnapshotTailReader? = null

    /** What a cache miss reads: through [snapshotTailsOf] when the backend has it, else apart, as the kernel does. */
    internal suspend fun EventLog.snapshotTail(
        ref: AggregateRef,
        snapshots: SnapshotStore,
        earlier: Int
    ): SnapshotTail {
        val reader = snapshotTailsOf(this, snapshots) ?: return readSnapshotTailApart(ref, snapshots, earlier)
        return reader.readWithSnapshot(ref, earlier)
    }

    internal fun snapshot(id: String, version: Int) = SnapshotRecord(
        ref = type.ref("tenant", id),
        version = version,
        schemaFingerprint = "fingerprint",
        state = """{"id":"$id","version":$version}""",
        scope = Scope("owner", "space"),
        deleted = false,
        firstEventTime = 1_700_000_000_001L,
        lastEventTime = 1_700_000_000_000L + version,
        access = mapOf("tier" to "gold", "teams" to listOf("a", "b")),
        operator = Operator("bob", "tenant"),
        schedules = mapOf("remind" to ScheduleRule.After(60_000)),
        appendId = "append-$version",
    )

    /**
     * The writers of a case where the contract speaks of several: [log] and, where the backend opens one store per
     * context, another node's log of it.
     */
    internal fun writers(log: EventLog): List<EventLog> =
        if (opensOneStorePerContext) listOf(log, createLog(context, log.partitions)) else listOf(log)

    /**
     * These sequences increase from after [floor]: a partition's sequences only increase, and a backend may leave some
     * unused.
     */
    internal fun List<Long>.assertIncreasingAfter(floor: Long) {
        zipWithNext().all { (earlier, later) -> later > earlier }.assert().describedAs("$this increase").isTrue()
        (first() > floor).assert().describedAs("$this start after $floor").isTrue()
    }

    /** An append of its own at each call, as each decision's is, whatever request it is of. */
    protected fun stream(
        id: String,
        version: Int,
        requestId: String = "$id-$version-${UUID.randomUUID()}",
        tenant: String = "tenant",
        commandType: String = "$context.aggregate.Act",
        scope: Scope = Scope("owner", "space"),
        causation: Causation? = null,
        headers: Map<String, String> = emptyMap(),
        aggregate: AggregateType = type,
        operator: Operator? = null,
        access: Map<String, Any?>? = null,
        sourceAppendId: String? = null,
    ) = EventStreamRecord(
        ref = aggregate.ref(tenant, id),
        version = version,
        commandId = "command-$requestId",
        requestId = requestId,
        commandType = commandType,
        commitTime = 1_700_000_000_000L + version,
        events = listOf(
            EventRecord("$context.aggregate.Happened", 1, """{"version":$version,"text":"ü \" é"}"""),
            EventRecord("$context.aggregate.Noted", 2, """{"note":"second"}"""),
        ),
        scope = scope,
        causation = causation,
        headers = headers,
        operator = operator,
        access = access,
        appendId = AppendIds.next(),
        sourceAppendId = sourceAppendId,
    )

    /**
     * One of [attempts], streams of one request appended at once, committed, and each other one is answered as its
     * duplicate, with the stream of the append that committed: not of the attempt refused, which its caller would take
     * for its own commit.
     */
    internal fun assertOneCommitted(attempts: List<EventStreamRecord>, outcomes: List<AppendOutcome>) {
        val committed = outcomes.indices.filter { outcomes[it] is AppendOutcome.Committed }
        committed.size.assert().describedAs(outcomes.toString()).isEqualTo(1)
        val winner = attempts[committed.single()]
        val duplicates = outcomes.filterIsInstance<AppendOutcome.AlreadyCommitted>().map { it.existing }
        duplicates.size.assert().describedAs(outcomes.toString()).isEqualTo(attempts.size - 1)
        duplicates.map { it.appendId }.toSet().assert().describedAs("the duplicates name the append that committed")
            .containsExactly(winner.appendId)
        duplicates.map { it.ref to it.commandId }.toSet().assert().containsExactly(winner.ref to winner.commandId)
    }

    /** The key [text] is reserved as in [namespace] by an aggregate of [type] in [stream]'s tenant. */
    internal fun reservedKey(
        namespace: String,
        text: String,
        tenancy: ReservationTenancy = ReservationTenancy.TENANT,
    ): ReservationKey = ReservationScope.of(type, "tenant", namespace, tenancy)
        .let { ReservationKey(namespace, it.digestOf(text), it.isSystem) }

    /** The stream a request's lookup found, or null when it found nothing; a void fails the case. */
    internal fun RequestLookup?.committed(): EventStreamRecord? = when (this) {
        null -> null
        is EventStreamRecord -> this
        is RequestLookup.Voided -> throw AssertionError("The request was voided, not committed.")
    }

    /** Distinct aggregate ids that land in partition 0 of [partitions]. */
    internal fun idsInPartitionZero(count: Int, partitions: Int, aggregate: AggregateType = type): List<String> =
        generateSequence(1) { it + 1 }.map { "g-$it" }
            .filter { Partitioner.partitionOf(aggregate.ref("tenant", it), partitions) == 0 }
            .take(count)
            .toList()

    protected companion object {
        internal const val DEFAULT_PARTITIONS = 8

        /** The streams of one aggregate a long read's appends commit at a time. */
        internal const val APPEND_GROUP = 64

        /** The streams each node appends at a time in the case of a held writer. */
        internal const val HELD_RUN = 8

        /** How often a case looks again at what a tail has given, in milliseconds. */
        internal const val TAIL_POLL = 10L

        /**
         * How long, in milliseconds, a case gives a tail started while a write is held to read before it releases it:
         * under MongoDB's grace before it seals a sequence left open (one second).
         */
        internal const val HOLD_WINDOW = 300L
        internal const val CONTEXT_SUFFIX = 12
    }
}

/**
 * Asserts this is [expected], each event by its name, its revision and its payload, which is compared as JSON: a
 * backend may store payloads as JSON and reformat them.
 */
internal fun EventStreamRecord.assertSameAs(expected: EventStreamRecord) {
    events.map { Triple(it.name, it.revision, ExactJson.of(it.body)) }.assert()
        .isEqualTo(expected.events.map { Triple(it.name, it.revision, ExactJson.of(it.body)) })
    copyWith(events = expected.events).assert().isEqualTo(expected)
}
