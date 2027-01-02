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
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerEntry
import me.ahoo.wow.api.ledger.MarkParkedRecoverable
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.ledger.RetryParked
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.ledger.LedgerPublishing
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.transport.TopicMessage
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * #8133: a refused ledger command (`wow.ledger.*`) whose record has a blank id is settled as a refused command record
 * of a blank id is on the command branch (D516 ③): one WARN line, nothing answered, its ledger lane going on. On `main`
 * its receipt could not be built, the lane was retried and then parked, and the lane's later records waited behind it.
 */
class LedgerBlankIdTest : CommandIntakeFixtures() {
    private val parkedItem = ITEM.ref(TENANT, "i-ledger")
    private val target = Ledger.targetOf(STOCK, Ledger.parkedId(STOCK_SERVICE, STOCK, CommandIntake.NAME, parkedItem))
    private val partition = Partitioner.partitionOf(target, PARTITIONS)

    @Test
    fun `a refused ledger record with a blank id is settled with one WARN line, and its lane's next record is answered`():
        Unit = runBlocking {
        stockNode().also { it.start() }
        assertSettled()
    }

    @Test
    fun `the ledger-only intake settles a refused ledger record with a blank id the same way`(): Unit = runBlocking {
        val node = stockNode(
            intake = false,
            options = fastNodeOptions().copyWith(ledger = LedgerPublishing(interval = 20.milliseconds)),
        ).also { it.start() }
        node.context(STOCK).intake.assert().isNotNull()
        // It starts at the end of its topic: ask until it answers, each ask a new record.
        var asks = 0
        eventually {
            send(ledgerWire("l-probe-${++asks}"))
            receiptIds().isNotEmpty()
        }
        assertSettled()
    }

    /** Condition 3: the accepted path is as on `main`; the blank id only goes into what the action publishes. */
    @Test
    fun `an accepted ledger record with a blank id runs its action, as on main`(): Unit = runBlocking {
        stockNode().also { it.start() }
        val broken = reserve("c-broken-ledger", BREAKING, item = "i-broken-ledger")
        val ledger = stockBackends.backends(STOCK).ledger
        eventually { ledger.parked(INTAKE, broken.ref) != null }
        val parkingId = ledger.parked(INTAKE, broken.ref)!!.parkingId
        stock.broken = false
        LoggedEvents.of<CommandIntake>().use { logged ->
            send(ledgerWire("l-accepted", Ledger.OPS_CONTEXT, broken.ref, parkingId)) { it.put("id", "") }
            eventually { ledger.parked(INTAKE, broken.ref) == null }
            stock.decided.assert().contains(broken.id)
            logged.messages.filter { it.startsWith("Settling") }.assert().isEmpty()
        }
        receiptIds().assert().isEmpty()
    }

    @Test
    fun `an accepted non-resolving ledger mark with a blank id publishes with request version answering without throwing`():
        Unit = runBlocking {
        val opsCommands = PREFIX + "wow.ops.commands"
        topics.create(opsCommands, PARTITIONS)
        stockNode(
            options = fastNodeOptions().copyWith(ledger = LedgerPublishing(interval = 1.hours)),
        ).also { it.start() }
        val broken = reserve("c-broken-mark", BREAKING, item = "i-broken-mark")
        val ledger = stockBackends.backends(STOCK).ledger
        eventually { ledger.parked(INTAKE, broken.ref) != null }
        val parkingId = ledger.parked(INTAKE, broken.ref)!!.parkingId
        val entry = AggregateType(Ledger.OPS_CONTEXT, "parked").ref(TENANT, "entry-1")
        val mark = MarkParkedRecoverable.of(CommandIntake.NAME, broken.ref, parkingId, Recoverable.UNRECOVERABLE)
        val wire = CommandWire(
            type = Ledger.MARK_PARKED_RECOVERABLE,
            id = "l-mark",
            requestId = "l-mark",
            ref = Ledger.targetOf(STOCK, Ledger.parkedId(STOCK_SERVICE, STOCK, CommandIntake.NAME, broken.ref)),
            body = ClusterCodec.mapper.valueToTree(mark),
            causation = Causation("root-mark", "$entry@4"),
            replyTo = ReplyTo(Ledger.OPS_CONTEXT, "OpsSaga.onParked", entry, 4, partition = 0),
        )
        send(wire) { it.put("id", "") }
        eventually { ledger.parked(INTAKE, broken.ref)?.recoverable == Recoverable.UNRECOVERABLE }
        eventually {
            topics.messages(opsCommands).any { msg ->
                val cmd = CommandMessages.commandOf(EnvelopeCodec.decode(msg.value))
                cmd.type == "ops.parked.RecordParked" &&
                    ClusterCodec.mapper.treeToValue(cmd.body[Ledger.ENTRY], LedgerEntry::class.java).let {
                        it.aggregate.id == "i-broken-mark" && it.recoverable == "unrecoverable" && it.answering == "4"
                    }
            }
        }
        (ledger.parked(INTAKE, wire.ref) != null).assert().isFalse()
    }

    /**
     * A refused record of a blank id, then a refused record of the same lane: the first is settled with the WARN line
     * and answers no one, the second is answered with its receipt, and the lane is never parked.
     */
    private suspend fun assertSettled() {
        val answered = receiptIds().size
        val offset = topics.offsets(COMMANDS, partition).end
        LoggedEvents.of<CommandIntake>().use { logged ->
            send(ledgerWire("l-blank")) { it.put("id", "") }
            send(ledgerWire("l-after"))
            eventually { "l-after" in receiptIds() }
            // A probe of the ledger-only intake's read may still be answered meanwhile.
            receiptIds().drop(answered).filterNot { it.startsWith("l-probe-") }.assert().containsExactly("l-after")
            logged.messages.filter { it.startsWith("Settling") }.assert().containsExactly(
                "Settling the command record at offset $offset of partition $partition of $COMMANDS with nothing " +
                    "answered: its id is blank, refused as ${FrameworkCodes.AUTH_FORBIDDEN}.",
            )
        }
        (stockBackends.backends(STOCK).ledger.parked(INTAKE, target) != null).assert().isFalse()
    }

    private fun receiptIds(): List<String> =
        topics.messages(RECEIPTS).map { CommandMessages.rejectedOf(EnvelopeCodec.decode(it.value)).commandId }

    /** A `wow.ledger.RetryParked` of [parked], from the saga of [source]: refused unless [source] is the ops context. */
    private fun ledgerWire(
        id: String,
        source: String = SALES,
        parked: AggregateRef = parkedItem,
        parkingId: String = "park-1",
    ): CommandWire {
        val entry = AggregateType(source, "parked").ref(TENANT, "entry-1")
        return CommandWire(
            type = Ledger.RETRY_PARKED,
            id = id,
            requestId = id,
            ref = Ledger.targetOf(STOCK, Ledger.parkedId(STOCK_SERVICE, STOCK, CommandIntake.NAME, parked)),
            body = ClusterCodec.mapper.valueToTree(RetryParked.of(CommandIntake.NAME, parked, parkingId)),
            causation = Causation("root-$id", "$entry@2"),
            replyTo = ReplyTo(source, "OpsSaga.onParked", entry, 2, partition = 0),
        )
    }

    /** Sends [wire]'s record, its payload edited by [edit], as a producer that writes the topic would. */
    private suspend fun send(wire: CommandWire, edit: (ObjectNode) -> Unit = {}) {
        val at = Partitioner.partitionOf(wire.ref, PARTITIONS)
        val message = CommandMessages.command(wire, PARTITIONS)
        val tree = ClusterCodec.mapper.readTree(message.value) as ObjectNode
        edit(tree["payload"] as ObjectNode)
        topics.send(
            COMMANDS,
            TopicMessage.of(message.key, ClusterCodec.mapper.writeValueAsBytes(tree), at, message.headers)
        )
    }
}
