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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CommandValidator
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.RefusingLater
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.HeldLog
import me.ahoo.wow.runtime.wait.RemoteOwner
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.transport.EnvelopeCodec
import org.junit.jupiter.api.Test

/**
 * #11058 at the command topic's intake: a command whose owner did not answer in time is read again, and its validators
 * refuse it by now, while the owner decides it still. Its saga gets the receipt of its commit, never a rejection it
 * would undo that commit for.
 */
class IntakeUnsettledRetryTest : CommandIntakeFixtures() {
    private val log = InMemoryEventLog()
    private val held = HeldLog(log)
    private val owner = RemoteOwner(Executor(Kernel(held)))

    private fun intake(validator: CommandValidator = RefusingLater(Reserve::class.java)) = CommandIntake(
        STOCK,
        listOf(stock.model),
        RemoteOwner.coordinatorOf("stock-1", Executor(Kernel(log)), owner),
        SourceTopics(topics, PREFIX, topics, intake = true),
        admissionOf(
            creations = CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log)),
            validators = listOf(validator),
        ),
    )

    private fun wire(requestId: String, ref: AggregateRef): CommandWire = ClusterCodec.wire(
        "stock.item.Reserve",
        Command("c-$requestId", requestId, ref, Reserve(1), causation = Causation("root", "root")),
        ReplyTo(SALES, "OrderSaga.onOrderPlaced", ORDER.ref(TENANT, "o-1"), 1, committed = true),
        actingTenant = TENANT,
    )

    private fun receipts(): List<Any> =
        topics.messages(RECEIPTS).map { CommandMessages.receiptOf(EnvelopeCodec.decode(it.value)) }

    @Test
    fun `a creation without an id refused while its first attempt is in flight sends the receipt of its commit`(): Unit =
        runBlocking {
            val intake = intake()
            val creating = wire("r-new", ITEM.unassigned(TENANT))
            runCatching { intake.execute(creating, null) }.exceptionOrNull().assert().isNotNull()
            held.reached.await()
            receipts().assert().isEmpty()

            val again = async(Dispatchers.Default) { intake.execute(creating, null) }
            eventually { again.isCompleted || owner.received.size == 2 }
            held.gate.complete(Unit)
            again.await()

            val receipt = receipts().single()
            receipt.assert().describedAs(receipt.toString()).isInstanceOf(CommandReceipt.Committed::class.java)
            receipt as CommandReceipt.Committed<*>
            receipt.result.duplicate.assert().isTrue()
            receipt.ref.assert().isEqualTo(owner.received.first().ref)
            stock.decided.assert().containsExactly("c-r-new")
            (0 until log.partitions).sumOf { log.head(it) ?: 0L }.assert().isEqualTo(1L)
        }

    @Test
    fun `an invalid command is refused each time it is read, beside one in flight`(): Unit = runBlocking {
        val intake = intake { if (it.ref.id == "i-2") listOf(RefusingLater.VIOLATION) else emptyList() }
        runCatching { intake.execute(wire("r-1", ITEM.ref(TENANT, "i-1")), null) }
            .exceptionOrNull().assert().isNotNull()
        held.reached.await()
        repeat(2) { intake.execute(wire("r-2", ITEM.ref(TENANT, "i-2")), null) }
        held.gate.complete(Unit)

        receipts().map { (it as CommandReceipt.Rejected<*>).error.code }.assert()
            .containsExactly(FrameworkCodes.COMMAND_INVALID, FrameworkCodes.COMMAND_INVALID)
        owner.received.map { it.ref.id }.assert().containsExactly("i-1")
    }
}
