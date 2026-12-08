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
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.WaitSignal
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.TickJob
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.admission.admissionOf
import me.ahoo.wow.runtime.binding.AddItems
import me.ahoo.wow.runtime.binding.CART
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.TENANT
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.clockOf
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.committed
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.wait.SignalSender
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.transport.EnvelopeCodec
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * #7909 on the command topic, executed by the intake directly: a record a producer wrote with a malformed schedule
 * header (a blank timer or key, a slot below 1) is a command no schedule sent. It is decided at once, with no due wait,
 * and settles as any other command: it never fails the build of the command, which the intake's subscription would
 * retry and then park, holding the aggregate's later commands.
 */
class MalformedScheduleHeadersTest {
    private val cart = cartModel()
    private val jobs = ScheduleJobModel.model(SHOP, listOf(ScheduleJob(JOB, ScheduleRule.Cron("0 0 3 * * *"))))
    private val log = InMemoryEventLog()
    private val signalled = CopyOnWriteArrayList<WaitSignal>()
    private val coordinator = WaitCoordinator(
        Executor(Kernel(log, clock = { NOW })),
        WaitRegistry(),
        SubscriptionDirectory.NONE,
        SignalSender { _, signal, _ -> signalled += signal },
        Origin(SHOP_SERVICE, "node-1", "node-1:9090"),
        WaitOptions(),
    )
    private val topics = InMemoryTopics(1)
    private val sourceTopics = SourceTopics(topics, "", topics, intake = true)
    private val intake = CommandIntake(
        SHOP,
        listOf(cart, jobs),
        coordinator,
        sourceTopics,
        admissionOf(),
        maxScheduleWait = 1.milliseconds,
        clock = clockOf { NOW },
    )

    /**
     * Well-formed, the slot is due an hour on, by the intake's clock and the kernel's: the intake waits a millisecond
     * for it, and the kernel then refuses it as not due, a failure out of the intake.
     */
    private val slot = ScheduleContext("timer-1", "release", 1, NOW + 3_600_000)

    private val malformed = listOf(
        ScheduleContext.TIMER to "",
        ScheduleContext.TIMER to " ",
        ScheduleContext.KEY to "",
        ScheduleContext.SLOT to "0",
        ScheduleContext.SLOT to "-1",
    )

    @Test
    fun `a command with a malformed schedule header is decided as a plain command, and the next one commits`(): Unit =
        runBlocking {
            val ref = CART.ref(TENANT, "alice")
            malformed.forEachIndexed { index, header ->
                val command = Command("c-$index", "r-$index", ref, AddItems(listOf("apple")))
                val wire = ClusterCodec.wire(cart, command).copyWith(headers = slot.headers() + header)
                intake.execute(wire, null)
                log.findByRequestId(
                    ref,
                    "r-$index"
                ).committed()!!.version.assert().describedAs("$header").isEqualTo(index + 1)
            }
            val next = Command("c-next", "r-next", ref, AddItems(listOf("pear")))
            intake.execute(ClusterCodec.wire(cart, next), null)
            log.findByRequestId(ref, "r-next").committed()!!.version.assert().isEqualTo(malformed.size + 1)
            // The same command read as scheduled is not decided before its slot is due: what the rows are not.
            val scheduled = Command("c-due", "r-due", ref, AddItems(listOf("plum")))
            runCatching { intake.execute(ClusterCodec.wire(cart, scheduled).copyWith(headers = slot.headers()), null) }
                .exceptionOrNull()?.message.assert().contains(FrameworkCodes.SCHEDULE_NOT_DUE)
            log.findByRequestId(ref, "r-due").assert().isNull()
        }

    @Test
    fun `a tick with a malformed schedule header is rejected as no schedule's, and settles`(): Unit = runBlocking {
        val ref = ScheduleJobModel.refOf(SHOP, JOB)
        val enable = Command("c-enable", "r-enable", ref, EnableJob(JOB))
        intake.execute(ClusterCodec.wire(jobs, enable), null)
        log.findByRequestId(ref, "r-enable").committed()!!.version.assert().isEqualTo(1)
        val tickSlot = ScheduleContext("timer-1", ScheduleJobs.TICK_KEY, 1, NOW)
        val replyTo = ReplyTo("sales", "OrderSaga.onOrderPlaced", CART.ref(TENANT, "order-1"), 1)
        malformed.forEachIndexed { index, header ->
            val tick = Command("c-tick-$index", "r-tick-$index", ref, TickJob())
            val wire = ClusterCodec.wire(ScheduleJobs.TICK_JOB, tick, replyTo)
                .copyWith(headers = tickSlot.headers() + header)
            intake.execute(wire, null)
            log.findByRequestId(ref, "r-tick-$index").assert().describedAs("$header").isNull()
        }
        val receipts = topics.messages(sourceTopics.receiptsOf("sales"))
            .map { CommandMessages.rejectedOf(EnvelopeCodec.decode(it.value)) }
        receipts.map { it.commandId }.assert().containsExactly(*malformed.indices.map { "c-tick-$it" }.toTypedArray())
        receipts.forEach {
            it.error.code.assert().describedAs(it.commandId).isEqualTo(FrameworkCodes.SCHEDULE_JOB_INVALID)
            it.error.message.assert().describedAs(it.commandId).isEqualTo("A tick is sent by the instance's schedule.")
        }
        // The instance takes its next command: a tick its schedule sent commits.
        val next = Command("c-tick-next", "r-tick-next", ref, TickJob())
        intake.execute(ClusterCodec.wire(jobs, next).copyWith(headers = tickSlot.headers()), null)
        log.findByRequestId(ref, "r-tick-next").committed()!!.version.assert().isEqualTo(2)
    }

    @Test
    fun `a scheduled command with due near Long MIN_VALUE executes immediately without stalling for maxScheduleWait`():
        Unit = runBlocking {
        // #8091: (Long.MIN_VALUE - NOW) overflows to a large positive Long; compare due <= now before subtracting.
        val longWaitIntake = CommandIntake(
            SHOP,
            listOf(cart, jobs),
            coordinator,
            sourceTopics,
            admissionOf(),
            maxScheduleWait = 30.seconds,
            clock = clockOf { NOW },
        )
        val ref = CART.ref(TENANT, "overflow")
        listOf(Long.MIN_VALUE, Long.MIN_VALUE + NOW - 1).forEachIndexed { index, due ->
            val past = ScheduleContext("timer-1", "release", index + 1L, due)
            val command = Command("c-min-$index", "r-min-$index", ref, AddItems(listOf("apple")))
            val wire = ClusterCodec.wire(cart, command).copyWith(headers = past.headers())
            withTimeout(1.seconds) {
                longWaitIntake.execute(wire, null)
            }
            log.findByRequestId(ref, "r-min-$index").committed()!!.version.assert().isEqualTo(index + 1)
        }
    }

    private companion object {
        const val NOW = 1_000_000L
        const val JOB = "nightly"
    }
}
