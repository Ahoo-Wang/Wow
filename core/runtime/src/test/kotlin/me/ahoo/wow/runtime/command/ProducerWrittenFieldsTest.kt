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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.RetryParked
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.cluster.intakeGroup
import me.ahoo.wow.runtime.ledger.LedgerPublishing
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.TopicMessage
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration.Companion.milliseconds

/**
 * #8133, D521 ①: every field of a command record a producer that writes the topic can write blank or malformed, on the
 * command branch and on the ledger branch (`wow.ledger.*`). For each, the topic's read does not throw (another
 * aggregate of the record's partition is decided after it), the intake neither stalls the partition nor parks the
 * lane unless the record is undecodable, and the row states the answer.
 */
class ProducerWrittenFieldsTest : CommandIntakeFixtures() {
    /** What the intake does with a record. */
    enum class Answer {
        /** Undecodable (D518): parked by its key at its offset, its waiter and sender not answered. */
        PARKED,

        /** Refused with nothing answered, its id blank (D516 ③): one WARN line, the lane going on. */
        SETTLED,

        /** Refused and settled: its receipt is sent to its saga, the lane going on. */
        REFUSED,

        /** Refused at ACCEPTED with replyTo set: parked as unproven without sending a final rejection receipt. */
        UNPROVEN,

        /** Decided, as any command. */
        ACCEPTED,
    }

    /** A producer's edit of the record's [path] (dot-separated) to [value], answered [command] and [ledger]. */
    class Field(val path: String, val value: String, val command: Answer, val ledger: Answer) {
        override fun toString(): String = "$path=$value"
    }

    @ParameterizedTest(name = "command branch: {0}")
    @MethodSource("fields")
    fun `a command record a producer wrote so is answered as its row states, its partition and lane going on`(
        field: Field,
    ): Unit = runBlocking {
        stockNode().also { it.start() }
        val ref = ITEM.ref(TENANT, "i-field")
        val wire = ClusterCodec.wire(
            "stock.item.Reserve",
            Command(
                "c-field",
                "r-field",
                ref,
                Reserve(1),
                causation = Causation("root", "cause"),
                operator = Operator("alice", TENANT),
            ),
            ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-field"), 1),
        )
        val logged = LoggedEvents.of<CommandIntake>()
        logged.use {
            send(wire, field)
            assertPartitionReadOn(ref)
            assertAnswered(field.command, ref, wire.id, logged) { wire.id in stock.decided }
        }
        if (field.command != Answer.PARKED && field.command != Answer.UNPROVEN) {
            // Its lane goes on: the aggregate's next command is decided.
            val next = reserve("c-next", 1, item = ref.id)
            eventually { next.id in stock.decided }
        }
    }

    @ParameterizedTest(name = "ledger branch: {0}")
    @MethodSource("fields")
    fun `a ledger record a producer wrote so is answered as its row states, its partition and lane going on`(
        field: Field,
    ): Unit = runBlocking {
        stockNode().also { it.start() }
        val parked = ITEM.ref(TENANT, "i-ledger-field")
        val wire = ledgerWire("l-field", parked)
        val logged = LoggedEvents.of<CommandIntake>()
        logged.use {
            send(wire, field)
            assertPartitionReadOn(wire.ref)
            assertAnswered(field.ledger, wire.ref, wire.id, logged) { false }
        }
        if (field.ledger != Answer.PARKED) {
            // Its lane goes on: the lane's next record is answered.
            send(ledgerWire("l-next", parked))
            eventually { "l-next" in receiptIds() }
        }
    }

    /**
     * D521 ①, condition 2: a record of a reply that cannot name its execution, which `main` decided and then parked at
     * its receipt, is undecodable: a retry of its entry reads it again and parks it again, never throwing, and a skip
     * frees its aggregate, as for any undecodable record (#8141).
     */
    @Test
    fun `a retry of a record whose reply names no execution parks it again, and a skip frees its aggregate`(): Unit =
        runBlocking {
            val node = stockNode().also { it.start() }
            val ref = ITEM.ref(TENANT, "i-reply-ops")
            val wire = ClusterCodec.wire(
                "stock.item.Reserve",
                Command("c-reply-ops", "r-reply-ops", ref, Reserve(1)),
                ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-reply-ops"), 1),
            )
            send(wire, Field("replyTo.version", "0", Answer.PARKED, Answer.PARKED))
            val held = reserve("c-held-reply", 1, item = ref.id)
            val ledger = stockBackends.backends(STOCK).ledger
            eventually { ledger.parked(INTAKE, ref) != null }
            // The held command waits behind the parking only once read past it: the checkpoint at the end says it was.
            val partition = Partitioner.partitionOf(ref, PARTITIONS)
            eventually { checkpoint(node, ref) == topics.offsets(COMMANDS, partition).end }
            val intake = node.context(STOCK).intake!!
            intake.retry(CommandIntake.NAME, ref).assert().isEqualTo(RetryOutcome.PARKED)
            (ledger.parked(INTAKE, ref) != null).assert().isTrue()
            intake.skip(CommandIntake.NAME, ref).assert().isTrue()
            val later = reserve("c-later-reply", 1, item = ref.id)
            eventually { later.id in stock.decided }
            stock.decided.assert().doesNotContain(wire.id, held.id)
            receiptIds().assert().isEmpty()
        }

    /**
     * D521 ①, "can answer worse than `main`": an ops record whose action `main` ran, its reply naming no execution, is
     * undecodable (D518): its ledger lane is parked by its key, and its action is not run.
     */
    @Test
    fun `an ops ledger record whose reply names no execution parks its lane, its action not run`(): Unit = runBlocking {
        stockNode().also { it.start() }
        val broken = reserve("c-broken-ops", BREAKING, item = "i-broken-ops")
        val ledger = stockBackends.backends(STOCK).ledger
        eventually { ledger.parked(INTAKE, broken.ref) != null }
        stock.broken = false
        val wire = ledgerWire("l-ops", broken.ref, source = Ledger.OPS_CONTEXT)
        send(wire, Field("replyTo.version", "0", Answer.PARKED, Answer.PARKED))
        assertPartitionReadOn(wire.ref)
        LoggedEvents.of<CommandIntake>().use { logged ->
            assertAnswered(Answer.PARKED, wire.ref, wire.id, logged) { false }
        }
        (ledger.parked(INTAKE, broken.ref) != null).assert().isTrue()
        stock.decided.assert().doesNotContain(broken.id)
    }

    /**
     * D521 ①, "can answer worse than `main`": the ledger-only intake, which passes over every record but the ledger's,
     * parks a command record whose reply names no execution by its key, as it parks any undecodable record (#8141).
     */
    @Test
    fun `the ledger-only intake parks a command record whose reply names no execution by its key`(): Unit =
        runBlocking {
            stockNode(
                intake = false,
                options = fastNodeOptions().copyWith(ledger = LedgerPublishing(interval = 20.milliseconds)),
            ).also { it.start() }
            // It starts at the end of its topic: ask until it answers, each ask a new record.
            var asks = 0
            eventually {
                send(ledgerWire("l-probe-${++asks}", ITEM.ref(TENANT, "i-probe")))
                receiptIds().isNotEmpty()
            }
            val ref = ITEM.ref(TENANT, "i-ledger-only")
            val wire = ClusterCodec.wire(
                "stock.item.Reserve",
                Command("c-ledger-only", "r-ledger-only", ref, Reserve(1)),
                ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-ledger-only"), 1),
            )
            send(wire, Field("replyTo.version", "0", Answer.PARKED, Answer.PARKED))
            val ledger = stockBackends.backends(STOCK).ledger
            val lane = SubscriptionId(STOCK, CommandIntake.LEDGER_NAME)
            eventually { ledger.parked(lane, ref) != null }
            ledger.parked(lane, ref)!!.reason.assert().startsWith(
                "me.ahoo.wow.runtime.subscription.UndecodableEntryException: not decodable by this version; ",
            )
            // Its partition's read goes on: a ledger record of that partition, sent after it, is answered.
            val partition = Partitioner.partitionOf(ref, PARTITIONS)
            val after = generateSequence(0) { it + 1 }
                .map { ledgerWire("l-after-$it", ITEM.ref(TENANT, "i-after-$it")) }
                .first { Partitioner.partitionOf(it.ref, PARTITIONS) == partition }
            send(after)
            eventually { after.id in receiptIds() }
        }

    /** Another aggregate's command in [ref]'s partition, sent after the record, is decided: the read went on. */
    private suspend fun assertPartitionReadOn(ref: AggregateRef) {
        val partition = Partitioner.partitionOf(ref, PARTITIONS)
        val other = generateSequence(0) { it + 1 }.map { "i-other-$it" }
            .first { Partitioner.partitionOf(ITEM.ref(TENANT, it), PARTITIONS) == partition }
        val command = reserve("c-other", 1, item = other)
        eventually { command.id in stock.decided }
    }

    private suspend fun assertAnswered(
        answer: Answer,
        lane: AggregateRef,
        id: String,
        logged: LoggedEvents,
        decided: () -> Boolean,
    ) {
        val ledger = stockBackends.backends(STOCK).ledger
        val partition = Partitioner.partitionOf(lane, PARTITIONS)
        when (answer) {
            Answer.PARKED -> {
                eventually { ledger.parked(INTAKE, lane) != null }
                // The cause is the decode's (Jackson's, wrapping what a type refused) or the entry's stream's.
                ledger.parked(INTAKE, lane)!!.reason.assert().startsWith(
                    "me.ahoo.wow.runtime.subscription.UndecodableEntryException: not decodable by this version; " +
                        "caused by ",
                )
                receiptIds().assert().isEmpty()
                // Undecodable: never decided.
                decided().assert().isFalse()
            }

            Answer.SETTLED -> {
                eventually { checkpointOf(partition) == topics.offsets(COMMANDS, partition).end }
                logged.messages.filter { it.startsWith("Settling") }.assert().hasSize(1)
                receiptIds().assert().isEmpty()
            }

            Answer.REFUSED -> eventually { id in receiptIds() }

            Answer.UNPROVEN -> {
                eventually { ledger.parked(INTAKE, lane) != null }
                ledger.parked(INTAKE, lane)!!.reason.assert().contains("UnprovenRefusalException")
                receiptIds().assert().isEmpty()
                decided().assert().isFalse()
            }

            Answer.ACCEPTED -> eventually { decided() }
        }
        if (answer != Answer.PARKED && answer != Answer.UNPROVEN) {
            (ledger.parked(INTAKE, lane) != null).assert().isFalse()
            decided().assert().isEqualTo(answer == Answer.ACCEPTED)
        }
    }

    private suspend fun checkpointOf(partition: Int): Long =
        stockBackends.backends(STOCK).checkpoints.loadCheckpoint(
            CheckpointGroup.of(nodes.single().context(STOCK).group.let { intakeGroup(it.service, it.name) }),
            CommandIntake.NAME,
            partition,
        )?.position ?: 0L

    private fun receiptIds(): List<String> =
        topics.messages(RECEIPTS).map { CommandMessages.rejectedOf(EnvelopeCodec.decode(it.value)).commandId }

    /** A `wow.ledger.RetryParked` of [parked] from the saga of [source]: refused unless [source] is the ops context. */
    private fun ledgerWire(id: String, parked: AggregateRef, source: String = SALES): CommandWire {
        val entry = AggregateType(source, "parked").ref(TENANT, "entry-1")
        return CommandWire(
            type = Ledger.RETRY_PARKED,
            id = id,
            requestId = id,
            ref = Ledger.targetOf(STOCK, Ledger.parkedId(STOCK_SERVICE, STOCK, CommandIntake.NAME, parked)),
            body = ClusterCodec.mapper.valueToTree(RetryParked.of(CommandIntake.NAME, parked)),
            causation = Causation("root-$id", "$entry@2"),
            operator = Operator("alice", TENANT),
            replyTo = ReplyTo(source, "OpsSaga.onParked", entry, 2),
        )
    }

    /** Sends [wire]'s record with [field] written into its payload, keyed and partitioned by its lane. */
    private suspend fun send(wire: CommandWire, field: Field? = null) {
        val at = Partitioner.partitionOf(wire.ref, PARTITIONS)
        val message = CommandMessages.command(wire, at)
        val tree = ClusterCodec.mapper.readTree(message.value) as ObjectNode
        field?.let {
            written(
                tree["payload"] as ObjectNode,
                it.path.split('.'),
                ClusterCodec.mapper.readTree(it.value)
            )
        }
        topics.send(
            COMMANDS,
            TopicMessage.of(message.key, ClusterCodec.mapper.writeValueAsBytes(tree), message.headers, at)
        )
    }

    private fun written(node: ObjectNode, path: List<String>, value: JsonNode) {
        if (path.size == 1) {
            node.set(path.single(), value)
            return
        }
        val child = node[path.first()] as? ObjectNode ?: node.putObject(path.first())
        written(child, path.drop(1), value)
    }

    companion object {
        private val P = Answer.PARKED
        private val S = Answer.SETTLED
        private val R = Answer.REFUSED
        private val U = Answer.UNPROVEN
        private val A = Answer.ACCEPTED

        /**
         * Every field of the record, by its JSON path. A field the types the record decodes into refuse is parked
         * (D518); one `Command` or its caller refuses, refused (D516); a blank id, settled (D516 ③); a blank acting
         * tenant names none, so its ref's counts, as on `main` (`TenantPolicy.tenantOf`). On the ledger
         * branch, which builds no `Command`, a field it does not read is answered as `main` answers the record: the
         * ledger's refusal of a sender that is not ops.
         */
        @JvmStatic
        fun fields(): List<Arguments> = listOf(
            Field("id", "\"\"", S, S),
            Field("requestId", "\"\"", R, R),
            Field("type", "\"\"", P, P),
            Field("ref.type.context", "\"\"", P, P),
            Field("ref.type.name", "\"\"", P, P),
            Field("ref.tenantId", "\"\"", P, P),
            Field("ref.id", "\"\"", P, P),
            Field("body", "\"not an object\"", R, R),
            Field("expectedVersion", "-1", R, R),
            Field("scope.ownerId", "\"\"", P, P),
            Field("scope.spaceId", "\"\"", P, P),
            Field("headers", """{"": "x"}""", A, R),
            Field("causation.correlationId", "\"\"", P, P),
            Field("causation.causationId", "\"\"", P, P),
            Field("operator.id", "\"\"", P, P),
            Field("operator.tenantId", "\"\"", P, P),
            Field("replyTo.context", "\"\"", P, P),
            Field("replyTo.context", "\"sales.x\"", P, P),
            Field("replyTo.context", "\"sales:x\"", P, P),
            Field("replyTo.context", "\"sales%x\"", P, P),
            Field("replyTo.subscription", "\"\"", P, P),
            Field("replyTo.version", "0", P, P),
            Field("replyTo.ref.id", "\"\"", P, P),
            Field("caller", """{"tenantId": " "}""", U, R),
            Field("caller", """{"tenantId": "t", "subject": " "}""", U, R),
            Field("actingTenant", "\"\"", A, R),
            Field("target.tenantId", "\"\"", P, P),
            Field("relayed", "\"not a boolean\"", P, P),
        ).map { Arguments.of(it) }
    }
}
