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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.lifecycle.AggregateDeleted
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.CancelSchedule
import me.ahoo.wow.api.schedule.ScheduleCancelled
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemorySnapshotStore
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.Timers
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Decision D198: a decide function's schedules are the system events `wow.schedule.ScheduleSet` and `wow.schedule.ScheduleCancelled`
 * committed with its events, in the same stream, or not at all; every aggregate decides the system commands
 * `wow.schedule.SetSchedule` and `wow.schedule.CancelSchedule`; the kernel keeps the rules beside the state, and a scheduled command
 * is not decided before its slot's due time.
 */
class KernelScheduleTest {
    data class Place(val refuse: Boolean = false)
    data class Pay(val alsoRemind: Boolean = false)
    data class Remind(val at: Long)
    data class Prepare(val at: Long)
    data class Report(val expression: String, val zone: String = ScheduleRule.UTC)
    data class ValidatedReport(val expression: String, val zone: String = ScheduleRule.UTC)
    data class CancelOrder(val reason: String)
    data class Notify(val text: String)
    data class Charge(val amount: BigDecimal, val rate: Double, val count: Long, val note: String)
    data class Placed(val at: Long)
    data object Paid

    class Order(val id: String) {
        var paid = false
    }

    private val decided = ArrayList<ScheduleContext?>()

    /** The time each decision of a [CancelOrder] read: its attempt's, which a commit would carry. */
    private val decidedAt = ArrayList<Long>()
    private val shipment = AggregateType("test", "shipment")
    private val model = aggregate<Order>("test", "order") {
        initial { Order(it.id) }
        decide<Place>(Creation.REQUIRED) { _, body ->
            schedule("pay-timeout", ScheduleRule.after(30.minutes), CancelOrder("unpaid"))
            if (body.refuse) Decision.reject("refused", "refused") else Decision.events(Placed(0))
        }
        decide<Pay> { _, body ->
            cancelSchedule("pay-timeout")
            if (body.alsoRemind) {
                schedule(
                    "remind",
                    ScheduleRule.at(Instant.ofEpochMilli(NOW + 5)),
                    Notify("paid"),
                    shipment.ref("t", "s-1")
                )
            }
            Decision.events(Paid)
        }
        decide<Remind> { _, body ->
            schedule("remind", ScheduleRule.At(body.at), CancelOrder("first"))
            schedule("remind", ScheduleRule.At(body.at + 1), CancelOrder("second"))
            schedule("gone", ScheduleRule.At(body.at), CancelOrder("gone"))
            cancelSchedule("gone")
            Decision.NoOp
        }
        decide<Prepare>(Creation.ALLOWED) { _, body ->
            schedule("prepare", ScheduleRule.At(body.at), CancelOrder("prepared"))
            Decision.NoOp
        }
        decide<Report> { _, body ->
            schedule(
                "report",
                ScheduleRule.cron(body.expression, body.zone),
                Notify("report"),
                shipment.ref("t", "s-1")
            )
            Decision.NoOp
        }
        decide<ValidatedReport> { _, body ->
            ScheduleRule.Cron.problem(body.expression, body.zone)?.let {
                return@decide Decision.reject("order.schedule.invalid", it)
            }
            schedule(
                "report",
                ScheduleRule.cron(body.expression, body.zone),
                Notify("report"),
                shipment.ref("t", "s-1"),
            )
            Decision.NoOp
        }
        decide<CancelOrder> { state, _ ->
            decided += command.schedule
            decidedAt += now
            if (state.paid) Decision.reject("order.paid", "paid") else Decision.NoOp
        }
        evolve<Placed> { }
        evolve<Paid> { paid = true }
        alias<CancelOrder>("test.order.Abort")
    }
    private val log = InMemoryEventLog(partitions = 1)
    private val names = CommandTypes { target, command ->
        if (target == shipment && command == Notify::class.java) "test.shipment.Notify" else null
    }
    private val now = AtomicLong(NOW)
    private val kernel = Kernel(log, clock = { now.get() }, commandTypes = names)
    private val codec = EventCodec()
    private val ref = model.type.ref("t", "o-1")
    private var sequence = 0

    private suspend fun send(
        body: Any,
        requestId: String = "r-${++sequence}",
        headers: Map<String, String> = emptyMap(),
        kernel: Kernel = this.kernel,
    ) = kernel.execute(model, Command("c-$requestId", requestId, ref, body, headers = headers))

    /**
     * A kernel on [log] whose clock reads [now] plus the test's virtual time, as a wall clock that follows the waits,
     * plus [skew]: a wall clock slewed or stepped back against them.
     */
    private fun TestScope.following(log: EventLog = this@KernelScheduleTest.log, skew: () -> Long = { 0L }) =
        Kernel(log, clock = { now.get() + testScheduler.currentTime + skew() }, commandTypes = names)

    private suspend fun streams(): List<EventStreamRecord> = log.read(ref).toList()

    private fun EventStreamRecord.decoded(): List<Any> = events.map { codec.decode(model, it) }

    @Test
    fun `a schedule commits as a system event after the command's events`(): Unit = runTest {
        val committed = send(Place()) as CommandOutcome.Committed
        committed.stream.events.map { it.name }.assert().containsExactly("test.order.Placed", Schedules.SCHEDULE_SET)
        committed.stream.decoded().last().assert().isEqualTo(
            ScheduleSet(
                key = "pay-timeout",
                rule = ScheduleRule.After(30.minutes.inWholeMilliseconds),
                target = ref,
                commandType = "test.order.CancelOrder",
                command = commandOf("reason" to "unpaid"),
            ),
        )
        committed.schedules.assert().isEqualTo(mapOf("pay-timeout" to ScheduleRule.After(1_800_000)))
        streams().single().assert().isEqualTo(committed.stream)
        // The stored event, byte for byte: the scheduled command is an object, not JSON in a string.
        committed.stream.events.last().body.assert().isEqualTo(
            """{"key":"pay-timeout","rule":{"type":"after","millis":1800000},""" +
                """"target":{"type":{"context":"test","name":"order"},"tenantId":"t","id":"o-1"},""" +
                """"commandType":"test.order.CancelOrder","command":{"reason":"unpaid"}}""",
        )
    }

    @Test
    fun `a scheduled command keeps its numbers exactly, and its timer sends the text the command is written as`(): Unit =
        runTest {
            val stream = (send(Place()) as CommandOutcome.Committed).stream
            val charge = Charge(BigDecimal("2.50"), 0.1, 9_007_199_254_740_993, "été \"x\"")
            val body = codec.commandBody(ref.type, "test.order.Charge", charge) { _, _ -> null }
            body.get("amount").decimalValue().assert().isEqualTo(BigDecimal("2.50"))
            val set = ScheduleSet("charge", ScheduleRule.After(1), ref, "test.order.Charge", body)
            val stored = WowJson.mapper.readValue(WowJson.mapper.writeValueAsString(set), ScheduleSet::class.java)
            stored.assert().isEqualTo(set)
            Timers.of(stream, stored, 4).body.assert().isEqualTo(WowJson.mapper.writeValueAsString(charge))
            // A command is written as an object; one written as anything else cannot be scheduled.
            assertThrownBy<Misuse.Argument> {
                codec.commandBody(ref.type, "test.order.Charge", "text") { _, _ -> null }
            }
        }

    @Test
    fun `a rejected command commits neither events nor schedules`(): Unit = runTest {
        send(Place(refuse = true)).assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        streams().assert().isEmpty()
    }

    @Test
    fun `an append that does not commit takes the schedules with it`(): Unit = runTest {
        val failing = object : EventLog by log {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                AppendOutcome.Unknown(IllegalStateException("down"))
        }
        Kernel(failing, clock = { NOW }).execute(model, Command("c-1", "r-1", ref, Place()))
            .assert().isInstanceOf(CommandOutcome.Unknown::class.java)
        streams().assert().isEmpty()
    }

    @Test
    fun `a cancel and a schedule of another aggregate type commit with the events`(): Unit = runTest {
        send(Place())
        val paid = send(Pay(alsoRemind = true)) as CommandOutcome.Committed
        paid.stream.decoded().assert().containsExactly(
            Paid,
            ScheduleCancelled("pay-timeout"),
            ScheduleSet(
                "remind",
                ScheduleRule.At(NOW + 5),
                shipment.ref("t", "s-1"),
                "test.shipment.Notify",
                commandOf("text" to "paid"),
            ),
        )
        paid.schedules.assert().isEqualTo(mapOf("remind" to ScheduleRule.At(NOW + 5)))
    }

    @Test
    fun `a decision that only schedules commits its schedule events, the last change of each key`(): Unit = runTest {
        send(Place())
        val reminded = send(Remind(at = NOW + 100)) as CommandOutcome.Committed
        reminded.stream.version.assert().isEqualTo(2)
        // `gone` was set and cancelled in the decision, and was not held before: nothing to cancel.
        reminded.stream.decoded().assert().containsExactly(
            ScheduleSet(
                "remind",
                ScheduleRule.At(NOW + 101),
                ref,
                "test.order.CancelOrder",
                commandOf("reason" to "second")
            ),
        )
        // The state is as it was: the next command decides on it.
        (send(Pay()) as CommandOutcome.Committed).stream.version.assert().isEqualTo(3)
        send(CancelOrder("late")).assert().isInstanceOf(CommandOutcome.Rejected::class.java)
    }

    /** Cron rules that cannot run, each with its reason: unreadable, in no time zone, naming no time that ever comes. */
    private val unrunnable = listOf(
        ScheduleRule.Cron("0 0 9 * *") to "Cron expression \"0 0 9 * *\" has 5 fields",
        ScheduleRule.Cron("0 0 9 * * *", "Mars/Olympus") to "\"Mars/Olympus\" is not a time zone",
        ScheduleRule.Cron("0 0 0 30 2 *") to "\"0 0 0 30 2 *\" in UTC names no time that ever comes.",
    )

    private fun EventStreamRecord.scheduleSets(): Int = events.count { it.name == Schedules.SCHEDULE_SET }

    @Test
    fun `a decide function's schedule of a cron rule that cannot run fails the command, committing nothing`(): Unit =
        runTest {
            send(Place())
            val before = streams()
            unrunnable.forEach { (rule, reason) ->
                val failure = runCatching { send(Report(rule.expression, rule.timeZone)) }.exceptionOrNull()
                failure.assert().isInstanceOf(Misuse.Argument::class.java)
                failure!!.message.assert().startsWith("The schedule report cannot run by its rule: ")
                    .contains(reason).endsWith(ScheduleSlots.FROM_INPUT)
            }
            streams().assert().isEqualTo(before)
            streams().sumOf { it.scheduleSets() }.assert().isEqualTo(1)
        }

    @Test
    fun `a decide function checking ScheduleRule Cron problem turns bad input into a domain rejection (#8922)`(): Unit =
        runTest {
            send(Place())
            val before = streams()
            val badInputs = listOf(
                "" to ScheduleRule.UTC,
                "0 0 9 * *" to ScheduleRule.UTC,
                "0 0 9 * * *" to " ",
                "0 0 9 * * *" to "Mars/Olympus",
                "0 0 0 30 2 *" to ScheduleRule.UTC,
            )
            badInputs.forEach { (expression, zone) ->
                val rejected = send(ValidatedReport(expression, zone)) as CommandOutcome.Rejected
                rejected.rejection.code.assert().isEqualTo("order.schedule.invalid")
            }
            streams().assert().isEqualTo(before)
            val committed = send(ValidatedReport("0 0 9 * * MON")) as CommandOutcome.Committed
            (committed.stream.decoded().single() as ScheduleSet).rule.assert()
                .isEqualTo(ScheduleRule.Cron("0 0 9 * * MON"))
        }

    @Test
    fun `a SetSchedule whose cron rule cannot run is rejected as invalid, committing nothing`(): Unit = runTest {
        send(Place())
        val before = streams()
        unrunnable.forEach { (rule, reason) ->
            val rejected = send(
                SetSchedule("ping", rule, "test.order.CancelOrder", commandOf())
            ) as CommandOutcome.Rejected
            rejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
            rejected.rejection.message.assert().startsWith(
                "The schedule ping cannot run by its rule: "
            ).contains(reason)
        }
        streams().assert().isEqualTo(before)
    }

    @Test
    fun `a saga's schedule of a cron rule that cannot run fails its handling, recording no command`() {
        val execution = ExecutionId("test", "ReportSaga.onPlaced", ref, 1)
        val event = StateEvent(ref, 1, "c-1", "r-1", "test.order.Place", NOW, listOf(Placed(NOW)), Any())
        val context = ExecutionSagaContext(execution, event, IdGenerators.DEFAULT, names, EventCodec())
        val request = CommandRequest.to(shipment.ref("t", "s-1"), Notify("report"))
        unrunnable.forEach { (rule, reason) ->
            assertThrownBy<Misuse.Argument> { context.schedule("report", rule, request) }
                .hasMessageContaining(reason).hasMessageEndingWith(ScheduleSlots.FROM_INPUT)
        }
        context.commandsOf(emptyList()).assert().isEmpty()
        // A rule that runs is recorded as the system command.
        context.schedule("report", ScheduleRule.cron("0 0 9 * * MON"), request)
        context.commandsOf(emptyList()).single().body.assert().isInstanceOf(SetSchedule::class.java)
    }

    @Test
    fun `a cron rule is stored with its schedule`(): Unit = runTest {
        send(Place())
        val reported = send(Report("0 0 9 * * MON")) as CommandOutcome.Committed
        (reported.stream.decoded().single() as ScheduleSet).rule.assert().isEqualTo(ScheduleRule.Cron("0 0 9 * * MON"))
    }

    @Test
    fun `a retried request is answered from the log and schedules nothing again`(): Unit = runTest {
        val first = send(Place(), requestId = "place") as CommandOutcome.Committed
        (send(Place(), requestId = "place") as CommandOutcome.AlreadyCommitted).stream.assert().isEqualTo(first.stream)
        streams().size.assert().isEqualTo(1)
    }

    @Test
    fun `a decision that only schedules needs an aggregate that exists`(): Unit = runTest {
        send(Remind(at = NOW)).assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        runCatching {
            send(
                Prepare(at = NOW)
            )
        }.exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java)
        streams().assert().isEmpty()
    }

    @Test
    fun `a command of another aggregate type needs its name`(): Unit = runTest {
        send(Place())
        runCatching {
            Kernel(log, clock = { NOW }).execute(model, Command("c-x", "r-x", ref, Pay(alsoRemind = true)))
        }.exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
        streams().size.assert().isEqualTo(1)
    }

    class Undecided

    @Test
    fun `a schedule of a command its own aggregate does not decide fails the command, never the caller's refusal`():
        Unit = runTest {
        // #6736: the code's mistake, as for a command of another aggregate type no Manifest names.
        val scheduling = aggregate<Order>("test", "order") {
            initial { Order(it.id) }
            decide<Place>(Creation.REQUIRED) { _, _ ->
                schedule("remind", ScheduleRule.At(NOW + 1_000), Undecided())
                Decision.events(Placed(now))
            }
            evolve<Placed> { }
        }
        val failure = runCatching {
            Kernel(InMemoryEventLog(), clock = { NOW }).execute(scheduling, Command("c-1", "r-1", ref, Place()))
        }.exceptionOrNull()
        failure.assert().isInstanceOf(Misuse.Argument::class.java)
        failure!!.message.assert().contains("Undecided", "a command it does not decide")
    }

    @Test
    fun `every aggregate decides the system commands of a saga's schedules`(): Unit = runTest {
        send(Place())
        val set = SetSchedule("ping", ScheduleRule.At(NOW + 9), "test.order.CancelOrder", commandOf("reason" to "ping"))
        val committed = send(set) as CommandOutcome.Committed
        committed.stream.commandType.assert().isEqualTo(Schedules.SET_SCHEDULE)
        committed.stream.decoded().assert()
            .containsExactly(ScheduleSet("ping", set.rule, ref, set.commandType, set.command))
        val cancelled = send(CancelSchedule("ping")) as CommandOutcome.Committed
        cancelled.stream.decoded().assert().containsExactly(ScheduleCancelled("ping"))
        cancelled.schedules.keys.assert().containsExactly("pay-timeout")
        // A key the aggregate does not keep: nothing to cancel.
        send(CancelSchedule("ping")).assert().isInstanceOf(CommandOutcome.Unchanged::class.java)
        model.findCommandType(Schedules.SET_SCHEDULE)?.type.assert().isEqualTo(SetSchedule::class.java)
    }

    private fun hookedScheduleModel(afterAction: () -> String): AggregateModel<Order> =
        aggregate<Order>("test", "order") {
            initial { Order(it.id) }
            decide<Place>(Creation.REQUIRED) { _, _ -> Decision.events(Placed(0)) }
            decide<CancelOrder> { _, _ -> Decision.NoOp }
            after(include = setOf(SetSchedule::class.java, CancelSchedule::class.java)) { _, body ->
                when (afterAction()) {
                    "reschedule" -> {
                        schedule((body as SetSchedule).key, ScheduleRule.At(NOW + 90), CancelOrder("rescheduled"))
                        emptyList()
                    }
                    "cancel-existing" -> {
                        cancelSchedule((body as SetSchedule).key)
                        emptyList()
                    }
                    "restore-cancelled" -> {
                        schedule((body as CancelSchedule).key, ScheduleRule.At(NOW + 120), CancelOrder("restored"))
                        emptyList()
                    }
                    "delete-and-keep" -> listOf(AggregateDeleted())
                    else -> emptyList()
                }
            }
            evolve<Placed> { }
        }

    private suspend fun applyStreamToTimers(timerStore: InMemoryTimerStore, stream: EventStreamRecord) {
        if (stream.events.any { it.name == Lifecycle.AGGREGATE_DELETED }) {
            timerStore.cancelAll(stream.ref, stream.version - 1)
        }
        stream.events.forEach { record ->
            when (record.name) {
                Schedules.SCHEDULE_SET -> {
                    val decoded = WowJson.mapper.readValue(record.body, ScheduleSet::class.java)
                    timerStore.put(ScheduleSlots.timerOf(stream, decoded, 1))
                }
                Schedules.SCHEDULE_CANCELLED -> {
                    val decoded = WowJson.mapper.readValue(record.body, ScheduleCancelled::class.java)
                    timerStore.cancel(stream.ref, decoded.key, stream.version)
                }
            }
        }
    }

    @Test
    fun `an after hook rescheduling the key of a SetSchedule or CancelSchedule commits one event, matching TimerStore`():
        Unit = runTest {
        var afterAction = ""
        val hooked = hookedScheduleModel { afterAction }
        val hookedKernel = Kernel(InMemoryEventLog(partitions = 1), clock = { NOW })
        val timerStore = InMemoryTimerStore()
        val placed = hookedKernel.execute(hooked, Command("c-0", "r-0", ref, Place())) as CommandOutcome.Committed
        applyStreamToTimers(timerStore, placed.stream)

        afterAction = "reschedule"
        val setPing = SetSchedule(
            "ping",
            ScheduleRule.At(NOW + 10),
            "test.order.CancelOrder",
            commandOf("reason" to "initial"),
        )
        val rescheduled = hookedKernel.execute(hooked, Command("c-1", "r-1", ref, setPing)) as CommandOutcome.Committed
        applyStreamToTimers(timerStore, rescheduled.stream)
        val expectedRescheduled = ScheduleSet(
            "ping",
            ScheduleRule.At(NOW + 90),
            ref,
            "test.order.CancelOrder",
            commandOf("reason" to "rescheduled"),
        )
        rescheduled.stream.events.map { codec.decode(hooked, it) }.assert().containsExactly(expectedRescheduled)
        rescheduled.schedules["ping"].assert().isEqualTo(ScheduleRule.At(NOW + 90))
        timerStore.find(ref, "ping")?.rule.assert().isEqualTo(rescheduled.schedules["ping"])

        afterAction = "restore-cancelled"
        val restored = hookedKernel.execute(
            hooked,
            Command("c-2", "r-2", ref, CancelSchedule("ping")),
        ) as CommandOutcome.Committed
        applyStreamToTimers(timerStore, restored.stream)
        val expectedRestored = ScheduleSet(
            "ping",
            ScheduleRule.At(NOW + 120),
            ref,
            "test.order.CancelOrder",
            commandOf("reason" to "restored"),
        )
        restored.stream.events.map { codec.decode(hooked, it) }.assert().containsExactly(expectedRestored)
        timerStore.find(ref, "ping")?.rule.assert().isEqualTo(restored.schedules["ping"])

        afterAction = "cancel-existing"
        val cancelledExisting = hookedKernel.execute(
            hooked,
            Command("c-3", "r-3", ref, setPing),
        ) as CommandOutcome.Committed
        applyStreamToTimers(timerStore, cancelledExisting.stream)
        cancelledExisting.stream.events.map { codec.decode(hooked, it) }.assert()
            .containsExactly(ScheduleCancelled("ping"))
        cancelledExisting.schedules.assert().isEmpty()
        timerStore.find(ref, "ping")?.status.assert().isEqualTo(TimerStatus.CANCELLED)
    }

    @Test
    fun `an after hook deleting the aggregate on a SetSchedule precedes ScheduleSet and keeps the schedule`(): Unit =
        runTest {
            val hooked = hookedScheduleModel { "delete-and-keep" }
            val hookedKernel = Kernel(InMemoryEventLog(partitions = 1), clock = { NOW })
            val timerStore = InMemoryTimerStore()
            val placed = hookedKernel.execute(hooked, Command("c-0", "r-0", ref, Place())) as CommandOutcome.Committed
            applyStreamToTimers(timerStore, placed.stream)
            val cleanupSet = SetSchedule(
                "cleanup",
                ScheduleRule.At(NOW + 500),
                "test.order.CancelOrder",
                commandOf("reason" to "purge"),
            )
            val deletedWithCleanup = hookedKernel.execute(
                hooked,
                Command("c-1", "r-1", ref, cleanupSet),
            ) as CommandOutcome.Committed
            applyStreamToTimers(timerStore, deletedWithCleanup.stream)
            deletedWithCleanup.stream.events.map { it.name }.assert()
                .containsExactly(Lifecycle.AGGREGATE_DELETED, Schedules.SCHEDULE_SET)
            deletedWithCleanup.schedules.assert().isEqualTo(mapOf("cleanup" to ScheduleRule.At(NOW + 500)))
            timerStore.find(ref, "cleanup")?.status.assert().isEqualTo(TimerStatus.PENDING)
            timerStore.find(ref, "cleanup")?.rule.assert().isEqualTo(deletedWithCleanup.schedules["cleanup"])
        }

    @Test
    fun `a SetSchedule whose newly set key an after hook cancels leaves the aggregate unchanged`(): Unit = runTest {
        val hooked = hookedScheduleModel { "cancel-existing" }
        val hookedLog = InMemoryEventLog(partitions = 1)
        val hookedKernel = Kernel(hookedLog, clock = { NOW })
        hookedKernel.execute(hooked, Command("c-0", "r-0", ref, Place())) as CommandOutcome.Committed
        val set = SetSchedule(
            "ephemeral",
            ScheduleRule.At(NOW + 10),
            "test.order.CancelOrder",
            commandOf("reason" to "noop"),
        )
        val outcome = hookedKernel.execute(hooked, Command("c-1", "r-1", ref, set))
        outcome.assert().isEqualTo(CommandOutcome.Unchanged(1))
        hookedLog.read(ref).toList().size.assert().isEqualTo(1)
    }

    @Test
    fun `a saga's schedule of a command type its target does not decide is rejected when it is set`(): Unit = runTest {
        // Review X-7: a wrong name is found when the schedule is set, not when it fires months later.
        send(Place())
        val wrong = send(SetSchedule("ping", ScheduleRule.cron("0 0 3 * * *"), "test.order.CancelOrdr", commandOf()))
        val rejection = (wrong as CommandOutcome.Rejected).rejection
        rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNHANDLED)
        rejection.message.assert().contains("test.order.CancelOrdr").contains("ping")
        // Another aggregate's command is not this one's either.
        send(SetSchedule("ping", ScheduleRule.At(NOW + 9), "test.shipment.Notify", commandOf()))
            .assert().isInstanceOf(CommandOutcome.Rejected::class.java)
        send(CancelSchedule("ping")).assert().isInstanceOf(CommandOutcome.Unchanged::class.java)
        // A former name, a lifecycle command and a schedule system command are the aggregate's own, each command read
        // as its class when the schedule is set, as its timer will read it.
        val commands = listOf(
            "test.order.Abort" to commandOf("reason" to "aborted"),
            Lifecycle.DELETE_AGGREGATE to commandOf(),
            Schedules.CANCEL_SCHEDULE to commandOf("key" to "pay-timeout"),
        )
        commands.forEachIndexed { index, (type, command) ->
            send(SetSchedule("ok-$index", ScheduleRule.At(NOW + 9), type, command))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }
    }

    @Test
    fun `a schedule's system command to an aggregate that does not exist is rejected`(): Unit = runTest {
        val outcome = send(SetSchedule("ping", ScheduleRule.At(NOW), "test.order.CancelOrder", commandOf()))
        (outcome as CommandOutcome.Rejected).rejection.code.assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
    }

    @Test
    fun `the kernel keeps the rules beside the state, and a deletion drops them`(): Unit = runTest {
        send(Place())
        send(Remind(at = NOW + 100))
        val state = kernel.stateAt(model, ref, Instant.ofEpochMilli(NOW))!!
        state.schedules.assert().isEqualTo(
            mapOf("pay-timeout" to ScheduleRule.After(1_800_000), "remind" to ScheduleRule.At(NOW + 101)),
        )
        val deleted = send(DeleteAggregate()) as CommandOutcome.Committed
        deleted.schedules.assert().isEmpty()
        // The rules come back with a snapshot of them.
        val snapshot = codec.snapshotOf(
            model,
            ref,
            Order("o-1"),
            deleted.stream.version,
            deleted.stream.scope,
            NOW,
            NOW,
            appendId = deleted.stream.appendId,
            schedules = state.schedules,
        )
        snapshot.schedules.assert().isEqualTo(state.schedules)
        Kernel(log, clock = { NOW }, snapshots = InMemorySnapshotStore().also { it.save(snapshot) })
            .stateAt(model, ref, Instant.ofEpochMilli(NOW), snapshot)!!.schedules.assert().isEqualTo(state.schedules)
    }

    @Test
    fun `a scheduled command waits for its due time on this node's clock`(): Unit = runTest {
        val kernel = following()
        send(Place(), kernel = kernel)
        val due = NOW + 300
        val headers = ScheduleContext("$ref#remind@2", "remind", 1, due).headers()
        send(CancelOrder("due"), headers = headers, kernel = kernel)
        currentTime.assert().isEqualTo(300L)
        decided.single()?.slot.assert().isEqualTo(1L)
        decidedAt.single().assert().isEqualTo(due)
        // Once due, it is decided at once.
        send(CancelOrder("now"), headers = headers.plus(ScheduleContext.SLOT to "2"), kernel = kernel)
        currentTime.assert().isEqualTo(300L)
        decidedAt.last().assert().isEqualTo(due)
    }

    @Test
    fun `a scheduled command is not decided until this node's clock says it is due, however long the wait ran`(): Unit =
        runTest {
            // The wall clock gains 1 ms less than the wait (a slew): due is read again, and waited for once more.
            val kernel = following(skew = { if (testScheduler.currentTime > 0) -1L else 0L })
            send(Place(), kernel = kernel)
            val due = NOW + 700
            val headers = ScheduleContext("$ref#remind@1", "remind", 1, due).headers()
            send(CancelOrder("due"), headers = headers, kernel = kernel)
            currentTime.assert().isEqualTo(701L)
            decidedAt.single().assert().isEqualTo(due)
        }

    @Test
    fun `a clock stepped back after the wait is waited for again, and the decision reads the time that found it due`():
        Unit = runTest {
        val due = NOW + 300
        var skew = 0L
        // The clock steps back 50 ms while the state loads, once the wait is over, then gains 1 ms less than the next
        // wait: the attempt waits for its due time again, reading the clock after each wait.
        val stepping = object : EventLog by log {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> {
                if (testScheduler.currentTime >= 300) {
                    skew = -50
                }
                return log.read(ref, fromVersion, toVersion)
            }
        }
        val kernel = following(stepping) { skew - if (testScheduler.currentTime > 300) 1 else 0 }
        send(Place(), kernel = kernel)
        val headers = ScheduleContext("$ref#remind@1", "remind", 1, due).headers()
        send(CancelOrder("due"), headers = headers, kernel = kernel)
        currentTime.assert().isEqualTo(351L)
        decidedAt.single().assert().isEqualTo(due)
    }

    @Test
    fun `a scheduled command due later than the maximum early wait fails at once, then waits within it`(): Unit =
        runTest {
            send(Place())
            val due = NOW + 5.seconds.inWholeMilliseconds + 1
            val headers = ScheduleContext("$ref#remind@1", "remind", 1, due).headers()
            val failure = runCatching { send(CancelOrder("early"), "timer#1", headers) }.exceptionOrNull()
            failure.assert().isInstanceOf(ScheduleNotDueException::class.java)
            failure as ScheduleNotDueException
            failure.ref.assert().isEqualTo(ref)
            failure.requestId.assert().isEqualTo("timer#1")
            failure.due.assert().isEqualTo(due)
            failure.now.assert().isEqualTo(NOW)
            failure.message.assert().contains("5001 ms")
            // Not decided, and nothing waited for.
            decided.assert().isEmpty()
            currentTime.assert().isEqualTo(0L)
            streams().size.assert().isEqualTo(1)
            // Sent again within the maximum early wait: it waits for its due time and is decided once.
            now.set(due - 5.seconds.inWholeMilliseconds)
            send(CancelOrder("again"), "timer#1", headers, following()).assert().isEqualTo(CommandOutcome.Unchanged(1))
            currentTime.assert().isEqualTo(5.seconds.inWholeMilliseconds)
            decided.single()?.slot.assert().isEqualTo(1L)
            decidedAt.single().assert().isEqualTo(due)
        }

    @Test
    fun `a scheduled command already committed is answered as a duplicate however early it arrives`(): Unit = runTest {
        send(Place())
        val headers = ScheduleContext("$ref#remind@1", "remind", 1, NOW).headers()
        send(Pay(), "timer#1", headers).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        now.set(NOW - 1.minutes.inWholeMilliseconds)
        send(Pay(), "timer#1", headers).assert().isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)
    }

    @Test
    fun `a negative maximum early wait is refused`() {
        runCatching { Kernel(log, options = KernelOptions(maxEarlyWait = (-1).seconds)) }
            .exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a stream without an event is refused`() {
        runCatching {
            EventStreamRecord(
                ref,
                1,
                "c",
                "r",
                "test.order.Pay",
                NOW,
                emptyList(),
                me.ahoo.wow.api.aggregate.Scope.NONE,
                appendId = "append-1",
            )
        }.exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}

private fun commandOf(vararg fields: Pair<String, String>): ObjectNode =
    JsonNodeFactory.instance.objectNode().apply { fields.forEach { (name, value) -> put(name, value) } }
