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

package me.ahoo.wow.kernel

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test

/**
 * A voided request ([EventLog.voidRequest]) never commits: the kernel answers [FrameworkCodes.COMMAND_REQUEST_VOIDED] to the
 * attempt whose append meets the void, giving its holds up, and to every later attempt of the request (#8491).
 */
class KernelVoidedRequestTest {
    data class Register(val name: String)
    data class Registered(val name: String)

    class User(val id: String) {
        var name: String? = null
    }

    /** How many decisions ran: a voided request found before deciding runs none. */
    private var decided = 0

    private val model = aggregate<User>("test", "user") {
        initial { User(it.id) }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            decided++
            if (reserve(NAMES, body.name)) {
                Decision.events(Registered(body.name))
            } else {
                Decision.reject("taken", body.name)
            }
        }
        evolve<Registered> { name = it.name }
    }
    private val reservations = InMemoryReservationStore()
    private val memory = InMemoryEventLog(partitions = 1)
    private val ref = model.type.ref("t", "u-1")

    private fun register(requestId: String, name: String = "ahoo") =
        Command("c-$requestId-${++sequence}", requestId, ref, Register(name))

    private var sequence = 0

    private suspend fun reservation(name: String) =
        ReservationScope(model.type, "t", NAMES).let { reservations.read(it, it.digestOf(name)) }

    private fun CommandOutcome.code(): String = (this as CommandOutcome.Rejected).rejection.code

    /** A log on which the request is voided as its append is sent: a takeover meeting the append in flight. */
    private class VoidingLog(private val delegate: EventLog) : EventLog by delegate {
        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            delegate.voidRequest(stream.ref, stream.requestId, null)
            return delegate.append(stream, transport)
        }
    }

    @Test
    fun `an append that meets a void is answered COMMAND_REQUEST_VOIDED, its holds given up and nothing committed`() = runTest {
        val kernel = Kernel(VoidingLog(memory), reservations = reservations)

        val outcome = kernel.execute(model, register("r-1"))

        outcome.code().assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
        (outcome as CommandOutcome.Rejected).rejection.message.assert().contains("r-1").contains("new request id")
        reservation("ahoo").assert().isNull()
        memory.read(ref).toList().assert().isEmpty()
    }

    @Test
    fun `every later attempt of a voided request is answered COMMAND_REQUEST_VOIDED, before it decides`() = runTest {
        memory.voidRequest(ref, "r-1", null)
        val kernel = Kernel(memory, reservations = reservations, options = KernelOptions(recentRequests = 0))

        kernel.execute(model, register("r-1")).code().assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
        kernel.execute(model, register("r-1")).code().assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)

        decided.assert().isEqualTo(0)
        reservation("ahoo").assert().isNull()
        // Another request of the same command commits: only the voided request id is spent.
        kernel.execute(model, register("r-2")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    @Test
    fun `a conflict whose request was voided is answered COMMAND_REQUEST_VOIDED, not decided again`() = runTest {
        val cart = cartModel.type.ref("tenant", "cart-1")
        // Another writer commits the version, and the request is voided, before this append lands, on a backend that
        // compares the version first: the append answers the conflict, and the request key holds the void. A pure
        // decide with recent requests looks nothing up before it decides again: only the conflict's lookup tells.
        var appends = 0
        val racing = object : EventLog by memory {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                if (stream.requestId != "voided") return memory.append(stream, transport)
                appends++
                memory.append(stream.copyWith(commandId = "other-$appends", requestId = "other-$appends"))
                memory.voidRequest(stream.ref, stream.requestId, null)
                return AppendOutcome.Conflict.of(stream.version)
            }
        }
        val kernel = Kernel(racing, options = KernelOptions(recentRequests = 256))
        kernel.execute(cartModel, Command("create", "create", cart, CreateCart("alice")))

        kernel.execute(cartModel, Command("add", "voided", cart, AddItem("a", 1)))
            .code().assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)

        appends.assert().isEqualTo(1)
        memory.findByRequestId(cart, "voided").assert().isEqualTo(RequestLookup.Voided.of(null))
    }

    @Test
    fun `a batch member that meets a void is answered COMMAND_REQUEST_VOIDED, and the aggregate's next one runs again`() =
        runTest {
            val cart = cartModel.type.ref("tenant", "cart-1")
            val kernel = Kernel(memory, options = KernelOptions(recentRequests = 256))
            kernel.execute(cartModel, Command("create", "create", cart, CreateCart("alice")))
            memory.voidRequest(cart, "voided", null)

            val outcomes = kernel.executeBatch(
                cartModel,
                listOf(
                    QueuedCommand(Command("a", "voided", cart, AddItem("a", 1))),
                    QueuedCommand(Command("b", "next", cart, AddItem("b", 1))),
                ),
            )

            ((outcomes[0] as BatchOutcome.Done).outcome).code().assert().isEqualTo(
                FrameworkCodes.COMMAND_REQUEST_VOIDED
            )
            outcomes[1].assert().isEqualTo(BatchOutcome.Again)
            memory.read(cart).toList().size.assert().isEqualTo(1)
        }

    @Test
    fun `a pure decide on a voided request that refuses, changes nothing or fails to append is answered voided`() =
        runTest {
            val cart = cartModel.type.ref("tenant", "cart-2")
            val kernel = Kernel(memory, options = KernelOptions(recentRequests = 256))
            kernel.execute(cartModel, Command("create", "create", cart, CreateCart("alice")))
            // Nothing to clear: unchanged, which never meets the request key, so the request is looked up.
            memory.voidRequest(cart, "unchanged", null)
            kernel.execute(cartModel, Command("clear", "unchanged", cart, ClearCart("again")))
                .code().assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
            listOf("a", "b").forEach { kernel.execute(cartModel, Command("add-$it", "add-$it", cart, AddItem(it, 1))) }
            // A full cart refuses a third product, writing nothing.
            memory.voidRequest(cart, "refused", null)
            kernel.execute(cartModel, Command("add-c", "refused", cart, AddItem("c", 1)))
                .code().assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)

            // An append that wrote nothing is answered as the request's lookup answers it.
            val unreachable = object : EventLog by memory {
                override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                    memory.voidRequest(stream.ref, stream.requestId, null)
                    return AppendOutcome.Unwritable.of(IllegalStateException("The store was not reached."))
                }
            }
            Kernel(unreachable, options = KernelOptions(recentRequests = 256))
                .execute(cartModel, Command("add-d", "failed", cart, AddItem("a", 1)))
                .code().assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_VOIDED)
        }

    @Test
    fun `an append that meets a void is observed as one the store refused`() = runTest {
        val observed = mutableListOf<ObservedOutcome>()
        val observer = object : Observer {
            override fun appending(stream: EventStreamRecord): Observation = object : Observation {
                override fun outcome(outcome: ObservedOutcome) {
                    observed += outcome
                }
            }
        }
        Kernel(VoidingLog(memory), reservations = reservations, observer = observer).execute(model, register("r-1"))
        observed.assert().containsExactly(ObservedOutcome.REJECTED)
    }

    private companion object {
        const val NAMES = "names"
    }
}
