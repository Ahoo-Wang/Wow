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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.Unaddressed
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration.Companion.seconds

/**
 * What the intake refuses or parks: a technical failure parked at the command's offset, command and aggregate types the
 * context does not know, a body its command type does not read, and messages that hold no command.
 */
class CommandIntakeRefusalsTest : CommandIntakeFixtures() {
    @Test
    fun `a technical failure should park the aggregate at the command's offset until it is retried`(): Unit =
        runBlocking {
            val node = stockNode().also { it.start() }
            val broken = reserve("c-broken", BREAKING, item = "i-b")
            val after = reserve("c-after", 1, item = "i-b")
            val elsewhere = reserve("c-elsewhere", 1, item = "i-e")
            val ledger = stockBackends.backends(STOCK).ledger
            eventually { ledger.parked(INTAKE, broken.ref) != null }
            val parked = ledger.parked(INTAKE, broken.ref)!!
            parked.fromPosition.assert().isEqualTo(0L)
            // Its cause by its class alone: the message of a decide function's failure may carry values (#6796).
            parked.reason.assert()
                .contains(UnsupportedOperationException::class.java.name)
                .doesNotContain("unreachable")
            eventually { elsewhere.id in stock.decided }
            // The parked aggregate's later command waits; the checkpoint passes both.
            val end = topics.offsets(COMMANDS, Partitioner.partitionOf(broken.ref, PARTITIONS)).end
            eventually { checkpoint(node, broken.ref) == end }
            stock.decided.assert().doesNotContain(broken.id, after.id)
            stock.broken = false
            node.context(STOCK).intake!!.retry(CommandIntake.NAME, broken.ref).assert().isEqualTo(RetryOutcome.RESOLVED)
            stock.decided.assert().contains(broken.id, after.id)
            (ledger.parked(INTAKE, broken.ref) != null).assert().isFalse()
            // A command of the aggregate after the retry runs as any other.
            val later = reserve("c-later", 1, item = "i-b")
            eventually { later.id in stock.decided }
        }

    @Test
    fun `a command held behind a parked one should have its wait told at once, and run once that one is retried`():
        Unit = runBlocking {
        // #7324: only the parked command's wait was told; a command held behind it waited out its timeout.
        val node = stockNode().also { it.start() }
        val broken = reserve("c-park", BREAKING, item = "i-h")
        val ledger = stockBackends.backends(STOCK).ledger
        eventually { ledger.parked(INTAKE, broken.ref) != null }
        val held = Command("c-held", "r-c-held", broken.ref, Reserve(1))
        val hops = listOf(Hop.committed(STOCK))
        val waiting = node.waits.register("w-held", hops, held.id)!!
        val origin = node.context(STOCK).coordinator.origin
        val wait = WaitContext("w-held", origin, hops, System.currentTimeMillis() + 30_000)
        val partition = Partitioner.partitionOf(held.ref, PARTITIONS)
        topics.send(COMMANDS, CommandMessages.command(ClusterCodec.wire(stock.model, held), partition, wait))

        val told = withTimeout(10.seconds) { waiting.results.receive() }
        told.status.assert().isEqualTo(CommandResult.Status.FAILED)
        told.error!!.code.assert().isEqualTo(ResultCodes.SUBSCRIPTION_PARKED)
        told.error!!.message.assert().contains("held behind")
        stock.decided.assert().doesNotContain(held.id)
        // It runs once the parked command is retried, as the answer said.
        stock.broken = false
        node.context(STOCK).intake!!.retry(CommandIntake.NAME, broken.ref).assert().isEqualTo(RetryOutcome.RESOLVED)
        stock.decided.assert().contains(broken.id, held.id)
    }

    @Test
    fun `a command type the context does not know should be rejected, not park its aggregate`(): Unit =
        runBlocking {
            // Review X-5: a sender's mistake is its rejection; the aggregate it names takes its later commands.
            val node = stockNode().also { it.start() }
            val unknown = Command("c-u", "r-c-u", ITEM.ref(TENANT, "i-u"), Reserve(1))
            val partition = Partitioner.partitionOf(unknown.ref, PARTITIONS)
            val replyTo = ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-u"), 1)
            val wire = ClusterCodec.wire("stock.item.Unknown", unknown, replyTo)
            topics.send(COMMANDS, CommandMessages.command(wire, partition))
            val later = reserve("c-u-later", 1, item = "i-u")
            eventually { later.id in stock.decided }
            val ledger = stockBackends.backends(STOCK).ledger
            (ledger.parked(INTAKE, unknown.ref) != null).assert().isFalse()
            eventually { checkpoint(node, unknown.ref) == 2L }
            val rejected = CommandMessages.rejectedOf(EnvelopeCodec.decode(topics.messages(RECEIPTS).single().value))
            rejected.commandId.assert().isEqualTo("c-u")
            rejected.commandType.assert().isEqualTo("stock.item.Unknown")
            rejected.ref.assert().isEqualTo(unknown.ref)
            rejected.error.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
            rejected.error.message.assert().contains("no command type stock.item.Unknown")
            rejected.executionId.ref.assert().isEqualTo(ORDER.ref(TENANT, "o-u"))
        }

    @Test
    fun `a command that names no aggregate and creates none should be refused without replyTo, or park with replyTo`():
        Unit = runBlocking {
        // #7494 + #11185: a non-creation naming no aggregate has no lane to prove whether an earlier attempt committed.
        // Without replyTo (not server-owned), it is refused cleanly at ACCEPTED; with replyTo, it parks rather than
        // sending an unproven final rejection receipt.
        val node = stockNode().also { it.start() }
        val nameless = Command("c-n", "r-c-n", ITEM.unassigned(TENANT), DeleteAggregate())
        val lane = ITEM.ref(TENANT, "(none):r-c-n")
        val hops = listOf(Hop.committed(STOCK))
        val waiting = node.waits.register("w-n", hops, nameless.id)!!
        val wait = WaitContext("w-n", node.context(STOCK).coordinator.origin, hops, System.currentTimeMillis() + 30_000)
        val wire = ClusterCodec.wire(Lifecycle.DELETE_AGGREGATE, nameless)
        topics.send(COMMANDS, CommandMessages.command(wire, Partitioner.partitionOf(lane, PARTITIONS), wait))
        val told = withTimeout(10.seconds) { waiting.results.receive() }
        told.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        told.hop.assert().isEqualTo(Hop.accepted(STOCK))
        told.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        told.error!!.message.assert().isEqualTo("${Lifecycle.DELETE_AGGREGATE} needs an aggregate id.")
        eventually { checkpoint(node, lane) == 1L }
        (stockBackends.backends(STOCK).ledger.parked(INTAKE, lane) != null).assert().isFalse()

        val sagaNameless = Command("c-n-saga", "r-c-n-saga", ITEM.unassigned(TENANT), DeleteAggregate())
        val sagaLane = ITEM.ref(TENANT, "(none):r-c-n-saga")
        val replyTo = ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-n"), 1)
        val sagaWire = ClusterCodec.wire(Lifecycle.DELETE_AGGREGATE, sagaNameless, replyTo)
        topics.send(COMMANDS, CommandMessages.command(sagaWire, Partitioner.partitionOf(sagaLane, PARTITIONS)))
        eventually { stockBackends.backends(STOCK).ledger.parked(INTAKE, sagaLane) != null }
        topics.messages(RECEIPTS).assert().isEmpty()
    }

    @Unaddressed
    class ClearItem

    @Test
    fun `an @Unaddressed command without an id on the topic should say to send it over the HTTP port`(): Unit =
        runBlocking {
            // #7998: an @Unaddressed command's transformer runs on the service's HTTP port, not on a command topic.
            val model = aggregate<ItemState>(STOCK, "item") {
                initial { ItemState() }
                decide<Reserve>(Creation.ALLOWED) { _, body -> Decision.events(Reserved(body.quantity)) }
                decide<Restock> { _, body -> Decision.events(Reserved(-body.quantity)) }
                aggregateId<Restock> { it.item }
                decide<ClearItem> { _, _ -> Decision.events(Reserved(0)) }
                evolve<Reserved> { reserved += it.quantity }
            }
            val base = stockManifest()
            val manifest = base.copyWith(
                contexts = base.contexts.map { ctx ->
                    ctx.copyWith(
                        aggregates = ctx.aggregates.map { agg ->
                            agg.copyWith(
                                commands = agg.commands + CommandManifest(
                                    "ClearItem",
                                    schema = Manifest.schemaRef(ClearItem::class.java.name),
                                ),
                            )
                        },
                    )
                },
            )
            val node = stockNode(models = listOf(model), manifest = manifest).also { it.start() }
            val unaddressed = Command("c-unaddr", "r-c-unaddr", ITEM.unassigned(TENANT), ClearItem())
            val lane = ITEM.ref(TENANT, "(none):r-c-unaddr")
            val hops = listOf(Hop.committed(STOCK))
            val waiting = node.waits.register("w-unaddr", hops, unaddressed.id)!!
            val wait = WaitContext(
                "w-unaddr",
                node.context(STOCK).coordinator.origin,
                hops,
                System.currentTimeMillis() + 30_000,
            )
            val wire = ClusterCodec.wire("stock.item.ClearItem", unaddressed)
            topics.send(COMMANDS, CommandMessages.command(wire, Partitioner.partitionOf(lane, PARTITIONS), wait))
            val rejected = withTimeout(10.seconds) { waiting.results.receive() }
            rejected.commandId.assert().isEqualTo("c-unaddr")
            rejected.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            rejected.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            rejected.error!!.message.assert()
                .contains("stock.item.ClearItem needs an aggregate id")
                .contains("HTTP port")
                .contains("transformer")
            eventually { checkpoint(node, lane) == 1L }
            (stockBackends.backends(STOCK).ledger.parked(INTAKE, lane) != null).assert().isFalse()
        }

    @Test
    fun `a body with a property its command lacks should be rejected, neither committed nor parked`(): Unit =
        runBlocking {
            // #7303: a sender on a newer contract gives a property this release's Reserve does not have yet.
            val node = stockNode().also { it.start() }
            val newer = Command("c-gift", "r-c-gift", ITEM.ref(TENANT, "i-g"), Reserve(1))
            val partition = Partitioner.partitionOf(newer.ref, PARTITIONS)
            val replyTo = ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-g"), 1)
            val wire = ClusterCodec.wire("stock.item.Reserve", newer, replyTo)
                .let { it.copyWith(body = ClusterCodec.mapper.readTree("""{"quantity":1,"giftNote":"for you"}""")) }
            topics.send(COMMANDS, CommandMessages.command(wire, partition))
            val later = reserve("c-g-later", 1, item = "i-g")
            eventually { later.id in stock.decided }
            stock.decided.assert().doesNotContain(newer.id)
            (stockBackends.backends(STOCK).ledger.parked(INTAKE, newer.ref) != null).assert().isFalse()
            eventually { checkpoint(node, newer.ref) == 2L }
            val rejected = CommandMessages.rejectedOf(EnvelopeCodec.decode(topics.messages(RECEIPTS).single().value))
            rejected.commandId.assert().isEqualTo("c-gift")
            rejected.error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            rejected.error.violations.single().path.assert().isEqualTo("giftNote")
            rejected.error.violations.single().code.assert().isEqualTo("unknown-property")
        }

    @Test
    fun `an aggregate type the context does not know should be rejected without a receipt when none is asked`(): Unit =
        runBlocking {
            val node = stockNode().also { it.start() }
            val ref = AggregateRef(AggregateType(STOCK, "shelf"), TENANT, "s-1")
            val partition = Partitioner.partitionOf(ref, PARTITIONS)
            val wire = ClusterCodec.wire(
                "stock.shelf.Reserve",
                Command("c-s", "r-c-s", ref, Reserve(1)),
            )
            topics.send(COMMANDS, CommandMessages.command(wire, partition))
            eventually { checkpoint(node, ref) == 1L }
            (stockBackends.backends(STOCK).ledger.parked(INTAKE, ref) != null).assert().isFalse()
            topics.messages(RECEIPTS).assert().isEmpty()
        }

    @Test
    fun `a saga's command of a type the other context does not know yet should come back as its rejection`(): Unit =
        runBlocking {
            // Review X-5: the sales service has a newer stock contract, which names the reservation ReserveV2.
            val stockNode = stockNode().also { it.start() }
            val sales = salesNode(peer = peer(renamed(stockManifest(), "Reserve", "ReserveV2"))).also { it.start() }
            sales.place("o-v2", 1).status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            // The saga's @OnRejected handler takes the rejection and cancels the order.
            eventually { cancelled.size == 1 }
            val rejected = rejections.single()
            rejected.commandType.assert().isEqualTo("stock.item.ReserveV2")
            rejected.error.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
            rejected.ref.assert().isEqualTo(ITEM.ref(TENANT, "o-v2"))
            stock.decided.assert().isEmpty()
            // The stock item is not parked: its later commands are executed.
            val item = ITEM.ref(TENANT, "o-v2")
            (stockBackends.backends(STOCK).ledger.parked(INTAKE, item) != null).assert().isFalse()
            val later = reserve("c-v2-later", 1, item = "o-v2")
            eventually { later.id in stock.decided }
            eventually { checkpoint(stockNode, item) == 2L }
        }

    @Test
    fun `a message of an aggregate that holds no command should park the aggregate there`(): Unit = runBlocking {
        // Review A3-14: an undecodable command is not dropped silently.
        val node = stockNode().also { it.start() }
        val ref = ITEM.ref(TENANT, "i-garbled")
        val partition = Partitioner.partitionOf(ref, PARTITIONS)
        topics.send(COMMANDS, TopicMessage.of(ref.toString(), "not an envelope".toByteArray(), partition = partition))
        val after = reserve("c-after-garbled", 1, item = "i-garbled")
        val ledger = stockBackends.backends(STOCK).ledger
        eventually { ledger.parked(INTAKE, ref) != null }
        ledger.parked(INTAKE, ref)!!.reason.assert().isEqualTo(
            "me.ahoo.wow.runtime.subscription.UndecodableEntryException: not decodable by this version; caused by " +
                "tools.jackson.core.exc.StreamReadException: malformed json at line 1 column 1",
        )
        eventually { checkpoint(node, ref) == topics.offsets(COMMANDS, partition).end }
        stock.decided.assert().doesNotContain(after.id)
        // Skipped by an operator, the aggregate takes its commands again.
        node.context(STOCK).intake!!.skip(CommandIntake.NAME, ref).assert().isTrue()
        val later = reserve("c-later-garbled", 1, item = "i-garbled")
        eventually { later.id in stock.decided }
    }

    /**
     * #7676: a caller's request whose `relayed` is `null`, or whose `target` names a blank tenant, as a producer might
     * write it, does not decode: it parks its aggregate as an undecodable message, as any other, and the aggregate's
     * later command is held behind it once the checkpoint passes it. Neither is read as unmarked or as no target.
     */
    @Test
    fun `a caller's request whose relayed is null, or whose target names a blank tenant, should park its aggregate, its later command held`(): Unit =
        runBlocking {
            val node = stockNode().also { it.start() }
            val ledger = stockBackends.backends(STOCK).ledger
            val clerk = Caller.of(TENANT, Scope("clerk"), "clerk")
            mapOf<String, Pair<(ObjectNode) -> Unit, String>>(
                "i-null-relayed" to Pair(
                    { it.putNull("relayed") },
                    "tools.jackson.databind.exc.InvalidNullException: cannot read 'relayed' as boolean",
                ),
                "i-blank-target" to Pair(
                    { it.putObject("target").put("tenantId", "").putNull("scope") },
                    "tools.jackson.databind.exc.ValueInstantiationException: unreadable 'target'; caused by " +
                        "java.lang.IllegalArgumentException",
                ),
            ).forEach { (item, case) -> parksUndecodable(node, ledger, clerk, item, case.first, case.second) }
        }

    /** Sends [item]'s request, its payload reshaped by [shape], and holds that it parks its aggregate for [cause]. */
    private suspend fun parksUndecodable(
        node: ServiceNode,
        ledger: FailureLedger,
        clerk: Caller,
        item: String,
        shape: (ObjectNode) -> Unit,
        cause: String,
    ) {
        val ref = ITEM.ref(TENANT, item)
        val partition = Partitioner.partitionOf(ref, PARTITIONS)
        val written = Command("c-$item", "r-c-$item", ref, Reserve(1), caller = clerk)
        val message = CommandMessages.command(ClusterCodec.wire(stock.model, written), partition)
        val tree = ClusterCodec.mapper.readTree(message.value) as ObjectNode
        shape(tree["payload"] as ObjectNode)
        val value = ClusterCodec.mapper.writeValueAsBytes(tree)
        topics.send(COMMANDS, TopicMessage.of(message.key, value, message.headers, partition))
        val after = reserve("c-after-$item", 1, item = item)
        eventually { ledger.parked(INTAKE, ref) != null }
        ledger.parked(INTAKE, ref)!!.reason.assert().isEqualTo(
            "me.ahoo.wow.runtime.subscription.UndecodableEntryException: not decodable by this version; " +
                "caused by $cause",
        )
        // The checkpoint passes the later command only once it is settled: held behind the parked one.
        eventually { checkpoint(node, ref) == topics.offsets(COMMANDS, partition).end }
        stock.decided.assert().doesNotContain(after.id)
    }

    /** #8545: an `assigned` that is `null` is not read as unmarked: the request parks its aggregate, as any other. */
    @Test
    fun `a request whose assigned is null should park its aggregate, its later command held`(): Unit = runBlocking {
        val node = stockNode().also { it.start() }
        parksUndecodable(
            node,
            stockBackends.backends(STOCK).ledger,
            Caller.of(TENANT, Scope("clerk"), "clerk"),
            "i-null-assigned",
            { it.putNull("assigned") },
            "tools.jackson.databind.exc.InvalidNullException: cannot read 'assigned' as boolean",
        )
    }

    @Test
    fun `a message that names no aggregate and holds no command should be passed over, parking nothing`(): Unit =
        runBlocking {
            val node = stockNode().also { it.start() }
            val ref = ITEM.ref(TENANT, "i-after-keyless")
            val partition = Partitioner.partitionOf(ref, PARTITIONS)
            topics.send(
                COMMANDS,
                TopicMessage.of("no aggregate", "not an envelope".toByteArray(), partition = partition)
            )
            val after = reserve("c-after-keyless", 1, item = "i-after-keyless")
            eventually { after.id in stock.decided }
            (stockBackends.backends(STOCK).ledger.parked(INTAKE, ref) != null).assert().isFalse()
            node.context(STOCK).intake.assert().isNotNull()
        }

    @Test
    fun `an intake refusal warns with code and identity without logging the error message`(): Unit = runBlocking {
        val marker = "MARKER-INTAKE-REFUSE-6611"
        val node = stockNode(
            admission = me.ahoo.wow.runtime.node.AdmissionPlugins(
                validators = listOf(
                    me.ahoo.wow.runtime.admission.CommandValidator {
                        listOf(me.ahoo.wow.api.result.Violation("quantity", "invalid", "Secret: $marker"))
                    },
                ),
            ),
        ).also { it.start() }
        val ref = ITEM.ref(TENANT, "i-refuse-log")
        val partition = Partitioner.partitionOf(ref, PARTITIONS)
        val wire = ClusterCodec.wire(
            "stock.item.Reserve",
            Command("c-refuse-log", "r-c-refuse-log", ref, Reserve(1)),
        )
        val logger = LoggerFactory.getLogger(CommandIntake::class.java) as Logger
        val previous = logger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            topics.send(COMMANDS, CommandMessages.command(wire, partition))
            eventually { checkpoint(node, ref) == 1L }
        } finally {
            logger.detachAppender(appender)
            logger.level = previous
        }
        val warn = appender.list.filter { it.level == Level.WARN && "c-refuse-log" in it.formattedMessage }
        warn.assert().hasSize(1)
        warn.single().formattedMessage.assert()
            .contains("wow.command.invalid", "$ref")
            .doesNotContain(marker)
    }
}
