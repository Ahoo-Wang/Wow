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

import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.RetryParked
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.schedule.CancelSchedule
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.cluster.UnknownFormatException
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.node.CommandTopics
import me.ahoo.wow.runtime.node.ContextNode
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.node.SubscriptionFactory
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.UndecodableMessage
import me.ahoo.wow.runtime.subscription.UnrecoverableException
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.snapshot.RebuildSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.EnvelopeHeaders
import me.ahoo.wow.spi.transport.EnvelopeKind
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The wire forms of the command and receipts topics (design 08 §8), how a command is named and partitioned when it is
 * sent (decisions D135, D157), and how their entries are read, retried and handed to a saga's handler.
 */
class CommandMessagesTest {
    private val topics = InMemoryTopics(2).also { it.create(COMMANDS, PARTITIONS) }
    private val ref = ITEM.ref(TENANT, "i-1")
    private val execution = ExecutionId(ORDER.context, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-1"), 3)
    private val wait = WaitContext(
        "w-1",
        Origin(SALES_SERVICE, "sales-1"),
        listOf(Hop.committed(STOCK)),
        99
    )

    data class Priced(val price: BigDecimal)

    @Test
    fun `a command should travel in its envelope with its wait context and the reply it asks for`() {
        val replyTo = ReplyTo.of(SALES, execution, 6)
        val wire = ClusterCodec.wire(
            "stock.item.Reserve",
            Command(
                "c-1",
                "r-1",
                ref,
                Priced(BigDecimal("2.50")),
                causation = Causation("root", "o-1@3"),
                operator = Operator("alice", "t0", actedElsewhere = true),
            ),
            replyTo,
        )
        val message = CommandMessages.command(wire, PARTITIONS, wait)
        message.partition.assert().isEqualTo(Partitioner.partitionOf(ref, PARTITIONS))
        message.key.assert().isEqualTo(ref.toString())
        message.headers[EnvelopeHeaders.KIND].assert().isEqualTo("command")
        message.headers[EnvelopeHeaders.TYPE].assert().isEqualTo("stock.item.Reserve")
        val envelope = EnvelopeCodec.decode(message.value)
        envelope.id.assert().isEqualTo("c-1")
        envelope.transport!!.wait.assert().isEqualTo(wait)
        val read = CommandMessages.commandOf(envelope)
        read.assert().isEqualTo(wire)
        read.operator.assert().isEqualTo(Operator("alice", "t0", actedElsewhere = true))
        read.body.toString().assert().isEqualTo("""{"price":2.50}""")
        read.replyTo!!.executionId().assert().isEqualTo(execution)
        assertThrows<IllegalArgumentException> { CommandMessages.rejectedOf(envelope) }
        // Without a reply, the field is absent from what older readers see as an unknown field.
        CommandMessages.commandOf(EnvelopeCodec.decode(CommandMessages.command(wire.copyWith(replyTo = null), 1).value))
            .replyTo.assert().isNull()
        // The trace it is sent in goes with it (decision D174), without a wait context or with one; neither, nothing.
        val trace = mapOf("traceparent" to "00-1-2-01")
        EnvelopeCodec.decode(CommandMessages.command(wire, 1, trace = trace).value).transport.assert()
            .isEqualTo(Transport(trace = trace))
        EnvelopeCodec.decode(CommandMessages.command(wire, 1, wait, trace).value).transport.assert()
            .isEqualTo(Transport(wait, trace = trace))
        EnvelopeCodec.decode(CommandMessages.command(wire, 1).value).transport.assert().isNull()
        // A creation whose id admission chose keeps its mark on the topic (#8545).
        val marked = CommandMessages.command(wire.copyWith(assigned = true), 1)
        CommandMessages.commandOf(EnvelopeCodec.decode(marked.value)).assigned.assert().isTrue()
    }

    @Test
    fun `a receipt should carry the rejection without the command's body`() {
        val rejected = CommandReceipt.Rejected<Any>(
            "c-1",
            "stock.item.Reserve",
            ref,
            ErrorInfo(INSUFFICIENT, "Only 5 left."),
            Causation("root", "o-1@3"),
            execution,
            Operator("alice", "t0"),
            Scope("alice", "space-a"),
            mapOf(RequestFacts.APP_ID to "console"),
            version = 7,
        )
        // The partition the reply names, as it is: the receiver never computes one.
        val message = CommandMessages.receipt(rejected, 6)
        message.key.assert().isEqualTo(execution.ref.toString())
        message.partition.assert().isEqualTo(6)
        val envelope = EnvelopeCodec.decode(message.value)
        envelope.kind.assert().isEqualTo(EnvelopeKind.COMMAND_RECEIPT)
        envelope.id.assert().isEqualTo("c-1")
        CommandMessages.rejectedOf(envelope).assert().isEqualTo(rejected)
        assertThrows<IllegalArgumentException> { CommandMessages.commandOf(envelope) }
        envelope.transport.assert().isNull()
        // The trace of the rejected command's execution goes back with its receipt (decision D174).
        val trace = mapOf("traceparent" to "00-1-2-01")
        EnvelopeCodec.decode(CommandMessages.receipt(rejected, 0, trace).value).transport.assert()
            .isEqualTo(Transport(trace = trace))
    }

    private fun rejected(commandId: String = "c-1", commandType: String = "stock.item.Reserve") =
        CommandReceipt.Rejected<Any>(
            commandId,
            commandType,
            ref,
            ErrorInfo(INSUFFICIENT, "none"),
            Causation("root", "o-1@3"),
            execution,
        )

    private fun committed(
        commandId: String = "c-1",
        duplicate: Boolean = false,
        commandType: String = "stock.item.Reserve",
    ): CommandReceipt.Committed<Any> {
        val item = ITEM.ref(TENANT, "i-9")
        return CommandReceipt.Committed(
            commandId = commandId,
            commandType = commandType,
            ref = item,
            version = 2,
            result = CommandResult(
                commandId = commandId,
                requestId = "r-$commandId",
                correlationId = "root",
                ref = item,
                hop = Hop.committed(STOCK),
                function = FunctionInfo(FunctionKind.COMMAND, STOCK, "item", "Reserve"),
                status = CommandResult.Status.SUCCEEDED,
                version = 2,
                duplicate = duplicate,
                results = mapOf("reserved" to 2),
                signalTime = 7L,
            ),
            causation = Causation("root", "o-1@3"),
            executionId = execution,
            operator = Operator("alice", "t0"),
            scope = Scope("alice", "space-a"),
            headers = mapOf(RequestFacts.APP_ID to "console"),
        )
    }

    @Test
    fun `a success receipt should carry the aggregate, its version and the command's result, and no state`() {
        val committed = committed()
        val message = CommandMessages.receipt(committed, 6)
        message.key.assert().isEqualTo(execution.ref.toString())
        message.partition.assert().isEqualTo(6)
        val envelope = EnvelopeCodec.decode(message.value)
        envelope.kind.assert().isEqualTo(EnvelopeKind.COMMAND_RECEIPT)
        envelope.id.assert().isEqualTo("c-1")
        envelope.type.assert().isEqualTo("stock.item.Reserve")
        envelope.payload.has("state").assert().isFalse()
        envelope.payload.has("error").assert().isFalse()
        CommandMessages.committedOf(envelope).assert().isEqualTo(committed)
        CommandMessages.receiptOf(envelope).assert().isEqualTo(committed)
        envelope.transport.assert().isNull()
        // It goes on in the trace the command was executed in (decision D174).
        val trace = mapOf("traceparent" to "00-1-2-01")
        EnvelopeCodec.decode(CommandMessages.receipt(committed, 0, trace).value).transport.assert()
            .isEqualTo(Transport(trace = trace))
        val rejection = EnvelopeCodec.decode(
            CommandMessages.receipt(
                CommandReceipt.Rejected<Any>(
                    "c-2",
                    "stock.item.Reserve",
                    ref,
                    ErrorInfo("e", "m"),
                    Causation("a", "b"),
                    execution
                ),
                0,
            ).value,
        )
        (CommandMessages.receiptOf(rejection) as CommandReceipt.Rejected<*>).commandId.assert().isEqualTo("c-2")
        val command = EnvelopeCodec.decode(
            CommandMessages.command(
                ClusterCodec.wire("stock.item.Reserve", Command("c", "c", ref, Reserve(1))),
                1
            ).value,
        )
        assertThrows<IllegalArgumentException> { CommandMessages.committedOf(command) }
        assertThrows<IllegalArgumentException> { CommandMessages.receiptOf(command) }
    }

    @Test
    fun `a receipt written before decision D232 carries no request facts`() {
        listOf(CommandMessages.receipt(committed(), 0), CommandMessages.receipt(committed().toRejected(), 0)).forEach {
            val envelope = EnvelopeCodec.decode(it.value)
            (envelope.payload as tools.jackson.databind.node.ObjectNode).remove("headers")
            when (val receipt = CommandMessages.receiptOf(envelope)) {
                is CommandReceipt.Committed<*> -> receipt.headers.assert().isEmpty()
                else -> (receipt as CommandReceipt.Rejected<*>).headers.assert().isEmpty()
            }
        }
    }

    private fun CommandReceipt.Committed<Any>.toRejected(): CommandReceipt.Rejected<Any> =
        CommandReceipt.Rejected(
            commandId,
            commandType,
            ref,
            ErrorInfo("e", "m"),
            causation,
            executionId,
            headers = headers
        )

    @Test
    fun `a reply should ask for the success receipt only when it says so, false for an older writer`() {
        val asking = ReplyTo.of(SALES, execution, 3, committed = true)
        asking.committed.assert().isTrue()
        ReplyTo.of(SALES, execution, 3).committed.assert().isFalse()
        val wire = ClusterCodec.wire("stock.item.Reserve", Command("c-1", "r-1", ref, Reserve(1)), asking)
        CommandMessages.commandOf(EnvelopeCodec.decode(CommandMessages.command(wire, 1).value)).replyTo
            .assert().isEqualTo(asking)
        // A reply written before decision D192 has no flag: it asks for the receipt of a rejection only.
        val tree = ClusterCodec.mapper.valueToTree<tools.jackson.databind.node.ObjectNode>(asking)
        tree.remove("committed")
        val older = ClusterCodec.mapper.treeToValue(tree, ReplyTo::class.java)
        older.committed.assert().isFalse()
        older.executionId().assert().isEqualTo(execution)
    }

    @Test
    fun `the entries of a receipts topic should hold both kinds of receipts in the saga aggregate's lane`(): Unit =
        runBlocking {
            topics.create(RECEIPTS, 1)
            val rejected = CommandReceipt.Rejected<Any>(
                "c-2",
                "stock.item.Reserve",
                ref,
                ErrorInfo("e", "m"),
                Causation("a", "b"),
                execution
            )
            topics.send(RECEIPTS, listOf(CommandMessages.receipt(committed(), 0), CommandMessages.receipt(rejected, 0)))
            val entries = MessageEntries.receipts(RECEIPTS, topics, 1, logPartitions = 1)
                .tail(0, me.ahoo.wow.spi.transport.ReadPosition.First.of()).take(2).toList()
            entries.map { it.message }.assert().containsExactly(committed(), rejected)
            entries.forEach {
                it.stream.ref.assert().isEqualTo(execution.ref)
                it.stream.scope.assert().isEqualTo(Scope.NONE)
            }
            entries.map { it.stream.commandId }.assert().containsExactly("c-1", "c-2")
            entries.first().stream.causation.assert().isEqualTo(Causation("root", "o-1@3"))
        }

    @Test
    fun `a success receipt should reach the handler once per command id with the command's class`(): Unit =
        runBlocking {
            val handled = CopyOnWriteArrayList<Pair<String, Class<*>>>()
            var answer: List<String>? = listOf("confirmed")
            val receipts = Receipts(
                SALES,
                ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
                receiptHandler(
                    rejected = { _, _ -> emptyList() },
                    committed = { committed, command ->
                        handled += committed.commandId to command
                        answer
                    },
                ),
            )
            receipts.handle(committed())
            // A copy, or the duplicate request's receipt, is dropped by the command id.
            receipts.handle(committed(duplicate = true))
            handled.assert().containsExactly("c-1" to Reserve::class.java)
            // A rejection of the same command is dropped too: one receipt per command id.
            receipts.handle(
                CommandReceipt.Rejected<Any>(
                    "c-1",
                    "stock.item.Reserve",
                    ref,
                    ErrorInfo("e", "m"),
                    Causation("a", "b"),
                    execution
                )
            )
            handled.size.assert().isEqualTo(1)
            // No handler takes a commit's receipt: logged and passed over, once.
            answer = null
            receipts.handle(committed("c-2"))
            receipts.handle(committed("c-2"))
            handled.size.assert().isEqualTo(2)
            assertThrows<IllegalStateException> {
                runBlocking { receipts.handle(committed("c-3", commandType = "stock.item.Gone")) }
            }.message.assert().contains("stock.item.Gone")
        }

    @Test
    fun `a command should be sent under the type its target's Manifest gives its class, in its log partition`(): Unit =
        runBlocking {
            val sender = CommandSender(
                ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
                SourceTopics(topics, PREFIX, topics),
            )
            sender.typeOf(Command("c", "r", ref, Reserve(1))).assert().isEqualTo("stock.item.Reserve")
            // A system command is every aggregate's, by its system name (decision D198).
            sender.typeOf(Command("c", "r", ref, CancelSchedule("k"))).assert().isEqualTo(Schedules.CANCEL_SCHEDULE)
            sender.typeOf(Command("c", "r", ref, DeleteAggregate())).assert().isEqualTo(Lifecycle.DELETE_AGGREGATE)
            assertThrows<IllegalStateException> { sender.typeOf(Command("c", "r", ref, "not a command")) }
                .message.assert().contains("depend on the api module of stock")
            // A job or rebuild command is a built-in aggregate's, which no saga sends: the failure says so.
            listOf(
                RebuildSnapshot(listOf("i-1")) to SnapshotRebuilds.REBUILD_SNAPSHOT,
                EnableJob("nightly") to ScheduleJobs.ENABLE_JOB,
            ).forEach { (body, name) ->
                assertThrows<IllegalStateException> { sender.typeOf(Command("c", "r", ref, body)) }.message.assert()
                    .isEqualTo(
                        "$name is a command of stock's built-in aggregates, which a saga does not send: its service " +
                            "takes it from its own routes.",
                    )
            }
            val wrong = AggregateType(STOCK, "warehouse").ref(TENANT, "w")
            assertThrows<IllegalStateException> { sender.typeOf(Command("c", "r", wrong, Reserve(1))) }
                .message.assert().contains("not one of stock.warehouse")
            sender.send(Command("c-1", "r-1", ref, Reserve(1)), wait)
            val partition = Partitioner.partitionOf(ref, PARTITIONS)
            topics.offsets(COMMANDS, partition).end.assert().isEqualTo(1L)
            // A context with no command topic yet: InMemoryTopics creates topics on first use, so test the check itself.
            assertThrows<IllegalStateException> {
                runBlocking { CommandTopics.checkPartitions(COMMANDS, topics, STOCK, PARTITIONS + 1) }
            }.message.assert().contains("has $PARTITIONS partitions")
            CommandTopics.checkPartitions(COMMANDS, topics, STOCK, PARTITIONS)
            assertThrows<IllegalArgumentException> {
                CommandSender(
                    ContractDirectory(stockManifest()),
                    SourceTopics(topics)
                )
            }
        }

    @Test
    fun `the entries of a command topic should be ordered, parked and retried by offset`(): Unit = runBlocking {
        val entries = MessageEntries.commands(COMMANDS, topics, PARTITIONS)
        val partition = Partitioner.partitionOf(ref, PARTITIONS)
        val wire: (String) -> CommandWire = { id ->
            ClusterCodec.wire(
                "stock.item.Reserve",
                Command(id, id, ref, Reserve(1))
            )
        }
        topics.send(COMMANDS, listOf("a", "b", "c").map { CommandMessages.command(wire(it), PARTITIONS) })
        entries.partitionOf(ref).assert().isEqualTo(partition)
        entries.checkpointOf(SubscriptionStart.End, partition).assert().isEqualTo(3L)
        entries.checkpointOf(SubscriptionStart.Beginning, partition).assert().isEqualTo(0L)
        val retried = entries.retryEntries(parked(1, partition)).toList()
        retried.map { (it.message as CommandWire).id }.assert().containsExactly("b", "c")
        retried.map { entries.ordinalOf(it) }.assert().containsExactly(2L, 3L)
        retried.map { entries.sourcePosition(it) }.assert().containsExactly(1L, 2L)
        retried.first().stream.version.assert().isEqualTo(1)
        entries.ordinalOf(
            ParkedAggregate.of(SubscriptionId(ref.type.context, CommandIntake.NAME), ref, 0, 1, "r", 0, 1)
        ).assert().isEqualTo(2L)
        entries.ordinalOf(
            ParkedAggregate.of(SubscriptionId(ref.type.context, CommandIntake.NAME), ref, 0, 1, "r", 0)
        ).assert().isEqualTo(0L)
        entries.positionOf(ref, 1).assert().isNull()
        assertThrows<UnrecoverableException> { runBlocking { entries.retryEntries(parked(null, partition)) } }
        topics.retain(COMMANDS, partition, 2)
        assertThrows<UnrecoverableException> { runBlocking { entries.retryEntries(parked(1, partition)) } }
            .message.assert().contains("no longer retains offset 1")
        assertThrows<IllegalArgumentException> { entries.requirePartition(PARTITIONS) }
    }

    @Test
    fun `a retry should not resolve an aggregate whose parked message another producer misplaced`(): Unit =
        runBlocking {
            // #5481: the entry records the partition it parked in; the log's partitioner gives another. What lies at the
            // parked offset there, nothing or the aggregate's own later message, is never taken for the parked one.
            val entries = MessageEntries.commands(COMMANDS, topics, PARTITIONS)
            val partition = Partitioner.partitionOf(ref, PARTITIONS)
            val before = (partition + 1) % PARTITIONS
            val wire = { id: String, of: me.ahoo.wow.api.aggregate.AggregateRef ->
                ClusterCodec.wire("stock.item.Reserve", Command(id, id, of, Reserve(1)))
            }
            val placed = CommandMessages.command(wire("parked", ref), PARTITIONS)
            topics.send(COMMANDS, TopicMessage.of(placed.key, placed.value, before, placed.headers))
            assertThrows<UnrecoverableException> { runBlocking { entries.retryEntries(parked(0, before)).toList() } }
                .message.assert().contains("offset 0 of partition $before of $COMMANDS is misplaced")
            topics.send(COMMANDS, CommandMessages.command(wire("later", ref), PARTITIONS))
            assertThrows<UnrecoverableException> { runBlocking { entries.retryEntries(parked(0, before)).toList() } }
            // Parked where the log's partitioner places it, the re-scan goes on.
            entries.retryEntries(parked(0, partition)).toList().map { (it.message as CommandWire).id }
                .assert().containsExactly("later")
        }

    /** [ref] parked at [fromPosition] of [partition]. */
    private fun parked(fromPosition: Long?, partition: Int) =
        ParkedAggregate.of(
            SubscriptionId(ref.type.context, CommandIntake.NAME),
            ref,
            partition,
            1,
            "r",
            0,
            fromPosition
        )

    @Test
    fun `a receipt should reach the handler once per command id with the command's class`(): Unit = runBlocking {
        val handled = CopyOnWriteArrayList<Pair<String, Class<*>>>()
        var answer: List<String>? = listOf("compensated")
        val receipts = Receipts(
            SALES,
            ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
            receiptHandler(rejected = { rejected, command ->
                handled += rejected.commandId to command
                answer
            }),
        )
        receipts.subscription.name.assert().isEqualTo("wow.receipts.sales")
        receipts.subscription.kind.assert().isEqualTo(FunctionKind.SYSTEM)
        receipts.handle(rejected())
        receipts.handle(rejected())
        handled.assert().containsExactly("c-1" to Reserve::class.java)
        // A ledger command no Manifest declares, refused back to the ops saga that sent it (decision D226).
        receipts.handle(rejected(commandId = "c-ledger", commandType = Ledger.RETRY_PARKED))
        handled.last().assert().isEqualTo("c-ledger" to RetryParked::class.java)
        handled.removeLast()
        // No handler takes it: the saga's aggregate parks at once, and the receipt is not remembered, so a retry of the
        // park hands it to the handler again, which parks it again while no handler takes it.
        answer = null
        repeat(2) {
            val unhandled = assertThrows<UnhandledReceiptRejectionException> {
                runBlocking { receipts.handle(rejected(commandId = "c-2")) }
            }
            unhandled.error.code.assert().isEqualTo(INSUFFICIENT)
            unhandled.message.assert().isEqualTo(
                "OrderSaga.onOrderPlaced in sales takes no rejection of stock.item.Reserve: the derived command c-2 " +
                    "on $ref was rejected: $INSUFFICIENT none"
            )
        }
        handled.size.assert().isEqualTo(3)
        assertThrows<IllegalStateException> {
            runBlocking { receipts.handle(rejected(commandId = "c-3", commandType = "stock.item.Gone")) }
        }
            .message.assert().contains("stock.item.Gone")
    }

    @Test
    fun `a commit after a rejection of the same command should reach the handler, a copy of either not`(): Unit =
        runBlocking {
            // Review R2.1-7: a rejection is not in the log (D47), so a command sent again may commit after it.
            val handled = CopyOnWriteArrayList<String>()
            val receipts = Receipts(
                SALES,
                ContractDirectory(salesManifest(), listOf(peer(stockManifest()))),
                receiptHandler(
                    rejected = { rejected, _ ->
                        handled += "rejected:${rejected.commandId}"
                        listOf("compensated")
                    },
                    committed = { committed, _ ->
                        handled += "committed:${committed.commandId}"
                        listOf("went on")
                    },
                ),
            )
            val rejected = CommandReceipt.Rejected<Any>(
                "c-1",
                "stock.item.Reserve",
                ref,
                ErrorInfo(INSUFFICIENT, "none"),
                Causation("root", "o-1@3"),
                execution,
            )
            receipts.handle(rejected)
            receipts.handle(committed("c-1"))
            receipts.handle(rejected)
            receipts.handle(committed("c-1", duplicate = true))
            handled.assert().containsExactly("rejected:c-1", "committed:c-1")
        }

    @Test
    fun `combined factories should ask each for the handler of a receipt in turn`(): Unit = runBlocking {
        val first = object : SubscriptionFactory {
            override fun subscriptions(
                context: ContextNode
            ) = emptyList<me.ahoo.wow.runtime.subscription.Subscription>()

            override fun receipts(context: ContextNode) = receiptHandler(
                rejected = { rejected, _ -> listOf("first").takeIf { rejected.commandId == "mine" } },
                committed = { committed, _ -> listOf("first").takeIf { committed.commandId == "mine" } },
            )
        }
        val second = object : SubscriptionFactory {
            override fun subscriptions(
                context: ContextNode
            ) = emptyList<me.ahoo.wow.runtime.subscription.Subscription>()

            override fun receipts(context: ContextNode) =
                receiptHandler(rejected = { _, _ -> listOf("second") }, committed = { _, _ -> listOf("second") })
        }
        val context = io.mockk.mockk<ContextNode>()
        val combined = (first + second).receipts(context)!!
        combined.rejected(rejected("mine"), Reserve::class.java).assert().containsExactly("first")
        combined.rejected(rejected("theirs"), Reserve::class.java).assert().containsExactly("second")
        combined.committed(committed("mine"), Reserve::class.java).assert().containsExactly("first")
        combined.committed(committed("theirs"), Reserve::class.java).assert().containsExactly("second")
        (SubscriptionFactory.NONE + second).receipts(context).assert().isNotNull()
        (first + SubscriptionFactory.NONE).receipts(context).assert().isNotNull()
        (SubscriptionFactory.NONE + SubscriptionFactory.NONE).receipts(context).assert().isNull()
    }

    @Test
    fun `receiptOf should require explicit outcome, refuse missing or unknown outcome and higher CommandResult format`() {
        val committed = committed("c-ok")
        val rejected = committed.toRejected()

        // Encoded receipts always carry explicit outcome.
        val encodedCommitted = EnvelopeCodec.decode(CommandMessages.receipt(committed, 0).value)
        encodedCommitted.payload.get("outcome").stringValue().assert().isEqualTo("committed")
        CommandMessages.receiptOf(encodedCommitted).assert().isEqualTo(committed)

        val encodedRejected = EnvelopeCodec.decode(CommandMessages.receipt(rejected, 0).value)
        encodedRejected.payload.get("outcome").stringValue().assert().isEqualTo("rejected")
        CommandMessages.receiptOf(encodedRejected).assert().isEqualTo(rejected)

        // Missing outcome is refused as a format error for both shapes (never guessed as rejected or committed).
        val missingOnCommitted = receiptWith(CommandMessages.receipt(committed, 0).value) { remove("outcome") }
        assertThrows<UnknownFormatException> { CommandMessages.receiptOf(missingOnCommitted) }
        assertThrows<UnknownFormatException> { CommandMessages.committedOf(missingOnCommitted) }
        val missingOnRejected = receiptWith(CommandMessages.receipt(rejected, 0).value) { remove("outcome") }
        assertThrows<UnknownFormatException> { CommandMessages.receiptOf(missingOnRejected) }
        assertThrows<UnknownFormatException> { CommandMessages.rejectedOf(missingOnRejected) }
        val missingWithNullResult = receiptWith(CommandMessages.receipt(rejected, 0).value) {
            remove("outcome")
            putNull("result")
        }
        assertThrows<UnknownFormatException> { CommandMessages.receiptOf(missingWithNullResult) }

        // Unknown future outcome (even if carrying an error field) is refused rather than misread as Rejected.
        val unknownOutcome = receiptWith(CommandMessages.receipt(rejected, 0).value) { put("outcome", "accepted") }
        assertThrows<UnknownFormatException> { CommandMessages.receiptOf(unknownOutcome) }
            .message.assert().contains("Unknown receipt outcome 'accepted'")

        // Non-string outcome and mismatched outcome are refused as format errors.
        val nullOutcome = receiptWith(CommandMessages.receipt(rejected, 0).value) { putNull("outcome") }
        assertThrows<UnknownFormatException> { CommandMessages.receiptOf(nullOutcome) }
        assertThrows<UnknownFormatException> { CommandMessages.committedOf(encodedRejected) }
        assertThrows<UnknownFormatException> { CommandMessages.rejectedOf(encodedCommitted) }

        // Committed receipt with higher CommandResult.format is refused with UnknownFormatException,
        // even when the higher format changes the shape of result.
        val futureResultFormat = receiptWith(CommandMessages.receipt(committed, 0).value) {
            (get("result") as tools.jackson.databind.node.ObjectNode).put("format", CommandResult.FORMAT + 1)
        }
        assertThrows<UnknownFormatException> { CommandMessages.committedOf(futureResultFormat) }
            .message.assert().contains("format ${CommandResult.FORMAT + 1}")
        assertThrows<UnknownFormatException> { CommandMessages.receiptOf(futureResultFormat) }
        val reshapedFutureResult = receiptWith(CommandMessages.receipt(committed, 0).value) {
            putObject("result").put("format", CommandResult.FORMAT + 1).put("changed", true)
        }
        assertThrows<UnknownFormatException> { CommandMessages.committedOf(reshapedFutureResult) }
            .message.assert().contains("format ${CommandResult.FORMAT + 1}")
    }

    @Test
    fun `MessageEntries receipts should turn missing or unknown outcome, future CommandResult format, and non-JSON wow-format headers into undecodable entries`(): Unit =
        runBlocking {
            val committed = committed("c-ok")
            val rejected = committed.toRejected()
            val missingOutcome = receiptWith(CommandMessages.receipt(rejected, 0).value) { remove("outcome") }
            val unknownOutcome = receiptWith(CommandMessages.receipt(rejected, 0).value) { put("outcome", "accepted") }
            val futureResultFormat = receiptWith(CommandMessages.receipt(committed, 0).value) {
                (get("result") as tools.jackson.databind.node.ObjectNode).put("format", CommandResult.FORMAT + 1)
            }
            val compatReceipts = PREFIX + "wow.sales.receipts.compat"
            topics.create(compatReceipts, 1)
            topics.send(
                compatReceipts,
                listOf(
                    EnvelopeCodec.placed(execution.ref, missingOutcome, 1),
                    EnvelopeCodec.placed(execution.ref, unknownOutcome, 1),
                    EnvelopeCodec.placed(execution.ref, futureResultFormat, 1),
                    TopicMessage.of(
                        execution.ref.toString(),
                        byteArrayOf(0x00, 0x01),
                        partition = 0,
                        headers = mapOf(EnvelopeHeaders.FORMAT to "2", EnvelopeHeaders.KIND to "command-receipt"),
                    ),
                ),
            )
            val entries = MessageEntries.receipts(compatReceipts, topics, 1, logPartitions = 1)
                .tail(0, me.ahoo.wow.spi.transport.ReadPosition.First.of()).take(4).toList()
            entries.forEach { entry ->
                UndecodableMessage.isUndecodable(entry).assert().isTrue()
                entry.stream.ref.assert().isEqualTo(execution.ref)
            }

            // Missing result, omitted result.format, and string-encoded higher result.format are handled cleanly.
            val missingResult = receiptWith(CommandMessages.receipt(committed(), 0).value) { remove("result") }
            assertThrows<Exception> { CommandMessages.committedOf(missingResult) }

            val omittedFormat = receiptWith(CommandMessages.receipt(committed(), 0).value) {
                (get("result") as tools.jackson.databind.node.ObjectNode).remove("format")
            }
            CommandMessages.committedOf(omittedFormat).result.format.assert().isEqualTo(CommandResult.FORMAT)

            val stringHigherFormat = receiptWith(CommandMessages.receipt(committed(), 0).value) {
                (get("result") as tools.jackson.databind.node.ObjectNode).put("format", "2")
            }
            assertThrows<tools.jackson.core.JacksonException> {
                CommandMessages.committedOf(stringHigherFormat)
            }
        }

    private fun receiptWith(
        bytes: ByteArray,
        mutate: tools.jackson.databind.node.ObjectNode.() -> Unit,
    ): Envelope {
        val env = EnvelopeCodec.decode(bytes)
        val payload = (env.payload as tools.jackson.databind.node.ObjectNode).deepCopy().apply(mutate)
        return Envelope(env.kind, env.id, env.type, payload)
    }

    @Test
    fun `MessageEntries commands should reject higher wow-format or unknown wow-kind headers as undecodable`(): Unit =
        runBlocking {
            val partition = Partitioner.partitionOf(ref, PARTITIONS)
            val compatCommands = PREFIX + "wow.stock.commands.compat"
            topics.create(compatCommands, PARTITIONS)
            topics.send(
                compatCommands,
                listOf(
                    TopicMessage.of(
                        ref.toString(),
                        "not-json".toByteArray(),
                        headers = mapOf(EnvelopeHeaders.FORMAT to "2", EnvelopeHeaders.KIND to "command"),
                        partition = partition,
                    ),
                    TopicMessage.of(
                        ref.toString(),
                        ByteArray(0),
                        headers = mapOf(EnvelopeHeaders.FORMAT to "1", EnvelopeHeaders.KIND to "future-command"),
                        partition = partition,
                    ),
                ),
            )
            val entries = MessageEntries.commands(compatCommands, topics, PARTITIONS)
                .tail(partition, me.ahoo.wow.spi.transport.ReadPosition.First.of())
                .take(2)
                .toList()
            entries.forEach { entry ->
                UndecodableMessage.isUndecodable(entry).assert().isTrue()
                entry.stream.ref.assert().isEqualTo(ref)
            }
        }

    private companion object {
        const val PARTITIONS = 4
        const val COMMANDS = PREFIX + "wow.stock.commands"
        const val RECEIPTS = PREFIX + "wow.sales.receipts"
    }
}
