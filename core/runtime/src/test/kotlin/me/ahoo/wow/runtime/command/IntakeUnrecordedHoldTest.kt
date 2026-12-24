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

package me.ahoo.wow.runtime.command

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.RecordedIncarnation
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * #7803: a command the intake ended with nothing in the log (a rejection, a command that changed nothing) holds its
 * aggregate's next command until the checkpoint stored is past it, so a handling of the partition again never decides
 * it behind a later command of its aggregate on the topic, on a state it was not decided on. A commit that reaches the
 * aggregate another way is not held: the limit row pins it.
 *
 * The items here decide on their state: a reservation past what is left is rejected, a restock gives back, and a
 * reservation of nothing changes nothing. Each command's position in the command topic is its offset + 1, so the
 * n-th command of one item, alone in its partition, is at n. Each node but where a row says saves its checkpoints every
 * hour: a save before that is one a held lane asked for.
 */
class IntakeUnrecordedHoldTest : CommandIntakeFixtures() {
    private val items = Items()
    private val item = "i-x"
    private val ref: AggregateRef = ITEM.ref(TENANT, item)

    @Test
    fun `a rejected command read again after a crash should be decided on the state it was rejected on`(): Unit =
        runBlocking {
            val store = Checkpoints().also { it.down = true }
            val first = node("stock-1", store)
            reserve("c-0", 1, item)
            reserve("c-r", AVAILABLE, item)
            restock("c-s")
            // The restock is decided, or its lane waits for the rejection's checkpoint, whose save the store refuses.
            eventually { "c-s" in items.decided || store.asked.any { it >= 2L } }
            crash(first, store)
            val second = node("stock-2")
            eventually { handled(second) == 3L }
            // Decided again on the state it was rejected on, it is rejected again: the log never holds it.
            requestsOf(ref).assert().containsExactly("r-c-0", "r-c-s")
            items.decided.assert().containsExactly("c-0", "c-r", "c-r", "c-s")
        }

    @Test
    fun `a rejected command's next one should wait for the checkpoint past it, saved at once`(): Unit = runBlocking {
        val node = node("stock-1")
        reserve("c-0", 1, item)
        reserve("c-r", AVAILABLE, item)
        restock("c-s")
        // A save every hour: the restock is decided only because the held lane asked for one.
        eventually { items.stored.containsKey("c-s") }
        items.stored.getValue("c-s").assert().isGreaterThanOrEqualTo(2L)
        eventually { handled(node) == 3L }
        requestsOf(ref).assert().containsExactly("r-c-0", "r-c-s")
    }

    @Test
    fun `an earlier command of another aggregate holding the watermark should hold the rejected one's next`(): Unit =
        runBlocking {
            val other = generateSequence(0) { it + 1 }.map { "i-$it" }
                .first { Partitioner.partitionOf(ITEM.ref(TENANT, it), PARTITIONS) == Partitioner.partitionOf(ref, PARTITIONS) }
            val gate = CompletableDeferred<Unit>()
            items.gates[other] = gate
            val node = node("stock-1")
            reserve("c-g", 1, other)
            reserve("c-r", AVAILABLE + 1, item)
            reserve("c-n", 1, item)
            eventually { "c-r" in items.decided }
            // Whatever the next one did meanwhile, it is decided only once the checkpoint passes the rejection, which
            // the gated command holds: no deadlock, and the save is asked for again once the watermark moves.
            gate.complete(Unit)
            eventually { items.stored.containsKey("c-n") }
            items.stored.getValue("c-n").assert().isGreaterThanOrEqualTo(2L)
            items.decided.indexOf("c-g").assert().isLessThan(items.decided.indexOf("c-n"))
            eventually { handled(node) == 3L }
        }

    @Test
    fun `a held lane should wait while the checkpoint store is down, and go on once a save succeeds`(): Unit =
        runBlocking {
            val store = Checkpoints().also { it.down = true }
            val node = node("stock-1", store, interval = fastNodeOptions().subscription.checkpointInterval)
            reserve("c-0", 1, item)
            reserve("c-r", AVAILABLE, item)
            restock("c-s")
            // The held lane asked for a save past the rejection, which failed.
            eventually { store.asked.any { it >= 2L } }
            store.down = false
            eventually { items.stored.containsKey("c-s") }
            items.stored.getValue("c-s").assert().isGreaterThanOrEqualTo(2L)
            eventually { handled(node) == 3L }
        }

    @Test
    fun `a stop should not wait for a held lane, and save the checkpoint past the rejection`(): Unit = runBlocking {
        val store = Checkpoints().also { it.down = true }
        val first = node("stock-1", store)
        reserve("c-0", 1, item)
        reserve("c-r", AVAILABLE, item)
        restock("c-s")
        eventually { "c-s" in items.decided || store.asked.any { it >= 2L } }
        store.down = false
        // A stop that waited for the held lane would wait an hour: its stop timeout.
        withTimeout(10.seconds) { first.stop() }
        nodes -= first
        val second = node("stock-2")
        eventually { handled(second) == 3L }
        // The next owner starts past the rejection: it decides the restock alone.
        items.stored.getValue("c-s").assert().isGreaterThanOrEqualTo(2L)
        items.decided.assert().containsExactly("c-0", "c-r", "c-s")
        requestsOf(ref).assert().containsExactly("r-c-0", "r-c-s")
    }

    @Test
    fun `a command that changed nothing should hold its next one, a duplicate should not`(): Unit = runBlocking {
        val node = node("stock-1")
        reserve("c-0", 1, item)
        reserve("c-u", 0, item)
        reserve("c-n", 1, item)
        eventually { items.stored.containsKey("c-n") }
        items.stored.getValue("c-n").assert().isGreaterThanOrEqualTo(2L)
        // A copy of a committed command: the log holds its outcome, so its next one does not wait for the copy.
        sender.send(Command("c-0", "r-c-0", ref, Reserve(1)))
        reserve("c-m", 1, item)
        eventually { items.stored.containsKey("c-m") }
        items.stored.getValue("c-m").assert().isLessThan(4L)
        eventually { handled(node) == 5L }
        requestsOf(ref).assert().containsExactly("r-c-0", "r-c-n", "r-c-m")
    }

    @Test
    fun `a rejection committed with its events should not hold its next one, nor should a copy of it`(): Unit =
        runBlocking {
            val node = node("stock-1")
            reserve("c-0", 1, item)
            reserve("c-e", -1, item)
            sender.send(Command("c-e", "r-c-e", ref, Reserve(-1)))
            reserve("c-n", 1, item)
            eventually { items.stored.containsKey("c-n") }
            // A save every hour, and none asked for: neither the rejection, which the log holds, nor its copy held it.
            items.stored.getValue("c-n").assert().isEqualTo(0L)
            eventually { handled(node) == 4L }
            requestsOf(ref).assert().containsExactly("r-c-0", "r-c-e", "r-c-n")
            items.decided.assert().containsExactly("c-0", "c-e", "c-n")
        }

    @Test
    fun `a limit - a commit of the aggregate that does not come through the topic is not held`(): Unit = runBlocking {
        // What this does not close, pinned as it is: only the commands on the topic wait for the checkpoint.
        val store = Checkpoints().also { it.down = true }
        val first = node("stock-1", store)
        reserve("c-0", 1, item)
        reserve("c-r", AVAILABLE, item)
        eventually { handled(first) == 2L }
        // A restock at the port, executed in process (the item is not routed through the topic): nothing holds it.
        val restocked = first.context(STOCK).coordinator.execute(
            items.model,
            Command("c-p", "r-c-p", ref, Restock(item, 1), wait = WaitPlan.COMMITTED),
        )
        restocked.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        crash(first, store)
        val second = node("stock-2")
        eventually { handled(second) == 2L }
        // Read again, the rejected command is decided on the state after the restock, and commits behind it.
        requestsOf(ref).assert().containsExactly("r-c-0", "r-c-p", "r-c-r")
        items.decided.assert().containsExactly("c-0", "c-r", "c-p", "c-r")
    }

    @Test
    fun `a parked retry moves the parked position past an unrecorded command before running the next (#7816)`():
        Unit = runBlocking {
        val innerLedger = stockBackends.backends(STOCK).ledger
        val failResolve = AtomicBoolean(false)
        val resolveFailed = CompletableDeferred<Unit>()
        val reparks = CopyOnWriteArrayList<ParkedAggregate>()
        val ledger = object : FailureLedger by innerLedger {
            override suspend fun repark(entry: ParkedAggregate, from: Int, parking: Long?): Boolean {
                reparks += entry
                return innerLedger.repark(entry, from, parking)
            }

            override suspend fun resolve(
                subscription: SubscriptionId,
                ref: AggregateRef,
                partition: Int,
                parking: Long?,
                revision: Long?,
            ): ParkedAggregate? {
                if (failResolve.get()) {
                    resolveFailed.complete(Unit)
                    error("the ledger is down")
                }
                return innerLedger.resolve(subscription, ref, partition, parking, revision)
            }
        }
        val backends = BackendFactory { context -> stockBackends.backends(context).copyWith(ledger = ledger) }
        val options = fastNodeOptions(maxAttempts = 1).let {
            it.copyWith(subscription = it.subscription.copyWith(checkpointInterval = 1.hours))
        }
        val node = stockNode("stock-retry", backends = backends, options = options, models = listOf(items.model)).also {
            items.node = it
            it.start()
        }
        val intakeId = SubscriptionId(STOCK, CommandIntake.NAME)

        // c-0 commits (reserved = 1). c-r fails transiently once and parks at offset 1.
        reserve("c-0", 1, item)
        items.failCommand = "c-r"
        reserve("c-r", AVAILABLE, item)
        eventually { innerLedger.parked(intakeId, ref) != null }
        innerLedger.parked(intakeId, ref)!!.fromPosition.assert().isEqualTo(1L)

        // c-s arrives while parked (offset 2), held back behind the parking.
        restock("c-s")
        eventually { handled(node) == 3L }
        items.decided.assert().containsExactly("c-0", "c-r")

        // Clear transient failure; c-r will be rejected (unrecorded) and c-s will commit.
        // The ledger takes no resolve; parked position must already have moved to offset 2 before c-s ran.
        items.failCommand = null
        val positionAtRestock = AtomicInteger(-1)
        items.onDecide = { cmd ->
            if (cmd.id == "c-s") {
                positionAtRestock.set(innerLedger.parked(intakeId, ref)?.fromPosition?.toInt() ?: -1)
            }
        }
        failResolve.set(true)
        val retrying = async { node.context(STOCK).intake!!.retry(CommandIntake.NAME, ref) }
        withTimeout(10.seconds) { resolveFailed.await() }

        // Before c-s ran, the retry moved the ledger's parked position past c-r (to offset 2), and c-s committed.
        positionAtRestock.get().assert().isEqualTo(2)
        innerLedger.parked(intakeId, ref)!!.fromPosition.assert().isEqualTo(2L)
        reparks.any { it.fromPosition == 2L }.assert().isTrue()
        requestsOf(ref).assert().containsExactly("r-c-0", "r-c-s")

        // After recovery, the retry resolves what it handled, and never decides c-r again on the newer state.
        failResolve.set(false)
        retrying.await().assert().isEqualTo(RetryOutcome.RESOLVED)
        innerLedger.parked(intakeId, ref).assert().isNull()
        requestsOf(ref).assert().containsExactly("r-c-0", "r-c-s")
        items.decided.assert().containsExactly("c-0", "c-r", "c-r", "c-s")
    }

    @Test
    fun `a retry's advance past an unrecorded command leaves a parking another writer made meanwhile (#8834)`():
        Unit = runBlocking {
        val ledger = stockBackends.backends(STOCK).ledger
        val options = fastNodeOptions(maxAttempts = 1).let {
            it.copyWith(subscription = it.subscription.copyWith(checkpointInterval = 1.hours))
        }
        val node = stockNode("stock-retry", options = options, models = listOf(items.model)).also {
            items.node = it
            it.start()
        }
        val intakeId = SubscriptionId(STOCK, CommandIntake.NAME)
        reserve("c-0", 1, item)
        items.failCommand = "c-r"
        reserve("c-r", AVAILABLE, item)
        eventually { ledger.parked(intakeId, ref) != null }
        restock("c-s")
        eventually { handled(node) == 3L }
        val parked = ledger.parked(intakeId, ref)!!

        // While the retry decides c-r again (rejected, unrecorded), another writer parks the aggregate anew.
        items.failCommand = null
        items.onDecide = { cmd ->
            if (cmd.id == "c-r") {
                val seen = ledger.parked(intakeId, ref)!!
                val anew = seen.copyWith(reason = "parked anew", failedAt = seen.failedAt + 1)
                ledger.repark(anew, parking = seen.failedAt).assert().isTrue()
            }
        }

        node.context(STOCK).intake!!.retry(CommandIntake.NAME, ref).assert().isEqualTo(RetryOutcome.PARKED)

        // Neither the advance past c-r nor the resolve wrote over it: parked from c-r's offset, as that writer left it.
        ledger.parked(intakeId, ref)!!.let {
            it.fromPosition.assert().isEqualTo(parked.fromPosition)
            it.failedAt.assert().isEqualTo(parked.failedAt + 1)
            it.reason.assert().isEqualTo("parked anew")
        }
    }

    @Test
    fun `a replay of a parking resolved elsewhere moves the one put back past an unrecorded command (#7816)`():
        Unit = runBlocking {
        val innerLedger = stockBackends.backends(STOCK).ledger
        val reparks = AtomicInteger()
        val ledger = object : FailureLedger by innerLedger {
            override suspend fun repark(entry: ParkedAggregate, from: Int, parking: Long?): Boolean {
                reparks.incrementAndGet()
                return innerLedger.repark(entry, from, parking)
            }
        }
        val backends = BackendFactory { context -> stockBackends.backends(context).copyWith(ledger = ledger) }
        val options = fastNodeOptions(maxAttempts = 1).let {
            it.copyWith(subscription = it.subscription.copyWith(checkpointInterval = 1.hours))
        }
        val node = stockNode(
            "stock-replay",
            backends = backends,
            options = options,
            models = listOf(items.model),
        ).also {
            items.node = it
            it.start()
        }
        val intakeId = SubscriptionId(STOCK, CommandIntake.NAME)

        reserve("c-0", 1, item)
        items.failCommand = "c-r"
        reserve("c-r", AVAILABLE, item)
        eventually { innerLedger.parked(intakeId, ref) != null }
        restock("c-s")
        eventually { handled(node) == 3L }

        // Resolved elsewhere, then put back and replayed via retry(): c-r is rejected (unrecorded), c-s commits.
        items.failCommand = null
        innerLedger.resolveAnywhere(intakeId, ref)
        node.context(STOCK).intake!!.retry(CommandIntake.NAME, ref).assert().isEqualTo(RetryOutcome.RESOLVED)
        reparks.get().assert().isEqualTo(1)
        innerLedger.parked(intakeId, ref).assert().isNull()
        requestsOf(ref).assert().containsExactly("r-c-0", "r-c-s")
    }

    @Test
    fun `a rejection a retry settled stays rejected after a crash after resolve (#8967)`(): Unit = runBlocking {
        val store = Checkpoints()
        val options = fastNodeOptions(maxAttempts = 1).let {
            it.copyWith(subscription = it.subscription.copyWith(checkpointInterval = 1.hours, stopTimeout = 1.hours))
        }
        val backends = BackendFactory { context -> stockBackends.backends(context).copyWith(checkpoints = store) }
        val first = stockNode("stock-1", backends = backends, options = options, models = listOf(items.model)).also {
            items.node = it
            it.start()
        }
        val intakeId = SubscriptionId(STOCK, CommandIntake.NAME)
        val ledger = stockBackends.backends(STOCK).ledger
        reserve("c-0", 1, item)
        items.failCommand = "c-r"
        reserve("c-r", AVAILABLE, item)
        eventually { ledger.parked(intakeId, ref) != null }
        restock("c-s")
        eventually { handled(first) == 3L }
        items.failCommand = null
        first.context(STOCK).intake!!.retry(CommandIntake.NAME, ref).assert().isEqualTo(RetryOutcome.RESOLVED)
        requestsOf(ref).assert().containsExactly("r-c-0", "r-c-s")
        ledger.parked(intakeId, ref).assert().isNull()
        items.stored.getValue("c-s").assert().isGreaterThanOrEqualTo(2L)
        crash(first, store)
        val second = node("stock-2")
        eventually { handled(second) == 3L }
        requestsOf(ref).assert().containsExactly("r-c-0", "r-c-s")
    }

    @Test
    fun `a rejection a retry settled stays rejected after a crash after commit and before resolve (#8967)`(): Unit =
        runBlocking {
            val store = Checkpoints()
            val innerLedger = stockBackends.backends(STOCK).ledger
            val resolveFailed = CompletableDeferred<Unit>()
            val ledger = object : FailureLedger by innerLedger {
                override suspend fun resolve(
                    subscription: SubscriptionId,
                    ref: AggregateRef,
                    partition: Int,
                    parking: Long?,
                    revision: Long?,
                ): ParkedAggregate? {
                    resolveFailed.complete(Unit)
                    error("the ledger is down")
                }
            }
            val backends = BackendFactory { context ->
                stockBackends.backends(context).copyWith(checkpoints = store, ledger = ledger)
            }
            // The stop of a node that crashes waits for no retry still at its resolve.
            val options = fastNodeOptions(maxAttempts = 1).let {
                it.copyWith(
                    subscription = it.subscription.copyWith(
                        checkpointInterval = 1.hours,
                        stopTimeout = 100.milliseconds,
                    ),
                )
            }
            val first = stockNode(
                "stock-1",
                backends = backends,
                options = options,
                models = listOf(items.model)
            ).also {
                items.node = it
                it.start()
            }
            val intakeId = SubscriptionId(STOCK, CommandIntake.NAME)
            reserve("c-0", 1, item)
            items.failCommand = "c-r"
            reserve("c-r", AVAILABLE, item)
            eventually { innerLedger.parked(intakeId, ref) != null }
            restock("c-s")
            eventually { handled(first) == 3L }
            items.failCommand = null
            val retrying = async { first.context(STOCK).intake!!.retry(CommandIntake.NAME, ref) }
            withTimeout(10.seconds) { resolveFailed.await() }
            requestsOf(ref).assert().containsExactly("r-c-0", "r-c-s")
            innerLedger.parked(intakeId, ref)!!.fromPosition.assert().isEqualTo(2L)
            crash(first, store)
            retrying.await().assert().isEqualTo(RetryOutcome.NOT_HERE)
            val second = node("stock-2")
            second.context(STOCK).intake!!.retry(CommandIntake.NAME, ref).assert().isEqualTo(RetryOutcome.RESOLVED)
            eventually { handled(second) == 3L }
            requestsOf(ref).assert().containsExactly("r-c-0", "r-c-s")
            // The next retry starts at c-s: c-r is never decided on the newer state.
            items.decided.count { it == "c-r" }.assert().isEqualTo(2)
        }

    @Test
    fun `a trailing rejection in a retry holds a later live command until the checkpoint passes it (#8967)`(): Unit =
        runBlocking {
            val store = Checkpoints()
            val options = fastNodeOptions(maxAttempts = 1).let {
                it.copyWith(
                    subscription = it.subscription.copyWith(checkpointInterval = 1.hours, stopTimeout = 1.hours)
                )
            }
            val backends = BackendFactory { context -> stockBackends.backends(context).copyWith(checkpoints = store) }
            val first = stockNode(
                "stock-1",
                backends = backends,
                options = options,
                models = listOf(items.model)
            ).also {
                items.node = it
                it.start()
            }
            val intakeId = SubscriptionId(STOCK, CommandIntake.NAME)
            val ledger = stockBackends.backends(STOCK).ledger
            reserve("c-0", 1, item)
            items.failCommand = "c-r"
            reserve("c-r", AVAILABLE, item)
            eventually { ledger.parked(intakeId, ref) != null }
            items.failCommand = null
            // Retry settles c-r alone (unrecorded) and resolves before c-s arrives live.
            first.context(STOCK).intake!!.retry(CommandIntake.NAME, ref).assert().isEqualTo(RetryOutcome.RESOLVED)
            ledger.parked(intakeId, ref).assert().isNull()
            // Live c-s must wait until the checkpoint passes c-r (position >= 2) before committing.
            restock("c-s")
            eventually { items.stored.containsKey("c-s") }
            items.stored.getValue("c-s").assert().isGreaterThanOrEqualTo(2L)
            eventually { handled(first) == 3L }
            crash(first, store)
            val second = node("stock-2")
            eventually { handled(second) == 3L }
            requestsOf(ref).assert().containsExactly("r-c-0", "r-c-s")
        }

    @Test
    fun `a retry waiting past an unrecorded command does not pass another aggregate or deadlock on queued live copies (#8967)`():
        Unit = runBlocking {
        val other = generateSequence(0) { it + 1 }.map { "i-$it" }
            .first { Partitioner.partitionOf(ITEM.ref(TENANT, it), PARTITIONS) == Partitioner.partitionOf(ref, PARTITIONS) }
        val store = Checkpoints()
        val innerLedger = stockBackends.backends(STOCK).ledger
        val currentEntryReached = CompletableDeferred<Unit>()
        val currentEntryContinue = CompletableDeferred<Unit>()
        val retryReads = AtomicInteger()
        val armed = AtomicBoolean(false)
        val ledger = object : FailureLedger by innerLedger {
            override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? {
                // Read #1 = placeOf, #2 = worker.retry (sets State.Retrying), #3 = ParkedRetryRun.currentEntry
                // (after State.Retrying is set, before retryEntries reads offsets.end).
                if (armed.get() && ref == this@IntakeUnrecordedHoldTest.ref && retryReads.incrementAndGet() == 3) {
                    currentEntryReached.complete(Unit)
                    currentEntryContinue.await()
                }
                return innerLedger.parked(subscription, ref)
            }
        }
        val options = fastNodeOptions(maxAttempts = 1).let {
            it.copyWith(subscription = it.subscription.copyWith(checkpointInterval = 1.hours, stopTimeout = 1.hours))
        }
        val backends = BackendFactory { context ->
            stockBackends.backends(context).copyWith(checkpoints = store, ledger = ledger)
        }
        val first = stockNode("stock-1", backends = backends, options = options, models = listOf(items.model)).also {
            items.node = it
            it.start()
        }
        val intakeId = SubscriptionId(STOCK, CommandIntake.NAME)
        // c-0 (seq 1) commits; c-r (seq 2) fails transiently and parks.
        reserve("c-0", 1, item)
        items.failCommand = "c-r"
        reserve("c-r", 1, item)
        eventually { innerLedger.parked(intakeId, ref) != null }
        items.failCommand = null

        val otherEntered = CompletableDeferred<Unit>()
        val otherGate = CompletableDeferred<Unit>()
        items.gates[other] = otherGate
        items.onDecide = { cmd ->
            if (cmd.id == "c-g") otherEntered.complete(Unit)
        }

        // Start retry and hold right inside ParkedRetryRun.currentEntry so State.Retrying is active.
        armed.set(true)
        val retrying = async { first.context(STOCK).intake!!.retry(CommandIntake.NAME, ref) }
        currentEntryReached.await()

        // seq 3: other aggregate (gated); seq 4: c-u (unrecorded); seq 5: c-s (restock).
        // Because ref is in State.Retrying, live admission enqueues c-u and c-s behind the retry in ref's lane.
        reserve("c-g", 1, other)
        reserve("c-u", AVAILABLE, item)
        restock("c-s")
        // Wait for live admission to reach seq 5 (inFlight == 3: c-g, c-u, c-s) before retryEntries reads offsets.end.
        eventually {
            first.context(STOCK).intake!!.positions()
                .firstOrNull { it.partition == Partitioner.partitionOf(ref, PARTITIONS) }?.inFlight == 3
        }

        // Let retryEntries read c-r (commits), c-u (rejected, unrecorded), and wait before c-s.
        currentEntryContinue.complete(Unit)
        eventually { "c-u" in items.decided }

        // While c-g holds the watermark at 2, the checkpoint must not pass c-g and c-s must not run yet.
        checkpoint(first, ref).assert().isLessThan(3L)
        ("c-s" in items.decided).assert().isFalse()

        // Releasing other's c-g lets the watermark pass c-u (whose queued live copy was drained), saves checkpoint >= 4,
        // and lets c-s commit and the retry resolve without deadlocking.
        otherGate.complete(Unit)
        withTimeout(10.seconds) { retrying.await() }.assert().isEqualTo(RetryOutcome.RESOLVED)
        items.stored.getValue("c-s").assert().isGreaterThanOrEqualTo(4L)
        requestsOf(ref).assert().containsExactly("r-c-0", "r-c-r", "r-c-s")

        crash(first, store)
        val second = node("stock-2")
        eventually { handled(second) == 5L }
        requestsOf(ref).assert().containsExactly("r-c-0", "r-c-r", "r-c-s")
    }

    @Test
    fun `a stop does not wait for a retry waiting on a down checkpoint store (#8967)`(): Unit = runBlocking {
        val store = Checkpoints()
        val options = fastNodeOptions(maxAttempts = 1).let {
            it.copyWith(subscription = it.subscription.copyWith(checkpointInterval = 1.hours, stopTimeout = 1.hours))
        }
        val backends = BackendFactory { context -> stockBackends.backends(context).copyWith(checkpoints = store) }
        val first = stockNode("stock-1", backends = backends, options = options, models = listOf(items.model)).also {
            items.node = it
            it.start()
        }
        val intakeId = SubscriptionId(STOCK, CommandIntake.NAME)
        val ledger = stockBackends.backends(STOCK).ledger
        reserve("c-0", 1, item)
        items.failCommand = "c-r"
        reserve("c-r", AVAILABLE, item)
        eventually { ledger.parked(intakeId, ref) != null }
        restock("c-s")
        eventually { handled(first) == 3L }
        items.failCommand = null
        store.down = true

        val retrying = async { runCatching { first.context(STOCK).intake!!.retry(CommandIntake.NAME, ref) } }
        eventually { store.asked.any { it >= 2L } }
        // c-s must not commit while the checkpoint store is unreachable.
        ("c-s" in items.decided).assert().isFalse()
        // Stopping must not block for the 1-hour stopTimeout.
        withTimeout(10.seconds) { first.stop() }
        nodes -= first
        // The partition stopped here: the retry answers so (#9783), and the next owner retries it.
        retrying.await().getOrThrow().assert().isEqualTo(RetryOutcome.NOT_HERE)
        requestsOf(ref).assert().containsExactly("r-c-0")

        store.down = false
        val second = node("stock-2")
        // Once the new owner read its partition up to the parked command (#10759).
        eventually { second.context(STOCK).intake!!.retry(CommandIntake.NAME, ref) == RetryOutcome.RESOLVED }
        eventually { handled(second) == 3L }
        requestsOf(ref).assert().containsExactly("r-c-0", "r-c-s")
    }

    private suspend fun restock(id: String, quantity: Int = 1) =
        sender.send(Command(id, "r-$id", ref, Restock(item, quantity)))

    /** How many commands [node]'s intake handled, every one before them handled too. */
    private suspend fun handled(node: ServiceNode): Long? =
        node.context(STOCK).intake!!.progress(CommandIntake.NAME, PARTITIONS)

    /** A started stock node of [items], over [checkpoints] when given, saving its checkpoints every [interval]. */
    private suspend fun node(
        name: String,
        checkpoints: CheckpointStore? = null,
        interval: Duration = 1.hours,
    ): ServiceNode {
        val backends = checkpoints?.let { store ->
            BackendFactory { context -> stockBackends.backends(context).copyWith(checkpoints = store) }
        } ?: stockBackends
        val options = fastNodeOptions().let {
            it.copyWith(subscription = it.subscription.copyWith(checkpointInterval = interval, stopTimeout = 1.hours))
        }
        return stockNode(name, backends = backends, options = options, models = listOf(items.model)).also {
            items.node = it
            it.start()
        }
    }

    /** [node] dies before the checkpoint passes what it handled: its last save is lost with it. */
    private suspend fun crash(node: ServiceNode, store: Checkpoints) {
        store.lost = true
        node.stop()
        nodes -= node
    }

    private suspend fun requestsOf(ref: AggregateRef): List<String> =
        stockBackends.backends(STOCK).log.read(ref).toList().map { it.requestId }

    /**
     * The stock's checkpoints, whose saves past the start fail while [down] and are lost once [lost]: each position
     * the intake asked to save is in [asked].
     */
    private inner class Checkpoints : CheckpointStore {
        private val inner get() = stockBackends.backends(STOCK).checkpoints

        @Volatile
        var down = false

        @Volatile
        var lost = false
        val asked = CopyOnWriteArrayList<Long>()

        override suspend fun load(group: CheckpointGroup, subscription: String, partition: Int): Long? =
            inner.load(group, subscription, partition)

        override suspend fun loadCheckpoint(group: CheckpointGroup, subscription: String, partition: Int) =
            inner.loadCheckpoint(group, subscription, partition)

        override suspend fun list(group: CheckpointGroup): List<Checkpoint> = inner.list(group)

        override suspend fun save(group: CheckpointGroup, subscription: String, partition: Int, position: Long) =
            save(group, subscription, partition, position, leaderEpoch = null)

        override suspend fun save(
            group: CheckpointGroup,
            subscription: String,
            partition: Int,
            position: Long,
            leaderEpoch: Int?,
        ) {
            if (subscription == CommandIntake.NAME) asked += position
            when {
                lost -> return
                down && position > 0L -> error("The checkpoint store is unreachable.")
                else -> inner.save(group, subscription, partition, position, leaderEpoch)
            }
        }

        override suspend fun begin(group: CheckpointGroup, checkpoints: List<Checkpoint>): List<Checkpoint> {
            asked += checkpoints.filter { it.subscription == CommandIntake.NAME }.map { it.position }
            check(lost || !down || checkpoints.none { it.position > 0L }) { "The checkpoint store is unreachable." }
            return if (lost) checkpoints else inner.begin(group, checkpoints)
        }

        override suspend fun recordIncarnation(group: LeaseGroup, incarnation: String, at: Long) =
            inner.recordIncarnation(group, incarnation, at)

        override suspend fun incarnations(group: LeaseGroup): List<RecordedIncarnation> = inner.incarnations(group)
    }

    /**
     * Stock items that decide on their state: a reservation past what is left is rejected, one of nothing changes
     * nothing, one below nothing is rejected with an event, and one waits for [gates] of its item, if any. Each command
     * decided is in [decided], and the intake's checkpoint stored for its item when it was decided in [stored].
     */
    private inner class Items {
        val decided: MutableList<String> = CopyOnWriteArrayList()
        val stored = ConcurrentHashMap<String, Long>()
        val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

        @Volatile
        var node: ServiceNode? = null

        @Volatile
        var failCommand: String? = null

        @Volatile
        var onDecide: (suspend (Command<*>) -> Unit)? = null

        private suspend fun decided(command: Command<*>) {
            onDecide?.invoke(command)
            decided += command.id
            stored[command.id] = checkpoint(checkNotNull(node), command.ref)
            if (command.id == failCommand) {
                throw UnsupportedOperationException("transient failure for ${command.id}")
            }
        }

        val model: AggregateModel<ItemState> = aggregate<ItemState>(STOCK, "item") {
            initial { ItemState() }
            decideSuspending<Reserve>(Creation.ALLOWED) { state, body ->
                gates[command.ref.id]?.await()
                decided(command)
                when {
                    body.quantity == 0 -> Decision.NoOp
                    body.quantity < 0 -> Decision.reject(INSUFFICIENT, "Not a quantity.", listOf(Reserved(0)))
                    state.reserved + body.quantity > AVAILABLE -> Decision.reject(INSUFFICIENT, "Not enough left.")
                    else -> Decision.events(Reserved(body.quantity))
                }
            }
            decideSuspending<Restock> { _, body ->
                decided(command)
                Decision.events(Reserved(-body.quantity))
            }
            aggregateId<Restock> { it.item }
            evolve<Reserved> { reserved += it.quantity }
        }
    }
}
