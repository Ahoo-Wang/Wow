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

import kotlinx.coroutines.flow.toList
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.cluster.JavaRestock
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import tools.jackson.databind.exc.InvalidNullException
import kotlin.time.Duration.Companion.seconds

/**
 * A timer's command stored before its Java record took a primitive (#7760): its context reads it as it reads a stored
 * event, so its firing fails on every Jackson minor, and the timer is retried, then parked, its outcome naming the
 * failure and the property. An operator skips it, or retries it once the command's class reads the stored body (the property boxed or
 * nullable).
 */
class LeftOutPrimitiveTimerTest : TimerRunnerFixtures() {
    data class Restocked(val sku: String)

    /** The command as a later release declares it, its quantity boxed: a body without one reads. */
    data class BoxedRestock(val sku: String, val quantity: Int? = null)

    class Stock

    private val stock = AggregateType(SHOP, "stock")
    private val target: AggregateRef = stock.ref(TENANT, "s-1")
    private val log = InMemoryEventLog()

    private val primitive = aggregate<Stock>(SHOP, "stock") {
        initial { Stock() }
        decide<JavaRestock>(Creation.ALLOWED) { _, body -> Decision.events(Restocked(body.sku())) }
        evolve<Restocked> { }
    }

    private val boxed = aggregate<Stock>(SHOP, "stock") {
        initial { Stock() }
        decide<BoxedRestock>(Creation.ALLOWED, name = "$stock.JavaRestock") { _, body ->
            Decision.events(Restocked(body.sku))
        }
        evolve<Restocked> { }
    }

    private fun firerOf(model: AggregateModel<*>): ContextTimerFirer {
        val registry = WaitRegistry()
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            registry,
            SubscriptionDirectory.NONE,
            LocalSignalSender("node-1", registry),
            Origin(SHOP_SERVICE, "node-1"),
            WaitOptions(),
            // On the loop's dispatcher, as the runner is: a command run on a thread of its own would leave the test's
            // virtual time to wait for it.
            executionContext = loopContext,
        )
        return ContextTimerFirer(listOf(model), coordinator, admissionOf())
    }

    /** The timer an order keeps, its command stored as the release before the primitive wrote it. */
    private fun restock(): Timer = Timer(
        id = "${order("o-1")}#restock@1",
        owner = order("o-1"),
        key = "restock",
        version = 1,
        partition = 0,
        rule = ScheduleRule.At(clock.millis()),
        dueAt = clock.millis(),
        target = target,
        commandType = "$stock.JavaRestock",
        body = """{"sku":"s-1"}""",
        sourceRequestId = "req-1",
        sourceAppendId = "append-1",
    )

    private suspend fun restocked(): Timer = checkNotNull(store.find(order("o-1"), "restock"))

    @Test
    fun `a timer's stored command that leaves out a primitive is retried, then parked, and skipped by an operator`(): Unit =
        runTimerTest {
            store.put(restock())
            val runner = TimerRunner(SHOP, store, ledger, firerOf(primitive), loop(maxAttempts = 2))
                .also { runners += it }
            runner.startPartition(0)
            awaitUntil { restocked().attempts == 1 }
            restocked().status.assert().isEqualTo(TimerStatus.PENDING)
            val reason = "${InvalidNullException::class.java.name}: cannot read 'quantity' as int"
            restocked().outcome.assert().isEqualTo(reason)
            clock.advance(1.seconds)
            awaitUntil { restocked().status == TimerStatus.PARKED }
            awaitUntil { ledger.parked(SubscriptionId(SHOP, TimerOptions.PARKED_SUBSCRIPTION), target) != null }
            log.read(target).toList().assert().isEmpty()

            runner.skip(target).assert().isEqualTo(1)
            restocked().status.assert().isEqualTo(TimerStatus.CANCELLED)
            restocked().outcome.assert().isEqualTo(TimerOutcomes.SKIPPED)
            log.read(target).toList().assert().isEmpty()
        }

    @Test
    fun `a parked one an operator retries once the command's class reads the stored body is sent`(): Unit =
        runTimerTest {
            store.put(restock())
            val before = TimerRunner(SHOP, store, ledger, firerOf(primitive), loop(maxAttempts = 1))
                .also { runners += it }
            before.startPartition(0)
            awaitUntil { restocked().status == TimerStatus.PARKED }
            before.stop()

            // The release that boxes the quantity reads the stored body without one.
            val after = TimerRunner(SHOP, store, ledger, firerOf(boxed), loop()).also { runners += it }
            after.startPartition(0)
            after.retry(target, parkingId = null).assert().isEqualTo(1)
            awaitUntil { restocked().status == TimerStatus.FIRED }
            restocked().outcome.assert().isEqualTo(TimerOutcomes.COMMITTED)
            log.read(target).toList().size.assert().isEqualTo(1)
        }
}
