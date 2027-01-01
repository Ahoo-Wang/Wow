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

package me.ahoo.wow.runtime.wait

import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.snapshot.SnapshotAssembly
import me.ahoo.wow.runtime.snapshot.SnapshotHops
import me.ahoo.wow.runtime.snapshot.SnapshotOptions
import me.ahoo.wow.runtime.snapshot.SnapshotTargets
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.SourcedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.WaitHops
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.FilteredTailLog
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.TailSignal
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.log.tailFiltered
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds

/**
 * A hop after a saga's names a subscription that leaves the aggregate type of one of the derived commands out (#11619):
 * it has nothing to handle of that command, and one catching up by a filtered tail
 * ([me.ahoo.wow.spi.log.FilteredTailLog]) reads its entry's position alone, without the wait to signal. The node that
 * runs the command answers the hop, as the subscription would.
 */
class UncoveredHopWaitTest {
    data class Place(val items: Int)
    data class Placed(val items: Int)
    data class FillCart(val order: String)
    data class CartFilled(val order: String)
    data class TakeStock(val order: String)
    data class StockTaken(val order: String)
    class State(val id: String)

    private val order = aggregate<State>(SHOP, "order") {
        initial { State(it.id) }
        decide<Place>(Creation.ALLOWED) { _, body -> Decision.events(Placed(body.items)) }
        evolve<Placed> { }
    }
    private val cart = aggregate<State>(SHOP, "cart") {
        initial { State(it.id) }
        decide<FillCart>(Creation.ALLOWED) { _, body -> Decision.events(CartFilled(body.order)) }
        evolve<CartFilled> { }
    }
    private val stock = aggregate<State>(SHOP, "stock") {
        initial { State(it.id) }
        decide<TakeStock>(Creation.ALLOWED) { _, body -> Decision.events(StockTaken(body.order)) }
        evolve<StockTaken> { }
    }
    private val origin = Origin(SHOP, "node-1")
    private val board = Hop.handled(BOARD, SHOP)
    private val command: Command<Any> = Command("c-2", "r-1", stock.type.ref("t", "s-1"), TakeStock("o-1"))
    private val stream = streamOf(stock.type)
    private val function = FunctionInfo(FunctionKind.COMMAND, SHOP, "stock", "TakeStock")

    /** A context with a board of carts, a saga of orders and a projection of everything, none past any stream. */
    private val directory = object : SubscriptionDirectory {
        private val kinds = mapOf(
            BOARD to FunctionKind.PROJECT,
            "cart.saga" to FunctionKind.SAGA,
            "all.board" to FunctionKind.PROJECT,
        )

        override fun kindOf(context: String, subscription: String): FunctionKind? =
            kinds[subscription].takeIf { context == SHOP }

        override fun covers(subscription: String, type: AggregateType): Boolean =
            subscription == "all.board" || type == cart.type && kindOf(type.context, subscription) != null

        override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = false
    }
    private val codec = EventCodec()
    private val store = InMemorySnapshotStore()
    private val targets = SnapshotTargets.single(store)

    /** [directory] in a context that keeps snapshots of its orders alone. */
    private val snapshotted = SnapshotHops(directory, SHOP, targets, setOf(order.type))

    @Test
    fun `a commit reaches the hop of a subscription that leaves its type out, as the subscription would signal it`(): Unit =
        runBlocking {
            val reached = settled(CommandOutcome.Committed(stream, LogPosition(0, 1), State("s-1")), board).single()
            reached.hop.assert().isEqualTo(board)
            reached.commandId.assert().isEqualTo(stream.commandId)
            reached.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            reached.duplicate.assert().isFalse()
            reached.derived.assert().isEmpty()

            // The subscription that reads the entry whole signals the same, so the wait takes one of the two.
            val signalled = signalOf(Subscription(BOARD, SubscriptionFilter(SHOP, setOf("cart"))) { }, board)
            SignalKey.of(reached).assert().isEqualTo(SignalKey.of(signalled))
            reached.copyWith(signalTime = 0L).assert().isEqualTo(signalled.copyWith(signalTime = 0L))
            takesOneOf(reached, signalled)
        }

    /** The snapshot subscription, as a node assembles it, answers both hops of a type it takes no stream of. */
    @Test
    fun `a commit reaches the snapshot hops of a type without snapshots, as the snapshot subscription signals them`(): Unit =
        runBlocking {
            val memory = InMemoryEventLog(partitions = 1)
            val snapshots = snapshotsOfOrders(memory, Kernel(memory, codec))
            val committed = CommandOutcome.Committed(stream, LogPosition(0, 1), State("s-1"))
            for (hop in listOf(Hop.snapshot(SHOP), Hop.queryable(SHOP))) {
                val reached = settled(committed, hop, directory = snapshotted).single()
                reached.hop.assert().isEqualTo(hop)
                reached.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
                val signalled = signalOf(snapshots, hop)
                // The subscription signs either hop with its own name, the node with the hop's.
                reached.copyWith(signalTime = 0L, function = signalled.function).assert()
                    .isEqualTo(signalled.copyWith(signalTime = 0L))
                takesOneOf(reached, signalled)

                // An order's snapshot has to be written first, and a context without any has no such hop.
                outcomes(streamOf(order.type)).forEach { outcome ->
                    settled(outcome, hop, directory = snapshotted).assert().isEmpty()
                }
                val none = SnapshotHops(directory, SHOP, targets, emptySet())
                settled(committed, hop, directory = none).assert().isEmpty()
            }
        }

    @Test
    fun `a duplicate reaches it too, before the subscription is past the stream and with hops still to come`(): Unit =
        runBlocking {
            val duplicate = CommandOutcome.AlreadyCommitted(stream)
            for (hops in listOf(listOf(board), listOf(Hop.handled("cart.saga", SHOP), Hop.committed(SHOP)))) {
                val reached = settled(duplicate, *hops.toTypedArray()).single()
                reached.hop.assert().isEqualTo(hops.first())
                reached.commandId.assert().isEqualTo(command.id)
                reached.duplicate.assert().isTrue()
                reached.derived.assert().isEmpty()
            }
        }

    @Test
    fun `a hop is left to its subscription when it takes the type, is unknown, or is of another context`(): Unit =
        runBlocking {
            outcomes(stream).forEach { outcome ->
                settled(outcome, Hop.handled("all.board", SHOP)).assert().isEmpty()
                settled(outcome, Hop.handled("no.board", SHOP)).assert().isEmpty()
                settled(outcome, Hop.handled(BOARD, "warehouse")).assert().isEmpty()
                settled(outcome).assert().isEmpty()
            }
            outcomes(streamOf(cart.type)).forEach { settled(it, board).assert().isEmpty() }
        }

    /**
     * The directory says of all of them that they do not cover the type, but only the snapshot subscription passes the
     * entry over: no entry of the log reaches a receipt handler or a reader of another context's published streams.
     */
    @Test
    fun `a snapshot hop of a type without snapshots is answered, a receipt handler's and a sourced one's are not`(): Unit =
        runBlocking {
            val receipts = ReceiptHops(snapshotted, SHOP, setOf(RECEIPT_HANDLER))
            receipts.kindOf(SHOP, RECEIPT_HANDLER).assert().isEqualTo(FunctionKind.SAGA)
            receipts.covers(RECEIPT_HANDLER, stock.type).assert().isFalse()
            val apart = object : SubscriptionDirectory by receipts, SourcedHops {
                override fun kindOf(context: String, subscription: String): FunctionKind? =
                    receipts.kindOf(context, subscription) ?: FunctionKind.PROJECT.takeIf { subscription == SOURCED }

                override fun isSourcedOnly(context: String, subscription: String): Boolean = subscription == SOURCED

                override fun isReceiptHandler(context: String, subscription: String): Boolean =
                    receipts.isReceiptHandler(context, subscription)
            }
            outcomes(stream).forEach { outcome ->
                for (snapshot in listOf("wow.snapshot", "wow.queryable")) {
                    snapshotted.kindOf(SHOP, snapshot).assert().isEqualTo(FunctionKind.SYSTEM)
                    snapshotted.covers(snapshot, stock.type).assert().isFalse()
                    for (known in listOf(snapshotted, receipts, apart)) {
                        settled(outcome, Hop.handled(snapshot, SHOP), directory = known)
                            .assert().describedAs(snapshot).hasSize(1)
                    }
                }
                settled(outcome, Hop.handled(RECEIPT_HANDLER, SHOP), directory = receipts).assert().isEmpty()
                settled(outcome, Hop.handled(RECEIPT_HANDLER, SHOP), directory = apart).assert().isEmpty()
                settled(outcome, Hop.handled(SOURCED, SHOP), directory = apart).assert().isEmpty()
                // The board is answered through either.
                settled(outcome, board, directory = receipts).assert().hasSize(1)
                settled(outcome, board, directory = apart).assert().hasSize(1)
            }
        }

    @Test
    fun `a rejection's events reach no hop past COMMITTED, where the rejection ends the wait`(): Unit = runBlocking {
        val rejection = Rejection("shop.stock.out", "Out of stock.")
        val rejected = streamOf(stock.type, EventStreamRecord.rejectionHeaders(rejection))
        val outcome = CommandOutcome.Committed(rejected, LogPosition(0, 1), State("s-1"), rejection = rejection)
        settled(outcome, board).assert().isEmpty()
    }

    /**
     * A saga derives a command for a cart and one for a stock, and the wait goes on to the board of the carts, which
     * is behind and catches up by position alone. Without the answer of the node that ran the stock's command, nothing
     * signals its hop, and the wait times out.
     */
    @Test
    fun `a chain to a subscription catching up by a filtered tail ends with every derived command`(): Unit = runBlocking {
        val memory = InMemoryEventLog(partitions = 1)
        val catchUp = CompletableDeferred<Unit>()
        val log = LaggingLog(memory, catchUp)
        repeat(2) { memory.append(streamOf(stock.type, id = "old-$it")) }
        val checkpoints = InMemoryCheckpointStore()
        // The saga stands at the head, which the shared tail starts from; the board is behind it.
        checkpoints.saveAll(testGroup(SHOP), listOf(Checkpoint.of(SAGA, 0, 2L), Checkpoint.of(BOARD, 0, 0L)))
        val registry = WaitRegistry()
        val signals = LocalSignalSender(origin.node, registry)
        val boarded = CopyOnWriteArrayList<String>()
        val coordinator = CompletableDeferred<WaitCoordinator>()
        val saga = Subscription.saga(SAGA, SubscriptionFilter(SHOP, setOf("order"))) { entry ->
            val wait = entry.transport?.wait?.derived()
            val id = entry.stream.commandId
            val to = entry.ref.id
            val waits = coordinator.await()
            waits.forward(cart, Command("$id-cart", "$id-cart", cart.type.ref("t", to), FillCart(to)), wait)
            waits.forward(stock, Command("$id-stock", "$id-stock", stock.type.ref("t", to), TakeStock(to)), wait)
            HandledEntry(listOf("$id-cart", "$id-stock"))
        }
        val runtime = SubscriptionRuntime(
            testGroup(SHOP),
            log,
            checkpoints,
            InMemoryFailureLedger(),
            listOf(saga, Subscription(BOARD, SubscriptionFilter(SHOP, setOf("cart"))) { boarded += it.ref.id }),
            testOptions(),
            signals = signals,
        )
        val waits = WaitCoordinator(Executor(Kernel(log)), registry, runtime, signals, origin)
        coordinator.complete(waits)
        val background = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            runtime.start(setOf(0))
            val plan = WaitPlan.of(Hop.handled(SAGA), Hop.handled(BOARD)).within(20.seconds)
            val placed = Command("c-1", "r-1", order.type.ref("t", "o-1"), Place(1), wait = plan)
            val emitted = CopyOnWriteArrayList<CommandResult>()
            val done = background.async { waits.stream(order, placed).collect { emitted += it } }

            // The board read nothing yet: the stock's hop is reached, the cart's is not.
            eventually { emitted.size == 2 }
            emitted.map { it.commandId to it.hop }.assert()
                .containsExactly("c-1" to Hop.handled(SAGA, SHOP), "c-1-stock" to board)
            boarded.assert().isEmpty()
            done.isCompleted.assert().isFalse()

            catchUp.complete(Unit)
            withTimeout(20.seconds) { done.await() }
            emitted.map { it.commandId }.assert().containsExactly("c-1", "c-1-stock", "c-1-cart")
            emitted.map { it.status }.distinct().assert().containsExactly(CommandResult.Status.SUCCEEDED)
            emitted.last().hop.assert().isEqualTo(board)
            boarded.assert().containsExactly("o-1")
        } finally {
            catchUp.complete(Unit)
            runtime.stop()
            background.cancel()
        }
    }

    @Test
    fun `a chain to the snapshot of a type without snapshots ends while the snapshots catch up`(): Unit =
        endsWhileSnapshotsCatchUp(Hop.snapshot())

    @Test
    fun `a chain to the queryable snapshot of a type without snapshots ends while the snapshots catch up`(): Unit =
        endsWhileSnapshotsCatchUp(Hop.queryable())

    /**
     * A saga of orders, which keep snapshots, derives a command for a cart, which keeps none, and the wait goes on to
     * [last], a hop of the snapshot subscription. That one is behind and takes the orders alone, so it reads the cart's
     * position without the wait to signal: the chain ends by the answer of the node that ran the cart's command, before
     * the subscription read anything.
     */
    private fun endsWhileSnapshotsCatchUp(last: Hop): Unit = runBlocking {
        val memory = InMemoryEventLog(partitions = 1)
        val catchUp = CompletableDeferred<Unit>()
        val log = LaggingLog(memory, catchUp)
        repeat(2) { memory.append(streamOf(cart.type, id = "old-$it")) }
        val checkpoints = InMemoryCheckpointStore()
        // The saga stands at the head, which the shared tail starts from; the snapshots are behind it.
        checkpoints.saveAll(
            testGroup(SHOP),
            listOf(Checkpoint.of(SAGA, 0, 2L), Checkpoint.of(SystemSubscriptions.SNAPSHOT, 0, 0L)),
        )
        val registry = WaitRegistry()
        val signals = LocalSignalSender(origin.node, registry)
        val coordinator = CompletableDeferred<WaitCoordinator>()
        val saga = Subscription.saga(SAGA, SubscriptionFilter(SHOP, setOf("order"))) { entry ->
            val wait = entry.transport?.wait?.derived()
            val id = "${entry.stream.commandId}-cart"
            val to = entry.ref.id
            coordinator.await().forward(cart, Command(id, id, cart.type.ref("t", to), FillCart(to)), wait)
            HandledEntry(listOf(id))
        }
        val kernel = Kernel(log, codec)
        val runtime = SubscriptionRuntime(
            testGroup(SHOP),
            log,
            checkpoints,
            InMemoryFailureLedger(),
            listOf(saga, snapshotsOfOrders(log, kernel)),
            testOptions(),
            signals = signals,
        )
        val hops = SnapshotHops(runtime, SHOP, targets, setOf(order.type))
        val waits = WaitCoordinator(Executor(kernel), registry, hops, signals, origin)
        coordinator.complete(waits)
        val background = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            runtime.start(setOf(0))
            val plan = WaitPlan.of(Hop.handled(SAGA), last).within(20.seconds)
            val placed = Command("c-1", "r-1", order.type.ref("t", "o-1"), Place(1), wait = plan)
            val emitted = CopyOnWriteArrayList<CommandResult>()
            val done = background.async { waits.stream(order, placed).collect { emitted += it } }

            // The gate is still closed: the snapshot subscription read nothing yet.
            withTimeout(20.seconds) { done.await() }
            emitted.map { it.commandId to it.hop }.assert()
                .containsExactly("c-1" to Hop.handled(SAGA, SHOP), "c-1-cart" to last.copyWith(context = SHOP))
            emitted.map { it.status }.distinct().assert().containsExactly(CommandResult.Status.SUCCEEDED)
            store.load(order.type.ref("t", "o-1")).assert().isNull()

            // Once it catches up, it keeps the order's snapshot and passes the cart over.
            catchUp.complete(Unit)
            eventually { store.load(order.type.ref("t", "o-1")) != null }
            store.load(cart.type.ref("t", "o-1")).assert().isNull()
        } finally {
            catchUp.complete(Unit)
            runtime.stop()
            background.cancel()
        }
    }

    /**
     * [memory], whose filtered tails begin once [catchUp] completes. They tell each entry they leave out by its
     * position alone, as a backend's own filtered tail tells it.
     */
    private class LaggingLog(
        private val memory: InMemoryEventLog,
        private val catchUp: CompletableDeferred<Unit>,
    ) : EventLog by memory, FilteredTailLog {
        override fun tail(partition: Int, after: Long?, aggregates: Set<String>): Flow<TailSignal> = flow {
            catchUp.await()
            emitAll(memory.tailFiltered(partition, after, aggregates))
        }
    }

    /** The snapshot subscription of a context that keeps snapshots of its orders alone, as a node assembles it. */
    private fun snapshotsOfOrders(log: EventLog, kernel: Kernel): Subscription {
        val assembly = SnapshotAssembly(SHOP, targets, listOf(order), kernel, log, codec)
        val views = SharedStates(codec, assembly.readers)
        return assembly.subscriptions(views, SnapshotOptions(), capacity = 16).single().subscription
    }

    /** What [subscription], reading the entry of [stream] whole, signals to a wait for [hop] as it passes it over. */
    private suspend fun signalOf(subscription: Subscription, hop: Hop): CommandResult {
        val sent = CopyOnWriteArrayList<CommandResult>()
        val wait = WaitContext("w-1", origin, listOf(hop), Long.MAX_VALUE)
        WaitHops(subscription, SignalSender { _, signal, _ -> sent += signal.result }, Clock.systemUTC()).signal(
            SourcedEntry(LogPosition(0, 1), stream, Transport(wait)),
            Result.success(HandledEntry.NOTHING),
        )
        return sent.single()
    }

    /** A wait for two derived commands that is told [first] and then [second], both of one, emits [first] alone. */
    private fun takesOneOf(first: CommandResult, second: CommandResult) {
        val saga = Hop.handled(SAGA, SHOP)
        val state = WaitState(listOf(saga, first.hop), "c-1")
        state.offer(first.copyWith(commandId = "c-1", hop = Hop.committed(SHOP)))
        state.offer(first.copyWith(commandId = "c-1", hop = saga, derived = listOf(first.commandId, "c-other")))
        state.offer(first.copyWith(hop = Hop.committed(SHOP)))
        state.offer(first).orEmpty().assert().containsExactly(first)
        state.offer(second).orEmpty().assert().isEmpty()
        state.outcome.assert().isNull()
    }

    /** What [command], settled by [outcome] with a wait for [hops] after its commit, reached at once past COMMITTED. */
    private suspend fun settled(
        outcome: CommandOutcome,
        vararg hops: Hop,
        directory: SubscriptionDirectory = this.directory,
    ): List<CommandResult> {
        val local = LocalExecution(mockk(), directory, Observer.NONE, Clock.systemUTC()) { origin }
        val wait = WaitContext("w-1", origin, listOf(Hop.committed(SHOP)) + hops, Long.MAX_VALUE)
        return local.settled(command, function, wait, outcome).reached
    }

    /** A first commit of [stream], and a duplicate of it. */
    private fun outcomes(stream: EventStreamRecord): List<CommandOutcome> = listOf(
        CommandOutcome.Committed(stream, LogPosition(0, 1), State("s-1")),
        CommandOutcome.AlreadyCommitted(stream),
    )

    private fun streamOf(
        type: AggregateType,
        headers: Map<String, String> = emptyMap(),
        id: String = "s-1",
    ): EventStreamRecord = EventStreamRecord(
        ref = type.ref("t", id),
        version = 1,
        commandId = "c-of-$id",
        requestId = "r-of-$id",
        commandType = "$type.Act",
        commitTime = 0L,
        events = listOf(EventRecord("$type.Acted", 1, "{}")),
        scope = Scope.NONE,
        headers = headers,
        appendId = "append-of-$id",
    )

    private companion object {
        const val SHOP = "shop"
        const val SAGA = "order.saga"
        const val BOARD = "cart.board"
        const val RECEIPT_HANDLER = "order.onTaken"
        const val SOURCED = "stock.reader"
    }
}
