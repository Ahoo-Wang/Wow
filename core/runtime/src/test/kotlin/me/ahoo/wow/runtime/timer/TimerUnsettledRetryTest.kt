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

package me.ahoo.wow.runtime.timer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.CommittedRequests
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.RefusingLater
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.HeldLog
import me.ahoo.wow.runtime.wait.RemoteOwner
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes
import org.junit.jupiter.api.Test

/**
 * #11058 for a timer's command: its target's owner did not answer in time, so its slot is fired again, and by now the
 * validators refuse the command, while the owner decides it still. The slot ends as the commit it makes, never as a
 * rejected command.
 */
class TimerUnsettledRetryTest {
    private val log = InMemoryEventLog()

    private fun timer(target: AggregateRef) = Timer(
        id = "t-add-${target.id}",
        owner = CART.ref(TENANT, "owner"),
        key = "key",
        version = 1,
        partition = 0,
        rule = ScheduleRule.At(0),
        dueAt = 0,
        target = target,
        commandType = "shop.cart.AddItems",
        body = """{"items":["apple"]}""",
        sourceRequestId = "req-1",
        sourceAppendId = "append-1",
    )

    @Test
    fun `a slot fired again while its command is in flight is duplicate for addressed and voided for id-less creation`():
        Unit = runBlocking {
        // Addressed timer command queues behind attempt 1 in the lane and returns DUPLICATE.
        val addressedHeld = HeldLog(log)
        val addressedOwner = RemoteOwner(Executor(Kernel(addressedHeld)))
        val addressedFirer = ContextTimerFirer(
            listOf(cartModel()),
            RemoteOwner.coordinatorOf("node-1", Executor(Kernel(log)), addressedOwner),
            admissionOf(
                CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log)),
                listOf(RefusingLater(AddItems::class.java)),
            ),
        )
        val addressedSlot = timer(CART.ref(TENANT, "alice"))
        runCatching { addressedFirer.fire(addressedSlot) }.exceptionOrNull().assert().isNotNull()
        addressedHeld.reached.await()

        val again = async(Dispatchers.Default) { addressedFirer.fire(addressedSlot) }
        eventually { again.isCompleted || addressedOwner.received.size == 2 }
        addressedHeld.gate.complete(Unit)

        again.await().assert().isEqualTo(TimerOutcomes.DUPLICATE)

        // Id-less creation voids the request atomically if it wins before attempt 1 appends.
        val creationHeld = HeldLog(log)
        val creationOwner = RemoteOwner(Executor(Kernel(creationHeld)))
        val creationFirer = ContextTimerFirer(
            listOf(cartModel()),
            RemoteOwner.coordinatorOf("node-1", Executor(Kernel(log)), creationOwner),
            admissionOf(
                CreationIds(IdGenerators.DEFAULT, CommittedRequests.of(log)),
                listOf(RefusingLater(AddItems::class.java)),
            ),
        )
        val creationSlot = timer(CART.unassigned(TENANT))
        runCatching { creationFirer.fire(creationSlot) }.exceptionOrNull().assert().isNotNull()
        creationHeld.reached.await()

        creationFirer.fire(creationSlot).assert().isEqualTo(TimerOutcomes.REJECTED)
        creationHeld.gate.complete(Unit)
        // Only the addressed slot committed; the voided creation wrote nothing.
        (0 until log.partitions).sumOf { log.head(it) ?: 0L }.assert().isEqualTo(1L)
    }
}
