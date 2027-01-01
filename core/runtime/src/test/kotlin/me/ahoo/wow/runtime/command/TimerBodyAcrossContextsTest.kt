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
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.timer.ContextTimerFirer
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerOutcomes
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test

/**
 * #7303 for a schedule across contexts: a timer of the sales context set for the stock's `Reserve` holds sales' stored
 * copy of the stock's command. When it falls due it is sent to the stock's command topic like any command, and the
 * stock's intake, the owner of the command type, refuses a property its `Reserve` does not declare, as its ports do.
 * A timer of a context's own command reads its stored body as the context reads its events (`TimerCommandValidationTest`).
 */
class TimerBodyAcrossContextsTest : CommandIntakeFixtures() {
    private val sales = WaitCoordinator(
        Executor(Kernel(InMemoryEventLog())),
        WaitRegistry(),
        SubscriptionDirectory.NONE,
        SignalSender.NONE,
        Origin(SALES_SERVICE, "sales-1"),
        WaitOptions(),
    )
    private val firer = ContextTimerFirer(listOf(orderModel()), sales, admissionOf(), sender)

    @Test
    fun `a schedule for another context's command with a property it does not declare is refused at its intake`(): Unit =
        runBlocking {
            val node = stockNode().also { it.start() }
            val item = ITEM.ref(TENANT, "i-timer")
            val timer = Timer(
                id = "t-gift",
                owner = ORDER.ref(TENANT, "o-timer"),
                key = "reserve",
                version = 1,
                partition = 0,
                rule = ScheduleRule.At(0),
                dueAt = 0,
                target = item,
                commandType = "stock.item.Reserve",
                body = """{"quantity":1,"giftNote":"for you"}""",
                sourceRequestId = "req-t-gift",
                sourceAppendId = "append-1",
            )

            firer.fire(timer).assert().isEqualTo(TimerOutcomes.SENT)

            // Settled as the sender's mistake: never decided, the aggregate not parked, its later commands executed.
            val later = reserve("c-timer-later", 1, item = "i-timer")
            eventually { later.id in stock.decided }
            stock.decided.assert().containsExactly(later.id)
            (stockBackends.backends(STOCK).ledger.parked(INTAKE, item) != null).assert().isFalse()
            eventually { checkpoint(node, item) == 2L }
        }
}
