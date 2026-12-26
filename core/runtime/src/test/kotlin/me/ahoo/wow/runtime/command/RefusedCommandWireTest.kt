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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.lifecycle.TransferSpace
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.kernel.AggregateIds
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.admission.UnprovenRefusalException
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.runtime.cluster.CallerWire
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.committed
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.runtime.wait.rejectedResult
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.WaitContext
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #8089: a command record whose fields the types it is built into refuse is the sender's mistake, refused and settled
 * by the intake, never thrown to be retried and then parked with the aggregate's later commands behind it.
 */
class RefusedCommandWireTest {
    private val cart = cartModel()
    private val log = InMemoryEventLog()
    private val origin = Origin(SHOP_SERVICE, "node-0")
    private val signalled = CopyOnWriteArrayList<WaitSignal>()
    private val coordinator = WaitCoordinator(
        Executor(Kernel(log)),
        WaitRegistry(),
        SubscriptionDirectory.NONE,
        SignalSender { _, signal, _ -> signalled += signal },
        Origin(SHOP_SERVICE, "node-1"),
        WaitOptions(),
        clock = clockOf { NOW },
    )
    private val topics = InMemoryTopics(1)
    private val sourceTopics = SourceTopics(topics, "", topics, intake = true)
    private val intake = CommandIntake(
        SHOP,
        listOf(cart),
        coordinator,
        sourceTopics,
        admissionOf(),
        clock = clockOf { NOW },
    )
    private val command = Command("c-1", "r-1", CART.ref(TENANT, "alice"), AddItems(listOf("apple")))
    private val wire: CommandWire = ClusterCodec.wire(
        "shop.cart.AddItems",
        command,
        ReplyTo("sales", "OrderSaga.onOrderPlaced", CART.ref(TENANT, "order-1"), 1),
    )
    private val wait = WaitContext("w-1", origin, listOf(Hop.committed(SHOP)), NOW + 1_000)

    private fun receipts() = topics.messages(sourceTopics.receiptsOf("sales"))

    @Test
    fun `a record with a blank command id is settled, answering nothing it could not key`(): Unit = runBlocking {
        LoggedEvents.of<CommandIntake>().use { logged ->
            intake.execute(wire.copyWith(id = ""), wait, LogPosition(0, 8)).assert().isEqualTo(HandledEntry.UNRECORDED)

            // One line, naming where the record is and the blank field, and no value of the record.
            logged.messages.single().assert().isEqualTo(
                "Settling the command record at offset 7 of partition 0 of wow.shop.commands with nothing answered: " +
                    "its id is blank, refused as wow.command.malformed.",
            )
        }
        signalled.assert().isEmpty()
        receipts().assert().isEmpty()
        log.findByRequestId(command.ref, command.requestId).assert().isNull()
        // Settled, not thrown: the aggregate's next command is executed.
        intake.execute(wire, null)
        log.findByRequestId(command.ref, command.requestId).committed()!!.version.assert().isEqualTo(1)
    }

    @Test
    fun `a record with a blank id and a command type the context lacks is settled the same way`(): Unit =
        runBlocking {
            // Answered on main as unhandled, its result and receipt could not be built: it threw, and parked.
            intake.execute(wire.copyWith(id = "", type = "shop.cart.Unknown"), wait).assert()
                .isEqualTo(HandledEntry.UNRECORDED)

            signalled.assert().isEmpty()
            receipts().assert().isEmpty()
        }

    @Test
    fun `a blank request id alone is refused to its wait and sender, neither of which holds it`(): Unit =
        runBlocking {
            intake.execute(wire.copyWith(requestId = " "), wait).assert().isEqualTo(HandledEntry.UNRECORDED)

            val error = signalled.single().result.error!!
            error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            error.message.assert().isEqualTo("A command needs a request id.")
            CommandMessages.rejectedOf(EnvelopeCodec.decode(receipts().single().value)).error.code.assert()
                .isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            log.findByRequestId(command.ref, " ").assert().isNull()
        }

    @Test
    fun `a negative expected version is refused to its wait and sender as malformed, committing nothing`(): Unit =
        runBlocking {
            intake.execute(wire.copyWith(expectedVersion = -1), wait).assert().isEqualTo(HandledEntry.UNRECORDED)

            val result = signalled.single().result
            result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            result.error!!.message.assert().isEqualTo("An expected version is never negative.")
            val receipt = CommandMessages.rejectedOf(EnvelopeCodec.decode(receipts().single().value))
            receipt.error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            log.findByRequestId(command.ref, command.requestId).assert().isNull()
        }

    @Test
    fun `a caller its own type refuses is refused as malformed, a rule neither the codec nor admission states`(): Unit =
        runBlocking {
            // The caller's subject is blank: Caller's own rule, which nothing on the intake's path restates.
            val badCaller = wire.copyWith(caller = CallerWire(tenantId = TENANT, subject = " "))
            // With replyTo set, an unproven ACCEPTED refusal throws rather than sending a final rejection receipt.
            runCatching { intake.execute(badCaller, wait) }.exceptionOrNull()
                .assert().isInstanceOf(UnprovenRefusalException::class.java)
            receipts().assert().isEmpty()
            // Without replyTo (as caller records travel), it is refused cleanly at ACCEPTED to its wait.
            intake.execute(badCaller.copyWith(replyTo = null), wait)
                .assert().isEqualTo(HandledEntry.UNRECORDED)

            val error = signalled.single().result.error!!
            error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
            error.message.assert().isEqualTo("A caller's subject, when present, is not blank.")
            log.findByRequestId(command.ref, command.requestId).assert().isNull()
        }

    @Test
    fun `a trailing-dot command type is refused as unhandled instead of throwing on function name`(): Unit = runBlocking {
        listOf("shop.cart.", ".", "shop.cart.   ").forEach { trailing ->
            signalled.clear()
            intake.execute(wire.copyWith(type = trailing), wait).assert().isEqualTo(HandledEntry.UNRECORDED)

            val result = signalled.single().result
            result.status.assert().isEqualTo(CommandResult.Status.REJECTED)
            result.function.name.assert().isEqualTo(trailing)
            result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
        }
        receipts().assert().hasSize(3)
        // EventStreamRecord.rejectedResult also handles a trailing-dot commandType without throwing.
        val stream = EventStreamRecord(
            ref = command.ref,
            version = 1,
            commandId = "c-trail",
            requestId = "r-trail",
            commandType = "shop.cart.",
            scope = Scope.NONE,
            commitTime = NOW,
            events = listOf(EventRecord("shop.cart.ItemAdded", 1, "{}")),
        )
        stream.rejectedResult(Rejection("shop.cart.declined", "declined"), NOW).function.name.assert()
            .isEqualTo("shop.cart.")
        // Settled, not thrown: the aggregate's next valid command still executes.
        intake.execute(wire, null)
        log.findByRequestId(command.ref, command.requestId).committed()!!.version.assert().isEqualTo(1)
    }

    @Test
    fun `a command body containing a NUL character is refused as malformed before reaching the log`(): Unit =
        runBlocking {
            val nulValue = ClusterCodec.wire(
                "shop.cart.AddItems",
                Command("c-nul-val", "r-nul-val", command.ref, AddItems(listOf("bad\u0000item"))),
                wire.replyTo,
            )
            val nulKeyBody = WowJson.mapper.createObjectNode().apply {
                putArray("items").add("ok")
                put("k\u0000", 1)
            }
            val nulKey = wire.copyWith(id = "c-nul-key", requestId = "r-nul-key", body = nulKeyBody)

            listOf(nulValue, nulKey).forEach { bad ->
                signalled.clear()
                intake.execute(bad, wait).assert().isEqualTo(HandledEntry.UNRECORDED)
                val error = signalled.single().result.error!!
                error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
                error.message.assert().contains("\\u0000")
                log.findByRequestId(bad.ref, bad.requestId).assert().isNull()
            }
            receipts().assert().hasSize(2)
            // Settled, not thrown: the aggregate's next valid command executes.
            intake.execute(wire, null)
            log.findByRequestId(command.ref, command.requestId).committed()!!.version.assert().isEqualTo(1)
        }

    @Test
    fun `oversized request, tenant, scope, and transfer ids on intake records are refused as malformed`(): Unit =
        runBlocking {
            val long = "x".repeat(AggregateIds.MAX_LENGTH + 1)
            val transferOwner = ClusterCodec.wire(
                Lifecycle.TRANSFER_OWNER,
                Command("c-owner", "r-owner", command.ref, TransferOwner(long)),
                wire.replyTo,
            )
            val transferSpace = ClusterCodec.wire(
                Lifecycle.TRANSFER_SPACE,
                Command("c-space", "r-space", command.ref, TransferSpace(long)),
                wire.replyTo,
            )
            val cases = listOf(
                wire.copyWith(id = "c-req", requestId = long),
                wire.copyWith(id = "c-tenant", requestId = "r-tenant", ref = CART.ref(long, "alice")),
                wire.copyWith(id = "c-scope-o", requestId = "r-scope-o", scope = Scope(ownerId = long)),
                wire.copyWith(id = "c-scope-s", requestId = "r-scope-s", scope = Scope(spaceId = long)),
                transferOwner,
                transferSpace,
            )
            cases.forEach { bad ->
                signalled.clear()
                intake.execute(bad, wait).assert().isEqualTo(HandledEntry.UNRECORDED)
                val error = signalled.single().result.error!!
                error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
                log.findByRequestId(bad.ref, bad.requestId).assert().isNull()
            }
            receipts().assert().hasSize(cases.size)
            // Unassigned creation with valid ids is still admitted and assigned an id.
            val creation = wire.copyWith(id = "c-create", requestId = "r-create", ref = CART.unassigned(TENANT))
            intake.execute(creation, null).assert().isEqualTo(HandledEntry.NOTHING)
            log.findByRequestId(CART, TENANT, "r-create").committed()!!.version.assert().isEqualTo(1)
        }

    private companion object {
        const val NOW = 1_000_000L
    }
}
