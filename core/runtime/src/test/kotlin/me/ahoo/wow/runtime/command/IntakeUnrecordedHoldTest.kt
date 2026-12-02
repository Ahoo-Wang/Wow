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
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointStore
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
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

        override suspend fun load(group: String, subscription: String, partition: Int): Long? =
            inner.load(group, subscription, partition)

        override suspend fun list(group: String): List<Checkpoint> = inner.list(group)

        override suspend fun save(group: String, subscription: String, partition: Int, position: Long) {
            if (subscription == CommandIntake.NAME) asked += position
            when {
                lost -> return
                down && position > 0L -> error("The checkpoint store is unreachable.")
                else -> inner.save(group, subscription, partition, position)
            }
        }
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

        private suspend fun decided(command: Command<*>) {
            decided += command.id
            stored[command.id] = checkpoint(checkNotNull(node), command.ref)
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
