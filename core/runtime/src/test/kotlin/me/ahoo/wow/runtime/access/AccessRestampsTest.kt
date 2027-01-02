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

package me.ahoo.wow.runtime.access

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.runtime.ledger.MaintenanceSkips
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.snapshot.LogProgress
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessStamps
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.access.AggregatePage
import me.ahoo.wow.spi.access.ClaimedLog
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.ObservedEvent.AccessStamped.Cause
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The rule every stamp follows, by a catch-up of `wow.access`: neither the log nor a target is stamped until every
 * target's own subscription passed the entry, the stamp ends at the last stream they passed, the targets are stamped
 * before the log, and nothing of it is this instance's to lose.
 */
class AccessRestampsTest : AccessWalkingFixtures() {
    /** Takes stamps, or fails as [failing] says, and notes the epoch the log's first stream had at each. */
    private inner class Target : AccessStamps {
        val taken = ArrayList<AccessStamp>()
        val logEpochs = ArrayList<Int>()
        var failing: (AccessStamp) -> Exception? = { null }

        override suspend fun stamp(stamp: AccessStamp): Int = stampAll(listOf(stamp))

        override suspend fun stampAll(stamps: List<AccessStamp>): Int {
            stamps.forEach { stamp ->
                failing(stamp)?.let { throw it }
                logEpochs += epochs(stamp.ref.id).first()
                taken += stamp
            }
            return stamps.size
        }

        fun told(): List<Pair<String, Any?>> = taken.map { it.ref.id to it.access["department"] }
    }

    private val log = InMemoryEventLog(partitions = 1)
    private val checkpoints = InMemoryCheckpointStore()
    private val ledger = InMemoryFailureLedger()
    private val group = LeaseGroup.of("service", "office")
    private val progress = LogProgress(group, log, checkpoints, ledger)
    private val target = Target()

    private fun walking(
        over: EventLog = log,
        skips: MaintenanceSkips? = null,
        progress: LogProgress? = this.progress,
    ) = accessWalkingWithMembership(
        "office",
        group,
        "n-1",
        listOf(model),
        Kernel(over),
        { over },
        InMemoryLeaseStore(),
        options,
        observer = observer,
        time = walkTime,
        skips = skips,
        progressOf = { progress },
    ).also { it.target(type, target, SINK) }

    private fun ref(id: String) = type.ref("tenant", id)

    /** The claim epoch of each stream of [id] in the log: 0 as committed here, 1 once stamped. */
    private suspend fun epochs(id: String): List<Int> = log.read(ref(id)).toList().map { it.accessEpoch }

    /** Commits a move of [id], and returns where the log holds it. */
    private suspend fun move(id: String, version: Int, department: String): LogPosition {
        Kernel(log).execute(
            model,
            Command("c-$id-$version", "r-$id-$version", ref(id), Move(department), scope = Scope("alice")),
        )
        return checkNotNull(log.positionOf(ref(id), version))
    }

    /** Completes the type's walk over a seeded stream, so that what is committed next is a catch-up's to stamp. */
    private suspend fun walked() {
        val seed = move("seed", 1, "legal")
        log.accessWalks.replace(
            type,
            null,
            AccessWalk.first(AccessSchema.of(model), mapOf(0 to seed.sequence), completed = true),
        ).assert().isTrue()
    }

    private suspend fun passed(position: LogPosition, subscription: String = SINK) =
        checkpoints.saveAll(progress.checkpointGroup, listOf(Checkpoint.of(subscription, 0, position.sequence)))

    private suspend fun AccessWalking.catchUp(id: String, position: LogPosition?) =
        stampCurrent(model, ref(id), Cause.CATCH_UP, position = position)

    private fun AccessWalking.waits(id: String, position: LogPosition): TargetCatchUpPendingException =
        assertThrows { runBlocking { catchUp(id, position) } }

    @Test
    fun `a target whose subscription passed the entry is stamped at once, before the log, and one of no position too`():
        Unit = runBlocking {
        walked()
        val walking = walking()
        val first = move("d-1", 1, "legal")
        passed(first)
        walking.catchUp("d-1", first)!!.epoch.assert().isEqualTo(1)
        target.told().assert().containsExactly("d-1" to "legal")
        target.logEpochs.assert().containsExactly(0)
        epochs("d-1").assert().containsExactly(1)
        walking.catchUp("d-1", position = null)
        target.taken.size.assert().isEqualTo(2)
    }

    @Test
    fun `a target behind the entry keeps the log unstamped too, until it passed it`(): Unit = runBlocking {
        walked()
        val walking = walking()
        val first = move("d-1", 1, "legal")
        val waiting = walking.waits("d-1", first)
        waiting.ref.assert().isEqualTo(ref("d-1"))
        waiting.subscription.assert().isEqualTo(SINK)
        waiting.position.assert().isEqualTo(first)
        target.taken.assert().isEmpty()
        epochs("d-1").assert().containsExactly(0)
        observed.assert().isEmpty()

        passed(first)
        walking.catchUp("d-1", first)
        target.told().assert().containsExactly("d-1" to "legal")
        epochs("d-1").assert().containsExactly(1)
    }

    @Test
    fun `a stamp goes through the entry the target passed, as the aggregate is by then, and a later stream waits for its own`():
        Unit = runBlocking {
        walked()
        val walking = walking()
        val first = move("d-1", 1, "legal")
        val second = move("d-1", 2, "finance")
        // The entry is the first: the second, which the target may not hold yet, does not hold it back.
        passed(first)
        walking.catchUp("d-1", first)!!.version.assert().isEqualTo(1)
        target.taken.single().let {
            it.asOf.assert().isEqualTo(2)
            it.until.assert().isEqualTo(2)
            it.access.assert().isEqualTo(access("finance"))
        }
        epochs("d-1").assert().containsExactly(1, 0)
        // Its epoch tells that it is still to be caught up on.
        walking.waits("d-1", second).position.assert().isEqualTo(second)

        passed(second)
        walking.catchUp("d-1", second)!!.version.assert().isEqualTo(2)
        target.taken.last().until.assert().isEqualTo(3)
        epochs("d-1").assert().containsExactly(1, 1)
    }

    @Test
    fun `a retry after the held entries stamps every store through what the target passed, and nothing while it passed none`():
        Unit = runBlocking {
        walked()
        val walking = walking()
        val first = move("d-1", 1, "legal")
        move("d-1", 2, "finance")
        walking.stampRetried(ref("d-1"))
        target.taken.assert().isEmpty()
        epochs("d-1").assert().containsExactly(0, 0)
        observed.assert().isEmpty()

        passed(first)
        walking.stampRetried(ref("d-1"))
        target.taken.single().until.assert().isEqualTo(2)
        epochs("d-1").assert().containsExactly(1, 0)
        // A Sink's own copy is stamped whole, and the log not at all.
        val copy = Target()
        walking.stampRetried(ref("d-1"), copy)
        copy.taken.single().until.assert().isEqualTo(3)
        epochs("d-1").assert().containsExactly(1, 0)
    }

    /** The claimed reads of an aggregate of [versions] streams, one at every tenth sequence, counting what is asked. */
    private class Positions(private val versions: Int) : ClaimedLog {
        var asked = 0
            private set

        override val walk: AccessWalk? get() = null

        override fun read(ref: AggregateRef): Flow<EventStreamRecord> = error("No history is read.")

        override suspend fun positionOf(ref: AggregateRef, version: Int): LogPosition? {
            asked++
            return LogPosition(0, version * STRIDE).takeIf { version <= versions }
        }

        override suspend fun aggregates(after: String?, limit: Int): AggregatePage = error("No page is read.")
    }

    /** Where a stamp of [versions] streams ends once the targets passed [through] of them, and the positions it asked. */
    private suspend fun reached(versions: Int, lastUnstamped: Int, through: Int?): Pair<Int, Int> {
        val positions = Positions(versions)
        val passed = through?.let { PassedPositions(mapOf(0 to it * STRIDE)) }
        val restamps = AccessRestamps(AccessWalkTargets(batch = 1, skips = null)) { null }
        return restamps.reach(positions, ref("d-1"), HEAD, lastUnstamped, passed) to positions.asked
    }

    @Test
    fun `a stamp's end costs no read where nothing is waited for, one where all is passed, and else a search by halves`():
        Unit = runBlocking {
        reached(HEAD, lastUnstamped = HEAD, through = null).assert().isEqualTo(HEAD to 0)
        reached(HEAD, lastUnstamped = 0, through = 0).assert().isEqualTo(HEAD to 0)
        for (last in 1..HEAD) {
            reached(HEAD, last, through = last).assert().isEqualTo(HEAD to 1)
            // The halvings of 1..last until one version is left: the logarithm of last, rounded up.
            val halvings = Int.SIZE_BITS - (last - 1).countLeadingZeroBits()
            for (through in 0 until last) {
                val (reach, asked) = reached(HEAD, last, through)
                reach.assert().describedAs("$through of $last").isEqualTo(through)
                asked.assert().describedAs("$through of $last").isLessThanOrEqualTo(halvings + 1)
            }
        }
        // A stream whose position is not found is not passed.
        reached(versions = 2, lastUnstamped = 5, through = HEAD).first.assert().isEqualTo(2)
    }

    @Test
    fun `what the targets passed is the least of their checkpoints in each partition, nothing where one has none`(): Unit =
        runBlocking {
            val targets = AccessWalkTargets(batch = 1, skips = null)
            val restamps = AccessRestamps(targets) { progress }
            restamps.passed(ref("d-1")).assert().isNull()
            targets.add(type, target, subscription = null)
            restamps.passed(ref("d-1")).assert().isNull()
            listOf(SINK, OTHER).forEach { targets.add(type, target, it) }
            AccessRestamps(targets) { null }.passed(ref("d-1")).assert().isNull()

            checkpoints.saveAll(
                progress.checkpointGroup,
                listOf(Checkpoint.of(SINK, 0, 5), Checkpoint.of(OTHER, 0, 3), Checkpoint.of(OTHER, 1, 4)),
            )
            val passed = checkNotNull(restamps.passed(ref("d-1")))
            passed.holds(LogPosition(0, 3)).assert().isTrue()
            passed.holds(LogPosition(0, 4)).assert().isFalse()
            passed.holds(LogPosition(1, 1)).assert().isFalse()
            // The entry caught up on has to be passed by each: the first behind it is named.
            assertThrows<TargetCatchUpPendingException> { restamps.passed(ref("d-1"), LogPosition(0, 4)) }
                .subscription.assert().isEqualTo(OTHER)
            assertThrows<TargetCatchUpPendingException> { restamps.passed(ref("d-1"), LogPosition(1, 1)) }
                .subscription.assert().isEqualTo(SINK)
        }

    @Test
    fun `every target is waited for before any is stamped, one without a subscription never`(): Unit = runBlocking {
        walked()
        val walking = walking()
        val other = Target()
        val unnamed = Target()
        walking.target(type, other, OTHER)
        walking.target(type, unnamed)
        walking.waitsForTargets(type).assert().isTrue()
        val first = move("d-1", 1, "legal")
        passed(first)
        walking.waits("d-1", first).subscription.assert().isEqualTo(OTHER)
        listOf(target, other, unnamed).forEach { it.taken.assert().isEmpty() }

        passed(first, OTHER)
        walking.catchUp("d-1", first)
        listOf(target, other, unnamed).forEach { it.taken.size.assert().isEqualTo(1) }
    }

    @Test
    fun `where no checkpoints are at hand, nothing tells what to wait for`(): Unit = runBlocking {
        walked()
        val walking = walking(progress = null)
        walking.waitsForTargets(type).assert().isFalse()
        walking.catchUp("d-1", move("d-1", 1, "legal"))
        target.told().assert().containsExactly("d-1" to "legal")
    }

    @Test
    fun `a node that ends while the target is behind leaves the entry to the next, which stamps both`(): Unit =
        runBlocking {
            walked()
            val first = move("d-1", 1, "legal")
            walking().waits("d-1", first)
            // Nothing of the first instance is left: its successor reads the entry again, as the log holds it.
            passed(first)
            walking().catchUp("d-1", first)
            target.told().assert().containsExactly("d-1" to "legal")
            epochs("d-1").assert().containsExactly(1)
        }

    @Test
    fun `a node that ends between the target's stamp and the log's leaves the entry to the next, which stamps both`():
        Unit = runBlocking {
        walked()
        val first = move("d-1", 1, "legal")
        passed(first)
        val dying = object : WalkLog(log) {
            override suspend fun stamp(stamp: AccessStamp): Int = throw StorageUnavailableException("The node ends.")
        }
        assertThrows<StorageUnavailableException> { runBlocking { walking(over = dying).catchUp("d-1", first) } }
        target.taken.size.assert().isEqualTo(1)
        epochs("d-1").assert().containsExactly(0)

        walking().catchUp("d-1", first)
        target.told().assert().containsExactly("d-1" to "legal", "d-1" to "legal")
        epochs("d-1").assert().containsExactly(1)
    }

    @Test
    fun `a target that does not answer keeps the log unstamped, so the entry is tried again whole`(): Unit = runBlocking {
        walked()
        val walking = walking()
        val first = move("d-1", 1, "legal")
        passed(first)
        target.failing = { StorageUnavailableException("down") }
        assertThrows<StorageUnavailableException> { runBlocking { walking.catchUp("d-1", first) } }
        epochs("d-1").assert().containsExactly(0)
        target.failing = { null }
        walking.catchUp("d-1", first)
        epochs("d-1").assert().containsExactly(1)
    }

    /** Hands [walking]'s follower the entry of [id]'s first version, as a retry of its parking does when [retried]. */
    private suspend fun follow(walking: AccessWalking, id: String, retried: Boolean) {
        val follower = AccessStamping("office", listOf(model), Kernel(log), { log.accessWalks }, options, walking)
            .subscription
        val entry = log.readEntries(ref(id)).toList().first()
        follower.handle(follower.decoder.decode(entry.stream, entry.position, null).copy(retried = retried))
    }

    @Test
    fun `a retried entry is caught up on as the first time, its target waited for and stamped`(): Unit = runBlocking {
        walked()
        val walking = walking()
        val first = move("d-1", 1, "legal")
        listOf(false, true).forEach { retried ->
            assertThrows<TargetCatchUpPendingException> { runBlocking { follow(walking, "d-1", retried) } }
        }
        epochs("d-1").assert().containsExactly(0)

        passed(first)
        follow(walking, "d-1", retried = true)
        target.told().assert().containsExactly("d-1" to "legal")
        epochs("d-1").assert().containsExactly(1)
    }

    @Test
    fun `a retried entry whose stamps the target refuses is parked for the walks, and holds no later one back`(): Unit =
        runBlocking {
            walked()
            val walking = walking(skips = MaintenanceSkips("office", Work.ACCESS_WALK, { SkipLedger(ledger, 1) }))
            passed(move("d-1", 1, "legal"))
            target.failing = { StorageRefusedException("a bad mapping") }
            assertThrows<StorageRefusedException> { runBlocking { follow(walking, "d-1", retried = false) } }
            val parked = SubscriptionId("office", MaintenanceSkips.ACCESS_WALK)
            ledger.parked(parked, ref("d-1")).assert().isNull()
            follow(walking, "d-1", retried = true)
            ledger.parked(parked, ref("d-1")).assert().isNotNull()

            target.failing = { null }
            walking.retry(ref("d-1")).assert().isTrue()
            target.told().assert().containsExactly("d-1" to "legal")
            epochs("d-1").assert().containsExactly(1)
        }

    @Test
    fun `what keeps a history unstamped is its aggregate's own, described without a value`() {
        val pending = TargetCatchUpPendingException(ref("o-secret"), SINK, LogPosition(3, 42))
        val partial = PartialStateAccessException(ref("o-secret"), setOf("Moved:com.example.Moved.secretField"))
        listOf(pending, partial).forEach { failure ->
            AggregateOwnFailure.isOwn(failure).assert().isTrue()
            RuntimeFailures.DEFAULT.classify(failure, null).assert().isEqualTo(FailureClass.RECOVERABLE)
            RuntimeFailures.DEFAULT.reasonOf(failure).assert().startsWith(failure.javaClass.name)
                .doesNotContain("o-secret").doesNotContain("secretField")
            RuntimeFailures.DEFAULT.forLog(failure).assert().isNotSameAs(failure)
        }
        RuntimeFailures.DEFAULT.reasonOf(pending).assert().contains("'$SINK'", "position 42", "partition 3")
        RuntimeFailures.DEFAULT.reasonOf(partial).assert().contains("leaves out fields 1")
        partial.message.assert().contains("1 fields").doesNotContain("secretField")
        // A name a description does not take is left out.
        RuntimeFailures.DEFAULT.reasonOf(TargetCatchUpPendingException(ref("d-1"), "not a name", LogPosition(0, 1)))
            .assert().contains("wait for the sink to checkpoint past position 1")
    }

    @Test
    fun `streams already committed at the current epoch after the entry do not move the Sink barrier`(): Unit =
        runBlocking {
            walked()
            val walking = walking()
            // Stream 1 committed under earlier epoch 0; streams 2 and 3 committed under current epoch 1.
            val first = move("d-1", 1, "legal")
            val currentKernel = Kernel(log, accessEpochs = { 1 })
            currentKernel.execute(
                model,
                Command("c-d-1-2", "r-d-1-2", ref("d-1"), Move("finance"), scope = Scope("alice")),
            )
            currentKernel.execute(
                model,
                Command("c-d-1-3", "r-d-1-3", ref("d-1"), Move("ops"), scope = Scope("alice")),
            )

            // Sink has passed only stream 1 (the earlier-epoch entry), not streams 2..3.
            passed(first)
            walking.catchUp("d-1", first)
            target.told().assert().containsExactly("d-1" to "ops")
            epochs("d-1").assert().containsExactly(1, 1, 1)
        }

    private companion object {
        const val SINK = "wow.index.document"
        const val OTHER = "wow.warehouse.document"

        /** The last version of the aggregate whose stamps' ends are searched. */
        const val HEAD = 40

        /** The sequences from one of its streams to the next. */
        const val STRIDE = 10L
    }
}
