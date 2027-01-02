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

package me.ahoo.wow.runtime.health

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.LogGroupBackends
import me.ahoo.wow.runtime.subscription.Appender
import me.ahoo.wow.runtime.subscription.testLeaseGroup
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.log.readSnapshotTailApart
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What a node records of its stores' calls (review R3.5-3). */
class StoreActivityTest {
    private var now = 0L
    private val nanos = { now }

    @Test
    fun `failures should be counted within their window and a success should end the outage`() {
        val activity = StoreActivity(StoreActivity.LOG, "bank", nanos)
        activity.lastSuccess.assert().isEqualTo(StoreActivity.NONE)
        activity.failingSince.assert().isEqualTo(StoreActivity.NONE)
        now = 10
        activity.failed(StorageUnavailableException("down"))
        now = 20
        activity.failed(IllegalStateException("down"))
        activity.failingSince.assert().isEqualTo(10L)
        activity.lastError.assert().isEqualTo("IllegalStateException")
        activity.failuresWithin(1.minutes).assert().isEqualTo(2)
        now = 30
        activity.succeeded()
        activity.failingSince.assert().isEqualTo(StoreActivity.NONE)
        activity.lastSuccess.assert().isEqualTo(30L)
        now = 20 + 2.minutes.inWholeNanoseconds
        activity.failuresWithin(1.minutes).assert().isEqualTo(0)
        repeat(StoreActivity.MAX_RECENT + 10) { activity.failed(StorageUnavailableException("down")) }
        activity.failuresWithin(1.minutes).assert().isEqualTo(StoreActivity.MAX_RECENT)
        activity.probeStarted()
        activity.probing.assert().isEqualTo(now)
        activity.probeEnded()
        activity.probing.assert().isEqualTo(StoreActivity.NONE)
        activity.toString().assert().isEqualTo("StoreActivity(log, bank)")
    }

    @Test
    fun `a recorded call should record its success, or its failure, which it throws again`(): Unit = runBlocking {
        val activity = StoreActivity(StoreActivity.STORE, "main")
        activity.recorded { }
        activity.lastSuccess.assert().isNotEqualTo(StoreActivity.NONE)
        assertThrows<IllegalStateException> { runBlocking { activity.recorded { error("down") } } }
        activity.failingSince.assert().isNotEqualTo(StoreActivity.NONE)
        activity.lastError.assert().isEqualTo("IllegalStateException")
    }

    @Test
    fun `a tracked read with the snapshot should be recorded as the log's`(): Unit = runBlocking {
        val memory = InMemoryEventLog(2)
        val cart = me.ahoo.wow.runtime.subscription.cart("c-1")
        val reader = me.ahoo.wow.spi.log.SnapshotTailReader { ref, earlier ->
            memory.readSnapshotTailApart(ref, InMemorySnapshotStore(), earlier)
        }
        val untracked = NodeStores.track(
            "bank",
            ContextBackends(memory, InMemoryCheckpointStore(), InMemoryLeaseStore(), InMemoryFailureLedger()),
        )
        untracked.snapshotTails.of(cart.type).assert().isNull()
        val backends = NodeStores.track(
            "bank",
            ContextBackends(
                memory,
                InMemoryCheckpointStore(),
                InMemoryLeaseStore(),
                InMemoryFailureLedger(),
                snapshotTails = me.ahoo.wow.runtime.node.SnapshotTailReaders(reader),
            ),
        )
        val activity = activityOf(backends.log)!!
        backends.snapshotTails.of(cart.type)!!.readWithSnapshot(cart, 1).tail.streams.assert().isEmpty()
        activity.lastSuccess.assert().isNotEqualTo(StoreActivity.NONE)
    }

    @Test
    fun `a tracked log's heads of many partitions are a read of its store, which an outage fails`(): Unit = runBlocking {
        val memory = InMemoryEventLog(2)
        val backends = NodeStores.track(
            "bank",
            ContextBackends(memory, InMemoryCheckpointStore(), InMemoryLeaseStore(), InMemoryFailureLedger()),
        )
        val activity = activityOf(backends.log)!!
        backends.log.heads(listOf(0, 1)).assert().isEqualTo(mapOf(0 to null, 1 to null))
        backends.log.appendedElsewhere(mapOf(0 to 0L, 1 to 0L)).assert().isEmpty()
        activity.lastSuccess.assert().isNotEqualTo(StoreActivity.NONE)
        activity.failingSince.assert().isEqualTo(StoreActivity.NONE)
        val failing = trackedLog(
            object : me.ahoo.wow.spi.log.EventLog by memory {
                override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> =
                    throw StorageUnavailableException("down")
            },
            activity,
        )
        assertThrows<StorageUnavailableException> { runBlocking { failing.heads(listOf(0)) } }
        activity.failingSince.assert().isNotEqualTo(StoreActivity.NONE)
    }

    @Test
    fun `a tracked log's frontier is its store's own, never its head in its place`(): Unit = runBlocking {
        val memory = InMemoryEventLog(2)
        val activity = activityOf(
            NodeStores.track(
                "bank",
                ContextBackends(memory, InMemoryCheckpointStore(), InMemoryLeaseStore(), InMemoryFailureLedger()),
            ).log,
        )!!
        // Another node's open block below the head (MongoDB, #8429): the store's frontier is below its head.
        val behind = trackedLog(
            object : me.ahoo.wow.spi.log.EventLog by memory {
                override suspend fun frontier(partition: Int): Long = 7L
            },
            activity,
        )
        behind.frontier(0).assert().isEqualTo(7L)
        activity.lastSuccess.assert().isNotEqualTo(StoreActivity.NONE)
    }

    @Test
    fun `a tracked log's void is its store's own, recorded as a call of the store`(): Unit = runBlocking {
        val memory = InMemoryEventLog(2)
        val activity = activityOf(
            NodeStores.track(
                "bank",
                ContextBackends(memory, InMemoryCheckpointStore(), InMemoryLeaseStore(), InMemoryFailureLedger()),
            ).log,
        )!!
        val tracked = trackedLog(memory, activity)
        val ref = AggregateType("bank", "account").ref("t", "a-1")
        tracked.voidRequest(ref, "r-1", "append-1").assert().isEqualTo(RequestLookup.Voided.of("append-1"))
        memory.findByRequestId(ref, "r-1").assert().isEqualTo(RequestLookup.Voided.of("append-1"))
        tracked.hasCreationClaims(ref.type).assert().isFalse()
        tracked.readKeyChanges(ref, 1).assert().isEmpty()
        activity.lastSuccess.assert().isNotEqualTo(StoreActivity.NONE)
    }

    @Test
    fun `a tracked log says of two aggregates' request key what its store's does, which is no call of the store`() {
        val memory = InMemoryEventLog(2)
        val account = AggregateType("bank", "account")
        val first = account.ref("t", "a-1")
        val second = account.ref("t", "a-2")
        val activity = StoreActivity(StoreActivity.LOG, "bank")
        trackedLog(memory, activity).sharesRequestKey(first, second).assert().isTrue()
        val narrow = object : EventLog by memory {
            override fun sharesRequestKey(one: AggregateRef, other: AggregateRef): Boolean = one == other
        }
        trackedLog(narrow, activity).sharesRequestKey(first, second).assert().isFalse()
        activity.lastSuccess.assert().isEqualTo(StoreActivity.NONE)
    }

    @Test
    fun `a tracked log should record its reads, appends and outages, and only the store's`(): Unit = runBlocking {
        val memory = InMemoryEventLog(2)
        val other = InMemoryEventLog(2)
        val backends = NodeStores.track(
            "bank",
            ContextBackends(
                memory,
                InMemoryCheckpointStore(),
                InMemoryLeaseStore(),
                InMemoryFailureLedger(),
                groups = listOf(
                    LogGroupBackends(
                        "archive",
                        setOf(AggregateType("bank", "archive")),
                        other,
                        InMemoryCheckpointStore(),
                        InMemoryFailureLedger(),
                    ),
                ),
            ),
        )
        activityOf(backends.groups.single().log)!!.name.assert().isEqualTo("bank#archive")
        activityOf(backends.leases)!!.kind.assert().isEqualTo(StoreActivity.LEASES)
        activityOf(memory).assert().isNull()
        activityOf(InMemoryLeaseStore()).assert().isNull()
        val log = backends.log
        val activity = activityOf(log)!!
        activity.name.assert().isEqualTo("bank")
        log.toString().assert().isEqualTo(memory.toString())
        log.partitions.assert().isEqualTo(2)

        val appender = Appender(log)
        appender.append("c-1")
        val success = activity.lastSuccess
        success.assert().isNotEqualTo(StoreActivity.NONE)
        val ref = me.ahoo.wow.runtime.subscription.cart("c-1")
        log.read(ref).toList().size.assert().isEqualTo(1)
        log.readEntries(ref).toList().size.assert().isEqualTo(1)
        log.readTail(ref, 1, 1).streams.size.assert().isEqualTo(1)
        log.tail(me.ahoo.wow.spi.log.Partitioner.partitionOf(ref, 2)).let { tail ->
            kotlinx.coroutines.withTimeoutOrNull(100) { tail.collect { } }
        }
        log.positionOf(ref, 1).assert().isNotNull()
        log.head(0)
        log.handedOff(0)
        log.findByRequestId(ref.type, "t", "missing").assert().isNull()
        log.appendAll(emptyList()).assert().isEmpty()
        activity.failingSince.assert().isEqualTo(StoreActivity.NONE)

        // A defect is not an outage; an unavailable store is.
        val failing = trackedLog(
            object : me.ahoo.wow.spi.log.EventLog by memory {
                override suspend fun head(partition: Int): Long? = throw IllegalArgumentException("defect")

                override fun tail(partition: Int, after: Long?) = kotlinx.coroutines.flow.flow<me.ahoo.wow.spi.log.LogEntry> {
                    throw StorageUnavailableException("down")
                }
            },
            activity,
        )
        assertThrows<IllegalArgumentException> { runBlocking { failing.head(0) } }
        activity.failingSince.assert().isEqualTo(StoreActivity.NONE)
        assertThrows<StorageUnavailableException> { runBlocking { failing.tail(0).toList() } }
        activity.failingSince.assert().isNotEqualTo(StoreActivity.NONE)
        activity.lastError.assert().isEqualTo("StorageUnavailableException")
    }

    @Test
    fun `a group the store answers all Unwritable is a call it answered, so it ends an outage`(): Unit =
        runBlocking {
            val activity = StoreActivity(StoreActivity.LOG, "bank")
            val refusal = IllegalStateException("no collection for bank.refund")
            val refusing = trackedLog(
                object : me.ahoo.wow.spi.log.EventLog by InMemoryEventLog(2) {
                    override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
                        streams.map { AppendOutcome.Unwritable.of(refusal) }
                },
                activity,
            )
            activity.failed(StorageUnavailableException("down"))
            activity.failingSince.assert().isNotEqualTo(StoreActivity.NONE)

            val ref = me.ahoo.wow.runtime.subscription.cart("c-1")
            val events = listOf(EventRecord("Added", 1, "{}"))
            val stream = EventStreamRecord(ref, 1, "c-1", "r-1", "Act", 0L, events, Scope.NONE)
            refusing.appendAll(listOf(Append.of(stream))).assert().containsExactly(AppendOutcome.Unwritable.of(refusal))

            activity.failingSince.assert().isEqualTo(StoreActivity.NONE)
            activity.lastSuccess.assert().isNotEqualTo(StoreActivity.NONE)
        }

    /** A tracked log whose every appendAll, and append with the first of them, answers [outcomes]. */
    private fun answering(activity: StoreActivity, vararg outcomes: AppendOutcome): EventLog = trackedLog(
        object : EventLog by InMemoryEventLog(2) {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome = outcomes[0]

            override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> = outcomes.toList()
        },
        activity,
    )

    private fun streams(count: Int): List<Append> {
        val events = listOf(EventRecord("Added", 1, "{}"))
        val ref = me.ahoo.wow.runtime.subscription.cart("c-1")
        return (1..count).map {
            Append.of(
                EventStreamRecord(ref, it, "c-$it", "r-$it", "Act", 0L, events, Scope.NONE, appendId = "append-$it"),
            )
        }
    }

    @Test
    fun `an append the store was not reached for, or did not answer, is an outage whose start stays`(): Unit =
        runBlocking {
            val down = StorageUnavailableException("down")
            listOf(AppendOutcome.Unwritable.of(down), AppendOutcome.Unknown.of(down)).forEach { outage ->
                val ticks = AtomicLong()
                val activity = StoreActivity(StoreActivity.LOG, "bank") { ticks.addAndGet(10) }
                val log = answering(activity, outage, outage)
                log.append(streams(1).single().stream).assert().isSameAs(outage)
                val since = activity.failingSince
                since.assert().isNotEqualTo(StoreActivity.NONE)
                log.appendAll(streams(2)).size.assert().isEqualTo(2)
                log.append(streams(1).single().stream)
                activity.failingSince.assert().describedAs("$outage").isEqualTo(since)
                activity.lastSuccess.assert().isEqualTo(StoreActivity.NONE)
                activity.lastError.assert().isEqualTo("StorageUnavailableException")
                activity.failuresWithin(1.minutes).assert().isEqualTo(4)
            }
        }

    @Test
    fun `a stream not tried behind an outage is no answer of the store, and a committed one beside it is`(): Unit =
        runBlocking {
            val outage = AppendOutcome.Unwritable.of(StorageUnavailableException("down"))
            val activity = StoreActivity(StoreActivity.LOG, "bank")
            answering(activity, outage, AppendOutcome.Conflict(0)).appendAll(streams(2))
            activity.lastSuccess.assert().isEqualTo(StoreActivity.NONE)
            activity.failingSince.assert().isNotEqualTo(StoreActivity.NONE)

            val committed = AppendOutcome.Committed.of(LogPosition(0, 1))
            answering(activity, committed, outage).appendAll(streams(2))
            activity.lastSuccess.assert().isNotEqualTo(StoreActivity.NONE)
            activity.failingSince.assert().isGreaterThanOrEqualTo(activity.lastSuccess)

            // A conflict, or a type it cannot take, is an answer.
            answering(activity, AppendOutcome.Conflict(3), AppendOutcome.Unwritable.of(IllegalStateException("none")))
                .appendAll(streams(2))
            activity.failingSince.assert().isEqualTo(StoreActivity.NONE)
        }

    @Test
    fun `a tracked log that walks should pass on the schemas its node serves, so its stores record their walks`(): Unit =
        runBlocking {
            val memory = InMemoryEventLog(2)
            val tracked = trackedLog(memory, StoreActivity(StoreActivity.LOG, "bank"))
            val ref = me.ahoo.wow.runtime.subscription.cart("c-1")
            checkNotNull(tracked.accessWalks).serve(mapOf(ref.type to "region:string"))
            Appender(tracked).append("c-1")
            memory.accessWalks.walk(ref.type).assert().isEqualTo(AccessWalk.created("region:string"))
        }

    @Test
    fun `a tracked lease store should record every call, any failure an outage`(): Unit = runBlocking {
        val activity = StoreActivity(StoreActivity.LEASES, "bank")
        val memory = InMemoryLeaseStore()
        val leases = trackedLeases(memory, activity)
        leases.toString().assert().isEqualTo(memory.toString())
        leases.heartbeat("g", "n", "a:1", 10.seconds)
        leases.members("g").size.assert().isEqualTo(1)
        leases.acquire(testLeaseGroup("g"), 0, "n", 10.seconds).assert().isNotNull()
        leases.renew(testLeaseGroup("g"), listOf(0), "n", 10.seconds).size.assert().isEqualTo(1)
        leases.owners(testLeaseGroup("g")).size.assert().isEqualTo(1)
        leases.release(testLeaseGroup("g"), 0, "n").assert().isTrue()
        leases.leave("g", "n")
        activity.lastSuccess.assert().isNotEqualTo(StoreActivity.NONE)
        val broken = trackedLeases(
            object : me.ahoo.wow.spi.subscription.LeaseStore by memory {
                override suspend fun members(group: String, membership: String) = throw IllegalStateException("refused")
            },
            activity,
        )
        assertThrows<IllegalStateException> { runBlocking { broken.members("g") } }
        activity.failingSince.assert().isNotEqualTo(StoreActivity.NONE)
    }
}
