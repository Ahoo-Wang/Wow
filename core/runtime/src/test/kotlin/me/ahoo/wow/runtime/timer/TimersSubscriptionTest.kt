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

import ch.qos.logback.classic.Level
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.ScheduleCancelled
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.api.subscribe.SystemSubscriptions
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryTimerStore
import me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.cancelledByFatal
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.overflown
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.SubscribedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.SystemicFailureOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerChange
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.Timers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.CopyOnWriteArrayList

/** The `timers` subscription writes the timer store from the schedule events (decisions D166, D198). */
class TimersSubscriptionTest {
    private val store = InMemoryTimerStore()
    private val timers = TimersSubscription(SHOP, store, PARTITIONS)
    private val owner = order("o-1")

    private fun stream(version: Int, vararg events: EventRecord, headers: Map<String, String> = mapOf("app" to "web")) =
        EventStreamRecord(
            ref = order("o-1"),
            version = version,
            commandId = "c-$version",
            requestId = "r-$version",
            commandType = "shop.order.PlaceOrder",
            commitTime = 1_000L * version,
            events = events.toList(),
            scope = Scope("alice", "space-a"),
            causation = Causation("root", "c-0"),
            headers = headers,
            operator = Operator("alice", "t"),
            appendId = "append-$version",
        )

    private fun set(key: String, rule: ScheduleRule) =
        ScheduleSet(key, rule, order("o-1"), "shop.order.CancelOrder", commandOf("reason" to "$key"))

    private fun event(name: String, payload: Any) = EventRecord(name, 1, WowJson.mapper.writeValueAsString(payload))

    private fun put(key: String, rule: ScheduleRule) = event(Schedules.SCHEDULE_SET, set(key, rule))

    private fun cancel(key: String) = event(Schedules.SCHEDULE_CANCELLED, ScheduleCancelled(key))

    private suspend fun handle(stream: EventStreamRecord) {
        timers.subscription.takes(stream).assert().isTrue()
        timers.subscription.handle(SubscribedEntry(stream, null, stream.events))
    }

    @Test
    fun `the subscription is the built-in timers one, and takes streams that only schedule`() {
        timers.subscription.name.assert().isEqualTo(SystemSubscriptions.TIMERS)
        timers.subscription.kind.assert().isEqualTo(FunctionKind.SYSTEM)
        val onlySchedules = stream(1, put("pay", ScheduleRule.At(5)))
        timers.subscription.takes(onlySchedules).assert().isTrue()
        // An application's subscription passes it over.
        Subscription("projection", SubscriptionFilter(SHOP)) {}.takes(onlySchedules).assert().isFalse()
        Subscription("projection", SubscriptionFilter(SHOP)) {}
            .takes(stream(1, put("pay", ScheduleRule.At(5)), EventRecord("shop.order.OrderPlaced", 1, "{}")))
            .assert().isTrue()
        assertThrownBy<IllegalArgumentException> { TimersSubscription(SHOP, store, 0) }
    }

    @Test
    fun `a set writes the timer of the stream, a cancel cancels it, and a replay changes nothing`(): Unit = runBlocking {
        val placed = stream(
            1,
            EventRecord("shop.order.OrderPlaced", 1, "{}"),
            put("pay", ScheduleRule.After(4_000)),
            headers = mapOf("app" to "web") + ScheduleContext("old#k@1", "k", 2, 5).headers(),
        )
        handle(placed)
        val timer = checkNotNull(store.find(owner, "pay"))
        timer.assert().isEqualTo(Timers.of(placed, set("pay", ScheduleRule.After(4_000)), PARTITIONS))
        timer.id.assert().isEqualTo("${order("o-1")}#pay@1")
        // An `after` rule counts from the commit that sets it.
        timer.dueAt.assert().isEqualTo(5_000)
        timer.slot.assert().isEqualTo(1)
        timer.sourceRequestId.assert().isEqualTo(placed.requestId)
        timer.sourceAppendId.assert().isEqualTo(placed.appendId)
        timer.requestId.assert().isEqualTo(Timers.requestIdOf(timer))
        timer.partition.assert().isEqualTo(Partitioner.partitionOf(order("o-1"), PARTITIONS))
        timer.causation.assert().isEqualTo(Causation("root", "${order("o-1")}@1"))
        // The headers of the command that set it, without the slot it was itself sent for (decision D198).
        timer.headers.assert().isEqualTo(mapOf("app" to "web"))
        // The scheduled command keeps the operator of the command that scheduled it (decisions D163, D166).
        timer.operator.assert().isEqualTo(Operator("alice", "t"))
        // And the scope of the commit that scheduled it (decision D189).
        timer.scope.assert().isEqualTo(Scope("alice", "space-a"))
        handle(stream(2, cancel("pay")))
        store.find(owner, "pay")?.status.assert().isEqualTo(TimerStatus.CANCELLED)
        // A replay of the log from the start writes nothing back.
        handle(placed)
        store.find(owner, "pay")?.status.assert().isEqualTo(TimerStatus.CANCELLED)
    }

    @Test
    fun `a cron rule's first slot is its first time after the commit`(): Unit = runBlocking {
        handle(stream(1, put("report", ScheduleRule.cron("0 0 9 * * *"))))
        val timer = checkNotNull(store.find(owner, "report"))
        timer.rule.assert().isEqualTo(ScheduleRule.Cron("0 0 9 * * *"))
        // Committed at 1970-01-01T00:00:01Z: due at 09:00 that day.
        timer.dueAt.assert().isEqualTo(9 * 3_600_000L)
        timer.slotDueAt.assert().isEqualTo(timer.dueAt)
        handle(stream(2, put("never", ScheduleRule.cron("0 0 0 30 2 *"))))
        store.find(owner, "never")?.dueAt.assert().isEqualTo(Timers.NOT_EVALUATED)
    }

    @Test
    fun `each timer this node writes is handed to its runner, a write that changes nothing is not`(): Unit =
        runBlocking {
            val written = ArrayList<String>()
            val local = TimersSubscription(SHOP, store, PARTITIONS) { written += it.key }
            val stream = stream(1, put("pay", ScheduleRule.At(5)))
            local.subscription.handle(SubscribedEntry(stream, null, stream.events))
            local.subscription.handle(SubscribedEntry(stream, null, stream.events))
            written.assert().containsExactly("pay")
        }

    @Test
    fun `a job instance's tick is sent as system schedule in its tenant, without the setting command's facts`(): Unit =
        runBlocking {
            val job = ScheduleJobs.typeOf(SHOP).ref("acme", "invoice")
            val rule = ScheduleRule.Cron("0 0 0 1 * *")
            val set = ScheduleSet(ScheduleJobs.TICK_KEY, rule, job, ScheduleJobs.TICK_JOB, commandOf())
            val stream = stream(1, event(Schedules.SCHEDULE_SET, set)).copyWith(ref = job)
            timers.subscription.handle(SubscribedEntry(stream, null, stream.events))
            val timer = checkNotNull(store.find(job, ScheduleJobs.TICK_KEY))
            timer.operator.assert().isEqualTo(Operator.system(ScheduleJobs.COMPONENT, "acme"))
            timer.headers.assert().isEmpty()
            timer.scope.assert().isEqualTo(Scope.NONE)
            timer.causation.assert().isNotNull()
        }

    @Test
    fun `cancelling a schedule or deleting the aggregate notifies the cancelled callback`(): Unit = runBlocking {
        val cancelled = ArrayList<Pair<AggregateRef, String?>>()
        val local = TimersSubscription(SHOP, store, PARTITIONS, cancelled = { ref, key -> cancelled += ref to key })
        local.subscription.handle(SubscribedEntry(stream(1, put("pay", ScheduleRule.At(5_000))), null, emptyList()))
        val cancelStream = stream(2, event(Schedules.SCHEDULE_CANCELLED, ScheduleCancelled("pay")))
        local.subscription.handle(SubscribedEntry(cancelStream, null, cancelStream.events))
        val deleteStream = stream(3, EventRecord(Lifecycle.AGGREGATE_DELETED, 1, "{}"))
        local.subscription.handle(SubscribedEntry(deleteStream, null, deleteStream.events))
        cancelled.assert().containsExactly(owner to "pay", owner to null)
    }

    @Test
    fun `deleting the aggregate cancels its pending timers before the stream's own changes`(): Unit = runBlocking {
        handle(stream(1, put("pay", ScheduleRule.At(5_000)), put("remind", ScheduleRule.At(6_000))))
        handle(
            stream(
                2,
                EventRecord(Lifecycle.AGGREGATE_DELETED, 1, "{}"),
                put("after", ScheduleRule.At(7_000)),
            ),
        )
        store.find(owner, "pay")?.status.assert().isEqualTo(TimerStatus.CANCELLED)
        store.find(owner, "remind")?.status.assert().isEqualTo(TimerStatus.CANCELLED)
        store.find(owner, "after")?.status.assert().isEqualTo(TimerStatus.PENDING)
    }

    private val deleted = EventRecord(Lifecycle.AGGREGATE_DELETED, 1, "{}")

    private val restored = EventRecord(Lifecycle.AGGREGATE_RESTORED, 1, "{}")

    private suspend fun settle(key: String, next: (Timer) -> Timer) {
        val loaded = checkNotNull(store.find(owner, key))
        store.settle(listOf(TimerChange.of(loaded, next(loaded)))).single().assert().isTrue()
    }

    @Test
    fun `the deleting stream delivered again keeps the timer it set`(): Unit = runBlocking {
        handle(stream(1, put("pay", ScheduleRule.At(5_000))))
        val deleting = stream(2, deleted, put("after", ScheduleRule.At(7_000)))
        handle(deleting)
        handle(deleting)
        store.find(owner, "pay")?.status.assert().isEqualTo(TimerStatus.CANCELLED)
        store.find(owner, "after")?.status.assert().isEqualTo(TimerStatus.PENDING)
    }

    @Test
    fun `the deleting stream delivered again after its recurring timer fired keeps it at its next slot`(): Unit =
        runBlocking {
            val deleting = stream(2, deleted, put("sweep", ScheduleRule.Cron("0 0 9 * * *")))
            handle(deleting)
            settle("sweep") { it.copyWith(slot = it.slot + 1, slotDueAt = it.dueAt + DAY, dueAt = it.dueAt + DAY) }
            val moved = store.find(owner, "sweep")
            handle(deleting)
            store.find(owner, "sweep").assert().isEqualTo(moved)
            moved?.status.assert().isEqualTo(TimerStatus.PENDING)
        }

    @Test
    fun `the deleting stream delivered again leaves its claimed or parked timer as it is`(): Unit = runBlocking {
        listOf(TimerStatus.FIRING, TimerStatus.PARKED).forEach { status ->
            val store = InMemoryTimerStore()
            val timers = TimersSubscription(SHOP, store, PARTITIONS)
            val deleting = stream(2, deleted, put("after", ScheduleRule.At(7_000)))
            timers.subscription.handle(SubscribedEntry(deleting, null, deleting.events))
            val loaded = checkNotNull(store.find(owner, "after"))
            store.settle(listOf(TimerChange.of(loaded, loaded.copyWith(status = status)))).single().assert().isTrue()
            timers.subscription.handle(SubscribedEntry(deleting, null, deleting.events))
            store.find(owner, "after")?.status.assert().isEqualTo(status)
        }
    }

    @Test
    fun `the deleting stream delivered again after its timer fired does not bring it back`(): Unit = runBlocking {
        val deleting = stream(2, deleted, put("after", ScheduleRule.At(7_000)))
        handle(deleting)
        settle("after") { it.copyWith(status = TimerStatus.FIRED, attempts = 1, outcome = "committed") }
        handle(deleting)
        store.find(owner, "after")?.status.assert().isEqualTo(TimerStatus.FIRED)
    }

    @Test
    fun `the deleting stream that sets a key held before keeps its own timer of the key when delivered again`(): Unit =
        runBlocking {
            handle(stream(1, put("pay", ScheduleRule.At(5_000))))
            val deleting = stream(2, deleted, put("pay", ScheduleRule.At(9_000)))
            handle(deleting)
            handle(deleting)
            val pay = checkNotNull(store.find(owner, "pay"))
            pay.version.assert().isEqualTo(2)
            pay.status.assert().isEqualTo(TimerStatus.PENDING)
        }

    @Test
    fun `a delete cancels the timer set by the stream just before it, and marks it at that stream's version`(): Unit =
        runBlocking {
            handle(stream(1, put("pay", ScheduleRule.At(5_000))))
            handle(stream(2, put("remind", ScheduleRule.At(6_000))))
            handle(stream(3, deleted))
            store.find(owner, "pay")?.status.assert().isEqualTo(TimerStatus.CANCELLED)
            val remind = checkNotNull(store.find(owner, "remind"))
            remind.status.assert().isEqualTo(TimerStatus.CANCELLED)
            remind.version.assert().isEqualTo(2)
        }

    @Test
    fun `a replay from an earlier checkpoint leaves the timers as the first pass left them`(): Unit = runBlocking {
        val history = listOf(
            stream(1, put("pay", ScheduleRule.At(5_000))),
            stream(2, put("remind", ScheduleRule.At(6_000)), cancel("pay")),
            stream(3, deleted, put("after", ScheduleRule.At(7_000))),
            stream(4, restored, put("later", ScheduleRule.At(8_000))),
        )
        history.forEach { handle(it) }
        val first = listOf("pay", "remind", "after", "later").map { store.find(owner, it) }
        history.forEach { handle(it) }
        history.drop(1).forEach { handle(it) }
        listOf("pay", "remind", "after", "later").map { store.find(owner, it) }.assert().isEqualTo(first)
        first.map { it?.status }.assert().containsExactly(
            TimerStatus.CANCELLED,
            TimerStatus.CANCELLED,
            TimerStatus.PENDING,
            TimerStatus.PENDING,
        )
    }

    @Test
    fun `the deleting stream applied by an older node's cancel first keeps the timer it set`(): Unit = runBlocking {
        // A rolling upgrade: a node before #8968 cancels at the stream's version, this one below it.
        handle(stream(1, put("pay", ScheduleRule.At(5_000))))
        store.cancelAll(owner, 2).assert().isEqualTo(1)
        val deleting = stream(2, deleted, put("after", ScheduleRule.At(7_000)))
        handle(deleting)
        handle(deleting)
        val pay = checkNotNull(store.find(owner, "pay"))
        pay.status.assert().isEqualTo(TimerStatus.CANCELLED)
        pay.version.assert().isEqualTo(2)
        store.find(owner, "after")?.status.assert().isEqualTo(TimerStatus.PENDING)
    }

    @Test
    fun `an unreadable schedule rule throws UnreadableScheduleRuleException and logs the rule only at DEBUG`(): Unit =
        runBlocking {
            LoggedEvents.of<TimersSubscription>().use { logged ->
                val badExpr = assertThrows<UnreadableScheduleRuleException> {
                    handle(stream(1, put("remind", ScheduleRule.Cron(UNPARSED))))
                }
                badExpr.key.assert().isEqualTo("remind")
                badExpr.part.assert().isEqualTo(UnreadableScheduleRuleException.Part.EXPRESSION)

                val badZone = assertThrows<UnreadableScheduleRuleException> {
                    handle(stream(2, put("monthly", ScheduleRule.Cron("0 0 9 * * *", UNKNOWN_ZONE))))
                }
                badZone.key.assert().isEqualTo("monthly")
                badZone.part.assert().isEqualTo(UnreadableScheduleRuleException.Part.TIME_ZONE)

                logged.events.filter { it.level.isGreaterOrEqual(Level.WARN) }.assert().isEmpty()
                logged.events.count { it.level == Level.DEBUG && it.throwableProxy != null }.assert().isEqualTo(2)
            }
        }

    @Test
    fun `a fatal error below what reading a rule failed with is thrown, any other failure the rule's`(): Unit =
        runBlocking {
            val scheduling = stream(1, put("report", ScheduleRule.Cron("0 0 9 * * *", TogglingZone.ID)))
            suspend fun failing(failure: Throwable): Throwable? {
                TogglingZone.failures += failure
                return runCatching { handle(scheduling) }.exceptionOrNull()
            }
            try {
                carrying(OutOfMemoryError("heap")).forEach { failure ->
                    failing(failure).assert().describedAs(failure.toString())
                        .isInstanceOf(OutOfMemoryError::class.java).hasMessage("heap")
                }
                listOf(overflown(), cancelledByFatal()).forEach { failure ->
                    failing(failure).assert().describedAs(failure.toString())
                        .isInstanceOf(UnreadableScheduleRuleException::class.java)
                }
            } finally {
                TogglingZone.failures.clear()
            }
            store.find(owner, "report").assert().isNull()
        }

    @Test
    fun `parking, reparking and pausing on unreadable schedule rules never log rule text at WARN or above`(): Unit =
        runBlocking {
            val log = InMemoryEventLog(partitions = 1)
            val ledger = InMemoryFailureLedger()
            val pausedEvents = CopyOnWriteArrayList<ObservedEvent.PartitionPaused>()
            val observer = object : Observer {
                override fun observed(event: ObservedEvent) {
                    if (event is ObservedEvent.PartitionPaused) pausedEvents += event
                }
            }
            val sub = TimersSubscription(SHOP, store, partitions = 1)
            val subId = SubscriptionId(SHOP, SystemSubscriptions.TIMERS)
            val runtime = SubscriptionRuntime(
                testGroup("timers-group"),
                log,
                InMemoryCheckpointStore(),
                ledger,
                listOf(sub.subscription),
                testOptions(maxAttempts = 1).copyWith(
                    systemic = SystemicFailureOptions(failingAggregates = 2),
                ),
                observer = observer,
            )
            try {
                LoggedEvents.of("me.ahoo.wow.runtime").use { logged ->
                    val s1 = stream(1, put("remind", ScheduleRule.Cron(UNPARSED, UNKNOWN_ZONE)))
                    log.append(s1)
                    runtime.start(setOf(0))
                    eventually { ledger.parked(subId, order("o-1")) != null }

                    val parked = checkNotNull(ledger.parked(subId, order("o-1")))
                    parked.reason.assert().contains("schedule 'remind' expression not readable")
                    listOf(UNPARSED, "32", UNKNOWN_ZONE, "Mars").forEach { secret ->
                        parked.reason.contains(secret).assert().isFalse()
                    }

                    // Repark on retry: still no rule text at WARN/ERROR.
                    runtime.retry(SystemSubscriptions.TIMERS, order("o-1")).assert().isEqualTo(RetryOutcome.PARKED)

                    // Second aggregate failing triggers PartitionPause: still no rule text in WARN or ObservedEvent.
                    val s2 = stream(1, put("monthly", ScheduleRule.Cron("0 0 9 * * *", UNKNOWN_ZONE)))
                        .copyWith(ref = order("o-2"), commandId = "c-2", requestId = "r-2")
                    log.append(s2)
                    eventually { pausedEvents.isNotEmpty() }

                    val warnOrAbove = logged.events.filter { it.level.isGreaterOrEqual(Level.WARN) }
                    warnOrAbove.assert().isNotEmpty()
                    warnOrAbove.forEach { event ->
                        event.throwableProxy.assert().isNull()
                        listOf(UNPARSED, "32", UNKNOWN_ZONE, "Mars").forEach { secret ->
                            event.formattedMessage.contains(secret).assert().isFalse()
                        }
                    }
                    pausedEvents.forEach { paused ->
                        listOf(UNPARSED, "32", UNKNOWN_ZONE, "Mars").forEach { secret ->
                            paused.reason.contains(secret).assert().isFalse()
                        }
                    }
                }
            } finally {
                runtime.stop()
            }
        }

    @Test
    fun `unknown 10_1 schedule rule subtype and misfire in ScheduleSet wrap in UnreadableScheduleRuleException`(): Unit =
        runBlocking {
            val secret = "future-rule-secret-token-8650"
            val unknownTypeBody = futureScheduleSetJson(
                key = "remind",
                ruleJson = """{"type":"future_rule_101","secret":"$secret"}""",
                secret = secret,
            )
            val unknownMisfireBody = futureScheduleSetJson(
                key = "monthly",
                ruleJson = """{"type":"cron","expression":"0 0 * * * *","timeZone":"UTC","misfire":"future_misfire_101"}""",
                secret = secret,
            )

            LoggedEvents.of<TimersSubscription>().use { logged ->
                val badType = assertThrows<UnreadableScheduleRuleException> {
                    handle(stream(1, EventRecord(Schedules.SCHEDULE_SET, 1, unknownTypeBody)))
                }
                badType.key.assert().isEqualTo("remind")
                badType.part.assert().isEqualTo(UnreadableScheduleRuleException.Part.NEXT_TIME)

                val badMisfire = assertThrows<UnreadableScheduleRuleException> {
                    handle(stream(2, EventRecord(Schedules.SCHEDULE_SET, 1, unknownMisfireBody)))
                }
                badMisfire.key.assert().isEqualTo("monthly")
                badMisfire.part.assert().isEqualTo(UnreadableScheduleRuleException.Part.NEXT_TIME)

                val nonStringKey = assertThrows<UnreadableScheduleRuleException> {
                    handle(
                        stream(
                            3,
                            EventRecord(Schedules.SCHEDULE_SET, 1, """{"key":123,"rule":{"type":"future_rule_101"}}"""),
                        ),
                    )
                }
                nonStringKey.key.assert().isEmpty()
                nonStringKey.part.assert().isEqualTo(UnreadableScheduleRuleException.Part.NEXT_TIME)

                val malformedJson = assertThrows<UnreadableScheduleRuleException> {
                    handle(stream(4, EventRecord(Schedules.SCHEDULE_SET, 1, """{"key":"broken", not-json""")))
                }
                malformedJson.key.assert().isEmpty()
                malformedJson.part.assert().isEqualTo(UnreadableScheduleRuleException.Part.NEXT_TIME)

                logged.events.filter { it.level.isGreaterOrEqual(Level.WARN) }.assert().isEmpty()
                logged.events.count { it.level == Level.DEBUG && it.throwableProxy != null }.assert().isEqualTo(4)
            }
        }

    @Test
    fun `parking and pausing on unknown 10_1 ScheduleSet rules never leak rule text or secrets`(): Unit = runBlocking {
        val secret = "future-rule-secret-token-8650"
        val unknownTypeRule = """{"type":"future_rule_101","secret":"$secret"}"""
        val unknownTypeBody = futureScheduleSetJson("remind", unknownTypeRule, secret)
        val unknownMisfireRule =
            """{"type":"cron","expression":"0 0 * * * *","timeZone":"UTC","misfire":"future_misfire_101"}"""
        val unknownMisfireBody = futureScheduleSetJson("monthly", unknownMisfireRule, secret)
        val log = InMemoryEventLog(partitions = 1)
        val ledger = InMemoryFailureLedger()
        val pausedEvents = CopyOnWriteArrayList<ObservedEvent.PartitionPaused>()
        val observer = object : Observer {
            override fun observed(event: ObservedEvent) {
                if (event is ObservedEvent.PartitionPaused) pausedEvents += event
            }
        }
        val sub = TimersSubscription(SHOP, store, partitions = 1)
        val subId = SubscriptionId(SHOP, SystemSubscriptions.TIMERS)
        val runtime = SubscriptionRuntime(
            testGroup("timers-101-group"),
            log,
            InMemoryCheckpointStore(),
            ledger,
            listOf(sub.subscription),
            testOptions(maxAttempts = 1).copyWith(systemic = SystemicFailureOptions(failingAggregates = 2)),
            observer = observer,
        )
        try {
            LoggedEvents.of("me.ahoo.wow.runtime").use { logged ->
                log.append(stream(1, EventRecord(Schedules.SCHEDULE_SET, 1, unknownTypeBody)))
                runtime.start(setOf(0))
                eventually { ledger.parked(subId, order("o-1")) != null }

                val parked = checkNotNull(ledger.parked(subId, order("o-1")))
                parked.reason.assert().contains("schedule 'remind' next time not readable")
                listOf(secret, "future_rule_101").forEach { parked.reason.contains(it).assert().isFalse() }

                val second = stream(1, EventRecord(Schedules.SCHEDULE_SET, 1, unknownMisfireBody))
                    .copyWith(ref = order("o-2"), commandId = "c-2", requestId = "r-2")
                log.append(second)
                eventually { pausedEvents.isNotEmpty() }

                val leaked = listOf(secret, "future_rule_101", "future_misfire_101")
                val warnOrAbove = logged.events.filter { it.level.isGreaterOrEqual(Level.WARN) }
                warnOrAbove.assert().isNotEmpty()
                warnOrAbove.forEach { event ->
                    event.throwableProxy.assert().isNull()
                    leaked.forEach { event.formattedMessage.contains(it).assert().isFalse() }
                }
                pausedEvents.forEach { paused -> leaked.forEach { paused.reason.contains(it).assert().isFalse() } }
            }
        } finally {
            runtime.stop()
        }
    }

    private fun futureScheduleSetJson(key: String, ruleJson: String, secret: String): String =
        """{"key":"$key","rule":$ruleJson,""" +
            """"target":{"type":{"context":"shop","name":"order"},"tenantId":"t","id":"o-1"},""" +
            """"commandType":"shop.order.CancelOrder","body":{"reason":"$secret"}}"""

    private companion object {
        const val PARTITIONS = 4
        const val UNPARSED = "0 0 0 32 * *"
        const val UNKNOWN_ZONE = "Mars/Olympus"
        const val DAY = 86_400_000L
    }
}

private fun commandOf(vararg fields: Pair<String, String>): ObjectNode =
    JsonNodeFactory.instance.objectNode().apply { fields.forEach { (name, value) -> put(name, value) } }
