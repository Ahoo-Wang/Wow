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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.runtime.node.ContextBackends
import me.ahoo.wow.runtime.node.NODE_SERVICE
import me.ahoo.wow.runtime.node.NodeSample
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.accountsManifest
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.subscription.EntryDecoder
import me.ahoo.wow.runtime.subscription.EntrySource
import me.ahoo.wow.runtime.subscription.ExternalSink
import me.ahoo.wow.runtime.subscription.LogSource
import me.ahoo.wow.runtime.subscription.PausedPartition
import me.ahoo.wow.runtime.subscription.SMALL_BACKLOG
import me.ahoo.wow.runtime.subscription.SinkPreparation
import me.ahoo.wow.runtime.subscription.StalledPartition
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionPosition
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.sink.PreparableSink
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.PartitionOffsets
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The subscriptions component of a node's health: behind, parking or paused is degraded and leaves the node ready, each
 * context's snapshot subscription with its own parked entries, a systemic pause degrading its subscription only.
 */
class NodeSubscriptionHealthTest : NodeHealthFixtures() {
    @Test
    fun `a subscription behind, parking or paused should be degraded, and leave the node ready`(): Unit =
        runBlocking {
            val node = node(
                subscriptions = {
                    listOf(
                        Subscription("Slow.onDeposit", SubscriptionFilter(BANK)) { slow.await() },
                        Subscription("Failing.onDeposit", SubscriptionFilter(BANK)) { error("Always fails.") },
                    )
                },
            )
            val paused = PausedPartition(
                testGroup("g"),
                "Slow.onDeposit",
                1,
                1_000,
                "a systemic failure: StorageUnavailableException: jdbc:postgresql://db-1/bank refused alice",
                "StorageUnavailableException",
            )
            val options = HealthOptions(storeDownAfter = Duration.ZERO, lagDegradedAt = 1, parkedDegradedAt = 5)
            val health = healthOf(node, options) {
                NodeHealth(node, it, options, pausedOf = { listOf(paused) }, clock = clockOf { 3_000 })
            }
            node.start()
            // A first sample, before anything parks: the parked count grows from it.
            health.sample()
            node.gateway.execute(deposit("a-1"))
            eventually {
                health.sample()
                health.health().component(NodeHealth.SUBSCRIPTIONS)!!.components.single()
                    .component("Failing.onDeposit")!!.details["parked"] == 1
            }
            val group = health.health().component(NodeHealth.SUBSCRIPTIONS)!!.components.single()
            group.status.assert().isEqualTo(HealthStatus.DEGRADED)
            val failing = group.component("Failing.onDeposit")!!
            failing.status.assert().isEqualTo(HealthStatus.DEGRADED)
            failing.details["parkedGrowing"].assert().isEqualTo(true)
            val behind = group.component("Slow.onDeposit")!!
            behind.status.assert().isEqualTo(HealthStatus.DEGRADED)
            (behind.details["lag"] as Long).assert().isGreaterThanOrEqualTo(1L)
            behind.details["paused"].assert().isEqualTo(
                // The failure's class alone, never its message, which here names a host and a user.
                listOf(mapOf("partition" to 1, "pausedMillis" to 2_000L, "failure" to "StorageUnavailableException")),
            )
            // Subscriptions never take the node out of service.
            health.readiness().status.assert().isEqualTo(HealthStatus.UP)
            slow.complete(Unit)
        }

    @Test
    fun `a subscription stalled in a partition should be degraded with how long, never the aggregate`(): Unit =
        runBlocking {
            val node = node(subscriptions = { listOf(Subscription("Slow.onDeposit", SubscriptionFilter(BANK)) {}) })
            val alice = AggregateType(BANK, "account").ref("t", "alice")
            val stalled = StalledPartition(testGroup("g"), "Slow.onDeposit", 2, 90.seconds, 1.minutes, alice)
            val health = healthOf(node, HealthOptions(storeDownAfter = Duration.ZERO)) {
                NodeHealth(node, it, HealthOptions(storeDownAfter = Duration.ZERO), stalledOf = { listOf(stalled) })
            }
            node.start()
            health.sample()
            val slow = health.health().component(NodeHealth.SUBSCRIPTIONS)!!.components.single()
                .component("Slow.onDeposit")!!
            slow.status.assert().isEqualTo(HealthStatus.DEGRADED)
            val expected = mapOf<String, Any>("partition" to 2, "stalledMillis" to 90_000L)
            slow.details["stalled"].assert().isEqualTo(listOf(expected))
            slow.details.toString().assert().doesNotContain("alice")
            // A stalled partition waits for its attempt: the node stays ready.
            health.readiness().status.assert().isEqualTo(HealthStatus.UP)
        }

    @Test
    fun `each context's snapshot subscription should show its own parked entries, never summed with another's`(): Unit =
        runBlocking {
            val ledgers = mapOf(BANK to InMemoryFailureLedger(), SHOP to InMemoryFailureLedger())
            val node = ServiceNode(
                NODE_SERVICE,
                "node-1",
                "node-1.internal:9090",
                listOf(account(), account(context = SHOP)),
                accountsManifest(BANK, SHOP),
                { context ->
                    ContextBackends(
                        log = InMemoryEventLog(PARTITIONS),
                        checkpoints = InMemoryCheckpointStore(),
                        leases = InMemoryLeaseStore(),
                        ledger = ledgers.getValue(context),
                        snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
                    )
                },
                channel,
                options = fastNodeOptions(),
            ).also { nodes += it }
            channel.bind(node.address, node.forwardHandler)
            ledgers.forEach { (context, ledger) ->
                ParkedAggregates(ledger).park(
                    ParkedAggregate.of(
                        SubscriptionId(context, "wow.snapshot"),
                        AggregateType(context, "account").ref("t", "a-1"),
                        0,
                        1,
                        "x",
                        0
                    )
                )
            }
            val health = health(node)
            node.start()
            health.sample()
            val groups = health.health().component(NodeHealth.SUBSCRIPTIONS)!!.components
            val parked = groups.associate { group -> group.name to group.component("wow.snapshot")?.details?.get("parked") }
            parked.values.assert().containsOnly(1)
            parked.size.assert().isEqualTo(2)
        }

    @Test
    fun `a partition the runtime paused on a systemic failure should degrade its subscription only (D243)`(): Unit =
        runBlocking {
            val node = node(
                subscriptions = {
                    listOf(
                        Subscription("Mirror.onDeposit", SubscriptionFilter(BANK)) {
                            throw StorageUnavailableException("The mirror's store is down.")
                        },
                    )
                },
            )
            val health = health(node)
            node.start()
            node.gateway.execute(deposit("a-1"))
            eventually { node.context(BANK).subscriptions.paused().isNotEmpty() }
            health.sample()
            val mirror = health.health().component(NodeHealth.SUBSCRIPTIONS)!!.components.single()
                .component("Mirror.onDeposit")!!
            mirror.status.assert().isEqualTo(HealthStatus.DEGRADED)
            @Suppress("UNCHECKED_CAST")
            val paused = (mirror.details["paused"] as List<Map<String, Any?>>).single()
            paused["partition"].assert().isEqualTo(node.context(BANK).subscriptions.paused().single().partition)
            // The failure's class name, never its message.
            (paused["failure"] as String).assert().matches("[\\w.$]+")
            paused.keys.assert().doesNotContain("reason")
            // A pause waits for what it depends on: the node stays ready and live.
            health.readiness().status.assert().isEqualTo(HealthStatus.UP)
            health.liveness().status.assert().isEqualTo(HealthStatus.UP)
        }

    /** A log whose [tail] holds each entry back until a signal is sent on [brought], while [head] already shows it. */
    private class LackingLog(private val delegate: EventLog) : EventLog by delegate {
        val brought = Channel<Unit>(Channel.UNLIMITED)

        override fun tail(partition: Int, after: Long?): Flow<LogEntry> = flow {
            delegate.tail(partition, after).collect { entry ->
                brought.receive()
                emit(entry)
            }
        }
    }

    @Test
    fun `a log whose head is past an entry it does not give degrades its subscription after a minute (#10643)`(): Unit =
        runBlocking {
            val lacking = LackingLog(InMemoryEventLog(PARTITIONS))
            val now = AtomicLong(1_000_000L)
            val appended = AtomicInteger(0)
            val node = waitNode(lacking)
            val health = healthAt(node, now)
            node.start()
            eventually { node.bankReading().size == PARTITIONS }

            // A quiet partition stays UP across a minute.
            health.sample()
            now.addAndGet(2.minutes.inWholeNanoseconds)
            health.sample()
            health.mirror().status.assert().isEqualTo(HealthStatus.UP)
            health.mirror().details.containsKey("waiting").assert().isFalse()

            // Append directly to the log so HandoffLog does not hand the entry to the tail in memory.
            appendTo(lacking, appended.incrementAndGet())
            val partition = (0 until PARTITIONS).single { lacking.head(it) == 1L }

            // First sample sees head > watermark; before 1m and before a confirming sample, health stays UP.
            health.sample()
            now.addAndGet(59.seconds.inWholeNanoseconds)
            health.sample()
            health.mirror().status.assert().isEqualTo(HealthStatus.UP)

            // Past 1m without a confirming sample stays UP; the confirming sample degrades and names the partition.
            now.addAndGet(1.seconds.inWholeNanoseconds)
            health.mirror().status.assert().isEqualTo(HealthStatus.UP)
            health.sample()
            health.mirror().status.assert().isEqualTo(HealthStatus.DEGRADED)
            health.mirror().details["waiting"].assert().isEqualTo(
                listOf(mapOf<String, Any>("partition" to partition, "waitingMillis" to 60_000L)),
            )
            // Elapsed waitingMillis grows between samples, while readiness stays UP.
            now.addAndGet(5.seconds.inWholeNanoseconds)
            health.mirror().details["waiting"].assert().isEqualTo(
                listOf(mapOf<String, Any>("partition" to partition, "waitingMillis" to 65_000L)),
            )
            health.readiness().status.assert().isEqualTo(HealthStatus.UP)

            // Once the entry is delivered, waiting ends on the next sample.
            lacking.brought.send(Unit)
            eventually { node.bankPositions().sumOf { it.watermark } == 1L }
            health.mirror().status.assert().isEqualTo(HealthStatus.DEGRADED)
            health.sample()
            health.mirror().status.assert().isEqualTo(HealthStatus.UP)
            health.mirror().details.containsKey("waiting").assert().isFalse()
        }

    @Test
    fun `a partition that catches up entry by entry stays UP (#10643)`(): Unit = runBlocking {
        val lacking = LackingLog(InMemoryEventLog(PARTITIONS))
        val now = AtomicLong(1_000_000L)
        val node = waitNode(lacking)
        val health = healthAt(node, now)
        node.start()
        eventually { node.bankReading().size == PARTITIONS }
        repeat(3) { appendTo(lacking, it + 1) }

        health.sample()
        (1L..3L).forEach { done ->
            now.addAndGet(59.seconds.inWholeNanoseconds)
            lacking.brought.send(Unit)
            eventually { node.bankPositions().sumOf { it.watermark } == done }
            health.sample()
            health.mirror().status.assert().isEqualTo(HealthStatus.UP)
            now.addAndGet(59.seconds.inWholeNanoseconds)
            health.sample()
            health.mirror().status.assert().isEqualTo(HealthStatus.UP)
        }
    }

    @Test
    fun `a handler that runs for long is stalled only, never waiting (#10643)`(): Unit = runBlocking {
        val now = AtomicLong(0L)
        val node = waitNode(InMemoryEventLog(PARTITIONS)) { slow.await() }
        val health = healthAt(node, now)
        node.start()
        node.gateway.execute(deposit("a-1"))
        eventually { node.bankPositions().sumOf { it.inFlight } == 1 }

        health.sample()
        now.addAndGet(2.minutes.inWholeNanoseconds)
        health.sample()
        health.mirror().status.assert().isEqualTo(HealthStatus.DEGRADED)
        health.mirror().details.containsKey("stalled").assert().isTrue()
        health.mirror().details.containsKey("waiting").assert().isFalse()

        slow.complete(Unit)
        eventually { node.bankPositions().sumOf { it.watermark } == 1L }
        health.sample()
        health.mirror().status.assert().isEqualTo(HealthStatus.UP)
    }

    @Test
    fun `a catch-up permit wait is not waiting, an unread head keeps a wait, and handing off clears it (#10643)`():
        Unit = runBlocking {
        val log = LackingLog(InMemoryEventLog(1))
        val head = SMALL_BACKLOG + 1
        repeat(head) { appendTo(log, it + 1) }
        val permits = Semaphore(1).also { it.acquire() }
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            InMemoryFailureLedger(),
            listOf(Subscription("projector", SubscriptionFilter(BANK)) {}),
            testOptions(),
            catchUps = permits,
        )
        val now = AtomicLong(1_000_000L)
        var paused: List<PausedPartition> = emptyList()
        val health = SubscriptionsHealth(HealthOptions(), Clock.systemUTC(), now::get, { paused }, { it.stalled() })
        fun sample(vararg heads: Pair<Int, Long>, unread: Boolean = false) = NodeSample(
            now.get(),
            heads.associate { (p, end) -> (runtime.shown() to p) to PartitionOffsets.of(0, end) },
            emptyMap(),
            null,
            if (unread) setOf(runtime.shown()) else emptySet(),
            emptySet(),
        )
        fun shown() = health.of(listOf(runtime), sample(0 to head.toLong()))
            .components.single().component("projector")!!

        runtime.start()
        try {
            runtime.startPartition(0)
            // Held back behind a catch-up permit: never reported as waiting.
            repeat(3) {
                health.sampled(listOf(runtime), sample(0 to head.toLong()))
                now.addAndGet(1.minutes.inWholeNanoseconds)
            }
            shown().status.assert().isEqualTo(HealthStatus.UP)
            shown().details.containsKey("waiting").assert().isFalse()

            // Once reading opens, a brief unread-heads sample preserves the wait start without advancing `seen`.
            permits.release()
            eventually { runtime.progressOf.reading().isNotEmpty() }
            health.sampled(listOf(runtime), sample(0 to head.toLong()))
            now.addAndGet(30.seconds.inWholeNanoseconds)
            health.sampled(listOf(runtime), sample(unread = true))
            now.addAndGet(30.seconds.inWholeNanoseconds)
            shown().status.assert().isEqualTo(HealthStatus.UP)
            health.sampled(listOf(runtime), sample(0 to head.toLong()))
            shown().status.assert().isEqualTo(HealthStatus.DEGRADED)
            shown().details["waiting"].assert().isEqualTo(
                listOf(mapOf<String, Any>("partition" to 0, "waitingMillis" to 60_000L)),
            )

            // Listed as paused hides `waiting` immediately, and clears it on the next sample.
            paused = listOf(PausedPartition(runtime.shown(), "projector", 0, 0L, "down", "StorageUnavailableException"))
            shown().details.containsKey("paused").assert().isTrue()
            shown().details.containsKey("waiting").assert().isFalse()
            health.sampled(listOf(runtime), sample(0 to head.toLong()))
            paused = emptyList()
            shown().status.assert().isEqualTo(HealthStatus.UP)

            // Re-establish wait, then hand off the partition: cleared immediately.
            health.sampled(listOf(runtime), sample(0 to head.toLong()))
            now.addAndGet(1.minutes.inWholeNanoseconds)
            health.sampled(listOf(runtime), sample(0 to head.toLong()))
            shown().details.containsKey("waiting").assert().isTrue()
            runtime.stopPartition(0)
            shown().status.assert().isEqualTo(HealthStatus.UP)
            shown().details.containsKey("waiting").assert().isFalse()
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `the partitions waiting for a catch-up permit are counted, degrading nothing, until they hold one or stop (#11569)`():
        Unit = runBlocking {
        val log = InMemoryEventLog(1)
        repeat(SMALL_BACKLOG + 1) { appendTo(log, it + 1) }
        val permits = Semaphore(1).also { it.acquire() }
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            InMemoryFailureLedger(),
            listOf(
                Subscription("projector", SubscriptionFilter(BANK)) {},
                Subscription("live", SubscriptionFilter(BANK), StartFrom.END) {},
            ),
            testOptions(),
            catchUps = permits,
        )
        val health =
            SubscriptionsHealth(HealthOptions(), Clock.systemUTC(), { 2L }, { it.paused() }, { it.stalled() })
        fun shown() = health.of(listOf(runtime), NodeSample(1L, emptyMap(), emptyMap(), null, emptySet(), emptySet()))
        fun ComponentHealth.waiting() = details["catchUpWaitingPartitions"]
        fun ComponentHealth.of(subscription: String) = components.single().component(subscription)!!

        runtime.start()
        try {
            shown().details.containsKey("catchUpWaitingPartitions").assert().isFalse()
            runtime.startPartition(0)
            eventually { shown().waiting() == 1 }
            shown().let {
                it.status.assert().isEqualTo(HealthStatus.UP)
                it.details.containsKey("sampledMillis").assert().isTrue()
                it.of("projector").waiting().assert().isEqualTo(1)
                // It reads on beside the one that waits.
                it.of("live").details.containsKey("catchUpWaitingPartitions").assert().isFalse()
            }

            runtime.stopPartition(0)
            shown().details.containsKey("catchUpWaitingPartitions").assert().isFalse()

            runtime.startPartition(0)
            eventually { shown().of("projector").waiting() == 1 }
            permits.release()
            eventually { shown().waiting() == null }
            shown().of("projector").details.containsKey("catchUpWaitingPartitions").assert().isFalse()
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `a PreparableSink still preparing is not reported as waiting (#10643)`(): Unit = runBlocking {
        val log = InMemoryEventLog(1)
        appendTo(log, 1)
        val preparing = CompletableDeferred<Unit>()
        val sink = object : PreparableSink {
            override suspend fun prepare() {
                preparing.await()
            }
        }
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            InMemoryFailureLedger(),
            listOf(
                Subscription("projector", SubscriptionFilter(BANK)) {},
                Subscription.sink(
                    name = "sink.account",
                    filter = SubscriptionFilter(BANK),
                    startFrom = StartFrom.BEGINNING,
                    decoder = EntryDecoder.RECORDS,
                    takesEventless = false,
                    externalSink = ExternalSink(preparation = SinkPreparation(sink)),
                ) {},
            ),
            testOptions(),
        )
        val now = AtomicLong(1_000_000L)
        val health = SubscriptionsHealth(
            HealthOptions(),
            Clock.systemUTC(),
            now::get,
            { it.paused() },
            { it.stalled() },
        )
        fun sample() = NodeSample(
            now.get(),
            mapOf((runtime.shown() to 0) to PartitionOffsets.of(0, 1)),
            emptyMap(),
            null,
            emptySet(),
            emptySet(),
        )

        runtime.start(setOf(0))
        try {
            // Wait until the partition is actively reading (projector appears in reading()), proving
            // sink.account is excluded by needsPreparation rather than by partition open timing.
            eventually { runtime.progressOf.reading().map { it.subscription } == listOf("projector") }
            health.sampled(listOf(runtime), sample())
            now.addAndGet(2.minutes.inWholeNanoseconds)
            health.sampled(listOf(runtime), sample())
            val component = health.of(listOf(runtime), sample()).components.single().component("sink.account")!!
            component.status.assert().isEqualTo(HealthStatus.UP)
            component.details.containsKey("waiting").assert().isFalse()
        } finally {
            preparing.complete(Unit)
            runtime.stop()
        }
    }

    @Test
    fun `a subscription still searching for its start is behind, never waiting nor caught up (#10654)`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(1)
            appendTo(log, 1)
            val searchable = CompletableDeferred<Unit>()
            val source = object : EntrySource by LogSource(log) {
                override suspend fun checkpointOf(start: SubscriptionStart, partition: Int): Long {
                    if (start is SubscriptionStart.At) searchable.await()
                    return LogSource(log).checkpointOf(start, partition)
                }
            }
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                source,
                InMemoryCheckpointStore(),
                InMemoryFailureLedger(),
                listOf(
                    Subscription("projector", SubscriptionFilter(BANK)) {},
                    Subscription("audit", SubscriptionFilter(BANK)) {},
                ),
                testOptions().copyWith(
                    starts = mapOf(
                        SubscriptionId(BANK, "audit") to SubscriptionStart.At(Instant.ofEpochSecond(4_000_000_000)),
                    ),
                ),
            )
            val now = AtomicLong(1_000_000L)
            val health = SubscriptionsHealth(
                HealthOptions(),
                Clock.systemUTC(),
                now::get,
                { it.paused() },
                { it.stalled() },
            )
            fun sample(start: Long, end: Long) = NodeSample(
                now.get(),
                mapOf((runtime.shown() to 0) to PartitionOffsets.of(start, end)),
                emptyMap(),
                null,
                emptySet(),
                emptySet(),
            )
            fun audit(sample: NodeSample) = health.of(listOf(runtime), sample).components.single().component("audit")!!

            runtime.start(setOf(0))
            try {
                eventually { runtime.progressOf.reading().map { it.subscription } == listOf("projector") }
                health.sampled(listOf(runtime), sample(0, 1))
                now.addAndGet(2.minutes.inWholeNanoseconds)
                health.sampled(listOf(runtime), sample(0, 1))
                audit(sample(0, 1)).status.assert().isEqualTo(HealthStatus.UP)
                audit(sample(0, 1)).details.containsKey("waiting").assert().isFalse()
                audit(sample(0, 1)).details["lag"].assert().isEqualTo(1L)
                // All a partition retains is before it, and it is behind one that holds nothing too.
                audit(sample(4, 9)).details["lag"].assert().isEqualTo(5L)
                audit(sample(0, 0)).details["lag"].assert().isEqualTo(1L)
                audit(sample(5, 5)).details["lag"].assert().isEqualTo(1L)

                searchable.complete(Unit)
                eventually { runtime.progressOf.reading().size == 2 }
                eventually { audit(sample(0, 1)).details["lag"] == 0L }
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `a subscription whose parked entries cannot be counted should be degraded with unread (#10656)`(): Unit =
        runBlocking {
            val failCount = AtomicBoolean(false)
            val backingLedger = InMemoryFailureLedger()
            val flakyLedger = object : FailureLedger by backingLedger {
                override suspend fun count(subscription: SubscriptionId, max: Int): Int {
                    if (failCount.get()) throw StorageUnavailableException("Ledger count failed.")
                    return backingLedger.count(subscription, max)
                }
            }
            val node = node(
                subscriptions = {
                    listOf(
                        Subscription("Failing.onDeposit", SubscriptionFilter(BANK)) {
                            error("broken")
                        },
                    )
                },
                backends = {
                    ContextBackends(
                        log = InMemoryEventLog(PARTITIONS),
                        checkpoints = InMemoryCheckpointStore(),
                        leases = leases,
                        ledger = flakyLedger,
                        snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
                    )
                },
            )
            val options = HealthOptions(storeDownAfter = Duration.ZERO, parkedDegradedAt = 1)
            val health = healthOf(node, options) { NodeHealth(node, it, options) }
            node.start()
            node.gateway.execute(deposit("a-1"))
            eventually {
                health.sample()
                health.health().component(NodeHealth.SUBSCRIPTIONS)!!.components.single()
                    .component("Failing.onDeposit")!!.details["parked"] == 1
            }
            health.health().component(NodeHealth.SUBSCRIPTIONS)!!.components.single()
                .component("Failing.onDeposit")!!.status.assert().isEqualTo(HealthStatus.DEGRADED)

            // When the ledger count fails, the subscription must stay DEGRADED with unread=true rather than turning UP.
            failCount.set(true)
            health.sample()
            val unreadable = health.health().component(NodeHealth.SUBSCRIPTIONS)!!.components.single()
                .component("Failing.onDeposit")!!
            unreadable.status.assert().isEqualTo(HealthStatus.DEGRADED)
            unreadable.details["unread"].assert().isEqualTo(true)
            unreadable.details.containsKey("parked").assert().isFalse()
            health.readiness().status.assert().isEqualTo(HealthStatus.UP)

            // Once the ledger count answers again, unread clears.
            failCount.set(false)
            health.sample()
            val recovered = health.health().component(NodeHealth.SUBSCRIPTIONS)!!.components.single()
                .component("Failing.onDeposit")!!
            recovered.status.assert().isEqualTo(HealthStatus.DEGRADED)
            recovered.details["parked"].assert().isEqualTo(1)
            recovered.details.containsKey("unread").assert().isFalse()
        }

    private fun waitNode(
        eventLog: EventLog,
        handle: suspend () -> Unit = {},
    ): ServiceNode = node(
        subscriptions = { listOf(Subscription("Mirror.onDeposit", SubscriptionFilter(BANK)) { handle() }) },
        backends = {
            ContextBackends(
                log = eventLog,
                checkpoints = InMemoryCheckpointStore(),
                leases = leases,
                ledger = InMemoryFailureLedger(),
                snapshots = SnapshotTargets.single(InMemorySnapshotStore()),
            )
        },
    )

    private fun healthAt(node: ServiceNode, now: AtomicLong): NodeHealth =
        healthOf(node, HealthOptions(storeDownAfter = Duration.ZERO)) { sampler ->
            NodeHealth(
                node,
                sampler,
                HealthOptions(storeDownAfter = Duration.ZERO),
                nanos = now::get,
                stalledOf = { it.stalled(System.nanoTime() + now.get()) },
            )
        }

    private fun ServiceNode.bankPositions(): List<SubscriptionPosition> =
        context(BANK).logGroups.single().subscriptions.positions().filter { it.subscription == "Mirror.onDeposit" }

    private fun ServiceNode.bankReading(): List<SubscriptionPosition> =
        context(BANK).logGroups.single().subscriptions.progressOf.reading()
            .filter { it.subscription == "Mirror.onDeposit" }

    private fun NodeHealth.mirror(): ComponentHealth =
        health().component(NodeHealth.SUBSCRIPTIONS)!!.components.single().component("Mirror.onDeposit")!!

    private suspend fun appendTo(eventLog: EventLog, version: Int) {
        val type = AggregateType(BANK, "account")
        eventLog.append(
            EventStreamRecord.of(
                ref = type.ref("t", "a-1"),
                version = version,
                commandId = "cmd-$version",
                requestId = "req-$version",
                commandType = "$BANK.account.Deposit",
                commitTime = 0L,
                scope = Scope.NONE,
                events = listOf(EventRecord.of("$BANK.account.Deposited", 1, """{"amount":1}""")),
                appendId = "append-$version",
            ),
        )
    }
}
