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

package me.ahoo.wow.spi.log

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessWalks

/**
 * The log of one bounded context: the only place a fact is written.
 *
 * What a backend must implement are the abstract members; [appendAll] and [heads] are optional optimizations whose
 * defaults are correct. It keeps the rules every port of a [Store][me.ahoo.wow.spi.store.Store] keeps, and this
 * contract, checked by the TCK:
 * - unique keys are (`ref`, `version`) and (`tenantId`, `requestId`) within each aggregate type; `ref` includes the
 *   tenant. Each aggregate type is stored apart, so a request id reused by two aggregate types of
 *   the context commits twice, which nothing refuses. A backend whose request key is narrower than the
 *   type, such as MongoDB's, unique within a partition, keeps one request to one aggregate of a creation that names
 *   none by its claims instead ([claimCreation]). The kernel answers a request id reused on another aggregate as what
 *   the request key meets (#8545): across the type on a key that spans it, within the partition on MongoDB's, where a
 *   request id reused on an aggregate of another partition is not met, and commits. Such a log can therefore hold one
 *   (`tenantId`, `requestId`) twice within a type, which a copy into a log whose key spans the type refuses;
 * - an aggregate's first stream is version 1 and each next stream is exactly one more;
 * - a stream lands in the partition [Partitioner] assigns its ref, at a sequence that orders it within the partition:
 *   an aggregate's streams are in version order. [tail] delivers in sequence order, never skips a committed entry,
 *   never delivers one before a lower sequence that may still commit, and reads the same entries again from the same
 *   position. A backend may leave sequences unused (MongoDB's blocks): a partition's sequences
 *   increase, without the promise that each follows the last by one;
 * - [partitions] is a power of two that divides [Partitioner.SLOTS]: a log of another count fails
 *   when it is created;
 * - the transport section an append carries is opaque bytes ([TransportCodec]): a backend stores them as
 *   they are and [tail] and [readEntries] give them back unchanged, so a field a newer version adds needs no backend
 *   change. Nothing correct depends on it;
 * - a stream's [EventStreamRecord.keyChanges] are a fact of it: every read that answers a stream gives them back, the
 *   request lookups ([findByRequestId], [voidRequest], [AppendOutcome.AlreadyCommitted]) included, which the kernel
 *   tells a committed key by. A backend stores their [KeyChanges.text] as it is and never reads into it
 *   ([KeyChanges.ofText]), so one this version cannot read stops no read of the partition.
 */
@WowSpi
interface EventLog {
    /**
     * The number of partitions: a power of two that divides [Partitioner.SLOTS], fixed once the log is created. A
     * later release may double it (#8888, not designed yet), so a caller reads it here rather than keep it for the
     * context's lifetime.
     */
    val partitions: Int

    /**
     * The access-walk capability of this log, or null when this log keeps no access walks. Returns the same instance on
     * every call. Exposing it on [EventLog] lets non-transforming delegating wrappers (`EventLog by inner`) forward it
     * without downcasts; a wrapper that transforms or intercepts [read] or [positionOf] must either wrap [accessWalks]
     * so [me.ahoo.wow.spi.access.ClaimedLog] routes through it, return null, or implement [EventLog] explicitly rather
     * than delegating with `by`.
     */
    @InternalWowApi
    val accessWalks: AccessWalks? get() = null

    /**
     * Appends [stream] atomically, with [transport] stored beside it as the opaque bytes they are:
     * [tail] and [readEntries] give them back unchanged, [read] and [findByRequestId] never do. A stream whose request
     * was voided ([voidRequest]) is not appended: [AppendOutcome.Voided].
     *
     * **What is known of the stream is answered, never thrown.** A backend that knows it wrote nothing, a store it
     * could not reach before it sent the stream or an aggregate type the store cannot take, answers
     * [AppendOutcome.Unwritable]; one that cannot tell answers [AppendOutcome.Unknown]. A throw says nothing of the
     * stream, which may be in the log: the kernel reads it as [AppendOutcome.Unknown] and looks the version up. Only a
     * stream the caller may not append here is refused with an [IllegalArgumentException], before anything is written:
     * one of another context, or one that names no append (a blank [EventStreamRecord.appendId], [AppendIds.require]).
     */
    suspend fun append(stream: EventStreamRecord, transport: ByteArray? = null): AppendOutcome

    /**
     * Whether [appendAll] takes the streams of several partitions in one call: the append queue then
     * hands it what several partitions' owners queued at once, so that one store call carries them. False by default:
     * the queue calls [appendAll] once per partition.
     */
    val appendsAcrossPartitions: Boolean get() = false

    /**
     * Appends [streams] of one partition (or of several, when [appendsAcrossPartitions]), each atomically with its
     * transport, and returns their outcomes in the same order. A partition's owner calls it with the appends it has
     * queued (group commit): a backend may commit them together to share the round trips, as long as every
     * outcome is what [append] would have returned:
     * a stream the backend refuses ([AppendOutcome.Rejected]) fails alone, and a group whose commit is unknown is
     * [AppendOutcome.Unknown] for each stream, never appended again one by one. An aggregate type the store, as it now
     * stands, cannot take (a collection or table it cannot make sure of) is [AppendOutcome.Unwritable] for each of its
     * streams, and the group goes on with the other types. A store that could not be reached is so for each stream that
     * was not sent, those not tried included.
     *
     * The streams are of one bounded context, and several streams of one aggregate come in consecutive versions, in
     * order (a kernel's batch of the commands its aggregate had queued): a group that is not so is refused before
     * anything is written, with an [IllegalArgumentException] ([requireChains]). Each names its append: a blank
     * [EventStreamRecord.appendId] is refused when the [Append] is built, so no group holds one.
     *
     * An aggregate's streams commit as a prefix: once one of them does not commit, its later streams that no write may
     * have carried are not appended, each [AppendOutcome.Conflict] at the version that stream's outcome leaves the
     * aggregate at ([notAppendedAfter]), or, behind an [AppendOutcome.Unwritable] one, unwritable as it is: a conflict
     * would have its caller decide again, and wait on the same store for each. A later stream that a write may have
     * carried (a write whose outcome is unknown) is answered by what is known of it, [AppendOutcome.Committed] or
     * [AppendOutcome.Unknown], never a conflict.
     *
     * Across partitions, each partition's streams take its sequences in the order they come, and one partition's
     * outcomes do not depend on another's: a stream that does not commit stops only its own aggregate's later streams.
     *
     * By default the streams are appended one by one, an aggregate's later streams skipped once one did not commit, and
     * every later stream once the store could not be reached, or did not answer: the other aggregates' are then
     * [AppendOutcome.Unwritable] with that [StorageUnavailableException], surely not appended, so that a group waits
     * for the store once. What [append] throws is thrown on only while no stream before it may have committed; then,
     * as [append]'s, it says nothing of any stream of the call. Once one may have, an outcome is returned for every
     * stream, so that no committed stream's outcome is lost: the stream whose append threw (a cancellation the store
     * throws while the caller's coroutine stays active included) is [AppendOutcome.Unknown], and so are the other
     * aggregates' streams after it, which were not tried, unless what was thrown says that the store is out of reach.
     * They were not appended either, but a failure that is no answer of the store is no cause to fail them with: their
     * caller looks them up, and may send them again. The caller's own cancellation, and an error fatal to the JVM
     * wherever it is in what [append] threw, are always thrown.
     */
    suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
        requireGroup(streams)
        val failed = HashMap<AggregateRef, AppendOutcome>()
        var written = false
        // What a stream is that is not tried, once the store is out of reach or an append threw.
        var untried: AppendOutcome? = null
        return streams.map { next ->
            val stream = next.stream
            failed[stream.ref]?.let { return@map it }
            val outcome = untried ?: try {
                append(stream, next.transport)
            } catch (cancelled: CancellationException) {
                unknownOrThrow(cancelled, written).also { untried = it }
            } catch (
                @Suppress("TooGenericExceptionCaught") // Whatever the store threw, what it committed stands.
                failure: Throwable,
            ) {
                Fatals.fatalIn(failure)?.let { throw it }
                if (!written) throw failure
                AppendOutcome.Unknown(failure).also { untried = it }
            }
            written = written || outcome.mayHaveCommitted
            // The store did not answer, or was not reached: the next stream would wait for it as long.
            outcome.outage?.let { untried = it }
            if (outcome !is AppendOutcome.Committed) {
                failed[stream.ref] = outcome as? AppendOutcome.Unwritable ?: notAppendedAfter(stream, outcome)
            }
            outcome
        }
    }

    /** The streams of [ref] with versions in [fromVersion]..[toVersion], in version order: facts only. */
    fun read(ref: AggregateRef, fromVersion: Int = 1, toVersion: Int = Int.MAX_VALUE): Flow<EventStreamRecord>

    /**
     * The [KeyChanges] of [ref]'s streams at versions from [fromVersion] onward that changed any key, in version
     * order. Streams without [EventStreamRecord.keyChanges] are skipped; returns an empty list when none match.
     *
     * Backends index commits with non-null `key_changes` via a partial index so checking whether a reserved key was
     * released since a commit never scans an aggregate's full stream history. Every backend implements it, and a log
     * that wraps another forwards the call: it has no default.
     */
    suspend fun readKeyChanges(ref: AggregateRef, fromVersion: Int = 1): List<KeyChanges>

    /**
     * The first streams of [ref] from [fromVersion] on, at most [VersionPages.SIZE] (512) of them, in version order
     * (facts only, as [read] gives them), and the request keys of its latest streams before [fromVersion], at most
     * [earlier] of them, the latest first, read in one round trip where the backend can: a kernel loading an aggregate
     * from its snapshot reads the tail after it together with the requests it most recently committed, so the next
     * command need not look its request id up.
     *
     * A page of [VersionPages.SIZE] streams says that more may follow: the caller reads on with [read] from the version
     * after its last, so a tail as long as an aggregate's history is never held whole. A shorter page is the end. The
     * bound is on the number of streams, never on the range of versions: past a version the log lost, the page goes on
     * with the next one, so the caller finds the gap; cut at a version, it would be short and read as the end.
     *
     * The keys are taken by version alone, whenever they committed; fewer than [earlier] means none is left before
     * them. They are counted as the streams are, never by a range of versions: past a version the log lost, the next
     * one before it is taken.
     *
     * Every backend implements it, and a log that wraps another forwards the call: it has no default.
     */
    suspend fun readTail(ref: AggregateRef, fromVersion: Int, earlier: Int): AggregateTail

    /**
     * The entries of [ref] with versions in [fromVersion]..[toVersion], in version order, each with its position and
     * transport: the read of recovery. A subscription that handles a parked aggregate again reads its streams by
     * version.
     */
    fun readEntries(ref: AggregateRef, fromVersion: Int = 1, toVersion: Int = Int.MAX_VALUE): Flow<LogEntry>

    /**
     * The position of [ref]'s stream at [version], or null when there is none. A duplicate request uses it to tell
     * whether a subscription's checkpoint has passed the stream committed for it.
     */
    suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition?

    /**
     * What holds [requestId]'s key for the aggregate [ref], if anything ([RequestLookup]): the stream committed for it
     * by [ref], or by another aggregate of its type and tenant that an append of [ref] would meet, or
     * [RequestLookup.Voided] when the request was voided where that append meets it ([voidRequest]). This is what an
     * append of the request to [ref] would find. A log whose request key is narrower than the aggregate type, such as
     * MongoDB's, unique within a partition, reads only what that append meets; by default the type's lookup. The
     * kernel's dedup pre-check, its settling of a conflict, and admission, for a creation whose generator aims at the
     * request's partition, for a command its validators refuse, and for a server-owned command refused for its form,
     * call it.
     */
    suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
        findByRequestId(ref.type, ref.tenantId, requestId)

    /**
     * What holds [requestId]'s key within [tenantId] in aggregate type [type], if anything: the stream committed for it,
     * or [RequestLookup.Voided] ([voidRequest]). It reads that type's storage alone, every partition of it. Admission
     * calls it for a creation command that names no aggregate, one its validators refuse too, when the type's generator
     * cannot aim at a partition, for a server-owned command refused for its form without an aggregate id, and for a
     * request a transformer takes, whose earlier attempt it may have sent to any
     * aggregate; a caller that knows the aggregate or its aimed partition calls the overload taking its [AggregateRef].
     */
    suspend fun findByRequestId(type: AggregateType, tenantId: String, requestId: String): RequestLookup?

    /**
     * Voids [requestId] where an append of it to [ref] meets its request key, unless a stream of it is committed
     * there: the insert of the void and the lookup of the key are one operation. Answers what then holds the key:
     * [RequestLookup.Voided] when the void does (this call's, or an earlier one's), else the stream committed for the
     * request, which keeps it. Either is as durable as a commit by then: the caller gives a key away on the answer, so
     * what a failover may still take back is waited for, or the call fails.
     *
     * Once voided, a request never commits: an append of it, alone or in a group, answers [AppendOutcome.Voided], and
     * [findByRequestId] answers [RequestLookup.Voided]. A void is not a stream: [read], [readTail], [readEntries],
     * [tail], [positionOf], [head], [frontier] and an aggregate listing never see it, and it takes no position in any
     * partition. It is
     * never removed, as a creation claim is not ([claimCreation]): a void removed while an attempt of its request is
     * still in flight would let that attempt commit. A log whose request key is narrower than the aggregate type places
     * the void where [ref]'s append goes (MongoDB's, in [ref]'s partition).
     *
     * [sourceAppendId] is the source of the command whose request is voided ([EventStreamRecord.sourceAppendId]), null
     * when it has none, and never blank: the void keeps it, and every later answer of the void gives it back. The first
     * void's stays when the request is voided again, whatever the later call names.
     *
     * It is how a taker of a key whose holds expired keeps an append of a holder still in flight from committing under
     * the key it lost (#8491): it then names the holder's source, not its own. A log that wraps another forwards the
     * call: it has no default.
     */
    suspend fun voidRequest(ref: AggregateRef, requestId: String, sourceAppendId: String?): RequestLookup

    /**
     * Whether one request id sent to [one] and to [other] meets at one request key here: an append of it to either then
     * meets what the other's committed or voided, so at most one commits. False for another type or tenant, and for
     * another partition where a request key is unique within a partition. Reads nothing. A log that wraps another
     * forwards the call: it has no default.
     */
    fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean

    /**
     * The claim of the aggregate that the creation of request [requestId] within [tenantId] in [type] targets:
     * [claim], the attempt's own (its freshly drawn id), when the request has none, else the request's first claim.
     * Admission calls it, after [findByRequestId] found nothing committed, for a creation command that names no
     * aggregate, so that every attempt of one request targets one aggregate, in one partition, whatever the attempts'
     * draws.
     *
     * A log whose request key spans the aggregate type keeps no claims and returns [claim]: a second attempt's
     * stream, under another id, meets the first's at the key. A log whose key is narrower must claim:
     * insert-if-absent, one claim per (type, tenant, request), as durable as its streams. A claim lost while an
     * attempt of its request is still deciding lets a retry draw again, and both attempts may then commit, two
     * aggregates under two ids. A claim is never released: no bound holds an attempt, so no time after which a claim
     * is no longer needed. A log that wraps another forwards the call: it has no default, so that a wrapper written
     * by hand cannot drop the claims it does not forward.
     */
    suspend fun claimCreation(
        type: AggregateType,
        tenantId: String,
        requestId: String,
        claim: CreationClaim,
    ): CreationClaim

    /**
     * Whether this log holds at least one creation claim ([claimCreation]) for aggregate type [type] (in any tenant).
     *
     * A log whose request key spans the aggregate type keeps no creation claims and answers `false`. A log whose
     * request key is narrower than the aggregate type (such as MongoDB's, unique within a partition) reads its claims
     * store with majority durability so admission knows whether prior creations of [type] used claims before switching
     * to a partition-aiming generator. A log that wraps another forwards the call: it has no default, so that a wrapper
     * written by hand cannot silently drop it.
     */
    suspend fun hasCreationClaims(type: AggregateType): Boolean

    /**
     * The entries of [partition] after [after] (exclusive; null from the start), in sequence order, each with its
     * transport. The flow does not complete: after the committed entries it waits for new ones.
     *
     * Their commit times are not ordered along the sequence: a stream's is the node's clock reading when its attempt
     * opened (or its `@OccurredAt` time for imported history), and attempts of different aggregates are appended in
     * another order than they opened.
     */
    fun tail(partition: Int, after: Long? = null): Flow<LogEntry>

    /**
     * The sequence of the last entry committed in [partition], or null when the partition is empty: a figure (how far
     * the partition reaches, how far behind a reader is). A lower sequence may still commit after it where sequences
     * are given out ahead of their commits (MongoDB's blocks, of several nodes or of one node's group across several
     * collections), so a caller that needs a point nothing commits below reads [frontier].
     */
    suspend fun head(partition: Int): Long?

    /**
     * The frontier of [partition]: a sequence, at most the [head], at or below which no entry can commit any more, the
     * highest the log can tell; 0 when that is before the first. A subscription that starts from the end starts after it, as does any
     * caller that splits the partition into what has committed and what a [tail] will deliver: an entry that commits
     * after this read lies past it. Starting there may deliver again an entry that committed before the read, above a
     * lower sequence still open; never one at or below it.
     *
     * A log whose commits take their sequences in commit order (one counter, held until the commit) answers its head; a
     * log that gives its sequences out ahead of their commits (MongoDB's blocks) answers lower while one of them may
     * still commit below the head. A log that wraps another forwards it: it has no default, since the head in its place is
     * the wrong answer for exactly the log that needs another (#8429).
     */
    suspend fun frontier(partition: Int): Long

    /**
     * The head of each of [partitions], as [head] gives it, null for an empty one: every partition of [partitions] is a
     * key of the answer. A store that can reads them all at once, so a caller that needs many partitions' heads (a
     * node's lag sampler, a snapshot backfill, an access walk) pays one round trip rather than one a partition. By
     * default, [head] of each.
     */
    suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> = partitions.associateWith { head(it) }

    /**
     * The partitions among [cursors]' keys in which another writer may have appeared since this log was last asked
     * about them: a node's tails ask it, all their partitions at once, for the entries other nodes appended, which no
     * hand-over brings them. A partition named calls for a read of its head (and of the store past the cursor when the
     * head is past it); one not named means nothing new was seen, not that nothing lies past its cursor. It may name a
     * partition that holds nothing new: the caller then finds its head at its cursor.
     *
     * A store without block tracking answers the exact partitions whose [heads] are past their cursors ([cursors]
     * gives each partition's last sequence the caller has). A store may instead answer from less than the heads and
     * from what it remembers of its previous answers, naming a partition once for each change it sees there; it
     * forgets a partition that a call does not ask about, so the next call that asks about it starts afresh. MongoDB's
     * log does so: it names a partition whose counter lists another node's block it had not listed at the previous call,
     * past the cursor ([cursors] serve it to leave out a block the caller has read through), and retires its own block
     * that the other node's lies past, so that its next append lands past it and the caller's tail, busy with this
     * node's commits or not, reads the other node's entry in sequence order. A log that wraps another forwards the call:
     * it has no default, so that a wrapper written by hand cannot fall back silently.
     */
    suspend fun appendedElsewhere(cursors: Map<Int, Long>): Set<Int>

    /**
     * This node handed [partition] off: the commands it ran as the partition's owner are drained, and those it runs
     * for it from now on run without the lease ([ExecutionLease.NOT_HELD]). A backend that gives the owner its
     * sequences ahead finalizes those it did not give out, so the next owner's tail does not wait at them; others
     * validate `partition in 0 until partitions` and return. Called once per hand-off, before the lease is released; a
     * failure is logged and the hand-off goes on. A node that stops without handing off (a crash, a lost lease) does
     * not call it: its sequences are then resolved by the backend's tail, as before. A log that wraps another forwards
     * the call: it has no default, so that a wrapper written by hand cannot drop it silently.
     */
    suspend fun handedOff(partition: Int)
}

/** Whether the stream answered so may stand in the log. */
private val AppendOutcome.mayHaveCommitted: Boolean
    get() = this is AppendOutcome.Committed || this is AppendOutcome.Unknown

/** What a stream not tried is behind this outcome, when it tells of a store out of reach. */
private val AppendOutcome.outage: AppendOutcome.Unwritable?
    get() = when (this) {
        is AppendOutcome.Unknown -> AppendOutcome.Unwritable(cause)
        is AppendOutcome.Unwritable -> this
        else -> null
    }?.takeIf { it.cause is StorageUnavailableException }

/** Refuses [streams] of several contexts, or whose streams of one aggregate are no chain: the caller's defect. */
private fun requireGroup(streams: List<Append>) {
    if (streams.size < 2) return
    val context = streams.first().stream.ref.type.context
    require(streams.all { it.stream.ref.type.context == context }) { "A group commit appends streams of $context." }
    requireChains(streams)
}

private suspend fun unknownOrThrow(cancelled: CancellationException, written: Boolean): AppendOutcome {
    Fatals.fatalIn(cancelled)?.let { throw it }
    currentCoroutineContext().ensureActive()
    if (!written) throw cancelled
    return AppendOutcome.Unknown(cancelled)
}
