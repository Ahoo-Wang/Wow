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

package me.ahoo.wow.runtime.log

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.cancelledByFatal
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.committed
import me.ahoo.wow.runtime.overflown
import me.ahoo.wow.runtime.snapshot.SnapshotStoreRouter
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.notAppendedAfter
import me.ahoo.wow.spi.log.readSnapshotTailApart
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.CopyOnWriteArrayList

/** The log and the snapshots of a context whose aggregates are in two groups (decision D177). */
class LogGroupRouterTest {
    private val orders = AggregateType("sales", "order")
    private val invoices = AggregateType("sales", "invoice")
    private val receipts = AggregateType("sales", "receipt")
    private val default = InMemoryEventLog(PARTITIONS)
    private val grouped = InMemoryEventLog(PARTITIONS)
    private val router = LogGroupRouter(default, mapOf(invoices to grouped))

    private fun stream(
        ref: AggregateRef,
        requestId: String? = null,
        commitTime: Long = 1L,
        version: Int = 1,
    ): EventStreamRecord {
        val resolvedRequestId = requestId ?: "${ref.id}-$version"
        return EventStreamRecord(
            ref = ref,
            version = version,
            commandId = "command-$resolvedRequestId",
            requestId = resolvedRequestId,
            commandType = "${ref.type}.Act",
            commitTime = commitTime,
            events = listOf(EventRecord("${ref.type}.Acted", 1, "{}")),
            scope = Scope.NONE,
            appendId = "append-$resolvedRequestId",
        )
    }

    @Test
    fun `a hand-off reaches each group's log once`(): Unit = runBlocking {
        val told = CopyOnWriteArrayList<String>()
        fun telling(name: String, log: EventLog) = object : EventLog by log {
            override suspend fun handedOff(partition: Int) {
                told += "$name $partition"
            }
        }
        val defaultLog = telling("default", default)
        LogGroupRouter(defaultLog, mapOf(invoices to telling("grouped", grouped), receipts to defaultLog)).handedOff(1)
        told.assert().containsExactly("default 1", "grouped 1")
        // The in-memory log gives no sequences ahead: nothing to do, a partition it has.
        router.handedOff(0)
        assertThrows<IllegalArgumentException> { default.handedOff(PARTITIONS) }
    }

    @Test
    fun `each aggregate is appended to and read from its group's log`(): Unit = runBlocking {
        val order = orders.ref("t", "o-1")
        val invoice = invoices.ref("t", "i-1")
        router.append(stream(order), null).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        router.append(stream(invoice), null).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        default.read(invoice).toList().assert().isEmpty()
        grouped.read(order).toList().assert().isEmpty()
        router.read(invoice).toList().assert().hasSize(1)
        router.readEntries(order).toList().assert().hasSize(1)
        router.readTail(invoice, 1, 1).streams.assert().hasSize(1)
        router.readSnapshotTailApart(invoice, me.ahoo.wow.kernel.memory.InMemorySnapshotStore(), 1).tail.streams
            .assert().hasSize(1)
        router.positionOf(invoice, 1)?.sequence.assert().isEqualTo(1L)
        router.findByRequestId(invoices, "t", "i-1-1").committed()?.ref.assert().isEqualTo(invoice)
        router.findByRequestId(orders, "t", "i-1-1").assert().isNull()
        router.logOf(invoices).assert().isSameAs(grouped)
        router.logOf(orders).assert().isSameAs(default)
        router.partitions.assert().isEqualTo(PARTITIONS)
    }

    @Test
    fun `a request is voided in its group's log, where its appends and lookups meet the void`(): Unit = runBlocking {
        val invoice = invoices.ref("t", "i-9")
        router.voidRequest(invoice, "i-9-1", "append-1").assert().isEqualTo(RequestLookup.Voided.of("append-1"))
        grouped.findByRequestId(invoice, "i-9-1").assert().isEqualTo(RequestLookup.Voided.of("append-1"))
        default.findByRequestId(invoice, "i-9-1").assert().isNull()
        router.append(stream(invoice, version = 1), null).assert().isEqualTo(AppendOutcome.Voided.of("append-1"))
    }

    @Test
    fun `an append of several groups' streams returns the outcomes in the streams' order`(): Unit = runBlocking {
        grouped.append(stream(invoices.ref("t", "i-2")))
        val streams = listOf(
            stream(invoices.ref("t", "i-1")),
            stream(orders.ref("t", "o-1")),
            stream(invoices.ref("t", "i-2")),
        )
        val outcomes = router.appendAll(streams.map { Append.of(it) })
        outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        outcomes[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        (outcomes[2] as AppendOutcome.AlreadyCommitted).existing.ref.assert().isEqualTo(invoices.ref("t", "i-2"))
        default.read(orders.ref("t", "o-1")).toList().assert().hasSize(1)
        router.appendAll(listOf(Append.of(stream(orders.ref("t", "o-2"))))).single().assert()
            .isInstanceOf(AppendOutcome.Committed::class.java)
        grouped.read(invoices.ref("t", "i-2")).toList().assert().hasSize(1)
    }

    @Test
    fun `a stream that names no append in one group leaves nothing of the call in another's log`(): Unit = runBlocking {
        val order = stream(orders.ref("t", "o-1"))
        listOf("", "   ").forEach { blank ->
            val invoice = stream(invoices.ref("t", "i-1")).copyWith(appendId = blank)
            assertThrows<IllegalArgumentException> { router.appendAll(listOf(order, invoice).map { Append.of(it) }) }
                .message.assert().contains("${invoice.ref}@1", "appendId")
            default.read(order.ref).toList().assert().isEmpty()
            grouped.read(invoice.ref).toList().assert().isEmpty()
        }
        router.appendAll(listOf(Append.of(order))).single().assert().isInstanceOf(AppendOutcome.Committed::class.java)
    }

    @Test
    fun `a group's log that fails once another group's share may have committed does not throw the call`(): Unit =
        runBlocking {
            val lost = IllegalStateException("The pool timed out.")
            val third = InMemoryEventLog(PARTITIONS)
            val router = LogGroupRouter(default, mapOf(invoices to failing(lost), receipts to third))
            // The default group's share is first and commits; the invoices' failure is unknown for each of its
            // streams, and the receipts' share after it is not tried.
            val streams = listOf(
                stream(orders.ref("t", "o-1")),
                stream(invoices.ref("t", "i-1")),
                stream(receipts.ref("t", "r-1")),
            )
            val outcomes = router.appendAll(streams.map { Append.of(it) })
            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            (outcomes[1] as AppendOutcome.Unknown).cause.assert().isSameAs(lost)
            (outcomes[2] as AppendOutcome.Unknown).cause.assert().isSameAs(lost)
            third.read(receipts.ref("t", "r-1")).toList().assert().isEmpty()
            // A share whose outcome is unknown may have committed too.
            val timedOut = IllegalStateException("timed out")
            val unknown = object : EventLog by third {
                override suspend fun appendAll(
                    streams: List<Append>,
                ): List<AppendOutcome> = streams.map { AppendOutcome.Unknown(timedOut) }
            }
            val afterUnknown = LogGroupRouter(default, mapOf(invoices to failing(lost), receipts to unknown))
            val shares =
                listOf(Append.of(stream(receipts.ref("t", "r-2"))), Append.of(stream(invoices.ref("t", "i-2"))))
            afterUnknown.appendAll(shares).map { (it as AppendOutcome.Unknown).cause }.assert()
                .containsExactly(timedOut, lost)
        }

    @Test
    fun `a failing group's streams are each unknown, a skipped group's later stream the conflict behind its first`():
        Unit = runBlocking {
        val lost = IllegalStateException("The pool timed out.")
        val third = InMemoryEventLog(PARTITIONS)
        val router = LogGroupRouter(default, mapOf(invoices to failing(lost), receipts to third))
        val i1 = stream(invoices.ref("t", "i-1"), version = 1)
        val i2 = stream(invoices.ref("t", "i-1"), version = 2)
        val r1 = stream(receipts.ref("t", "r-1"), version = 1)
        val r2 = stream(receipts.ref("t", "r-1"), version = 2)
        val streams = listOf(stream(orders.ref("t", "o-1")), i1, i2, r1, r2)
        val outcomes = router.appendAll(streams.map { Append.of(it) })
        outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        // The failing group's log was called: each of its streams may have committed (#9776).
        (outcomes[1] as AppendOutcome.Unknown).cause.assert().isSameAs(lost)
        (outcomes[2] as AppendOutcome.Unknown).cause.assert().isSameAs(lost)
        // The skipped group's log was never called: its later stream is the conflict behind its first (#8112).
        (outcomes[3] as AppendOutcome.Unknown).cause.assert().isSameAs(lost)
        outcomes[4].assert().isEqualTo(notAppendedAfter(r1, outcomes[3]))
    }

    @Test
    fun `a group's log that fails while no other share may have committed is thrown, a cancellation too`(): Unit =
        runBlocking {
            val lost = IllegalStateException("The pool timed out.")
            val router = LogGroupRouter(default, mapOf(invoices to failing(lost)))
            val first = listOf(Append.of(stream(invoices.ref("t", "i-1"))), Append.of(stream(orders.ref("t", "o-1"))))
            assertThrows<IllegalStateException> { runBlocking { router.appendAll(first) } }.assert().isSameAs(lost)
            // A share that only conflicted wrote nothing.
            default.append(stream(orders.ref("t", "o-2")))
            val conflicted = listOf(
                Append.of(stream(orders.ref("t", "o-2"), requestId = "o-2-again")),
                Append.of(stream(invoices.ref("t", "i-2"))),
            )
            assertThrows<IllegalStateException> { runBlocking { router.appendAll(conflicted) } }.assert().isSameAs(lost)
            val cancelling = LogGroupRouter(default, mapOf(invoices to failing(CancellationException("cancelled"))))
            val streams = listOf(Append.of(stream(invoices.ref("t", "i-3"))), Append.of(stream(orders.ref("t", "o-3"))))
            assertThrows<CancellationException> { runBlocking { cancelling.appendAll(streams) } }
        }

    @Test
    fun `a store's cancellation once another share may have committed is that group's unknown (#9776)`(): Unit =
        runBlocking {
            val store = CancellationException("The driver was interrupted.")
            val router = LogGroupRouter(default, mapOf(invoices to failing(store)))
            val streams = listOf(
                Append.of(stream(orders.ref("t", "o-4"))),
                Append.of(stream(invoices.ref("t", "i-4"), version = 1)),
                Append.of(stream(invoices.ref("t", "i-4"), version = 2)),
            )
            val outcomes = router.appendAll(streams)
            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            // Each stream the cancelled group's log was called with, never the conflict behind the first.
            (outcomes[1] as AppendOutcome.Unknown).cause.assert().isSameAs(store)
            (outcomes[2] as AppendOutcome.Unknown).cause.assert().isSameAs(store)
        }

    @Test
    fun `the caller's own cancellation is thrown, whatever another share committed`(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val hanging = object : EventLog by InMemoryEventLog(PARTITIONS) {
            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val router = LogGroupRouter(default, mapOf(invoices to hanging))
        val streams = listOf(Append.of(stream(orders.ref("t", "o-5"))), Append.of(stream(invoices.ref("t", "i-5"))))
        var result: Result<List<AppendOutcome>>? = null
        val call = launch { result = runCatching { router.appendAll(streams) } }
        entered.await()
        call.cancel()
        call.join()
        result!!.exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun `a group's share the store cannot take is answered by its log, and the shares after it go on`(): Unit =
        runBlocking {
            // #7622: a share of refused streams alone is answered, not thrown, so it neither throws the call nor
            // makes the shares after it unknown.
            val refused = IllegalStateException("The collection does not exist.")
            val unwritable = object : EventLog by grouped {
                override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
                    streams.map { AppendOutcome.Unwritable(refused) }
            }
            val third = InMemoryEventLog(PARTITIONS)
            val router = LogGroupRouter(default, mapOf(invoices to unwritable, receipts to third))
            val streams = listOf(
                stream(invoices.ref("t", "i-1")),
                stream(orders.ref("t", "o-1")),
                stream(receipts.ref("t", "r-1")),
            )
            val outcomes = router.appendAll(streams.map { Append.of(it) })
            outcomes[0].assert().isEqualTo(AppendOutcome.Unwritable(refused))
            outcomes[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            outcomes[2].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            third.read(receipts.ref("t", "r-1")).toList().size.assert().isEqualTo(1)
        }

    @Test
    fun `a group whose store is out of reach leaves the groups after it surely not appended`(): Unit = runBlocking {
        val outage = StorageUnavailableException("The store is out of reach.")
        val third = InMemoryEventLog(PARTITIONS)
        val router = LogGroupRouter(default, mapOf(invoices to failing(outage), receipts to third))
        val receipt = receipts.ref("t", "r-7")
        val streams = listOf(
            stream(orders.ref("t", "o-7")),
            stream(invoices.ref("t", "i-7")),
            stream(receipt, version = 1),
            stream(receipt, version = 2),
        )
        val outcomes = router.appendAll(streams.map { Append.of(it) })
        outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        // Its log was called and threw, which says nothing of its stream.
        (outcomes[1] as AppendOutcome.Unknown).cause.assert().isSameAs(outage)
        outcomes.drop(2).forEach { (it as AppendOutcome.Unwritable).cause.assert().isSameAs(outage) }
        third.read(receipt).toList().assert().isEmpty()
    }

    @Test
    fun `an error of a group's log after another share committed is unknown, and one fatal to the JVM is thrown`(): Unit =
        runBlocking {
            fun streams(id: String) =
                listOf(orders, invoices).map { Append.of(stream(it.ref("t", id))) }
            val error = NoClassDefFoundError("A driver's class.")
            val outcomes = LogGroupRouter(default, mapOf(invoices to failing(error))).appendAll(streams("8"))
            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            (outcomes[1] as AppendOutcome.Unknown).cause.assert().isSameAs(error)

            val fatal = OutOfMemoryError("not really")
            val router = LogGroupRouter(default, mapOf(invoices to failing(fatal)))
            runCatching { router.appendAll(streams("9")) }.exceptionOrNull().assert().isSameAs(fatal)
        }

    @Test
    fun `a fatal error below what a group's log threw is thrown, and any other failure the group's`(): Unit =
        runBlocking {
            fun streams(id: String) =
                listOf(orders, invoices).map { Append.of(stream(it.ref("t", id))) }
            val fatal = OutOfMemoryError("not really")
            val cancelled = CancellationException("The store's own.").apply { addSuppressed(fatal) }
            (carrying(fatal) + cancelled).forEachIndexed { index, failure ->
                val router = LogGroupRouter(default, mapOf(invoices to failing(failure)))
                runCatching { router.appendAll(streams("fatal-$index")) }.exceptionOrNull()
                    .assert().describedAs(failure.toString()).isSameAs(fatal)
            }
            listOf(overflown(), cancelledByFatal()).forEachIndexed { index, failure ->
                val router = LogGroupRouter(default, mapOf(invoices to failing(failure)))
                val outcomes = router.appendAll(streams("harmless-$index"))
                outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
                (outcomes[1] as AppendOutcome.Unknown).cause.assert().isSameAs(failure)
                // Nothing was committed before it: thrown as it is.
                runCatching { router.appendAll(streams("first-$index").reversed()) }.exceptionOrNull()
                    .assert().isSameAs(failure)
            }
        }

    /** A group's log whose every group commit throws [failure]. */
    private fun failing(failure: Throwable): EventLog = object : EventLog by grouped {
        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
            throw failure
    }

    @Test
    fun `a request of any type is the earliest committed among the groups`(): Unit = runBlocking {
        router.append(stream(invoices.ref("t", "i-1"), requestId = "shared", commitTime = 5), null)
        router.append(stream(orders.ref("t", "o-1"), requestId = "shared", commitTime = 7), null)
        router.findByRequestId(invoices, "t", "shared").committed()?.ref.assert().isEqualTo(invoices.ref("t", "i-1"))
        router.findByRequestId(invoices, "t", "missing").assert().isNull()
    }

    @Test
    fun `a creation's claim goes to its type's group log`(): Unit = runBlocking {
        val claimed = CreationClaim.of("i-1", Scope("alice"))
        val claims = CopyOnWriteArrayList<AggregateType>()
        val claiming = object : EventLog by grouped {
            override suspend fun claimCreation(
                type: AggregateType,
                tenantId: String,
                requestId: String,
                claim: CreationClaim,
            ): CreationClaim = claimed.also { claims += type }

            override suspend fun hasCreationClaims(type: AggregateType): Boolean = type == invoices
        }
        val routed = LogGroupRouter(default, mapOf(invoices to claiming))
        routed.claimCreation(invoices, "t", "r-1", CreationClaim.of("i-2", Scope("bob"))).assert().isSameAs(claimed)
        routed.hasCreationClaims(invoices).assert().isTrue()
        routed.hasCreationClaims(orders).assert().isFalse()
        routed.readKeyChanges(invoices.ref("t", "i-1"), 1).assert().isEmpty()
        routed.readKeyChanges(orders.ref("t", "o-1"), 1).assert().isEmpty()
        val own = CreationClaim.of("o-1", Scope("bob"))
        routed.claimCreation(orders, "t", "r-1", own).assert().isSameAs(own)
        claims.assert().containsExactly(invoices)
    }

    @Test
    fun `whether two aggregates share a request key is their type's group log's to say, and two types never do`() {
        fun answering(log: EventLog, rule: (AggregateRef, AggregateRef) -> Boolean) = object : EventLog by log {
            override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean = rule(one, other)
        }
        val order = orders.ref("t", "o-1")
        val invoice = invoices.ref("t", "i-1")
        // The default log's request key spans the type; the group's meets one aggregate's own appends alone.
        val routed = LogGroupRouter(default, mapOf(invoices to answering(grouped) { one, other -> one == other }))
        routed.sharesRequestKey(order, orders.ref("t", "o-2")).assert().isTrue()
        routed.sharesRequestKey(order, orders.ref("other", "o-2")).assert().isFalse()
        routed.sharesRequestKey(invoice, invoices.ref("t", "i-2")).assert().isFalse()
        routed.sharesRequestKey(invoice, invoice).assert().isTrue()
        // Two types' streams may lie in two logs: neither log is asked.
        val always = LogGroupRouter(
            answering(default) { _, _ -> true },
            mapOf(invoices to answering(grouped) { _, _ -> true }),
        )
        always.sharesRequestKey(order, invoice).assert().isFalse()
        always.sharesRequestKey(invoice, order).assert().isFalse()
        always.sharesRequestKey(order, receipts.ref("t", "r-1")).assert().isFalse()
    }

    @Test
    fun `a partition is read in each group's log, not here`(): Unit = runBlocking {
        assertThrows<UnsupportedOperationException> { router.tail(0, null) }
        assertThrows<UnsupportedOperationException> { router.head(0) }
        assertThrows<UnsupportedOperationException> { router.frontier(0) }
        assertThrows<UnsupportedOperationException> { router.heads(listOf(0)) }
        assertThrows<UnsupportedOperationException> { router.appendedElsewhere(mapOf(0 to 0L)) }
    }

    @Test
    fun `the router takes several partitions a call when every group's log does`() {
        router.appendsAcrossPartitions.assert().isTrue()
        val single = object : EventLog by InMemoryEventLog(PARTITIONS) {
            override val appendsAcrossPartitions: Boolean get() = false
        }
        LogGroupRouter(default, mapOf(invoices to single)).appendsAcrossPartitions.assert().isFalse()
        LogGroupRouter(single, mapOf(invoices to grouped)).appendsAcrossPartitions.assert().isFalse()
    }

    @Test
    fun `the groups have the context's partitions, and one group is its own log`() {
        assertThrows<IllegalArgumentException> { LogGroupRouter(default, mapOf(invoices to InMemoryEventLog(1))) }
        LogGroupRouter.of(default, emptyMap()).assert().isSameAs(default)
        LogGroupRouter.of(default, mapOf(invoices to grouped)).assert().isInstanceOf(LogGroupRouter::class.java)
    }

    @Test
    fun `each aggregate's snapshot is in its type's store`(): Unit = runBlocking {
        val fallback = InMemorySnapshotStore()
        val own = InMemorySnapshotStore()
        val snapshots = SnapshotStoreRouter.of(fallback, mapOf(invoices to own))
        val invoice = SnapshotRecord(invoices.ref("t", "i-1"), 1, "fp", "{}", firstEventTime = 1, lastEventTime = 1)
        val order = SnapshotRecord(orders.ref("t", "o-1"), 1, "fp", "{}", firstEventTime = 1, lastEventTime = 1)
        snapshots.save(invoice).written.assert().isTrue()
        snapshots.save(order).written.assert().isTrue()
        own.load(invoice.ref).assert().isEqualTo(invoice)
        fallback.load(invoice.ref).assert().isNull()
        snapshots.load(order.ref).assert().isEqualTo(order)
        SnapshotStoreRouter.of(fallback, emptyMap()).assert().isSameAs(fallback)
    }

    private companion object {
        const val PARTITIONS = 2
    }
}
