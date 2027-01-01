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

package me.ahoo.wow.observability

import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.context.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.CommandHookFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.observation.TraceContext
import me.ahoo.wow.spi.observation.TrimmedStart
import me.ahoo.wow.spi.observation.observe
import me.ahoo.wow.spi.observation.trace
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext

class OtelObserverTest {
    /** The tags of the board's subscription metrics: its group's name, no incarnation, its name. */
    private val board = with(WowMetrics) { arrayOf(GROUP, "sales", INCARNATION, "", SUBSCRIPTION, "Board.onEvent") }

    private val telemetry = Telemetry().apply { now = 10_000 }
    private val observer = telemetry.observer
    private val ref = ORDER.ref("t", "o-1")
    private val command = Command("c-1", "r-1", ref, PlaceOrder(1))
    private val stream = EventStreamRecord(
        ref = ref,
        version = 2,
        commandId = "c-1",
        requestId = "r-1",
        commandType = "$ORDER.PlaceOrder",
        commitTime = 9_000,
        events = listOf(EventRecord("$ORDER.OrderPlaced", 1, "{}")),
        scope = Scope.NONE,
    )

    /** The propagation fields of a span of another service, as a request or a message carries them. */
    private fun remote(): Pair<Span, Map<String, String>> {
        val span = telemetry.sdk.getTracer("remote").spanBuilder("remote").startSpan()
        val fields = HashMap<String, String>()
        telemetry.sdk.propagators.textMapPropagator.inject(Context.root().with(span), fields, MapSetter)
        span.end()
        return span to fields
    }

    @Test
    fun `an admission should be an internal span, the child of the request's trace without a current span`(): Unit =
        runBlocking {
            val (caller, fields) = remote()
            val observed = observer.admitting(SALES, "order", "PlaceOrder", fields)
            observed.observe { observed.outcome(ObservedOutcome.ADMITTED) }
            val admit = telemetry.single("admit $SALES.order")
            admit.kind.assert().isEqualTo(SpanKind.INTERNAL)
            admit.traceId.assert().isEqualTo(caller.spanContext.traceId)
            admit.parentSpanId.assert().isEqualTo(caller.spanContext.spanId)
            admit.attr(WowAttributes.COMMAND).assert().isEqualTo("$SALES.order.PlaceOrder")
            admit.attr(WowAttributes.OUTCOME).assert().isEqualTo("admitted")
        }

    @Test
    fun `an admission should be the child of the current span, the request's server span, before its fields`() {
        val (_, fields) = remote()
        val server = telemetry.sdk.getTracer("web").spanBuilder("POST /sales/order").setSpanKind(SpanKind.SERVER)
            .startSpan()
        server.makeCurrent().use { observer.admitting(SALES, "order", "PlaceOrder", fields).end() }
        server.end()
        val admit = telemetry.single("admit $SALES.order")
        admit.parentSpanId.assert().isEqualTo(server.spanContext.spanId)
        admit.attr(WowAttributes.OUTCOME).assert().isEqualTo(ObservedOutcome.OK.value)
    }

    @Test
    fun `a stage without propagated fields should be the child of the current span`(): Unit = runBlocking {
        val parent = telemetry.sdk.getTracer("app").spanBuilder("app").startSpan()
        parent.makeCurrent().use { observer.admitting(SALES, "order", "PlaceOrder", emptyMap()).end() }
        parent.end()
        telemetry.single("admit $SALES.order").parentSpanId.assert().isEqualTo(parent.spanContext.spanId)
    }

    @Test
    fun `an execution should time the commit by its outcome, and its decision and append be its children`(): Unit =
        runBlocking {
            val executing = observer.executing(command, PLACE_ORDER)
            executing.observe {
                observer.deciding(command).observe { }
                val appending = observer.appending(stream)
                appending.observe { appending.trace["traceparent"].assert().isNotNull() }
                executing.outcome(ObservedOutcome.COMMITTED)
            }
            observer.executing(command, PLACE_ORDER).observe { }
            val execute = telemetry.named("execute $ORDER").first()
            execute.attr(WowAttributes.COMMAND_ID).assert().isEqualTo("c-1")
            execute.attr(WowAttributes.COMMAND).assert().isEqualTo("$ORDER.PlaceOrder")
            execute.attr(WowAttributes.REQUEST_ID).assert().isEqualTo("r-1")
            execute.attr(WowAttributes.AGGREGATE_ID).assert().isEqualTo("o-1")
            telemetry.single("decide $ORDER").parentSpanId.assert().isEqualTo(execute.spanId)
            telemetry.single("append $ORDER").parentSpanId.assert().isEqualTo(execute.spanId)
            val committed = telemetry.meters.find(WowMetrics.COMMAND_DURATION.name)
                .tags(
                    WowMetrics.CONTEXT,
                    SALES,
                    WowMetrics.AGGREGATE,
                    "order",
                    WowMetrics.OUTCOME,
                    "committed"
                ).timer()!!
            committed.count().assert().isEqualTo(1L)
            // An execution that names no outcome ends `ok`.
            telemetry.meters.find(
                WowMetrics.COMMAND_DURATION.name
            ).tags(WowMetrics.OUTCOME, ObservedOutcome.OK.value).timer()!!
                .count().assert().isEqualTo(1L)
        }

    @Test
    fun `the execution span should carry the kernel's resolved command type, as the admission does`(): Unit =
        runBlocking {
            observer.executing(command, "$ORDER.Place").observe { }
            observer.admitting(SALES, "order", "$ORDER.Place", emptyMap()).end()
            telemetry.single("execute $ORDER").attr(WowAttributes.COMMAND).assert().isEqualTo("$ORDER.Place")
            telemetry.single("admit $SALES.order").attr(WowAttributes.COMMAND).assert().isEqualTo("$ORDER.Place")
        }

    @Test
    fun `stamped streams should be counted and timed by why, walked aggregates counted`() {
        val change = ObservedEvent.AccessStamped(ORDER, ObservedEvent.AccessStamped.Cause.CHANGE, 3, 12)
        observer.observed(change)
        observer.observed(ObservedEvent.AccessStamped(ORDER, ObservedEvent.AccessStamped.Cause.CHANGE, 2, 8))
        observer.observed(ObservedEvent.AccessStamped(ORDER, ObservedEvent.AccessStamped.Cause.WALK, 5, 4))
        observer.observed(ObservedEvent.AccessWalked(ORDER, 100, completed = false))
        observer.observed(ObservedEvent.AccessWalked(ORDER, 7, completed = true))
        val meters = telemetry.meters
        fun stamped(cause: String) =
            meters.get(WowMetrics.ACCESS_STAMPED.name).tags(WowMetrics.AGGREGATE, "order", WowMetrics.REASON, cause)
        stamped("change").counter().count().assert().isEqualTo(5.0)
        stamped("walk").counter().count().assert().isEqualTo(5.0)
        meters.get(WowMetrics.ACCESS_STAMP_DURATION.name)
            .tags(WowMetrics.CONTEXT, SALES, WowMetrics.REASON, "change").timer().count().assert().isEqualTo(2L)
        meters.get(WowMetrics.ACCESS_WALKED.name).tags(WowMetrics.AGGREGATE, "order").counter().count()
            .assert().isEqualTo(107.0)
        change.toString().assert().isEqualTo("AccessStamped(type=$ORDER, cause=CHANGE, streams=3, millis=12)")
        ObservedEvent.AccessWalked(ORDER, 7, true).assert()
            .isEqualTo(ObservedEvent.AccessWalked(ORDER, 7, completed = true))
    }

    @Test
    fun `an aggregate the background work skipped is counted by its type and work`() {
        val walk = ObservedEvent.MaintenanceSkipped(ORDER, ObservedEvent.MaintenanceSkipped.Work.ACCESS_WALK)
        val rewrite = ObservedEvent.MaintenanceSkipped(ORDER, ObservedEvent.MaintenanceSkipped.Work.SNAPSHOT_REWRITE)
        observer.observed(walk)
        observer.observed(walk)
        observer.observed(rewrite)
        fun skipped(work: String) = telemetry.meters.get(WowMetrics.MAINTENANCE_SKIPPED.name)
            .tags(WowMetrics.CONTEXT, SALES, WowMetrics.AGGREGATE, "order", WowMetrics.KIND, work).counter().count()
        skipped("access-walk").assert().isEqualTo(2.0)
        skipped("snapshot-rewrite").assert().isEqualTo(1.0)
        walk.toString().assert().isEqualTo("MaintenanceSkipped(type=$ORDER, work=ACCESS_WALK)")
    }

    @Test
    fun `a peer node's bypass and its return should be counted by context and kind, never by its address`() {
        observer.observed(ObservedEvent.PeerBypassed(SALES, "http://10.0.0.7:9093"))
        observer.observed(
            ObservedEvent.PeerRestored(SALES, "http://10.0.0.7:9093", 4_000, ObservedEvent.PeerRestored.Reason.RELISTED)
        )
        val meters = telemetry.meters
        listOf(WowMetrics.BYPASSED_KIND, "relisted").forEach { kind ->
            meters.get(WowMetrics.PEER_BYPASS_NOTICES.name)
                .tags(WowMetrics.CONTEXT, SALES, WowMetrics.KIND, kind).counter().count()
                .assert().isEqualTo(1.0)
        }
        meters.get(WowMetrics.PEER_BYPASS_NOTICES.name).counters().flatMap { it.id.tags }.map { it.key }.toSet()
            .assert().containsExactlyInAnyOrder(WowMetrics.CONTEXT, WowMetrics.KIND)
    }

    @Test
    fun `refusals, wait timeouts, dropped signals, failed forwards, tail reads and store fallbacks should be counted`() {
        observer.observed(ObservedEvent.Refused(ORDER, "wow.command.busy"))
        observer.observed(ObservedEvent.Refused(ORDER, "wow.command.busy"))
        observer.observed(ObservedEvent.WaitTimedOut(ORDER, Stage.COMMITTED))
        observer.observed(ObservedEvent.SignalDropped("node-2", ObservedEvent.SignalDropped.Reason.QUEUE_FULL))
        observer.observed(ObservedEvent.ForwardFailed(ORDER, ObservedEvent.ForwardFailed.Outcome.UNKNOWN))
        observer.observed(ObservedEvent.TailRead(SALES, 3, ObservedEvent.TailRead.Reason.GAP))
        observer.observed(ObservedEvent.StateCache(SALES, ObservedEvent.StateCache.Outcome.MISS))
        observer.observed(ObservedEvent.StateCache(SALES, ObservedEvent.StateCache.Outcome.EVICTED))
        observer.observed(ObservedEvent.StateCache(SALES, ObservedEvent.StateCache.Outcome.STALE))
        observer.observed(ObservedEvent.ReservationLost(SALES))
        observer.observed(ObservedEvent.OwnershipFenced(testGroup(SALES).group, 61_000))
        observer.observed(ObservedEvent.OwnershipRecovered(testGroup(SALES).group, 5_000))
        observer.observed(
            ObservedEvent.StoreFellBack(
                SALES,
                ObservedEvent.StoreFellBack.Capability.SNAPSHOT_TAIL_READ,
                ObservedEvent.StoreFellBack.Reason.FAILED
            )
        )
        val meters = telemetry.meters
        meters.get(WowMetrics.STORE_FALLBACKS.name).tags(
            WowMetrics.CONTEXT,
            SALES,
            WowMetrics.CAPABILITY,
            "snapshot-tail-read",
            WowMetrics.REASON,
            "failed",
        ).counter().count().assert().isEqualTo(1.0)
        meters.get(WowMetrics.RESERVATION_LOSSES.name)
            .tags(WowMetrics.CONTEXT, SALES).counter().count().assert().isEqualTo(1.0)
        listOf(WowMetrics.FENCED_KIND, WowMetrics.RECOVERED_KIND).forEach { kind ->
            meters.get(WowMetrics.FENCE_NOTICES.name)
                .tags(WowMetrics.GROUP, SALES, WowMetrics.KIND, kind).counter().count()
                .assert().isEqualTo(1.0)
        }
        meters.get(WowMetrics.STATE_CACHE_LOOKUPS.name).tags(WowMetrics.CONTEXT, SALES, WowMetrics.OUTCOME, "miss")
            .counter().count().assert().isEqualTo(1.0)
        // An eviction is not a lookup: it counts on its own.
        meters.get(WowMetrics.STATE_CACHE_EVICTIONS.name).tags(WowMetrics.CONTEXT, SALES).counter().count()
            .assert().isEqualTo(1.0)
        meters.find(WowMetrics.STATE_CACHE_LOOKUPS.name).tags(WowMetrics.OUTCOME, "evicted").counter().assert().isNull()
        // A state dropped as stale is neither a lookup nor an eviction.
        meters.get(WowMetrics.STATE_CACHE_INVALIDATIONS.name).tags(WowMetrics.CONTEXT, SALES).counter().count()
            .assert().isEqualTo(1.0)
        meters.find(WowMetrics.STATE_CACHE_LOOKUPS.name).tags(WowMetrics.OUTCOME, "stale").counter().assert().isNull()
        meters.get(
            WowMetrics.TAIL_READS.name
        ).tags(WowMetrics.CONTEXT, SALES, WowMetrics.REASON, "gap").counter().count()
            .assert().isEqualTo(1.0)
        meters.get(WowMetrics.COMMAND_REFUSALS.name)
            .tags(WowMetrics.CONTEXT, SALES, WowMetrics.ERROR_TYPE, "wow.command.busy")
            .counter().count().assert().isEqualTo(2.0)
        meters.get(WowMetrics.WAIT_TIMEOUTS.name).tags(WowMetrics.AGGREGATE, "order", WowMetrics.STAGE, "committed")
            .counter().count().assert().isEqualTo(1.0)
        meters.get(WowMetrics.SIGNAL_DROPS.name).tags(WowMetrics.REASON, "queue-full").counter().count()
            .assert().isEqualTo(1.0)
        meters.get(WowMetrics.FORWARD_FAILURES.name).tags(WowMetrics.OUTCOME, "unknown").counter().count()
            .assert().isEqualTo(1.0)
    }

    private fun dashboardObservedEvents(): List<ObservedEvent> = listOf(
        ObservedEvent.Refused(ORDER, "wow.command.busy"),
        ObservedEvent.Rejected(ORDER, "PlaceOrder", "sales.order.out_of_stock", withEvents = true),
        ObservedEvent.WaitTimedOut(ORDER, Stage.COMMITTED),
        ObservedEvent.SignalDropped("node-2", ObservedEvent.SignalDropped.Reason.QUEUE_FULL),
        ObservedEvent.ForwardFailed(ORDER, ObservedEvent.ForwardFailed.Outcome.UNKNOWN),
        ObservedEvent.StateCache(SALES, ObservedEvent.StateCache.Outcome.MISS),
        ObservedEvent.StateCache(SALES, ObservedEvent.StateCache.Outcome.EVICTED),
        ObservedEvent.ReservationLost(SALES),
        CommandHookFailed(ORDER, CommandHookFailed.Kind.COMPENSATION),
        ObservedEvent.StoreFellBack(
            SALES,
            ObservedEvent.StoreFellBack.Capability.SNAPSHOT_TAIL_READ,
            ObservedEvent.StoreFellBack.Reason.FAILED,
        ),
        ObservedEvent.PartitionPaused(testGroup("sales"), "Board.onEvent", 3, "down"),
        ObservedEvent.PartitionResumed(testGroup("sales"), "Board.onEvent", 3, 1_500),
        ObservedEvent.PartitionThrottled(testGroup("sales"), "Board.onEvent", 3, true),
        ObservedEvent.Backpressured(testGroup("sales"), "Board.onEvent", 3, "wow.command.busy"),
        ObservedEvent.TailRead(SALES, 3, ObservedEvent.TailRead.Reason.GAP),
        ObservedEvent.Undecodable("orders", 0, 7, parked = true),
        ObservedEvent.OffsetGap("orders", 0),
        TrimmedStart("orders", 1, 7),
    )

    @Test
    fun `a route looked up again should count by what it found, and the reads made apart`() {
        observer.observed(ObservedEvent.RouteLookedUp(ORDER, ObservedEvent.RouteLookedUp.Outcome.OWNER, read = true))
        observer.observed(ObservedEvent.RouteLookedUp(ORDER, ObservedEvent.RouteLookedUp.Outcome.OWNER, read = false))
        observer.observed(ObservedEvent.RouteLookedUp(ORDER, ObservedEvent.RouteLookedUp.Outcome.FAILED, read = false))
        val meters = telemetry.meters
        fun lookups(outcome: String) = meters.get(WowMetrics.ROUTE_LOOKUPS.name)
            .tags(WowMetrics.CONTEXT, SALES, WowMetrics.OUTCOME, outcome).counter().count()
        listOf(lookups("owner"), lookups("failed")).assert().containsExactly(2.0, 1.0)
        // One of them made the read; the others took it, or a failed one's back-off.
        meters.get(WowMetrics.ROUTE_READS.name).tags(WowMetrics.CONTEXT, SALES).counter().count()
            .assert().isEqualTo(1.0)
    }

    @Test
    fun `rejections should be counted by their code, apart from refusals, with or without events`() {
        observer.observed(ObservedEvent.Rejected(ORDER, "PlaceOrder", "sales.order.out_of_stock", withEvents = true))
        observer.observed(ObservedEvent.Rejected(ORDER, "PlaceOrder", "sales.order.out_of_stock", withEvents = false))
        observer.observed(ObservedEvent.Rejected(ORDER, "PlaceOrder", "sales.order.closed", withEvents = false))
        val meters = telemetry.meters
        meters.get(WowMetrics.COMMAND_REJECTIONS.name).tags(
            WowMetrics.CONTEXT,
            SALES,
            WowMetrics.AGGREGATE,
            "order",
            WowMetrics.ERROR_TYPE,
            "sales.order.out_of_stock",
        ).counter().count().assert().isEqualTo(2.0)
        meters.get(WowMetrics.COMMAND_REJECTIONS.name).tags(WowMetrics.ERROR_TYPE, "sales.order.closed")
            .counter().count().assert().isEqualTo(1.0)
        // A rejection is the business's answer, not a refusal before the kernel.
        meters.find(WowMetrics.COMMAND_REFUSALS.name).counter().assert().isNull()
    }

    @Test
    fun `command hook failures should be counted by aggregate and kind`() {
        observer.observed(CommandHookFailed(ORDER, CommandHookFailed.Kind.COMPENSATION))
        observer.observed(CommandHookFailed(ORDER, CommandHookFailed.Kind.AFTER_APPEND))
        listOf("compensation", "after-append").forEach { kind ->
            telemetry.meters.get(WowMetrics.COMMAND_HOOK_FAILURES.name)
                .tags(WowMetrics.CONTEXT, SALES, WowMetrics.AGGREGATE, "order", WowMetrics.KIND, kind)
                .counter().count().assert().isEqualTo(1.0)
        }
    }

    @Test
    fun `every stage and every observed event should record under the metric names a dashboard reads`(): Unit =
        runBlocking {
            observer.admitting(SALES, "order", "PlaceOrder", emptyMap()).observe { }
            observer.executing(command, PLACE_ORDER).observe { }
            observer.deciding(command).observe { }
            observer.appending(stream).observe { }
            observer.handling(testGroup(SALES), "Board.onOrder", SALES, stream, emptyMap(), null).observe { }
            observer.firing(
                Timer(
                    "t",
                    ref,
                    "expire",
                    2,
                    0,
                    ScheduleRule.At(9_000),
                    9_000,
                    ref,
                    "$ORDER.CancelOrder",
                    "{}",
                    sourceRequestId = "req-t",
                    sourceAppendId = "append-1",
                ),
            ).observe { }
            dashboardObservedEvents().forEach(observer::observed)
            telemetry.meters.find(WowMetrics.OFFSET_GAPS.name).tags(WowMetrics.OFFSET_GAPS.tagsOf("orders")).counter()!!
                .count().assert().isEqualTo(1.0)
            // A first read past records deleted is no gap, and counted apart.
            telemetry.meters.find(WowMetrics.TRIMMED_STARTS.name).tags(WowMetrics.TRIMMED_STARTS.tagsOf("orders"))
                .counter()!!.count().assert().isEqualTo(1.0)
            // The names dashboards and alerts are built on: a change here is a breaking change for operators.
            telemetry.meters.meters.map { it.id.name }.toSortedSet().assert().containsExactly(
                "wow.command.duration",
                "wow.command.forward.failures",
                "wow.command.hook.failures",
                "wow.command.refusals",
                "wow.command.rejections",
                "wow.log.tail.reads",
                "wow.reservation.losses",
                "wow.state_cache.evictions",
                "wow.state_cache.lookups",
                "wow.store.fallbacks",
                "wow.subscription.backpressure.refusals",
                "wow.subscription.lag",
                "wow.subscription.offset.gaps",
                "wow.subscription.paused.notices",
                "wow.subscription.throttled.notices",
                "wow.subscription.trimmed.starts",
                "wow.subscription.undecodable.messages",
                "wow.timer.delay",
                "wow.wait.signal.drops",
                "wow.wait.timeouts",
            )
        }

    @Test
    fun `a shared state's rebuild should count by whether the gate held it and how it ended, timing a gated wait`() {
        observer.observed(ObservedEvent.StateRebuilt(ORDER, false, ObservedEvent.StateRebuilt.Outcome.RAN, 0))
        observer.observed(ObservedEvent.StateRebuilt(ORDER, true, ObservedEvent.StateRebuilt.Outcome.RAN, 30))
        observer.observed(ObservedEvent.StateRebuilt(ORDER, true, ObservedEvent.StateRebuilt.Outcome.REFUSED, 200))
        val meters = telemetry.meters
        fun rebuilds(kind: String, outcome: String) = meters.get(WowMetrics.SHARED_STATE_REBUILDS.name).tags(
            WowMetrics.CONTEXT,
            ORDER.context,
            WowMetrics.AGGREGATE,
            ORDER.name,
            WowMetrics.KIND,
            kind,
            WowMetrics.OUTCOME,
            outcome,
        ).counter().count()
        rebuilds("ungated", "ran").assert().isEqualTo(1.0)
        rebuilds("gated", "ran").assert().isEqualTo(1.0)
        rebuilds("gated", "refused").assert().isEqualTo(1.0)
        fun waited(outcome: String) =
            meters.get(WowMetrics.SHARED_STATE_REBUILD_WAIT.name).tags(WowMetrics.OUTCOME, outcome).timer()
        // Only a gated rebuild waits for a permit: the ungated one is not timed.
        waited("ran").count().assert().isEqualTo(1)
        waited("ran").totalTime(TimeUnit.MILLISECONDS).assert().isEqualTo(30.0)
        waited("refused").totalTime(TimeUnit.MILLISECONDS).assert().isEqualTo(200.0)
    }

    @Test
    fun `every value of a closed set should tag its meter as it always has`() {
        ObservedEvent.SignalDropped.Reason.entries.forEach { observer.observed(ObservedEvent.SignalDropped("n", it)) }
        ObservedEvent.ForwardFailed.Outcome.entries.forEach {
            observer.observed(
                ObservedEvent.ForwardFailed(ORDER, it)
            )
        }
        ObservedEvent.StateCache.Outcome.entries.forEach { observer.observed(ObservedEvent.StateCache(SALES, it)) }
        ObservedEvent.TailRead.Reason.entries.forEach { observer.observed(ObservedEvent.TailRead(SALES, 0, it)) }
        ObservedEvent.StoreFellBack.Capability.entries.forEach { capability ->
            ObservedEvent.StoreFellBack.Reason.entries.forEach {
                observer.observed(ObservedEvent.StoreFellBack(SALES, capability, it))
            }
        }
        ObservedEvent.SnapshotLoaded.Outcome.entries.forEach {
            observer.observed(ObservedEvent.SnapshotLoaded(ORDER, it, 1_500_000L))
        }
        ObservedEvent.Fatal.Component.entries.forEach {
            observer.observed(ObservedEvent.Fatal(it, "svc/sales", "java.lang.OutOfMemoryError"))
        }
        fun tags(meter: String, tag: String) =
            telemetry.meters.find(meter).counters().mapNotNull { it.id.getTag(tag) }.toSortedSet()
        tags(WowMetrics.SIGNAL_DROPS.name, WowMetrics.REASON).assert()
            .containsExactly("closed", "expired", "failed", "queue-full", "refused")
        tags(WowMetrics.FORWARD_FAILURES.name, WowMetrics.OUTCOME).assert().containsExactly("busy", "local", "unknown")
        tags(WowMetrics.STATE_CACHE_LOOKUPS.name, WowMetrics.OUTCOME).assert().containsExactly("hit", "miss")
        telemetry.meters.get(WowMetrics.STATE_CACHE_EVICTIONS.name).counter().count().assert().isEqualTo(1.0)
        telemetry.meters.get(WowMetrics.STATE_CACHE_INVALIDATIONS.name).counter().count().assert().isEqualTo(1.0)
        tags(WowMetrics.TAIL_READS.name, WowMetrics.REASON).assert()
            .containsExactly("backstop", "gap", "idle", "overflow", "scheduled", "start")
        tags(WowMetrics.STORE_FALLBACKS.name, WowMetrics.CAPABILITY).assert()
            .containsExactly("snapshot-load", "snapshot-tail-read")
        tags(WowMetrics.STORE_FALLBACKS.name, WowMetrics.REASON).assert()
            .containsExactly("failed", "skipped", "timed-out", "unsupported")
        telemetry.meters.find(WowMetrics.SNAPSHOT_LOAD_DURATION.name).timers()
            .mapNotNull { it.id.getTag(WowMetrics.OUTCOME) }.toSortedSet().assert()
            .containsExactly("discarded", "failed", "hit", "miss", "skipped", "timed-out")
        tags(WowMetrics.FATAL_ERRORS.name, WowMetrics.KIND).assert().containsExactly(
            "append-queue",
            "executor",
            "ledger",
            "membership",
            "node",
            "ownership",
            "subscription",
            "timer",
        )
    }

    @Test
    fun `a fatal error should be counted by the part of the node that met it and the error's class`() {
        val fatal = ObservedEvent.Fatal(ObservedEvent.Fatal.Component.TIMER, "sales", "java.lang.OutOfMemoryError")
        repeat(2) { observer.observed(fatal) }
        telemetry.meters.get(WowMetrics.FATAL_ERRORS.name)
            .tags(WowMetrics.FATAL_ERRORS.tagsOf("timer", "java.lang.OutOfMemoryError"))
            .counter().count().assert().isEqualTo(2.0)
    }

    @Test
    fun `the throttles of a partition and its backpressured attempts should be counted`() {
        observer.observed(ObservedEvent.PartitionThrottled(testGroup("sales"), "Board.onEvent", 3, true))
        observer.observed(ObservedEvent.PartitionThrottled(testGroup("sales"), "Board.onEvent", 3, false))
        observer.observed(ObservedEvent.Backpressured(testGroup("sales"), "Board.onEvent", 3, "wow.wait.timeout"))
        observer.observed(ObservedEvent.Backpressured(testGroup("sales"), "Board.onEvent", 3, "wow.wait.timeout"))
        listOf(WowMetrics.THROTTLED_KIND, WowMetrics.UNTHROTTLED_KIND).forEach {
            telemetry.meters.get(WowMetrics.THROTTLED_NOTICES.name)
                .tags(*board, WowMetrics.KIND, it)
                .counter().count().assert().isEqualTo(1.0)
        }
        telemetry.meters.get(WowMetrics.BACKPRESSURE_REFUSALS.name)
            .tags(*board, WowMetrics.ERROR_TYPE, "wow.wait.timeout").counter().count()
            .assert().isEqualTo(2.0)
    }

    @Test
    fun `the pauses of a partition and its resumes should be counted`() {
        observer.observed(ObservedEvent.PartitionPaused(testGroup("sales"), "Board.onEvent", 3, "a systemic failure"))
        observer.observed(ObservedEvent.PartitionResumed(testGroup("sales"), "Board.onEvent", 3, 1_500))
        observer.observed(ObservedEvent.PartitionPaused(testGroup("sales"), "Board.onEvent", 3, "a systemic failure"))
        telemetry.meters.get(WowMetrics.PAUSED_NOTICES.name).tags(*board, WowMetrics.KIND, WowMetrics.PAUSED_KIND)
            .counter().count().assert().isEqualTo(2.0)
        telemetry.meters.get(WowMetrics.PAUSED_NOTICES.name).tags(*board, WowMetrics.KIND, WowMetrics.RESUMED_KIND)
            .counter().count().assert().isEqualTo(1.0)
    }

    @Test
    fun `a failure should be recorded on the span by its class alone, a cancellation only named`(): Unit = runBlocking {
        assertThrows<IllegalStateException> {
            observer.executing(command, PLACE_ORDER).observe { error("The store is down.") }
        }
        assertThrows<CancellationException> {
            observer.executing(command, PLACE_ORDER).observe { throw CancellationException("The caller left.") }
        }
        val (failed, cancelled) = telemetry.named("execute $ORDER")
        failed.status.statusCode.assert().isEqualTo(StatusCode.ERROR)
        failed.status.description.assert().isEqualTo(IllegalStateException::class.java.name)
        failed.events.assert().isEmpty()
        failed.attr(WowAttributes.OUTCOME).assert().isEqualTo(ObservedOutcome.ERROR.value)
        failed.attr(WowAttributes.ERROR_TYPE).assert().isEqualTo(IllegalStateException::class.java.name)
        cancelled.status.statusCode.assert().isEqualTo(StatusCode.UNSET)
        cancelled.attr(WowAttributes.OUTCOME).assert().isEqualTo(ObservedOutcome.CANCELLED.value)
        listOf(ObservedOutcome.ERROR.value, ObservedOutcome.CANCELLED.value).forEach { outcome ->
            telemetry.meters.find(WowMetrics.COMMAND_DURATION.name).tags(WowMetrics.OUTCOME, outcome).timer()!!
                .count().assert().isEqualTo(1L)
        }
    }

    @Test
    fun `a handling of the log should continue the entry's trace and time the subscription's lag`(): Unit =
        runBlocking {
            val (append, fields) = remote()
            observer.handling(testGroup(SALES), "Board.onOrder", SALES, stream, fields, null).observe { }
            val handle = telemetry.single("handle Board.onOrder")
            handle.kind.assert().isEqualTo(SpanKind.INTERNAL)
            handle.parentSpanId.assert().isEqualTo(append.spanContext.spanId)
            handle.attr(WowAttributes.SUBSCRIPTION).assert().isEqualTo("Board.onOrder")
            handle.attr(WowAttributes.GROUP).assert().isEqualTo(SALES)
            handle.attr(WowAttributes.INCARNATION).assert().isNull()
            val lag = telemetry.meters.find(WowMetrics.SUBSCRIPTION_LAG.name)
                .tags(WowMetrics.SUBSCRIPTION_LAG.tagsOf(SALES, "", "Board.onOrder")).timer()!!
            lag.count().assert().isEqualTo(1L)
            lag.totalTime(TimeUnit.MILLISECONDS).assert().isEqualTo(1_000.0)
        }

    @Test
    fun `an imported commit's lag should count from when it was written, not from when it occurred`(): Unit =
        runBlocking {
            // Created years before in the system it came from, written 500 ms ago.
            val imported = stream.copyWith(commitTime = 1_000, headers = mapOf(EventStreamRecord.WRITTEN_AT to "9500"))
            observer.handling(testGroup(SALES), "Board.onOrder", SALES, imported, emptyMap(), null).observe { }
            val lag = telemetry.meters.find(WowMetrics.SUBSCRIPTION_LAG.name)
                .tags(WowMetrics.SUBSCRIPTION_LAG.tagsOf(SALES, "", "Board.onOrder")).timer()!!
            lag.totalTime(TimeUnit.MILLISECONDS).assert().isEqualTo(500.0)
        }

    @Test
    fun `a handling of a topic should be a consumer span, and a message without a commit time lag nothing`(): Unit =
        runBlocking {
            observer.handling(
                me.ahoo.wow.spi.subscription.CheckpointGroup.of(testGroup("intake:$STOCK").group, "inc-1"),
                "wow.commands",
                STOCK,
                stream.copyWith(commitTime = 0),
                emptyMap(),
                "wow.stock.commands"
            )
                .observe { }
            val process = telemetry.single("process wow.stock.commands")
            process.kind.assert().isEqualTo(SpanKind.CONSUMER)
            process.attr(WowAttributes.MESSAGING_SYSTEM).assert().isEqualTo(OtelObserver.MEMORY_SYSTEM)
            process.attr(WowAttributes.MESSAGING_DESTINATION).assert().isEqualTo("wow.stock.commands")
            process.attr(WowAttributes.MESSAGING_OPERATION_NAME).assert().isEqualTo("process")
            process.attr(WowAttributes.MESSAGING_OPERATION).assert().isEqualTo("process")
            process.attr(WowAttributes.GROUP).assert().isEqualTo("intake:$STOCK")
            process.attr(WowAttributes.INCARNATION).assert().isEqualTo("inc-1")
            telemetry.meters.find(WowMetrics.SUBSCRIPTION_LAG.name).timer().assert().isNull()
        }

    @Test
    fun `a timer's firing should be a span, its delay past the due time timed`(): Unit = runBlocking {
        fun timer(dueAt: Long) = Timer(
            id = "$ref#expire@2",
            owner = ref,
            key = "expire",
            version = 2,
            partition = 0,
            rule = ScheduleRule.At(dueAt),
            dueAt = dueAt,
            target = ref,
            commandType = "$ORDER.CancelOrder",
            body = "{}",
            sourceRequestId = "req-1",
            sourceAppendId = "append-1",
        )
        observer.firing(timer(9_750)).observe { }
        // A timer fired before its due time, by this node's clock, is not late.
        observer.firing(timer(20_000)).observe { }
        val fire = telemetry.named("fire $ORDER.CancelOrder").first()
        fire.attr(WowAttributes.TIMER_ID).assert().isEqualTo("$ref#expire@2")
        val delay = telemetry.meters.find(WowMetrics.TIMER_DELAY.name).tags(WowMetrics.CONTEXT, SALES).timer()!!
        delay.count().assert().isEqualTo(2L)
        delay.totalTime(TimeUnit.MILLISECONDS).assert().isEqualTo(250.0)
    }

    @Test
    fun `a claimed timer's delay should be from its slot's due time, as the firing loop sends it (#6857)`(): Unit =
        runBlocking {
            val due = 1_000L
            // The firing loop claims a timer before it sends it (TimerRunner.attempt): FIRING, looked at again after
            // the claim timeout (30 s), its slot still due when it was; the firer is given that claimed row.
            val claimed = Timer(
                id = "$ref#expire@2",
                owner = ref,
                key = "expire",
                version = 2,
                partition = 0,
                rule = ScheduleRule.At(due),
                dueAt = telemetry.now + CLAIM_TIMEOUT_MILLIS,
                target = ref,
                commandType = "$ORDER.CancelOrder",
                body = "{}",
                sourceRequestId = "req-1",
                sourceAppendId = "append-1",
                status = TimerStatus.FIRING,
                slotDueAt = due,
            )
            observer.firing(claimed).observe { }
            val delay = telemetry.meters.find(WowMetrics.TIMER_DELAY.name).tags(WowMetrics.CONTEXT, SALES).timer()!!
            delay.totalTime(TimeUnit.MILLISECONDS).assert().isEqualTo((telemetry.now - due).toDouble())
        }

    @Test
    fun `a trace resumed from its fields should make its span current, and nothing should be resumed without`(): Unit =
        runBlocking {
            observer.resuming(emptyMap()).assert().isSameAs(EmptyCoroutineContext)
            val (forwarder, fields) = remote()
            val resumed = observer.resuming(fields) as OtelTraceContext
            withContext(resumed) {
                Span.current().spanContext.spanId.assert().isEqualTo(forwarder.spanContext.spanId)
                currentCoroutineContext().trace.assert().isEqualTo(fields)
                currentCoroutineContext()[TraceContext].assert().isSameAs(resumed)
            }
            Span.current().spanContext.isValid.assert().isFalse()
            resumed.toString().assert().startsWith("OtelTraceContext(")
        }

    private companion object {
        /** The kernel's resolved type name of [PlaceOrder]. */
        val PLACE_ORDER = "$ORDER.PlaceOrder"

        /** The firing loop's claim timeout by default: a claimed timer is looked at again this much later. */
        const val CLAIM_TIMEOUT_MILLIS = 30_000L
    }
}
