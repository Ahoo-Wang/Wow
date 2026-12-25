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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.subscription.Checkpoint
import org.junit.jupiter.api.Test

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
                operator = lostCreator,
                firstOperator = lostCreator,
            ),
        ).written.assert().isTrue()

        LoggedEvents.of<SnapshotSubscription>().use { logged ->
            committedElsewhere(3)
            val third = log.read(ref("a"), 3, 3).toList().single()
            eventually { runtime.hasHandled(SystemSubscriptions.SNAPSHOT, third) }
            // Stream 3 met the stale snapshot at the same version and warned rather than adopting its FirstCommit.
            logged.messages.any { "does not match its log" in it }.assert().isTrue()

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
}
