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

package me.ahoo.wow.runtime.sink

import ch.qos.logback.classic.Level
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.admission.CommandBody
import me.ahoo.wow.runtime.admission.ServerCommandRequest
import me.ahoo.wow.runtime.binding.ORDER
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.binding.orderModel
import me.ahoo.wow.runtime.binding.shopManifest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.health.HealthOptions
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.NodeSampler
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.sink.CommitMark
import me.ahoo.wow.spi.sink.MarkingSink
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A sink whose destination is away after a start (#10784): asks for one partition at a time while the destination is
 * away, logs the outage once for the sink when it starts and once when it ends, and lists every unread partition under
 * `failing` in the health.
 */
class SinkOutageTest {
    private val nodes = ArrayList<ServiceNode>()

    @AfterEach
    fun stop(): Unit = runBlocking { nodes.forEach { it.stop() } }

    private fun fastRetryOptions(starts: Map<SubscriptionId, SubscriptionStart> = emptyMap()) =
        fastNodeOptions().let { base ->
            base.copyWith(
                subscription = base.subscription.copyWith(
                    readRetry = FAST_RETRY,
                    starts = starts,
                ),
            )
        }

    private fun node(
        backends: InMemoryBackends,
        destination: ProbedDestination,
        starts: Map<SubscriptionId, SubscriptionStart> = emptyMap(),
    ): ServiceNode = ServiceNode(
        SHOP_SERVICE,
        "node-${nodes.size + 1}",
        "node.internal:9090",
        listOf(orderModel(), cartModel()),
        shopManifest(),
        backends,
        LoopbackClusterChannel(),
        options = fastRetryOptions(starts),
        subscriptions = PublishedSinks(
            mapOf(SHOP to listOf(PublishedManifest("order", PublishedManifest.defaultTopic(SHOP, "order")))),
            "marking",
            masks = null,
        ) { _, _ -> destination }.factory,
    ).also { nodes += it }

    private suspend fun ServiceNode.place(id: String) = gateway.execute(
        ServerCommandRequest(
            context = SHOP,
            aggregate = "order",
            command = "Place",
            body = CommandBody.of("""{"items":["apple"]}"""),
            caller = Caller(TENANT, Scope(ownerId = "alice")),
            aggregateId = id,
            wait = WaitPlan.COMMITTED,
        ),
    )

    @Suppress("UNCHECKED_CAST")
    private fun ServiceNode.failing(): Map<Int, Map<String, Any?>> =
        NodeHealth(this, NodeSampler(this), HealthOptions()).health().component(NodeHealth.SUBSCRIPTIONS)!!
            .component(GROUP.display)!!.component(SINK)!!
            .details["failing"].let { it as List<Map<String, Any?>>? }.orEmpty().associateBy { it["partition"] as Int }

    @Test
    fun `while the destination is away after a start, asks one partition at a time and logs the outage once`(): Unit =
        runBlocking {
            val partitions = 16
            val destination = ProbedDestination(away = (0 until partitions).toSet(), probeDelayMs = 10)
            val backends = InMemoryBackends(partitions)
            LoggedEvents.of<SinkSubscription>().use { sinkLogs ->
                LoggedEvents.of(RETRY_LOGGER).use { retryLogs ->
                    val node = node(backends, destination)
                    node.start()
                    destination.resetPeak()
                    eventually { node.failing().keys == (0 until partitions).toSet() }
                    eventually { destination.postStartAttempts.get() >= 6 }

                    destination.maxInFlight.get().assert().isLessThanOrEqualTo(1)
                    node.failing().values.forEach {
                        it["failure"].assert().isEqualTo(StorageUnavailableException::class.java.name)
                        it.keys.assert().doesNotContain("remedy")
                    }
                    retryLogs.events.filter { it.level.isGreaterOrEqual(Level.WARN) }.assert().isEmpty()
                    sinkLogs.events.filter { it.level == Level.ERROR }.assert().isEmpty()
                    sinkLogs.events.filter { it.level == Level.WARN }.assert().hasSize(1)
                    sinkLogs.events.filter { it.level == Level.INFO && "answers again" in it.formattedMessage }
                        .assert().isEmpty()

                    destination.away = emptySet()
                    eventually {
                        node.failing().isEmpty() &&
                            sinkLogs.events.any { it.level == Level.INFO && "answers again" in it.formattedMessage }
                    }
                    sinkLogs.events.filter { it.level == Level.INFO && "answers again" in it.formattedMessage }
                        .assert().hasSize(1)
                    sinkLogs.events.filter { it.level == Level.WARN }.assert().hasSize(1)
                    sinkLogs.events.filter { it.level == Level.ERROR }.assert().isEmpty()
                }
            }
        }

    private suspend fun restoredTwoPartitions(destination: ProbedDestination): InMemoryBackends {
        val orders = (0 until 2).map { partition ->
            generateSequence(1) { it + 1 }.map { "o-$it" }
                .filter { Partitioner.partitionOf(ORDER.ref(TENANT, it), 2) == partition }.take(2).toList()
        }
        val first = InMemoryBackends(2)
        val initial = node(first, destination)
        initial.start()
        orders.flatten().forEach { initial.place(it) }
        eventually { destination.written.size == 4 }
        initial.stop()
        val log: EventLog = first.backends(SHOP).log
        val restored = InMemoryBackends(2)
        listOf(2, 1).forEachIndexed { partition, kept ->
            log.tail(partition).take(kept).toList().forEach { restored.backends(SHOP).log.append(it.stream) }
        }
        listOf(2L, 1L).forEachIndexed { partition, at ->
            restored.backends(SHOP).checkpoints.saveAll(GROUP, listOf(Checkpoint.of(SINK, partition, at)))
        }
        destination.written.clear()
        return restored
    }

    @Test
    fun `one lost partition and one unreadable partition log no repeated lines across rounds`(): Unit = runBlocking {
        val destination = ProbedDestination()
        val restored = restoredTwoPartitions(destination)
        destination.away = setOf(0, 1)

        LoggedEvents.of<SinkSubscription>().use { sinkLogs ->
            LoggedEvents.of(RETRY_LOGGER).use { retryLogs ->
                val node = node(restored, destination)
                node.start()
                destination.resetPeak()
                eventually { node.failing().keys == setOf(0, 1) }

                // Partition 1 becomes readable and proves lost; partition 0 stays unreadable.
                destination.away = setOf(0)
                eventually {
                    node.failing()[1]?.get("failure") == LostHistoryException::class.java.name &&
                        node.failing()[0]?.get("failure") == StorageUnavailableException::class.java.name
                }
                val afterDetected = destination.postStartAttempts.get()
                eventually { destination.postStartAttempts.get() >= afterDetected + 10 }

                node.failing().getValue(1)["remedy"].assert().isEqualTo(ProbedDestination.REMEDY)
                retryLogs.events.filter { it.level.isGreaterOrEqual(Level.WARN) }.assert().isEmpty()
                sinkLogs.events.filter { it.level == Level.ERROR }.assert().hasSize(1)
                sinkLogs.events.filter { it.level == Level.INFO && "answers again" in it.formattedMessage }
                    .assert().isEmpty()
                val warnsDuringOutage = sinkLogs.events.filter { it.level == Level.WARN }.size
                warnsDuringOutage.assert().isLessThanOrEqualTo(2)

                val afterWarmup = destination.postStartAttempts.get()
                eventually { destination.postStartAttempts.get() >= afterWarmup + 6 }
                sinkLogs.events.filter { it.level == Level.WARN }.assert().hasSize(warnsDuringOutage)
                sinkLogs.events.filter { it.level == Level.ERROR }.assert().hasSize(1)

                destination.clear()
                destination.away = emptySet()
                eventually {
                    node.failing().isEmpty() &&
                        sinkLogs.events.any { it.level == Level.INFO && "answers again" in it.formattedMessage } &&
                        sinkLogs.events.any { it.level == Level.INFO && "partition 1" in it.formattedMessage }
                }
                sinkLogs.events.filter { it.level == Level.INFO && "answers again" in it.formattedMessage }
                    .assert().hasSize(1)
                sinkLogs.events.filter { it.level == Level.INFO && "partition 1" in it.formattedMessage }
                    .assert().hasSize(1)
            }
        }
    }

    @Test
    fun `outage without lost() at start serializes probes, reports failing, and logs once at start and end`(): Unit =
        runBlocking {
            val destination = ProbedDestination(away = setOf(0, 1, 2, 3), probeDelayMs = 10)
            destination.resetPeak()
            val log = InMemoryBackends(4).backends(SHOP).log
            val history = SinkHistory(SINK, destination, log)

            LoggedEvents.of<SinkSubscription>().use { sinkLogs ->
                val jobs = (0 until 4).map { p -> launch(Dispatchers.Default) { history.awaitChecked(p, FAST_RETRY) } }
                eventually { (0 until 4).all { history.failing(it, System.nanoTime()) != null } }
                eventually { destination.postStartAttempts.get() >= 5 }

                destination.maxInFlight.get().assert().isEqualTo(1)
                sinkLogs.events.filter { it.level == Level.WARN }.assert().hasSize(1)
                sinkLogs.events.filter { it.level == Level.ERROR }.assert().isEmpty()

                destination.away = emptySet()
                jobs.forEach { it.join() }

                (0 until 4).all { history.isChecked(it) }.assert().isTrue()
                (0 until 4).all { history.failing(it, System.nanoTime()) == null }.assert().isTrue()
                sinkLogs.events.filter { it.level == Level.WARN }.assert().hasSize(1)
                sinkLogs.events.filter { it.level == Level.INFO && "answers again" in it.formattedMessage }
                    .assert().hasSize(1)
            }
        }

    @Test
    fun `one permanently broken partition does not starve healthy partitions and logs its own cause once`(): Unit =
        runBlocking {
            val destination = ProbedDestination(
                away = setOf(0, 1, 2, 3),
                reason = { p -> if (p == 0) "corrupt mark on 0" else "destination away" },
            )
            val log = InMemoryBackends(4).backends(SHOP).log
            val history = SinkHistory(SINK, destination, log)

            LoggedEvents.of<SinkSubscription>().use { sinkLogs ->
                history.lost()
                destination.resetPeak()
                val jobs = (0 until 4).map { p -> launch(Dispatchers.Default) { history.awaitChecked(p, FAST_RETRY) } }
                eventually { (0 until 4).all { history.failing(it, System.nanoTime()) != null } }

                // Partitions 1, 2, 3 recover while partition 0 stays broken for its own reason.
                destination.away = setOf(0)
                jobs.drop(1).forEach { it.join() }
                (1 until 4).all { history.isChecked(it) }.assert().isTrue()
                history.isChecked(0).assert().isFalse()

                val beforeRounds = destination.postStartAttempts.get()
                eventually { destination.postStartAttempts.get() >= beforeRounds + 5 }
                sinkLogs.events.filter { it.level == Level.WARN && "corrupt mark on 0" in it.formattedMessage }
                    .assert().hasSize(1)
                sinkLogs.events.filter { it.level == Level.INFO && "answers again" in it.formattedMessage }
                    .assert().isEmpty()

                destination.away = emptySet()
                jobs.first().join()
                history.isChecked(0).assert().isTrue()
                sinkLogs.events.filter { it.level == Level.INFO && "answers again" in it.formattedMessage }
                    .assert().hasSize(1)
            }
        }

    @Test
    fun `cancelling holder inside markIn, during backoff, or in queue hands over cleanly without spurious INFO`():
        Unit = runBlocking {
        val log = InMemoryBackends(4).backends(SHOP).log

        // 1) Cancel holder inside markIn -> next waiter takes over, no INFO while still away.
        run {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val calls = CopyOnWriteArrayList<Int>()
            val sink = object : MarkingSink {
                override val remedy: String = ProbedDestination.REMEDY
                override suspend fun mark(mark: CommitMark) = Unit
                override suspend fun write(records: List<StateEventRecord>) = Unit
                override suspend fun markIn(partition: Int): CommitMark? {
                    calls += partition
                    if (partition == 0) {
                        entered.complete(Unit)
                        release.await()
                    }
                    throw StorageUnavailableException("away")
                }
            }
            val history = SinkHistory(SINK, sink, log)
            LoggedEvents.of<SinkSubscription>().use { sinkLogs ->
                val p0 = launch(Dispatchers.Default) { history.awaitChecked(0, FAST_RETRY) }
                entered.await()
                val p1 = launch(Dispatchers.Default) { history.awaitChecked(1, FAST_RETRY) }
                p0.cancelAndJoin()
                eventually { 1 in calls }
                p1.cancelAndJoin()
                sinkLogs.events.filter { it.level == Level.INFO }.assert().isEmpty()
            }
        }

        // 2) Cancel holder during backoff -> next waiter runs after only the remaining backoff, no INFO while away.
        run {
            val clock = AtomicLong(1_000_000_000L)
            val destination = ProbedDestination(away = setOf(0, 1))
            val longBackoff = RetryPolicy(maxAttempts = 5, initialBackoff = 5.seconds, maxBackoff = 5.seconds)
            val history = SinkHistory(SINK, destination, log, nanos = clock::get)
            destination.resetPeak()
            LoggedEvents.of<SinkSubscription>().use { sinkLogs ->
                val p0 = launch(Dispatchers.Default) { history.awaitChecked(0, longBackoff) }
                eventually { destination.postStartAttempts.get() >= 1 }
                val p1 = launch(Dispatchers.Default) { history.awaitChecked(1, longBackoff) }
                eventually { history.failing(1, clock.get()) != null }
                // Advance clock past the 5s backoff and cancel p0 (which holds the turn inside delay(5s)).
                clock.addAndGet(5.seconds.inWholeNanoseconds)
                p0.cancelAndJoin()
                // p1 acquires turn and sees untilNext() == 0, probing immediately without another 5s wait.
                eventually { destination.postStartAttempts.get() >= 2 }
                p1.cancelAndJoin()
                // Outage stayed open because the last waiter left with failures > 0 -> no INFO.
                sinkLogs.events.filter { it.level == Level.INFO }.assert().isEmpty()
            }
        }

        // 3) Last waiter cancelled AFTER another partition got an answer -> logs INFO and clears outage.
        run {
            val enteredP0AfterAnswer = CompletableDeferred<Unit>()
            val p1Answered = AtomicBoolean(false)
            val sink = object : MarkingSink {
                override val remedy: String = ProbedDestination.REMEDY
                override suspend fun mark(mark: CommitMark) = Unit
                override suspend fun write(records: List<StateEventRecord>) = Unit
                override suspend fun markIn(partition: Int): CommitMark? = when {
                    partition == 0 && !p1Answered.get() -> throw StorageUnavailableException("away")
                    partition == 0 -> {
                        enteredP0AfterAnswer.complete(Unit)
                        CompletableDeferred<Unit>().await()
                        null
                    }
                    else -> {
                        p1Answered.set(true)
                        null
                    }
                }
            }
            val history = SinkHistory(SINK, sink, log)
            LoggedEvents.of<SinkSubscription>().use { logs ->
                val j0 = launch(Dispatchers.Default) { history.awaitChecked(0, FAST_RETRY) }
                eventually { history.failing(0, System.nanoTime()) != null }
                val j1 = launch(Dispatchers.Default) { history.awaitChecked(1, FAST_RETRY) }
                j1.join()
                // p1 answered while p0 still waits -> failures = 0, no INFO yet.
                logs.events.filter { it.level == Level.INFO }.assert().isEmpty()
                enteredP0AfterAnswer.await()
                // Last waiter leaves after an answer -> INFO logged and outage cleared.
                j0.cancelAndJoin()
                logs.events.filter { it.level == Level.INFO && "answers again" in it.formattedMessage }
                    .assert().hasSize(1)
            }
        }
    }

    @Test
    fun `spurious CancellationException from markIn retries, and cancelling lost history logs no recovery`(): Unit =
        runBlocking {
            val log = InMemoryBackends(2).backends(SHOP).log
            val threwSpurious = AtomicBoolean(false)
            val sink = object : MarkingSink {
                override val remedy: String = ProbedDestination.REMEDY
                override suspend fun mark(mark: CommitMark) = Unit
                override suspend fun write(records: List<StateEventRecord>) = Unit
                override suspend fun markIn(partition: Int): CommitMark? {
                    if (partition == 0 && threwSpurious.compareAndSet(false, true)) {
                        throw CancellationException("spurious client cancel")
                    }
                    if (partition == 1) {
                        return CommitMark(ORDER.ref(TENANT, "missing"), 1, "append-1", LogPosition(1, 1), "cmd-1")
                    }
                    return null
                }
            }
            val history = SinkHistory(SINK, sink, log)
            LoggedEvents.of<SinkSubscription>().use { sinkLogs ->
                history.awaitChecked(0, FAST_RETRY)
                history.isChecked(0).assert().isTrue()
                sinkLogs.events.filter { it.level == Level.WARN }.assert().hasSize(1)
                sinkLogs.events.filter { it.level == Level.INFO && "answers again" in it.formattedMessage }
                    .assert().hasSize(1)

                val lostJob = launch(Dispatchers.Default) { history.awaitChecked(1, FAST_RETRY) }
                eventually { history.failing(1, System.nanoTime())?.failure == LostHistoryException::class.java.name }
                lostJob.cancelAndJoin()
                history.failing(1, System.nanoTime()).assert().isNull()
                sinkLogs.events.filter { it.level == Level.INFO && "partition 1" in it.formattedMessage }
                    .assert().isEmpty()
            }
        }

    @Test
    fun `a log failure during isHeld propagates without logging a destination outage`(): Unit = runBlocking {
        val backing = InMemoryBackends(1).backends(SHOP).log
        val failingLog = object : EventLog by backing {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                throw StorageUnavailableException("log down")
        }
        val destination = ProbedDestination().apply {
            marks[0] = CommitMark(ORDER.ref(TENANT, "o-1"), 1, "append-1", LogPosition(0, 1), "cmd-1")
        }
        val history = SinkHistory(SINK, destination, failingLog)
        LoggedEvents.of<SinkSubscription>().use { sinkLogs ->
            assertThrows<StorageUnavailableException> { history.awaitChecked(0, FAST_RETRY) }
            history.isChecked(0).assert().isFalse()
            history.failing(0, System.nanoTime()).assert().isNull()
            sinkLogs.events.filter { it.level.isGreaterOrEqual(Level.INFO) }.assert().isEmpty()
        }
    }

    @Test
    fun `clearing all waiters during an outage resets state so a later outage logs WARN and healthy return logs no INFO`():
        Unit = runBlocking {
        val log = InMemoryBackends(2).backends(SHOP).log

        // 1) Outage -> all waiters cancelled -> second outage logs a fresh WARN (and starts from fresh backoff).
        run {
            val destination = ProbedDestination(away = setOf(0, 1))
            destination.resetPeak()
            val history = SinkHistory(SINK, destination, log)
            val paced = RetryPolicy(maxAttempts = 5, initialBackoff = 60.milliseconds, maxBackoff = 1.seconds)
            LoggedEvents.of<SinkSubscription>().use { logs ->
                val j0 = launch(Dispatchers.Default) { history.awaitChecked(0, paced) }
                eventually { logs.events.any { it.level == Level.WARN } }
                j0.cancelAndJoin()
                logs.events.filter { it.level == Level.WARN }.assert().hasSize(1)
                logs.events.filter { it.level == Level.INFO }.assert().isEmpty()

                // Second outage after every waiter left: logs a fresh WARN and probes again at initialBackoff (not 1s).
                val beforeSecond = destination.postStartAttempts.get()
                val j1 = launch(Dispatchers.Default) { history.awaitChecked(1, paced) }
                eventually {
                    destination.postStartAttempts.get() >= beforeSecond + 2 &&
                        logs.events.count { it.level == Level.WARN } >= 2
                }
                j1.cancelAndJoin()
                logs.events.filter { it.level == Level.WARN }.assert().hasSize(2)
                logs.events.filter { it.level == Level.INFO }.assert().isEmpty()
                logs.events.filter { it.level == Level.WARN }.forEach {
                    it.formattedMessage.assert().doesNotContain("..")
                }
            }
        }

        // 2) Outage -> all waiters cancelled -> destination recovers before next waiter -> no spurious INFO.
        run {
            val destination = ProbedDestination(away = setOf(0))
            destination.resetPeak()
            val history = SinkHistory(SINK, destination, log)
            LoggedEvents.of<SinkSubscription>().use { logs ->
                val j0 = launch(Dispatchers.Default) { history.awaitChecked(0, FAST_RETRY) }
                eventually { history.failing(0, System.nanoTime()) != null }
                j0.cancelAndJoin()
                logs.events.filter { it.level == Level.INFO }.assert().isEmpty()

                destination.away = emptySet()
                history.awaitChecked(0, FAST_RETRY)
                history.isChecked(0).assert().isTrue()
                logs.events.filter { it.level == Level.INFO }.assert().isEmpty()
            }
        }
    }

    @Test
    fun `probing paces retries by readBackoff instead of spinning`(): Unit = runBlocking {
        val log = InMemoryBackends(2).backends(SHOP).log
        val destination = ProbedDestination(away = setOf(0))
        destination.resetPeak()
        val history = SinkHistory(SINK, destination, log)
        val paced = RetryPolicy(maxAttempts = 5, initialBackoff = 80.milliseconds, maxBackoff = 80.milliseconds)
        val started = System.nanoTime()
        val job = launch(Dispatchers.Default) { history.awaitChecked(0, paced) }
        eventually { destination.postStartAttempts.get() >= 3 }
        val elapsed = (System.nanoTime() - started).nanoseconds
        job.cancelAndJoin()
        // Three attempts require two 80ms backoffs; removing delay(wait) finishes in a few milliseconds.
        elapsed.assert().isGreaterThanOrEqualTo(140.milliseconds)
    }

    @Test
    fun `a sink starting at the end during a destination outage skips no commit written meanwhile`(): Unit =
        runBlocking {
            val destination = ProbedDestination(away = setOf(0, 1))
            val backends = InMemoryBackends(2)
            val node = node(
                backends,
                destination,
                starts = mapOf(SubscriptionId(SHOP, SINK) to SubscriptionStart.End),
            )
            node.start()
            eventually { node.failing().keys == setOf(0, 1) }

            // Commit while the destination is still away: the end-start checkpoint was already placed before waiting.
            node.place("o-during-outage")
            val committed = backends.backends(SHOP).log
                .let { log -> (0 until 2).firstNotNullOf { p -> log.tail(p).take(1).toList().firstOrNull() } }
            committed.stream.ref.id.assert().isEqualTo("o-during-outage")

            // Destination returns: the commit written during the outage is delivered, not skipped.
            destination.away = emptySet()
            eventually { destination.written.any { it.ref.id == "o-during-outage" } }
            eventually { node.failing().isEmpty() }
            destination.marks[committed.position.partition]?.ref?.id.assert().isEqualTo("o-during-outage")
        }

    private class ProbedDestination(
        @Volatile var away: Set<Int> = emptySet(),
        private val probeDelayMs: Long = 0,
        private val reason: (Int) -> String = { "The destination is not reachable." },
    ) : MarkingSink {
        val marks = ConcurrentHashMap<Int, CommitMark>()
        val written = CopyOnWriteArrayList<StateEventRecord>()
        private val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val postStartAttempts = AtomicInteger()

        @Volatile
        private var trackingPostStart = false

        fun resetPeak() {
            inFlight.set(0)
            maxInFlight.set(0)
            postStartAttempts.set(0)
            trackingPostStart = true
        }

        override val remedy: String get() = REMEDY

        override suspend fun mark(mark: CommitMark) {
            if (mark.position.partition in away) {
                throw StorageUnavailableException(reason(mark.position.partition))
            }
            marks.merge(mark.position.partition, mark) { held, new ->
                if (new.position.sequence > held.position.sequence) new else held
            }
        }

        override suspend fun markIn(partition: Int): CommitMark? {
            val active = if (trackingPostStart) {
                postStartAttempts.incrementAndGet()
                inFlight.incrementAndGet().also { current -> maxInFlight.accumulateAndGet(current, ::maxOf) }
            } else {
                0
            }
            try {
                if (probeDelayMs > 0) {
                    delay(probeDelayMs)
                }
                if (partition in away) {
                    throw StorageUnavailableException(reason(partition))
                }
                return marks[partition]
            } finally {
                if (active > 0) {
                    inFlight.decrementAndGet()
                }
            }
        }

        override suspend fun write(records: List<StateEventRecord>) {
            written += records
        }

        fun clear() {
            marks.clear()
            written.clear()
        }

        companion object {
            const val REMEDY = "Clear the destination."
        }
    }

    private companion object {
        const val SINK = "marking.order"
        const val RETRY_LOGGER = "me.ahoo.wow.runtime.subscription.SubscriptionOptionsKt"
        val GROUP: CheckpointGroup = CheckpointGroup.of(LeaseGroup.of(SHOP_SERVICE, SHOP))
        val FAST_RETRY = RetryPolicy(
            maxAttempts = 2,
            initialBackoff = 10.milliseconds,
            maxBackoff = 20.milliseconds,
        )
    }
}
