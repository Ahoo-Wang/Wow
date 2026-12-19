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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

class SubscriptionCheckpointTest {
    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val checkpoints = RecordingCheckpoints()
    private val ledger = InMemoryFailureLedger()

    private fun runtime(subscription: Subscription, options: SubscriptionOptions = testOptions()) =
        SubscriptionRuntime(testGroup("group"), log, checkpoints, ledger, listOf(subscription), options)

    private suspend fun checkpoint(subscription: String): Long? = checkpoints.load(testGroup("group"), subscription, 0)

    @Test
    fun `the checkpoint is the contiguous low watermark and only moves forward`(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val handled = Handled()
        val runtime = runtime(
            Subscription("watermark", SubscriptionFilter("shop")) { entry ->
                if (entry.ref.id == "slow") gate.await()
                handled.record(entry)
            },
        )
        appender.append("fast") // 1
        appender.append("slow") // 2: blocks
        repeat(9) { appender.append("fast") } // 3..11
        runtime.start(setOf(0))

        // The ten fast entries are complete, counted in the progress: the watermark, which the checkpoint saves, stays
        // below the blocked one.
        eventually { runtime.progress("watermark", 1) == 10L }
        runtime.positions().single().watermark.assert().isEqualTo(1L)
        eventually { checkpoint("watermark") == 1L }

        gate.complete(Unit)
        eventually { checkpoint("watermark") == 11L }
        runtime.stop()
        val saves = checkpoints.savesOf("watermark")
        saves.zipWithNext().all { (a, b) -> a < b }.assert().isTrue()
        saves.last().assert().isEqualTo(11L)
    }

    @Test
    fun `the progress sums the watermarks read here and the checkpoints of the other partitions`(): Unit =
        runBlocking {
            val inner = InMemoryEventLog(partitions = 2)
            val log = withHeads(inner, mapOf(1 to 7L))
            val appender = Appender(inner)
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                checkpoints,
                ledger,
                listOf(Subscription("progress", SubscriptionFilter("shop")) {}),
                testOptions(checkpointInterval = 1.hours),
            )
            runtime.progress("unknown", 2).assert().isNull()
            runtime.progress("progress", 2).assert().isEqualTo(0L)
            checkpoints.save(testGroup("group"), "progress", 1, 7)
            runtime.progress("progress", 2).assert().isEqualTo(7L)

            runtime.start(setOf(0))
            repeat(10) { appender.append("a$it") }
            val end = checkNotNull(appender.ends[0])
            // Partition 0's watermark, not yet saved, and partition 1's saved checkpoint.
            eventually { runtime.progress("progress", 2) == end + 7 }
            checkpoints.load(testGroup("group"), "progress", 0).assert().isEqualTo(0L)
            runtime.stop()
            runtime.progress("progress", 2).assert().isEqualTo(end + 7)
        }

    @Test
    fun `the progress reads the checkpoints of the partitions run elsewhere in one call of the store`(): Unit =
        runBlocking {
            // RT-15: a node that runs a third of 64 partitions, as on three nodes; a count query asks for this.
            val counted = ReadCounting(checkpoints)
            checkpoints.save(testGroup("group"), "progress", 40, 7)
            checkpoints.save(testGroup("group"), "progress", 63, 5)
            checkpoints.save(testGroup("group"), "other", 41, 100)
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                withHeads(InMemoryEventLog(partitions = 64), mapOf(40 to 7L, 63 to 5L)),
                counted,
                ledger,
                listOf(Subscription("progress", SubscriptionFilter("shop")) {}),
                testOptions(checkpointInterval = 1.hours),
            )
            runtime.start((0 until 21).toSet())
            try {
                counted.reset()
                runtime.progress("progress", 64).assert().isEqualTo(12L)
                counted.loads.get().assert().isZero()
                counted.lists.get().assert().isZero()
                counted.subscriptionLists.get().assert().isEqualTo(1)
            } finally {
                runtime.stop()
            }
        }

    /** [delegate], reporting [heads] for partitions another node has already appended to. */
    private fun withHeads(delegate: EventLog, heads: Map<Int, Long>): EventLog = object : EventLog by delegate {
        override suspend fun head(partition: Int): Long? = heads[partition] ?: delegate.head(partition)

        override suspend fun heads(partitions: Collection<Int>): Map<Int, Long?> =
            partitions.associateWith { head(it) }
    }

    @Test
    fun `a stream is handled once the progress in its partition is past it, the worker's here, else the checkpoint`():
        Unit = runBlocking {
        val handled = Handled()
        val runtime = runtime(Subscription("handled", SubscriptionFilter("shop")) { handled.record(it) })
        appender.append("order")
        val stream = log.read(cart("order")).toList().single()
        // Not read yet, so no checkpoint: not handled.
        runtime.hasHandled("handled", stream).assert().isFalse()

        runtime.start(setOf(0))
        eventually { runtime.hasHandled("handled", stream) }
        // Neither a subscription the runtime does not have, nor one of another context's streams.
        runtime.hasHandled("unknown", stream).assert().isFalse()
        val desk = AggregateType("office", "desk").ref("t", "order")
        val other = EventStreamRecord(desk, 1, "c-d", "r-d", "desk.Act", 0L, stream.events, Scope.NONE)
        runtime.hasHandled("handled", other).assert().isFalse()

        runtime.stop()
        // Stopped: the checkpoint it saved says so.
        runtime.hasHandled("handled", stream).assert().isTrue()
    }

    @Test
    fun `the progress reads no checkpoint when every partition runs here`(): Unit = runBlocking {
        val counted = ReadCounting(checkpoints)
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            counted,
            ledger,
            listOf(Subscription("progress", SubscriptionFilter("shop")) {}),
            testOptions(checkpointInterval = 1.hours),
        )
        runtime.start(setOf(0))
        try {
            counted.reset()
            runtime.progress("progress", 1).assert().isEqualTo(0L)
            (counted.loads.get() + counted.lists.get() + counted.subscriptionLists.get()).assert().isZero()
        } finally {
            runtime.stop()
        }
    }

    /** [delegate], counting its reads of checkpoints. */
    private class ReadCounting(private val delegate: CheckpointStore) : CheckpointStore by delegate {
        val loads = AtomicInteger()
        val lists = AtomicInteger()
        val subscriptionLists = AtomicInteger()

        fun reset() {
            loads.set(0)
            lists.set(0)
            subscriptionLists.set(0)
        }

        override suspend fun load(group: CheckpointGroup, subscription: String, partition: Int): Long? =
            delegate.load(group, subscription, partition).also { loads.incrementAndGet() }

        override suspend fun loadCheckpoint(group: CheckpointGroup, subscription: String, partition: Int): Checkpoint? =
            delegate.loadCheckpoint(group, subscription, partition).also { loads.incrementAndGet() }

        override suspend fun list(group: CheckpointGroup): List<Checkpoint> =
            delegate.list(group).also { lists.incrementAndGet() }

        override suspend fun list(group: CheckpointGroup, subscription: String): List<Checkpoint> =
            delegate.list(group, subscription).also { subscriptionLists.incrementAndGet() }
    }

    @Test
    fun `the progress counts the entries complete above one still running`(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val handled = Handled()
        val runtime = runtime(
            Subscription("ahead", SubscriptionFilter("shop")) { entry ->
                if (entry.ref.id == "slow") gate.await()
                handled.record(entry)
            },
            testOptions(checkpointInterval = 1.hours),
        )
        appender.append("slow") // 1: blocks
        repeat(3) { appender.append("fast") } // 2..4
        runtime.start(setOf(0))
        eventually { runtime.progress("ahead", 1) == 3L }
        runtime.positions().single().watermark.assert().isEqualTo(0L)
        gate.complete(Unit)
        eventually { runtime.progress("ahead", 1) == 4L }
        runtime.stop()
        handled.size.assert().isEqualTo(4)
    }

    @Test
    fun `the periodic save stores every moved checkpoint in one call, and a failed one again on the next tick`(): Unit =
        runBlocking {
            // B.D diagnostics: one round trip a tick for all the subscriptions and partitions, not one each.
            val log = InMemoryEventLog(partitions = 4)
            val appender = Appender(log)
            // The store fails once the partitions have started, whose first checkpoints it saves in one call each.
            val failures = AtomicInteger(0)
            val failingOnce = object : CheckpointStore by checkpoints {
                override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) {
                    check(failures.getAndDecrement() <= 0) { "The store is down." }
                    this@SubscriptionCheckpointTest.checkpoints.saveAll(group, checkpoints)
                }
            }
            val runtime = SubscriptionRuntime(
                testGroup("group"),
                log,
                failingOnce,
                ledger,
                listOf(
                    Subscription("one", SubscriptionFilter("shop")) {},
                    Subscription("two", SubscriptionFilter("shop")) {}
                ),
                testOptions(checkpointInterval = 200.milliseconds),
            )
            repeat(30) { appender.append("a$it") }
            runtime.start(setOf(0, 1, 2, 3))
            failures.set(1)
            eventually {
                (0..3).all { partition ->
                    listOf(
                        "one",
                        "two"
                    ).all { checkpoints.load(testGroup("group"), it, partition) == appender.ends[partition] }
                }
            }
            runtime.stop()
            failures.get().assert().isLessThan(0)
            checkpoints.batches.assert().startsWith(2, 2, 2, 2).contains(8)
        }

    @Test
    fun `stop waits for the entries in flight and saves the checkpoint`(): Unit = runBlocking {
        val handled = Handled()
        val started = AtomicInteger()
        lateinit var runtime: SubscriptionRuntime
        runtime = runtime(
            Subscription("stopping", SubscriptionFilter("shop")) { entry ->
                started.incrementAndGet()
                // Held until the stop has begun: it is in flight when the stop comes, never queued behind another.
                while (runtime.isRunning) {
                    delay(1)
                }
                handled.record(entry)
            },
            testOptions(checkpointInterval = 1.hours),
        )
        // Nine aggregates of one entry each: nine lanes, each running its entry at once, none queued for the stop to
        // abandon. The stop is called once all nine have started, and none ends before the stop marks the runtime
        // stopped, which it does before it waits: all nine are handled by the time it returns, and it saves the last.
        repeat(9) { appender.append("a$it") }
        runtime.start(setOf(0))
        eventually { started.get() == 9 }
        runtime.stop()
        runtime.isRunning.assert().isFalse()

        handled.sequences().sorted().assert().isEqualTo((1L..9L).toList())
        checkpoint("stopping").assert().isEqualTo(9L)
    }

    @Test
    fun `a restart resumes from the checkpoint without losing an entry`(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val first = Handled()
        val firstRun = runtime(
            Subscription("restart", SubscriptionFilter("shop")) { entry ->
                if (entry.ref.id == "slow") gate.await()
                first.record(entry)
            },
            testOptions(stopTimeout = 20.milliseconds),
        )
        repeat(5) { appender.append("fast") } // 1..5
        appender.append("slow") // 6: never completes in the first run
        repeat(5) { appender.append("fast") } // 7..11
        firstRun.start(setOf(0))
        eventually { first.versionsOf("fast").size == 10 }
        firstRun.stop() // abandons the slow entry
        val saved = checkNotNull(checkpoint("restart"))
        saved.assert().isEqualTo(5L)
        repeat(3) { appender.append("fast") } // 12..14, committed while stopped

        val second = Handled()
        val secondRun = runtime(Subscription("restart", SubscriptionFilter("shop")) { second.record(it) })
        secondRun.start(setOf(0))
        eventually { checkpoint("restart") == 14L }
        secondRun.stop()

        (first.sequences() + second.sequences()).toSet().assert().isEqualTo((1L..14L).toSet())
        // Nothing at or below the checkpoint is handled again; duplicates only above it.
        second.sequences().all { it > saved }.assert().isTrue()
        second.sequences().sorted().assert().isEqualTo((6L..14L).toList())
    }

    @Test
    fun `a subscription from the end skips what was committed before it first started`(): Unit = runBlocking {
        repeat(10) { appender.append("old") }
        val handled = Handled()
        val subscription = Subscription("tail", SubscriptionFilter("shop"), StartFrom.END) { handled.record(it) }
        val runtime = runtime(subscription)
        runtime.start(setOf(0))
        checkpoint("tail").assert().isEqualTo(10L) // saved at once
        repeat(5) { appender.append("new") }
        eventually { handled.size == 5 }
        runtime.stop()
        handled.sequences().assert().isEqualTo((11L..15L).toList())

        // Restarted, it continues from its checkpoint rather than from a new end.
        repeat(2) { appender.append("new") }
        val again = Handled()
        val restarted = runtime(Subscription("tail", SubscriptionFilter("shop"), StartFrom.END) { again.record(it) })
        restarted.start(setOf(0))
        eventually { again.size == 2 }
        restarted.stop()
        again.sequences().assert().isEqualTo(listOf(16L, 17L))
    }

    @Test
    fun `a subscription from the end of an empty partition handles its first entries after a kill before any save`():
        Unit = runBlocking {
        // G33: a node killed before its first periodic save saves nothing more; its successor starts from the store.
        val killable = object : CheckpointStore by checkpoints {
            @Volatile
            var killed = false

            override suspend fun save(group: CheckpointGroup, subscription: String, partition: Int, position: Long) {
                if (!killed) checkpoints.save(group, subscription, partition, position)
            }

            // A stop saves its checkpoints in one call.
            override suspend fun saveAll(group: CheckpointGroup, checkpoints: List<Checkpoint>) {
                if (!killed) this@SubscriptionCheckpointTest.checkpoints.saveAll(group, checkpoints)
            }
        }
        val first = Handled()
        val killedNode = SubscriptionRuntime(
            testGroup("group"),
            log,
            killable,
            ledger,
            listOf(Subscription("saga", SubscriptionFilter("shop"), StartFrom.END) { first.record(it) }),
            testOptions(checkpointInterval = 1.hours),
        )
        killedNode.start(setOf(0))
        // The start, 0 in an empty partition, is saved at once.
        checkpoint("saga").assert().isEqualTo(0L)
        repeat(2) { appender.append("order") }
        eventually { first.size == 2 }
        killable.killed = true
        killedNode.stop()
        checkpoint("saga").assert().isEqualTo(0L)

        // The next owner starts at the saved 0, not at the log's end, 2 by now: nothing committed meanwhile is lost.
        appender.append("order")
        val next = Handled()
        val successor = runtime(Subscription("saga", SubscriptionFilter("shop"), StartFrom.END) { next.record(it) })
        successor.start(setOf(0))
        eventually { next.size == 3 }
        successor.stop()
        next.sequences().assert().isEqualTo(listOf(1L, 2L, 3L))
    }

    @Test
    fun `a replay is a new subscription from the beginning`(): Unit = runBlocking {
        repeat(8) { appender.append("a") }
        val v1 = Handled()
        runtime(Subscription("projection-v1", SubscriptionFilter("shop")) { v1.record(it) }).apply {
            start(setOf(0))
            eventually { v1.size == 8 }
            stop()
        }
        val v2 = Handled()
        runtime(Subscription("projection-v2", SubscriptionFilter("shop")) { v2.record(it) }).apply {
            start(setOf(0))
            eventually { v2.size == 8 }
            stop()
        }
        v2.versionsOf("a").assert().isEqualTo((1..8).toList())
        checkpoint("projection-v1").assert().isEqualTo(8L)
        checkpoint("projection-v2").assert().isEqualTo(8L)
    }

    @Test
    fun `subscriptions that start where the service joins a stream read it from the beginning on its first join`():
        Unit = runBlocking {
        repeat(4) { appender.append("old") }
        val saga = Handled()
        val reactor = Handled()
        val joining = listOf(
            Subscription("saga", SubscriptionFilter("shop"), StartFrom.JOIN) { saga.record(it) },
            Subscription("reactor", SubscriptionFilter("shop"), StartFrom.JOIN) { reactor.record(it) },
        )
        SubscriptionRuntime(testGroup("group"), log, checkpoints, ledger, joining, testOptions()).apply {
            start(setOf(0))
            eventually { saga.size == 4 && reactor.size == 4 }
            stop()
        }
        saga.sequences().assert().isEqualTo((1L..4L).toList())
        reactor.sequences().assert().isEqualTo((1L..4L).toList())
    }

    @Test
    fun `a subscription added to a service that reads the stream starts after what it committed before`():
        Unit = runBlocking {
        repeat(4) { appender.append("old") }
        // An earlier subscription of the service read the stream, even one since removed from the code.
        checkpoints.save(testGroup("group"), "removed", 0, 4)
        val added = Handled()
        val runtime = runtime(Subscription("added", SubscriptionFilter("shop"), StartFrom.JOIN) { added.record(it) })
        runtime.start(setOf(0))
        checkpoint("added").assert().isEqualTo(4L)
        repeat(2) { appender.append("new") }
        eventually { added.size == 2 }
        runtime.stop()
        added.sequences().assert().isEqualTo(listOf(5L, 6L))
    }

    @Test
    fun `a subscription that starts where the service joins reads a partition no other one has read from its beginning`():
        Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 2)
        val appender = Appender(log)
        repeat(10) { appender.append("old-$it") }
        // Another subscription read partition 0 alone: partition 1 was added since, or no node has started it yet.
        checkpoints.save(testGroup("group"), "other", 0, checkNotNull(appender.ends[0]))
        val joining = Handled()
        val runtime = SubscriptionRuntime(
            testGroup("group"),
            log,
            checkpoints,
            ledger,
            listOf(Subscription("joining", SubscriptionFilter("shop"), StartFrom.JOIN) { joining.record(it) }),
            testOptions(),
        )
        runtime.start(setOf(0, 1))
        // Its first checkpoints: at the end of partition 0, which the other one read, at the beginning of partition 1.
        checkpoints.savesOf("joining", 0).first().assert().isEqualTo(appender.ends[0])
        checkpoints.savesOf("joining", 1).first().assert().isEqualTo(0L)
        val end = checkNotNull(appender.ends[1])
        eventually { joining.size.toLong() == end }
        runtime.stop()
        // Each entry is an aggregate of its own, handled side by side.
        joining.sequences().sorted().assert().isEqualTo((1L..end).toList())
    }

    @Test
    fun `a subscription added to a running runtime starts where the service joined the stream`(): Unit = runBlocking {
        repeat(3) { appender.append("old") }
        val first = Handled()
        val runtime = runtime(Subscription("first", SubscriptionFilter("shop"), StartFrom.JOIN) { first.record(it) })
        runtime.start(setOf(0))
        eventually { first.size == 3 }
        val later = Handled()
        runtime.add(Subscription("later", SubscriptionFilter("shop"), StartFrom.JOIN) { later.record(it) })
        checkpoint("later").assert().isEqualTo(3L)
        appender.append("new")
        eventually { later.size == 1 && first.size == 4 }
        runtime.stop()
        later.sequences().assert().isEqualTo(listOf(4L))
    }

    @Test
    fun `unmatched entries fast-advance watermark when idle and preserve ordering behind in-flight entries`(): Unit =
        runBlocking {
            val gate = CompletableDeferred<Unit>()
            val startedMatch = CompletableDeferred<Unit>()
            val matched = Handled()
            val filter = SubscriptionFilter("shop", events = setOf("shop.cart.Important"))
            val runtime = runtime(
                Subscription("selective", filter) {
                    startedMatch.complete(Unit)
                    gate.await()
                    matched.record(it)
                },
            )
            runtime.start(setOf(0))

            // 1. Unmatched entries while pending is empty fast-advance watermark and checkpoint without invoking handler.
            appender.append("o-1", events = listOf(EventRecord("shop.cart.Ignored", 1, "{}")))
            appender.append("o-2", events = listOf(EventRecord("shop.cart.Ignored", 1, "{}")))
            eventually { checkpoint("selective") == 2L }
            matched.size.assert().isEqualTo(0)

            // 2. A matched entry holds pending non-empty; subsequent unmatched entries must NOT leapfrog watermark.
            appender.append("o-3", events = listOf(EventRecord("shop.cart.Important", 1, "{}")))
            startedMatch.await()
            appender.append("o-4", events = listOf(EventRecord("shop.cart.Ignored", 1, "{}")))
            appender.append("o-5", events = listOf(EventRecord("shop.cart.Ignored", 1, "{}")))
            delay(50)
            checkpoint("selective").assert().isEqualTo(2L)

            // 3. Once the matched entry finishes, watermark advances through both trailing unmatched entries.
            gate.complete(Unit)
            eventually { checkpoint("selective") == 5L }
            matched.sequences().assert().isEqualTo(listOf(3L))
            runtime.stop()
        }

    @Test
    fun `SubscriptionFilter and Subscription takes cover ids, known event sets, and schedule-only streams`() {
        val ref = CART.ref("t", "c-1")
        val otherRef = CART.ref("t", "c-2")
        val idFilter = SubscriptionFilter(
            context = "shop",
            ids = setOf("c-1"),
            events = setOf("shop.cart.Wanted"),
            known = setOf("shop.cart.Wanted", "shop.cart.KnownOther"),
        )
        fun stream(target: me.ahoo.wow.api.aggregate.AggregateRef, vararg names: String) = EventStreamRecord(
            ref = target,
            version = 1,
            commandId = "cmd-1",
            requestId = "req-1",
            commandType = "shop.cart.Act",
            commitTime = 0L,
            events = names.map { EventRecord(it, 1, "{}") },
            scope = Scope.NONE,
        )

        idFilter.matches(stream(otherRef, "shop.cart.Wanted")).assert().isFalse()
        idFilter.matches(stream(ref, "shop.cart.KnownOther")).assert().isFalse()
        // Unknown event outside `known` matches so newer schema versions are handed to decoding.
        idFilter.matches(stream(ref, "shop.cart.FutureEvent")).assert().isTrue()

        val sub = Subscription("sub", SubscriptionFilter("shop")) { }
        // Schedule-only streams are skipped unless takesEventless is true.
        val scheduleEvent = me.ahoo.wow.api.schedule.Schedules.EVENTS.keys.first()
        sub.takes(stream(ref, scheduleEvent)).assert().isFalse()
        sub.takes(stream(ref, scheduleEvent, "shop.cart.Added")).assert().isTrue()
    }

    @Test
    fun `SubscriptionWorker accept and tryAccept cover fast-skip with leaderEpoch, duplicates, and held signals`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val signalsSent = AtomicInteger()
            val filter = SubscriptionFilter("shop", events = setOf("shop.cart.Wanted"))
            val sub = Subscription("selective-worker", filter) { }
            val worker = SubscriptionWorker(
                group = testGroup("group"),
                subscription = sub,
                partition = 0,
                source = LogSource(log),
                ledger = ledger,
                options = testOptions(),
                clock = java.time.Clock.systemUTC(),
                lanes = scope,
                signals = me.ahoo.wow.runtime.wait.SignalSender { _, _, _ -> signalsSent.incrementAndGet() },
                checkpoint = 0L,
                parked = emptyMap(),
            )
            fun sourced(seq: Long, event: String, epoch: Int? = null, withWait: Boolean = false): SourcedEntry {
                val stream = EventStreamRecord(
                    ref = CART.ref("t", "c-$seq"),
                    version = 1,
                    commandId = "cmd-$seq",
                    requestId = "req-$seq",
                    commandType = "shop.cart.Act",
                    commitTime = 0L,
                    events = listOf(EventRecord(event, 1, "{}")),
                    scope = Scope.NONE,
                )
                val transport = if (withWait) {
                    me.ahoo.wow.spi.log.Transport(
                        wait = me.ahoo.wow.spi.wait.WaitContext(
                            waitId = "w-$seq",
                            origin = me.ahoo.wow.spi.wait.Origin("shop", "n-1"),
                            remaining = listOf(me.ahoo.wow.api.result.Hop.handled("selective-worker")),
                            deadline = Long.MAX_VALUE,
                        ),
                    )
                } else {
                    null
                }
                return SourcedEntry(
                    position = me.ahoo.wow.spi.log.LogPosition(0, seq),
                    stream = stream,
                    transport = transport,
                    leaderEpoch = epoch,
                )
            }

            // accept() fast-skips unmatched entry with leaderEpoch and ignores duplicate sequences.
            worker.accept(sourced(1L, "shop.cart.Ignored", epoch = 3))
            worker.watermark.assert().isEqualTo(1L)
            worker.accept(sourced(1L, "shop.cart.Ignored", epoch = 3))
            worker.tryAccept(sourced(1L, "shop.cart.Ignored", epoch = 3)).assert().isTrue()

            // tryAccept() fast-skips unmatched entry with waitsHere=true and still signals the waiting hop.
            worker.tryAccept(sourced(2L, "shop.cart.Ignored", epoch = 4, withWait = true)).assert().isTrue()
            worker.watermark.assert().isEqualTo(2L)
            eventually { signalsSent.get() == 1 }

            // accept() admits matched entry cleanly.
            worker.accept(sourced(3L, "shop.cart.Wanted", epoch = 4))
            eventually { worker.watermark == 3L }
            worker.abandon()
            scope.cancel()
        }

    @Test
    fun `SubscriptionWorker accept falls back from fast-skip when pending is non-empty`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val filter = SubscriptionFilter("shop", events = setOf("shop.cart.Wanted"))
        val holdGate = CompletableDeferred<Unit>()
        val holdStarted = CompletableDeferred<Unit>()
        val gatedWorker = SubscriptionWorker(
            group = testGroup("group"),
            subscription = Subscription("gated-worker", filter) {
                holdStarted.complete(Unit)
                holdGate.await()
            },
            partition = 0,
            source = LogSource(log),
            ledger = ledger,
            options = testOptions(),
            clock = java.time.Clock.systemUTC(),
            lanes = scope,
            signals = me.ahoo.wow.runtime.wait.SignalSender.NONE,
            checkpoint = 0L,
            parked = emptyMap(),
        )
        fun sourced(seq: Long, event: String) = SourcedEntry(
            position = me.ahoo.wow.spi.log.LogPosition(0, seq),
            stream = EventStreamRecord(
                ref = CART.ref("t", "g-$seq"),
                version = 1,
                commandId = "cmd-$seq",
                requestId = "req-$seq",
                commandType = "shop.cart.Act",
                commitTime = 0L,
                events = listOf(EventRecord(event, 1, "{}")),
                scope = Scope.NONE,
            ),
            transport = null,
            leaderEpoch = 4,
        )
        gatedWorker.accept(sourced(1L, "shop.cart.Wanted"))
        holdStarted.await()
        gatedWorker.accept(sourced(2L, "shop.cart.Ignored"))
        gatedWorker.watermark.assert().isEqualTo(0L)
        holdGate.complete(Unit)
        eventually { gatedWorker.watermark == 2L }
        gatedWorker.abandon()
        scope.cancel()
    }
}
