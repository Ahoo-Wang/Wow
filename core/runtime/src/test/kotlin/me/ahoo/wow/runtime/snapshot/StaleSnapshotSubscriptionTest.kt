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

package me.ahoo.wow.runtime.snapshot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRebuildStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.spi.subscription.Checkpoint
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Stale snapshot verification in [SnapshotSubscription] (#8771): rebuilding a stream without a view must neither adopt
 * a stale snapshot's state nor launder its stale first-commit metadata into newly saved snapshots.
 */
class StaleSnapshotSubscriptionTest : SnapshotSubscriptionFixtures() {
    private val now = System.currentTimeMillis()
    private val lostCreator = Operator("lost-creator", "t")
    private val elsewhereOp = Operator("elsewhere", "t")

    private suspend fun committedElsewhere(version: Int) {
        log.append(
            EventStreamRecord(
                ref = ref("a"),
                version = version,
                commandId = "elsewhere-$version",
                requestId = "elsewhere-r-$version",
                commandType = "shop.counter.Add",
                commitTime = now + 1_000L * version,
                events = listOf(codec.encode(counter, Added(1))),
                scope = Scope.NONE,
                operator = elsewhereOp,
                appendId = "append-elsewhere-r-$version",
            ),
            null,
        )
    }

    private suspend fun committedHere() {
        coordinator.execute(counter, add("a").copyWith(operator = ALICE)).status
            .assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        coordinator.execute(counter, add("a").copyWith(operator = BOB)).status
            .assert().isEqualTo(CommandResult.Status.SUCCEEDED)
    }

    private suspend fun awaitSnapshot(version: Int) {
        eventually { store.load(ref("a"))?.version == version }
    }

    @Test
    fun `control a stream without a view writes the log's replayed state and real first commit`(): Unit = runBlocking {
        runtime.start(setOf(0))
        committedHere()
        val firstStream = log.read(ref("a"), 1, 1).toList().single()
        committedElsewhere(3)
        committedElsewhere(4)
        awaitSnapshot(4)

        val written = store.load(ref("a"))!!
        written.state.assert().isEqualTo("""{"total":4}""")
        written.firstEventTime.assert().isEqualTo(firstStream.commitTime)
        written.firstOperator.assert().isEqualTo(ALICE)

        coordinator.execute(counter, add("a")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        awaitSnapshot(5)
        store.load(ref("a"))!!.state.assert().isEqualTo("""{"total":5}""")
    }

    @Test
    fun `a stream without a view never builds on or launders a stale snapshot of a lost history`(): Unit = runBlocking {
        runtime.start(setOf(0))
        committedHere()
        val firstStream = log.read(ref("a"), 1, 1).toList().single()
        // Stale snapshot from a lost history at v3 holding total=300 and stale first-commit metadata.
        store.save(
            codec.snapshotOf(
                counter,
                ref("a"),
                Counter().apply { total = 300 },
                3,
                Scope.NONE,
                firstEventTime = now - 9_000L,
                lastEventTime = now - 3_000L,
                appendId = "append-lost",
                operator = lostCreator,
                firstOperator = lostCreator,
            ),
        ).written.assert().isTrue()

        LoggedEvents.of<SnapshotSubscription>().use { logged ->
            committedElsewhere(3)
            val third = log.read(ref("a"), 3, 3).toList().single()
            eventually { runtime.hasHandled(SystemSubscriptions.SNAPSHOT, third) }
            // Stream 3 met the stale snapshot at the same version, warned, and rewrote it in place from the log.
            logged.messages.any { "does not match its log" in it }.assert().isTrue()
            val rewritten = store.load(ref("a"))!!
            rewritten.version.assert().isEqualTo(3)
            rewritten.state.assert().isEqualTo("""{"total":3}""")
            rewritten.firstEventTime.assert().isEqualTo(firstStream.commitTime)
            rewritten.firstOperator.assert().isEqualTo(ALICE)

            committedElsewhere(4)
            awaitSnapshot(4)
            val written = store.load(ref("a"))!!
            written.state.assert().isEqualTo("""{"total":4}""")
            written.firstEventTime.assert().isEqualTo(firstStream.commitTime)
            written.firstOperator.assert().isEqualTo(ALICE)
        }

        // The next command on this node sees the true state (total=5), not 302.
        coordinator.execute(counter, add("a")).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        awaitSnapshot(5)
        store.load(ref("a"))!!.state.assert().isEqualTo("""{"total":5}""")
    }

    @Test
    fun `after a restart with no held state, a stale snapshot's first commit is never adopted`(): Unit = runBlocking {
        runtime.start(setOf(0))
        committedHere()
        val firstStream = log.read(ref("a"), 1, 1).toList().single()
        runtime.stop()

        // Replace snapshot with a stale v3 record from a lost history, then append v3 and v4 elsewhere.
        store.save(
            codec.snapshotOf(
                counter,
                ref("a"),
                Counter().apply { total = 300 },
                3,
                Scope.NONE,
                firstEventTime = now - 9_000L,
                lastEventTime = now - 3_000L,
                appendId = "append-lost",
                operator = lostCreator,
                firstOperator = lostCreator,
            ),
        ).written.assert().isTrue()
        committedElsewhere(3)
        committedElsewhere(4)
        val fourth = log.read(ref("a"), 4, 4).toList().single()

        // Fresh subscription starting from checkpoint 2 (no held Written, no in-memory views).
        val restarted = SnapshotSubscription("shop", listOf(counter), store, kernel, log, codec)
        val resumed = runtime(
            InMemoryCheckpointStore().also {
                it.saveAll(
                    testGroup("shop"),
                    listOf(Checkpoint.of(SystemSubscriptions.SNAPSHOT, 0, 2)),
                )
            },
            restarted,
        )
        resumed.start(setOf(0))
        eventually { resumed.hasHandled(SystemSubscriptions.SNAPSHOT, fourth) }

        val written = store.load(ref("a"))!!
        written.version.assert().isEqualTo(4)
        written.state.assert().isEqualTo("""{"total":4}""")
        written.firstEventTime.assert().isEqualTo(firstStream.commitTime)
        written.firstOperator.assert().isEqualTo(ALICE)
    }

    @Test
    fun `a matching snapshot at the entry's version remembers its first commit without saving again`(): Unit =
        runBlocking {
            runtime.start(setOf(0))
            committedHere()
            val second = log.read(ref("a"), 2, 2).toList().single()
            runtime.stop()
            val savedBefore = store.saves.size

            // Fresh subscription starting at checkpoint 1 encounters v2 matching the stored v2 snapshot.
            val restarted = SnapshotSubscription("shop", listOf(counter), store, kernel, log, codec)
            val resumed = runtime(
                InMemoryCheckpointStore().also {
                    it.saveAll(
                        testGroup("shop"),
                        listOf(Checkpoint.of(SystemSubscriptions.SNAPSHOT, 0, 1)),
                    )
                },
                restarted,
            )
            resumed.start(setOf(0))
            eventually { resumed.hasHandled(SystemSubscriptions.SNAPSHOT, second) }
            store.saves.size.assert().isEqualTo(savedBefore)
        }

    @Test
    fun `an entry behind a stored snapshot skips saving without adopting an unverified first commit`(): Unit =
        runBlocking {
            runtime.start(setOf(0))
            committedHere()
            val firstStream = log.read(ref("a"), 1, 1).toList().single()
            runtime.stop()

            // Stale snapshot at v3 from a lost history while a fresh subscription replays from checkpoint 1 (entry v2).
            val second = log.read(ref("a"), 2, 2).toList().single()
            store.save(
                codec.snapshotOf(
                    counter,
                    ref("a"),
                    Counter().apply { total = 300 },
                    3,
                    Scope.NONE,
                    firstEventTime = now - 9_000L,
                    lastEventTime = now - 3_000L,
                    appendId = "append-lost",
                    operator = lostCreator,
                    firstOperator = lostCreator,
                ),
            ).written.assert().isTrue()

            val restarted = SnapshotSubscription("shop", listOf(counter), store, kernel, log, codec)
            val resumed = runtime(
                InMemoryCheckpointStore().also {
                    it.saveAll(
                        testGroup("shop"),
                        listOf(Checkpoint.of(SystemSubscriptions.SNAPSHOT, 0, 1)),
                    )
                },
                restarted,
            )
            resumed.start(setOf(0))
            eventually { resumed.hasHandled(SystemSubscriptions.SNAPSHOT, second) }

            committedElsewhere(3)
            committedElsewhere(4)
            val fourth = log.read(ref("a"), 4, 4).toList().single()
            eventually { resumed.hasHandled(SystemSubscriptions.SNAPSHOT, fourth) }

            val written = store.load(ref("a"))!!
            written.version.assert().isEqualTo(4)
            written.state.assert().isEqualTo("""{"total":4}""")
            written.firstEventTime.assert().isEqualTo(firstStream.commitTime)
            written.firstOperator.assert().isEqualTo(ALICE)
        }

    @Test
    fun `a local command with a held view rewrites a same-version stale snapshot when save is refused`(): Unit =
        runBlocking {
            runtime.start(setOf(0))
            committedHere()
            val firstStream = log.read(ref("a"), 1, 1).toList().single()
            // Wait until the subscription holds v2, then plant a stale v3 snapshot from a lost history.
            awaitSnapshot(2)
            store.save(
                codec.snapshotOf(
                    counter,
                    ref("a"),
                    Counter().apply { total = 300 },
                    3,
                    Scope.NONE,
                    firstEventTime = now - 9_000L,
                    lastEventTime = now - 3_000L,
                    appendId = "append-lost",
                    operator = lostCreator,
                    firstOperator = lostCreator,
                ),
            ).written.assert().isTrue()

            // Local command executes on this node, populating snapshots.views with v3 so SnapshotSubscription takes
            // the fast view-hit save path (no pre-save load) and meets a version-guard refusal.
            coordinator.execute(counter, add("a").copyWith(operator = ALICE)).status
                .assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            val third = log.read(ref("a"), 3, 3).toList().single()
            eventually { runtime.hasHandled(SystemSubscriptions.SNAPSHOT, third) }

            val rewritten = store.load(ref("a"))!!
            rewritten.version.assert().isEqualTo(3)
            rewritten.state.assert().isEqualTo("""{"total":3}""")
            rewritten.firstEventTime.assert().isEqualTo(firstStream.commitTime)
            rewritten.firstOperator.assert().isEqualTo(ALICE)
        }

    @Test
    fun `coalesced writes return COALESCED without triggering extra snapshot store loads`(): Unit = runBlocking {
        val backing = InMemorySnapshotStore()
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val loadCount = AtomicInteger(0)
        val gatedStore = object : SnapshotStore by backing {
            override suspend fun saveAll(snapshots: List<SnapshotRecord>) =
                backing.saveAll(snapshots).also {
                    if (snapshots.any { it.ref == ref("blocker") }) {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                }

            override suspend fun load(ref: AggregateRef): SnapshotRecord? {
                loadCount.incrementAndGet()
                return backing.load(ref)
            }

            override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> {
                loadCount.addAndGet(refs.size)
                return backing.loadAll(refs)
            }
        }
        val writes = SnapshotWrites(gatedStore, maxBatch = 8, committers = 1)
        fun counterSnap(id: String, total: Int, version: Int, append: String): SnapshotRecord {
            val state = Counter().apply { this.total = total }
            return codec.snapshotOf(counter, ref(id), state, version, Scope.NONE, now, now, append)
        }
        val blocker = async { writes.saveOutcome(counterSnap("blocker", 0, 1, "append-blocker")) }
        firstStarted.await()
        // Queue v1 and v2 of the same aggregate while the single committer is busy so v1 coalesces into v2.
        val v1 = async { writes.saveOutcome(counterSnap("a", 1, 1, "append-1"), partition = 0) }
        val v2 = async {
            writes.saveOutcome(
                codec.snapshotOf(
                    counter,
                    ref("a"),
                    Counter().apply { total = 2 },
                    2,
                    Scope.NONE,
                    now,
                    now,
                    appendId = "append-2",
                ),
                partition = 0,
            )
        }
        eventually { writes.waiting == 2 }
        releaseFirst.complete(Unit)

        blocker.await().assert().isEqualTo(SnapshotWriteOutcome.WRITTEN)
        v1.await().assert().isEqualTo(SnapshotWriteOutcome.COALESCED)
        v2.await().assert().isEqualTo(SnapshotWriteOutcome.WRITTEN)
        loadCount.get().assert().isEqualTo(0)
    }

    @Test
    fun `a same-version mismatch under a higher claim epoch marks the row stale instead of forging epoch`(): Unit =
        runBlocking {
            val backing = InMemorySnapshotStore()
            backing.rebuilds.replace(
                counter.type,
                null,
                SnapshotTable.of(revision = 1, epoch = 2, fill = SnapshotFill.SUBSCRIPTION),
            ).assert().isTrue()
            val held = AtomicBoolean(true)
            val fenced = SnapshotSubscription(
                "shop",
                listOf(counter),
                backing,
                Kernel(log, codec, snapshots = backing),
                log,
                codec,
                epochOf = { 1 },
                membershipHeld = { held.get() },
            )
            // Seed v1..v3 in log and plant a stale v3 at claim epoch 2 (> node's epoch 1).
            committedElsewhere(1)
            committedElsewhere(2)
            committedElsewhere(3)
            backing.save(
                codec.snapshotOf(
                    counter,
                    ref("a"),
                    Counter().apply { total = 300 },
                    3,
                    Scope.NONE,
                    firstEventTime = now - 9_000L,
                    lastEventTime = now - 3_000L,
                    appendId = "append-lost",
                    operator = lostCreator,
                    firstOperator = lostCreator,
                ).copyWith(epoch = 2),
            ).written.assert().isTrue()

            val subRuntime = runtime(
                InMemoryCheckpointStore().also {
                    it.saveAll(testGroup("shop"), listOf(Checkpoint.of(SystemSubscriptions.SNAPSHOT, 0, 2)))
                },
                fenced,
            )
            subRuntime.start(setOf(0))
            val third = log.read(ref("a"), 3, 3).toList().single()
            eventually { subRuntime.hasHandled(SystemSubscriptions.SNAPSHOT, third) }

            val stored = backing.load(ref("a"))!!
            stored.epoch.assert().isEqualTo(2)
            stored.staleVersion.assert().isEqualTo(3)
            backing.rebuilds.table(counter.type)!!.rebuilding.assert().isTrue()
        }

    private fun staleV1() = codec.snapshotOf(
        counter,
        ref("a"),
        Counter().apply { total = 99 },
        1,
        Scope.NONE,
        firstEventTime = now - 9_000L,
        lastEventTime = now - 3_000L,
        appendId = "append-lost",
        operator = lostCreator,
        firstOperator = lostCreator,
    )

    @Test
    fun `a concurrent matching rewrite or membership loss during mismatch rewrite ends cleanly`(): Unit = runBlocking {
        committedElsewhere(1)
        val stream1 = log.read(ref("a"), 1, 1).toList().single()
        val stale1 = staleV1()

        val backing = InMemorySnapshotStore()
        backing.save(stale1).written.assert().isTrue()
        val racingStore = object : SnapshotStore by backing {
            override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by backing.rebuilds {
                override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
                    backing.rebuilds.rewrite(snapshot, before)
                    return false
                }
            }
        }
        val sub = SnapshotSubscription(
            "shop",
            listOf(counter),
            racingStore,
            Kernel(log, codec, snapshots = racingStore),
            log,
            codec,
        )
        val subRuntime = runtime(InMemoryCheckpointStore(), sub)
        subRuntime.start(setOf(0))
        eventually { subRuntime.hasHandled(SystemSubscriptions.SNAPSHOT, stream1) }
        backing.load(ref("a"))!!.state.assert().isEqualTo("""{"total":1}""")
        subRuntime.stop()

        val membership = AtomicBoolean(false)
        val membershipChecks = AtomicInteger(0)
        val backing2 = InMemorySnapshotStore()
        backing2.save(stale1).written.assert().isTrue()
        val sub2 = SnapshotSubscription(
            "shop",
            listOf(counter),
            backing2,
            Kernel(log, codec, snapshots = backing2),
            log,
            codec,
            membershipHeld = {
                membershipChecks.incrementAndGet()
                membership.get()
            },
        )
        val subRuntime2 = runtime(InMemoryCheckpointStore(), sub2)
        subRuntime2.start(setOf(0))
        eventually { membershipChecks.get() >= 1 }
        backing2.load(ref("a"))!!.state.assert().isEqualTo("""{"total":99}""")
        membership.set(true)
        eventually { subRuntime2.hasHandled(SystemSubscriptions.SNAPSHOT, stream1) }
        backing2.load(ref("a"))!!.state.assert().isEqualTo("""{"total":1}""")
        subRuntime2.stop()
    }

    @Test
    fun `a concurrent higher version or removed table during mismatch rewrite ends cleanly`(): Unit = runBlocking {
        committedElsewhere(1)
        val stream1 = log.read(ref("a"), 1, 1).toList().single()
        val stale1 = staleV1()

        val backing3 = InMemorySnapshotStore()
        backing3.save(stale1).written.assert().isTrue()
        val advancingStore = object : SnapshotStore by backing3 {
            override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by backing3.rebuilds {
                override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
                    backing3.save(snapshot.copyWith(version = 2))
                    return false
                }
            }
        }
        val sub3 = SnapshotSubscription(
            "shop",
            listOf(counter),
            advancingStore,
            Kernel(log, codec, snapshots = advancingStore),
            log,
            codec,
        )
        val subRuntime3 = runtime(InMemoryCheckpointStore(), sub3)
        subRuntime3.start(setOf(0))
        eventually { subRuntime3.hasHandled(SystemSubscriptions.SNAPSHOT, stream1) }
        backing3.load(ref("a"))!!.version.assert().isEqualTo(2)
        subRuntime3.stop()

        val backing4 = InMemorySnapshotStore()
        backing4.save(stale1).written.assert().isTrue()
        val removed = AtomicBoolean(false)
        val removingStore = object : SnapshotStore by backing4 {
            override suspend fun load(ref: AggregateRef): SnapshotRecord? =
                if (removed.get()) null else backing4.load(ref)

            override suspend fun loadAll(refs: Collection<AggregateRef>): Map<AggregateRef, SnapshotRecord> =
                if (removed.get()) emptyMap() else backing4.loadAll(refs)

            override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by backing4.rebuilds {
                override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
                    removed.set(true)
                    backing4.rebuilds.replace(
                        snapshot.ref.type,
                        null,
                        SnapshotTable.of(revision = 1, fill = SnapshotFill.SUBSCRIPTION, removed = true),
                    )
                    return false
                }
            }
        }
        val sub4 = SnapshotSubscription(
            "shop",
            listOf(counter),
            removingStore,
            Kernel(log, codec, snapshots = removingStore),
            log,
            codec,
        )
        val subRuntime4 = runtime(InMemoryCheckpointStore(), sub4)
        subRuntime4.start(setOf(0))
        eventually { subRuntime4.hasHandled(SystemSubscriptions.SNAPSHOT, stream1) }
        subRuntime4.stop()
    }

    @Test
    fun `a concurrent tag update during mismatch rewrite retries and succeeds on the reloaded tag`(): Unit =
        runBlocking {
            committedElsewhere(1)
            val stream1 = log.read(ref("a"), 1, 1).toList().single()
            val backing = InMemorySnapshotStore()
            backing.save(staleV1()).written.assert().isTrue()
            val attempts = AtomicInteger(0)
            val tagRacingStore = object : SnapshotStore by backing {
                override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by backing.rebuilds {
                    override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean {
                        if (attempts.incrementAndGet() == 1) {
                            backing.rebuilds.markStale(snapshot.ref)
                            return false
                        }
                        return backing.rebuilds.rewrite(snapshot, before)
                    }
                }
            }
            val sub = SnapshotSubscription(
                "shop",
                listOf(counter),
                tagRacingStore,
                Kernel(log, codec, snapshots = tagRacingStore),
                log,
                codec,
            )
            val subRuntime = runtime(InMemoryCheckpointStore(), sub)
            subRuntime.start(setOf(0))
            eventually { subRuntime.hasHandled(SystemSubscriptions.SNAPSHOT, stream1) }
            attempts.get().assert().isEqualTo(2)
            backing.load(ref("a"))!!.state.assert().isEqualTo("""{"total":1}""")
            subRuntime.stop()
        }

    @Test
    fun `same-version mismatch rewrite stamps own epoch and fails with StorageUnavailableException after retries`(): Unit =
        runBlocking {
            committedElsewhere(1)
            val stream1 = log.read(ref("a"), 1, 1).toList().single()

            // Own epoch matches stored epoch: rewrites at epoch 1 without marking the table rebuilding.
            val backing = InMemorySnapshotStore()
            backing.rebuilds.replace(
                counter.type,
                null,
                SnapshotTable.of(revision = 1, epoch = 1, fill = SnapshotFill.SUBSCRIPTION),
            ).assert().isTrue()
            backing.save(staleV1().copyWith(epoch = 1)).written.assert().isTrue()
            val sub = SnapshotSubscription(
                "shop",
                listOf(counter),
                backing,
                Kernel(log, codec, snapshots = backing),
                log,
                codec,
                epochOf = { 1 },
            )
            val entry = sub.subscription.decoder.decode(stream1, null, null)
            sub.subscription.handle(entry)
            backing.load(ref("a"))!!.let {
                it.state.assert().isEqualTo("""{"total":1}""")
                it.epoch.assert().isEqualTo(1)
            }
            backing.rebuilds.table(counter.type)!!.rebuilding.assert().isFalse()

            // Always-refusing CAS exhausts MAX_MISMATCH_REWRITES and throws StorageUnavailableException.
            val stuck = InMemorySnapshotStore()
            stuck.save(staleV1()).written.assert().isTrue()
            val alwaysRefuse = object : SnapshotStore by stuck {
                override val rebuilds: SnapshotRebuildStore = object : SnapshotRebuildStore by stuck.rebuilds {
                    override suspend fun rewrite(snapshot: SnapshotRecord, before: SnapshotTag): Boolean = false
                }
            }
            val stuckSub = SnapshotSubscription(
                "shop",
                listOf(counter),
                alwaysRefuse,
                Kernel(log, codec, snapshots = alwaysRefuse),
                log,
                codec,
            )
            assertThrows<StorageUnavailableException> {
                stuckSub.subscription.handle(stuckSub.subscription.decoder.decode(stream1, null, null))
            }
        }

    private fun staleV3() = codec.snapshotOf(
        counter,
        ref("a"),
        Counter().apply { total = 300 },
        3,
        Scope.NONE,
        firstEventTime = now - 9_000L,
        lastEventTime = now - 3_000L,
        appendId = "append-lost",
        operator = lostCreator,
        firstOperator = lostCreator,
    )

    @Test
    fun `unverified higher stored version remembered on v2 is checked and rewritten when v3 arrives without view`(): Unit =
        runBlocking {
            runtime.start(setOf(0))
            committedHere()
            val firstStream = log.read(ref("a"), 1, 1).toList().single()
            runtime.stop()

            val noViewStore = RecordingStore()
            noViewStore.save(staleV3()).written.assert().isTrue()
            val noViewSub = SnapshotSubscription(
                "shop",
                listOf(counter),
                noViewStore,
                Kernel(log, codec, snapshots = noViewStore),
                log,
                codec,
            )
            val second = log.read(ref("a"), 2, 2).toList().single()
            noViewSub.subscription.handle(noViewSub.subscription.decoder.decode(second, null, null))
            noViewStore.load(ref("a"))!!.state.assert().isEqualTo("""{"total":300}""")

            committedElsewhere(3)
            val third = log.read(ref("a"), 3, 3).toList().single()
            noViewSub.subscription.handle(noViewSub.subscription.decoder.decode(third, null, null))
            noViewStore.load(ref("a"))!!.let {
                it.version.assert().isEqualTo(3)
                it.state.assert().isEqualTo("""{"total":3}""")
                it.firstEventTime.assert().isEqualTo(firstStream.commitTime)
                it.firstOperator.assert().isEqualTo(ALICE)
            }
        }

    @Test
    fun `unverified higher stored version remembered on v2 is checked and rewritten when local v3 has a view`(): Unit =
        runBlocking {
            val localLog = RecordingLog(me.ahoo.wow.kernel.memory.InMemoryEventLog(partitions = 1))
            val localStore = RecordingStore()
            val localKernel = Kernel(localLog, codec, snapshots = localStore)
            val localSub = SnapshotSubscription("shop", listOf(counter), localStore, localKernel, localLog, codec)
            val localExec = me.ahoo.wow.runtime.Executor(localKernel, views = localSub.views)
            localExec.execute(counter, add("a").copyWith(operator = ALICE))
            localExec.execute(counter, add("a").copyWith(operator = BOB))
            val localFirst = localLog.read(ref("a"), 1, 1).toList().single()
            val localSecond = localLog.read(ref("a"), 2, 2).toList().single()
            localStore.save(staleV3()).written.assert().isTrue()

            val freshSub = SnapshotSubscription("shop", listOf(counter), localStore, localKernel, localLog, codec)
            freshSub.subscription.handle(freshSub.subscription.decoder.decode(localSecond, null, null))
            val freshExec = me.ahoo.wow.runtime.Executor(localKernel, views = freshSub.views)
            freshExec.execute(counter, add("a").copyWith(operator = ALICE))
            val localThird = localLog.read(ref("a"), 3, 3).toList().single()
            freshSub.subscription.handle(freshSub.subscription.decoder.decode(localThird, null, null))
            localStore.load(ref("a"))!!.let {
                it.version.assert().isEqualTo(3)
                it.state.assert().isEqualTo("""{"total":3}""")
                it.firstEventTime.assert().isEqualTo(localFirst.commitTime)
                it.firstOperator.assert().isEqualTo(ALICE)
            }
        }
}
