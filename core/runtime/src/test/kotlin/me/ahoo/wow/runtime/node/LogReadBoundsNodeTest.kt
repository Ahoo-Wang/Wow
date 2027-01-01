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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.kernel.ProcessorBinding
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.runtime.binding.SubscriptionBindings
import me.ahoo.wow.runtime.cluster.Account
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.Deposit
import me.ahoo.wow.runtime.cluster.Hrw
import me.ahoo.wow.runtime.command.CommandIntakeFixtures
import me.ahoo.wow.runtime.command.CommandMessages
import me.ahoo.wow.runtime.command.ITEM
import me.ahoo.wow.runtime.command.Reserve
import me.ahoo.wow.runtime.command.STOCK
import me.ahoo.wow.runtime.command.StockItems
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.runtime.subscription.EntryDecoder
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.TopicMessage
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val ACCOUNT = AggregateType("bank", "account")

/** The tenant of every aggregate here, as the fixtures' own. */
private const val TENANT_ID = "t"

/** The partitions of each log and command topic here, as [CommandIntakeFixtures] creates its own. */
private const val LOG_PARTITIONS = 4

/** The commits of a long history: read [DRIP] apart, together far past [BOUND] from any base a test starts at. */
private const val LONG = 12
private val DRIP = 40.milliseconds

/** The log read timeout of each kernel and node here: far above one answer's wait. */
private val BOUND = 300.milliseconds

/**
 * What a long history costs where no caller waits for it, on a log that is slow but healthy: each answer comes well
 * within `wow.log.read-timeout`, all of them together do not. It is never taken for an outage, which would pause the
 * partition for every aggregate in it.
 *
 * - A subscription that rebuilds the state finishes, bounded by its handler's own timeout alone (#10416).
 * - A command that loads the state fails as its aggregate's trouble, so the saga or the intake that ran it parks that
 *   aggregate alone, whether this node or another owns the target (#10696).
 *
 * In real time, as the timeouts count.
 */
class LogReadBoundsNodeTest {
    @Nested
    inner class StateRebuilds {
        private val backing = InMemoryEventLog(1)
        private val slow = ACCOUNT.ref(TENANT_ID, "slow")
        private val well = ACCOUNT.ref(TENANT_ID, "well")
        private val log = DrippingLog(backing).also { it.slow += slow }
        private val codec = EventCodec()
        private val model = accountModel(ACCOUNT.context)
        private val snapshots = InMemorySnapshotStore()
        private val reader = SharedStateReader(
            READER,
            listOf(model),
            Kernel(log, codec = codec, options = KernelOptions(logReadTimeout = BOUND)),
            codec,
            SharedStates(codec, mapOf(READER to setOf(ACCOUNT))),
            snapshots,
        )
        private val ledger = InMemoryFailureLedger()
        private val subscription = SubscriptionId(ACCOUNT.context, READER)
        private val pauses = Pauses()

        /** The aggregates whose state the subscription read, with the balance it read. */
        private val balances = CopyOnWriteArrayList<Pair<AggregateRef, Int>>()

        /** A subscription that reads the state after each entry [reads] says, and passes the others by. */
        private fun runtime(options: SubscriptionOptions, reads: (SubscribedEntry) -> Boolean) = SubscriptionRuntime(
            testGroup("bank"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(
                Subscription(
                    READER,
                    SubscriptionFilter(ACCOUNT.context),
                    decoder = EntryDecoder.stateEvents(reader),
                ) { entry ->
                    if (reads(entry)) {
                        balances += entry.ref to codec.decodeState(model, entry.state().state).balance
                    }
                },
            ),
            options,
            observer = pauses,
        )

        /** The state after the last commit of [slow] is rebuilt by one read of the log from version [from]. */
        private suspend fun rebuildsFrom(from: Int) {
            val runtime = runtime(testOptions()) { it.version == LONG }
            runtime.start(setOf(0))
            eventually { balances.isNotEmpty() }
            runtime.stop()
            balances.assert().containsExactly(slow to LONG)
            log.reads.assert().containsExactly(from)
            (ledger.parked(subscription, slow) == null).assert().isTrue()
            pauses.heard.assert().isEmpty()
        }

        @Test
        fun `a state replayed from version 1 outlasts the log read timeout without pausing the partition`(): Unit =
            runBlocking {
                seed(backing, model, slow, Deposit(1))
                rebuildsFrom(1)
            }

        @Test
        fun `a state rebuilt from an earlier snapshot outlasts the log read timeout without pausing the partition`():
            Unit = runBlocking {
            val (first, second) = seed(backing, model, slow, Deposit(1))
            snapshots.save(
                codec.snapshotOf(
                    model,
                    slow,
                    Account().apply { balance = 2 },
                    2,
                    second.scope,
                    first.commitTime,
                    second.commitTime,
                    appendId = second.appendId,
                    operator = second.operator,
                ),
            )
            // From the snapshot's own version, whose stream proves it.
            rebuildsFrom(2)
        }

        @Test
        fun `a state rebuilt from an earlier shared view outlasts the log read timeout without pausing the partition`():
            Unit = runBlocking {
            // The first two states come from the streams in hand, and leave the view the rebuild starts from.
            seed(backing, model, slow, Deposit(1)).take(2).forEach { reader.read(it) }
            log.reads.assert().isEmpty()
            rebuildsFrom(3)
        }

        @Test
        fun `a rebuild that outlasts each attempt parks its aggregate alone, the others of its partition going on`():
            Unit = runBlocking {
            seed(backing, model, slow, Deposit(1))
            seed(backing, model, well, Deposit(1), versions = 3)
            val attempts = RetryPolicy(
                maxAttempts = 2,
                initialBackoff = 1.milliseconds,
                maxBackoff = 5.milliseconds,
                timeout = 150.milliseconds,
            )
            val runtime = runtime(testOptions().copyWith(retry = attempts)) { it.ref == well || it.version == LONG }
            runtime.start(setOf(0))
            eventually { ledger.parked(subscription, slow) != null }
            Kernel(backing).execute(model, Command("later", "later", well, Deposit(1)))
            eventually { balances.size == 4 }
            runtime.stop()

            balances.assert().containsExactly(well to 1, well to 2, well to 3, well to 4)
            ledger.parked(subscription, slow)!!.fromVersion.assert().isEqualTo(LONG)
            (ledger.parked(subscription, well) == null).assert().isTrue()
            // Each attempt started the rebuild again.
            log.reads.assert().containsExactly(1, 1)
            pauses.heard.assert().isEmpty()
        }
    }

    @Nested
    inner class SagaCommands : ServiceNodeFixtures() {
        private val stores = InMemoryBackends(LOG_PARTITIONS).backends(ACCOUNT.context)
        private val log = DrippingLog(stores.log)

        /** The deposits each node decided, by node. */
        private val decided = ConcurrentHashMap<String, MutableList<String>>()

        /** The account a deposit to an account is passed on to; none for an account not here. */
        private val targets = ConcurrentHashMap<AggregateRef, AggregateRef>()
        private val transfers = ProcessorBinding.saga(
            "Transfers",
            "onDeposited",
            Account::class.java,
            derives = listOf(Deposit::class.java),
        ) { event, _ ->
            targets[event.ref]?.let { listOf(CommandRequest.to(it, Deposit(1))) }.orEmpty()
        }
        private val subscription = SubscriptionId(ACCOUNT.context, "Transfers.onDeposited")
        private val pauses = Pauses()

        /**
         * The saga runs on the first of [names], and its targets are owned by the last: the source whose target takes
         * too long to load parks alone, and the entries of another source in its partition are handled all the same.
         */
        private suspend fun parksAlone(vararg names: String) {
            val sources = partitionOf(names.first(), names)
            val owned = partitionOf(names.last(), names)
            val slow = ACCOUNT.refIn(owned, "slow").also { log.slow += it }
            val well = ACCOUNT.refIn(owned, "well")
            val toSlow = ACCOUNT.refIn(sources, "to-slow").also { targets[it] = slow }
            val toWell = ACCOUNT.refIn(sources, "to-well").also { targets[it] = well }
            seed(stores.log, accountModel(ACCOUNT.context), slow, Deposit(1))
            val started = names.map { name ->
                node(
                    name,
                    // Without snapshots: every load of the slow account replays its history.
                    backends = BackendFactory { stores.copyWith(log = log, snapshots = null) },
                    decided = decided.computeIfAbsent(name) { CopyOnWriteArrayList() },
                    options = fastNodeOptions(maxAttempts = 2).copyWith(logReadTimeout = BOUND),
                    subscriptions = SubscriptionBindings(mapOf(ACCOUNT.context to listOf(transfers))),
                    observer = pauses,
                ).also { it.start() }
            }
            awaitOwners(started, ACCOUNT.context)

            for (source in listOf(toSlow, toWell)) {
                started.first().gateway.execute(deposit(id = source.id)).status.assert()
                    .isEqualTo(CommandResult.Status.SUCCEEDED)
            }
            eventually { stores.ledger.parked(subscription, toSlow) != null }
            eventually { stores.log.read(well).toList().size == 1 }
            started.first().gateway.execute(deposit(id = toWell.id))
            eventually { stores.log.read(well).toList().size == 2 }

            stores.ledger.parked(subscription, toSlow)!!.reason.assert()
                .contains(FrameworkCodes.COMMAND_DECIDE_TIMEOUT)
            (stores.ledger.parked(subscription, toWell) == null).assert().isTrue()
            stores.log.read(slow).toList().assert().hasSize(LONG)
            pauses.heard.assert().isEmpty()
        }

        @Test
        fun `a saga whose target here takes too long to load parks its source alone`(): Unit = runBlocking {
            parksAlone("node-1")
        }

        @Test
        fun `a saga whose target on another node takes too long to load parks its source alone`(): Unit = runBlocking {
            parksAlone("node-1", "node-2")
            // The three deposits to the sources here, the two passed on where their target is owned.
            decided.getValue("node-1").assert().hasSize(3)
            decided.getValue("node-2").assert().hasSize(2)
        }
    }

    @Nested
    inner class IntakeCommands : CommandIntakeFixtures() {
        private val stores = stockBackends.backends(STOCK)
        private val log = DrippingLog(stores.log)

        /** The items each node decides on, by node. */
        private val items = ConcurrentHashMap<String, StockItems>()
        private val pauses = Pauses()

        /** Sends a reservation of [item] as the command [id], in [partition] of the command topic. */
        private suspend fun send(id: String, item: AggregateRef, partition: Int) {
            val wire = ClusterCodec.wire("stock.item.Reserve", Command(id, "r-$id", item, Reserve(1)))
            val placed = CommandMessages.command(wire, stores.log.partitions)
            topics.send(COMMANDS, listOf(TopicMessage.of(placed.key, placed.value, partition, placed.headers)))
        }

        /**
         * The first of [names] takes the commands in, and the last owns the items: the item that takes too long to load
         * parks alone, and the commands to another in the same partition of the topic commit before and after.
         */
        private suspend fun parksAlone(vararg names: String) {
            val taken = partitionOf(names.first(), names)
            val owned = partitionOf(names.last(), names)
            val slow = ITEM.refIn(owned, "slow").also { log.slow += it }
            val well = ITEM.refIn(owned, "well")
            seed(stores.log, StockItems().model, slow, Reserve(0))
            val started = names.map { name ->
                stockNode(
                    name,
                    // Without snapshots: every load of the slow item replays its history.
                    backends = BackendFactory { stores.copyWith(log = log, snapshots = null) },
                    options = fastNodeOptions(maxAttempts = 2).copyWith(logReadTimeout = BOUND),
                    observer = pauses,
                    models = listOf(items.computeIfAbsent(name) { StockItems() }.model),
                ).also { it.start() }
            }
            awaitOwners(started, STOCK)

            send("to-slow", slow, taken)
            send("to-well", well, taken)
            eventually { stores.ledger.parked(INTAKE, slow) != null }
            eventually { stores.log.read(well).toList().size == 1 }
            send("later", well, taken)
            eventually { stores.log.read(well).toList().size == 2 }

            stores.ledger.parked(INTAKE, slow)!!.reason.assert().contains(FrameworkCodes.COMMAND_DECIDE_TIMEOUT)
            (stores.ledger.parked(INTAKE, well) == null).assert().isTrue()
            stores.log.read(slow).toList().assert().hasSize(LONG)
            // Decided where the items are owned, and nowhere else.
            items.getValue(names.last()).decided.assert().containsExactly("to-well", "later")
            names.dropLast(1).forEach { items.getValue(it).decided.assert().isEmpty() }
            pauses.heard.assert().isEmpty()
        }

        @Test
        fun `a command from the topic whose target here takes too long to load parks its target alone`(): Unit =
            runBlocking {
                parksAlone("stock-1")
            }

        @Test
        fun `a command from the topic whose target on another node takes too long to load parks its target alone`():
            Unit = runBlocking {
            parksAlone("stock-1", "stock-2")
        }
    }

    private companion object {
        const val READER = "Balances.onDeposited"
    }
}

/** [delegate], which gives the streams of the aggregates [slow] names [DRIP] apart, the first at once. */
private class DrippingLog(private val delegate: EventLog) : EventLog by delegate {
    val slow: MutableSet<AggregateRef> = ConcurrentHashMap.newKeySet()

    /** The version each read of a slow aggregate started at. */
    val reads = CopyOnWriteArrayList<Int>()

    override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
        val streams = delegate.read(ref, fromVersion, toVersion)
        if (ref !in slow) return streams
        return flow {
            reads += fromVersion
            streams.collect { stream ->
                if (stream.version > fromVersion) delay(DRIP)
                emit(stream)
            }
        }
    }
}

/** Hears the partitions paused, with their reasons. */
private class Pauses : Observer {
    val heard = CopyOnWriteArrayList<String>()

    override fun observed(event: ObservedEvent) {
        if (event is ObservedEvent.PartitionPaused) {
            heard += "${event.subscription}@${event.partition}: ${event.reason}"
        }
    }
}

/** Commits [versions] streams of [ref] straight to [log], each by a command of [body], where no node keeps a state. */
private suspend fun <S : Any> seed(
    log: EventLog,
    model: AggregateModel<S>,
    ref: AggregateRef,
    body: Any,
    versions: Int = LONG,
): List<EventStreamRecord> {
    val elsewhere = Kernel(log)
    repeat(versions) {
        val id = "seed-${ref.id}-$it"
        elsewhere.execute(model, Command(id, id, ref, body))
    }
    return log.read(ref).toList().also { it.assert().hasSize(versions) }
}

/** The first partition [node] owns when [names] are the nodes. */
private fun partitionOf(node: String, names: Array<out String>): Int =
    Hrw.partitionsOf(node, names.toList(), LOG_PARTITIONS).min()

/** An aggregate of this type in [partition] of its log, its id [prefix] and a number. */
private fun AggregateType.refIn(partition: Int, prefix: String): AggregateRef =
    generateSequence(0) { it + 1 }.map { ref(TENANT_ID, "$prefix-$it") }
        .first { Partitioner.partitionOf(it, LOG_PARTITIONS) == partition }

/** Waits until each of [nodes] owns its share of [context]'s log, and routes the others' to them. */
private suspend fun awaitOwners(nodes: List<ServiceNode>, context: String) {
    val names = nodes.map { it.node }
    eventually(15.seconds) {
        nodes.all { node ->
            val ownership = node.context(context).ownership
            ownership.owned == Hrw.partitionsOf(node.node, names, LOG_PARTITIONS) &&
                ownership.routes.owners.mapValues { it.value.node } == Hrw.assignment(names, LOG_PARTITIONS)
        }
    }
}
