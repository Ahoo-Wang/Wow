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

package me.ahoo.wow.runtime.ledger

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.ledger.ApplyParkedRetrySpec
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerCommand
import me.ahoo.wow.api.ledger.LedgerEntry
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.LedgerResolution
import me.ahoo.wow.api.ledger.MarkParkedRecoverable
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.ledger.RetryParked
import me.ahoo.wow.api.ledger.SkipParked
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.subscription.Appender
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.cart
import me.ahoo.wow.runtime.subscription.endsParking
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The ledger's system commands on the owning service (decision D141): taken from the ops context's saga alone
 * (decision D226), run, and published.
 */
class LedgerCommandsTest {
    private val log = InMemoryEventLog(partitions = 2)
    private val appender = Appender(log)
    private val scanOnResolve = AtomicBoolean(false)

    /** The ledger, which scans the publisher right after it resolves an entry while [scanOnResolve] is set. */
    private val ledger: FailureLedger = ScanningLedger(InMemoryFailureLedger())

    private inner class ScanningLedger(private val inner: FailureLedger) : FailureLedger by inner {
        override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean =
            inner.replace(before, after).also { ok ->
                val resolved = ok && endsParking(before, after)
                if (resolved && scanOnResolve.get()) publisher.scan()
            }
    }

    private val failing = AtomicBoolean(true)
    private val handled = CopyOnWriteArrayList<String>()
    private val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
        if (failing.get()) error("${entry.ref.id} is broken")
        handled += entry.ref.id
    }
    private val spec = ParkedRetrySpec(maxRetries = 2, initialBackoff = 1.hours, claimTtl = 1.seconds)
    private val runtime = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(subscription),
        testOptions(maxAttempts = 1).copyWith(parked = ParkedRetryOptions(spec, scanInterval = 1.hours)),
    )
    private val ops = ParkedOps { listOf(ParkedOps.Scope.of(runtime)) }
    private val clock = SettableClock()
    private val sent = CopyOnWriteArrayList<CommandWire>()
    private val publisher = LedgerPublisher("shop-service", LedgerPublishing(), ops, { sent += it }, clock = clock)
    private val commands = LedgerCommands(ops, Ledger.OPS_CONTEXT) { publisher }

    private suspend fun parkAll(vararg ids: String, start: Boolean = true) {
        ids.forEach { appender.append(it) }
        runtime.start(setOf(0, 1))
        eventually { ledger.list(SubscriptionId("shop", NAME)).size == ids.size }
        if (!start) runtime.stop()
    }

    private fun wire(command: LedgerCommand, operator: Operator? = ALICE): CommandWire = wire(
        Ledger.nameOf(command.javaClass)!!,
        ClusterCodec.mapper.valueToTree(command),
        command.toRef(),
        operator,
    )

    /** A ledger command as the ops context's saga derives it ([source]): with a causation, its reply to that context. */
    private fun wire(
        type: String,
        body: JsonNode,
        ref: AggregateRef = cart("x1"),
        operator: Operator? = ALICE,
        source: String? = Ledger.OPS_CONTEXT,
        causation: Causation? = CAUSATION,
    ) = CommandWire(
        type,
        "c-1",
        "r-1",
        ref,
        body,
        scope = Scope.NONE,
        causation = causation,
        operator = operator,
        replyTo = source?.let { ReplyTo(it, "ParkedOperationSaga.onParkedChanged", PARKED_ENTRY, 2, partition = 0) },
    )

    private fun wire(command: LedgerCommand, source: String?, causation: Causation? = CAUSATION): CommandWire = wire(
        Ledger.nameOf(command.javaClass)!!,
        ClusterCodec.mapper.valueToTree(command),
        command.toRef(),
        source = source,
        causation = causation,
    )

    private fun lastRecord(): JsonNode = sent.last().record

    /** This command under another id and ops request version, as the ops saga sends each request. */
    private fun CommandWire.withId(id: String, requestVersion: Int = replyTo?.version ?: 2): CommandWire =
        CommandWire(
            type,
            id,
            requestId,
            ref,
            body,
            causation = causation,
            operator = operator,
            replyTo = replyTo?.let { ReplyTo(it.context, it.subscription, it.ref, requestVersion, it.partition) },
        )

    /** The parking the ledger holds of [ref]. */
    private suspend fun parkingOf(ref: AggregateRef): String =
        ledger.parked(SubscriptionId("shop", NAME), ref)!!.parkingId

    /** A skip of [ref]'s entry, naming the parking the ledger holds, as the ops saga sends one. */
    private suspend fun skipOf(ref: AggregateRef): SkipParked = SkipParked.of(NAME, ref, parkingOf(ref))

    /** A retry of [ref]'s entry, naming the parking the ledger holds, as the ops saga sends one. */
    private suspend fun retryOf(ref: AggregateRef): RetryParked = RetryParked.of(NAME, ref, parkingOf(ref))

    /** Each ledger command on [ref]'s parking [parkingId]. */
    private fun commandsOn(ref: AggregateRef, parkingId: String): List<LedgerCommand> = listOf(
        RetryParked.of(NAME, ref, parkingId),
        SkipParked.of(NAME, ref, parkingId),
        MarkParkedRecoverable.of(NAME, ref, parkingId, Recoverable.UNRECOVERABLE),
        ApplyParkedRetrySpec.of(NAME, ref, parkingId, maxRetries = 0),
    )

    /**
     * The flake of LedgerNodeTest and EshopLedgerOpsTest: the reconciliation scan ran after the retry resolved the
     * entry and before the retry published its outcome, so it published the entry as RESOLVED first, and ops kept
     * that. Here the scan runs exactly there, every time.
     */
    @Test
    fun `a scan between an action's resolution and its publication leaves the outcome to the action`(): Unit =
        runBlocking {
            parkAll("x1", "x2")
            publisher.scan()
            failing.set(false)
            scanOnResolve.set(true)
            commands.execute(wire(retryOf(X1))).assert().isNull()
            commands.execute(wire(skipOf(cart("x2")))).assert().isNull()
            scanOnResolve.set(false)
            publisher.scan()
            sent.filter { it.type.endsWith(Ledger.RECORD_RESOLVED) }
                .map { it.record["aggregate"]["id"].asString() to it.record["outcome"].asString() }
                .assert().containsExactly("x1" to LedgerResolution.RETRIED, "x2" to LedgerResolution.SKIPPED)
            runtime.stop()
        }

    @Test
    fun `a retry of an entry this node runs handles it again and publishes it resolved`(): Unit = runBlocking {
        parkAll("x1")
        commands.execute(wire(retryOf(X1))).assert().isNull()
        sent.last().record["outcome"].assert().isNull()
        ClusterCodec.mapper.treeToValue(lastRecord(), LedgerEntry::class.java).let {
            it.fromVersion.assert().isEqualTo(1)
            it.parkingId.assert().describedAs("the retry failed again: another parking").isEqualTo(parkingOf(X1))
        }
        failing.set(false)
        val parkingId = parkingOf(X1)
        // This node publishes the resolution under the parking it resolved, whether or not it published that before.
        commands.execute(wire(RetryParked.of(NAME, X1, parkingId))).assert().isNull()
        handled.assert().containsExactly("x1")
        ClusterCodec.mapper.treeToValue(lastRecord(), LedgerResolution::class.java).let {
            it.outcome.assert().isEqualTo(LedgerResolution.RETRIED)
            it.context.assert().isEqualTo("shop")
            it.parkingId.assert().isEqualTo(parkingId)
        }
        commands.execute(wire(RetryParked.of(NAME, X1, parkingId))).assert().isNull()
        lastRecord()["outcome"].asString().assert().isEqualTo(LedgerResolution.NOT_PARKED)
        runtime.stop()
    }

    @Test
    fun `an action on a parking resolved already publishes not-parked of that parking, not of whatever ops holds`():
        Unit = runBlocking {
        // Ops may hold a later parking another node recorded meanwhile: the resolution ends the one the action names.
        parkAll("x1")
        val parkingId = parkingOf(X1)
        failing.set(false)
        commands.execute(wire(RetryParked.of(NAME, X1, parkingId))).assert().isNull()
        lastRecord()["outcome"].asString().assert().isEqualTo(LedgerResolution.RETRIED)
        commandsOn(X1, parkingId).forEachIndexed { index, command ->
            val type = command.javaClass.simpleName
            commands.execute(wire(command).withId("late-$index")).assert().describedAs(type).isNull()
            val notParked = ClusterCodec.mapper.treeToValue(lastRecord(), LedgerResolution::class.java)
            notParked.outcome.assert().describedAs(type).isEqualTo(LedgerResolution.NOT_PARKED)
            notParked.parkingId.assert().describedAs(type).isEqualTo(parkingId)
        }
        // Each answer is a request of its own, so ops closes the parking even when it took an earlier one.
        sent.map { it.requestId }.distinct().size.assert().isEqualTo(sent.size)
        runtime.stop()
    }

    @Test
    fun `an action on a parking resolved and parked again in the same millisecond is stale and discards nothing`():
        Unit = runBlocking {
        val broken = CopyOnWriteArrayList(listOf(1))
        val versions = CopyOnWriteArrayList<Int>()
        val frozenLedger = InMemoryFailureLedger()
        val sub = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
            if (entry.version in broken) error("version ${entry.version} is broken")
            versions += entry.version
        }
        val frozen = SubscriptionRuntime(
            testGroup("group"),
            log,
            InMemoryCheckpointStore(),
            frozenLedger,
            listOf(sub),
            testOptions(maxAttempts = 1).copyWith(parked = ParkedRetryOptions(spec, scanInterval = 1.hours)),
            Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), ZoneOffset.UTC),
        )
        val id = SubscriptionId("shop", NAME)
        val frozenOps = ParkedOps { listOf(ParkedOps.Scope.of(frozen)) }
        val frozenPublisher = LedgerPublisher("shop-service", LedgerPublishing(), frozenOps, { sent += it }, clock)
        val frozenCommands = LedgerCommands(frozenOps, Ledger.OPS_CONTEXT) { frozenPublisher }
        appender.append("x1")
        frozen.start(setOf(0, 1))
        try {
            // Version 1 parks as A; a retry handles it; version 2 parks as B, and version 3 waits behind it.
            eventually { frozenLedger.parked(id, X1) != null }
            val first = frozenLedger.parked(id, X1)!!
            broken.clear()
            frozenCommands.execute(wire(RetryParked.of(NAME, X1, first.parkingId))).assert().isNull()
            broken += 2
            appender.append("x1")
            eventually { frozenLedger.parked(id, X1) != null }
            val third = appender.append("x1")
            eventually { frozenLedger.parked(id, X1)!!.heldThrough == third }
            val second = frozenLedger.parked(id, X1)!!
            second.failedAt.assert().describedAs("the two parkings share their time").isEqualTo(first.failedAt)
            second.parkingId.assert().isNotEqualTo(first.parkingId)

            commandsOn(X1, first.parkingId).forEach { command ->
                val refused = frozenCommands.execute(wire(command))!!
                refused.code.assert().isEqualTo(FrameworkCodes.LEDGER_STALE)
                refused.message.assert().contains(first.parkingId, second.parkingId)
            }
            // B stands as it was, with what it holds back: nothing of versions 2 and 3 is discarded.
            val held = frozenLedger.parked(id, X1)!!
            held.parkingId.assert().isEqualTo(second.parkingId)
            held.fromVersion.assert().isEqualTo(2)
            held.heldThrough.assert().isEqualTo(third)
            held.request.assert().isNull()
            held.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
            held.retrySpec.assert().isNull()
            versions.assert().containsExactly(1)
            lastRecord()["parkingId"].asString().assert().isEqualTo(second.parkingId)

            broken.clear()
            frozenCommands.execute(wire(RetryParked.of(NAME, X1, second.parkingId))).assert().isNull()
            versions.assert().containsExactly(1, 2, 3)
            lastRecord()["outcome"].asString().assert().isEqualTo(LedgerResolution.RETRIED)
        } finally {
            frozen.stop()
        }
    }

    @Test
    fun `an action that leaves the entry as it was is published under a request id of its own to that action`():
        Unit = runBlocking {
        parkAll("x1")
        val spec = ApplyParkedRetrySpec.of(NAME, X1, parkingOf(X1), maxRetries = 0)
        commands.execute(wire(spec)).assert().isNull()
        val applied = sent.last()
        // The same spec again, as the console sends a spec it shows unchanged: the entry stays as it was.
        commands.execute(wire(spec).withId("c-2", requestVersion = 3)).assert().isNull()
        val answer = sent.last()
        answer.type.assert().isEqualTo(applied.type)
        answer.record["answering"].asString().assert().isEqualTo("3")
        answer.record["revision"].asLong().assert().isGreaterThan(applied.record["revision"].asLong())
        listOf("recordedAt", "revision", "answering").forEach { field ->
            (answer.record as ObjectNode).remove(field)
            (applied.record as ObjectNode).remove(field)
        }
        answer.record.assert().describedAs("the entry as it was").isEqualTo(applied.record)
        answer.requestId.assert().describedAs("ops takes it as the answer, not a duplicate")
            .isNotEqualTo(applied.requestId)
        // Immediate scans skip the already-delivered entry; the confirmation is a request of its own, and so is the 24h
        // drift reconciliation, under its period bucket id.
        val countAfterAnswer = sent.size
        publisher.scan()
        sent.size.assert().isEqualTo(countAfterAnswer)
        clock.advance(LedgerPublisher.CONFIRM_DELAY)
        publisher.scan()
        sent.size.assert().isEqualTo(countAfterAnswer + 1)
        val confirmation = sent.last().requestId
        confirmation.assert().isNotEqualTo(applied.requestId).isNotEqualTo(answer.requestId)
        clock.advance(24.hours)
        publisher.scan()
        sent.size.assert().isEqualTo(countAfterAnswer + 2)
        sent.last().requestId.assert().isNotEqualTo(answer.requestId)
        sent.last().requestId.assert().isNotEqualTo(applied.requestId)
        sent.last().requestId.assert().isNotEqualTo(confirmation)
        runtime.stop()
    }

    @Test
    fun `an operator answer the broker refused is retried by scans under that answer's request id until delivered (#9042)`():
        Unit = runBlocking {
        val refuse = AtomicBoolean(false)
        val refused = CopyOnWriteArrayList<CommandWire>()
        val delivered = CopyOnWriteArrayList<CommandWire>()
        val flakyClock = SettableClock()
        val flakyPublisher = LedgerPublisher("shop-service", LedgerPublishing(), ops, { wire ->
            if (refuse.get()) {
                refused += wire
                error("The broker is down.")
            }
            delivered += wire
        }, clock = flakyClock)
        val flakyCommands = LedgerCommands(ops, Ledger.OPS_CONTEXT) { flakyPublisher }
        try {
            parkAll("x1")
            val spec = ApplyParkedRetrySpec.of(NAME, X1, parkingOf(X1), maxRetries = 0)
            flakyCommands.execute(wire(spec)).assert().isNull()
            val applied = delivered.last()

            // The same spec again leaves the entry as it was; broker refuses the answer.
            refuse.set(true)
            flakyCommands.execute(wire(spec).withId("c-2")).assert().isNull()
            val answerRequestId = refused.single().requestId
            answerRequestId.assert().isNotEqualTo(applied.requestId)

            // Broker still refuses on the next scan: the pending answer stays pending under the same request id.
            flakyPublisher.scan()
            refused.last().requestId.assert().isEqualTo(answerRequestId)

            // Broker recovers: the next scan delivers the answer under its own request id.
            refuse.set(false)
            flakyPublisher.scan()
            delivered.last().requestId.assert().isEqualTo(answerRequestId)

            // Once delivered, immediate scans skip the unchanged entry, the confirmation is a request of its own, and
            // so is the 24h drift reconciliation, under its period bucket id.
            val countAfterDelivery = delivered.size
            flakyPublisher.scan()
            delivered.size.assert().isEqualTo(countAfterDelivery)
            flakyClock.advance(LedgerPublisher.CONFIRM_DELAY)
            flakyPublisher.scan()
            delivered.size.assert().isEqualTo(countAfterDelivery + 1)
            val confirmation = delivered.last().requestId
            confirmation.assert().isNotEqualTo(applied.requestId).isNotEqualTo(answerRequestId)
            flakyClock.advance(24.hours)
            flakyPublisher.scan()
            delivered.size.assert().isEqualTo(countAfterDelivery + 2)
            delivered.last().requestId.assert().isNotEqualTo(answerRequestId)
            delivered.last().requestId.assert().isNotEqualTo(applied.requestId)
            delivered.last().requestId.assert().isNotEqualTo(confirmation)
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `a retry or a skip of another parking than the entry's is refused as stale`(): Unit = runBlocking {
        parkAll("x1")
        val parkingId = parkingOf(X1)
        // The parking the operator saw was resolved, and the aggregate parked again since: its id differs.
        commands.execute(wire(SkipParked.of(NAME, X1, "park-seen")))!!.let {
            it.code.assert().isEqualTo(FrameworkCodes.LEDGER_STALE)
            it.message.assert().contains(parkingId, "park-seen")
        }
        // A stale refusal also publishes the current entry so ops refreshes to the newer parking immediately (#10711).
        sent.last().type.assert().isEqualTo("ops.parked.RecordParked")
        ClusterCodec.mapper.treeToValue(lastRecord(), LedgerEntry::class.java).parkingId.assert().isEqualTo(parkingId)
        commands.execute(wire(RetryParked.of(NAME, X1, "park-seen")))!!.code.assert()
            .isEqualTo(FrameworkCodes.LEDGER_STALE)
        // Stale refusal on an ops-context entry still publishes the refreshed entry via answering != null (F1).
        val opsLog = InMemoryEventLog(partitions = 1)
        val opsLedger = InMemoryFailureLedger()
        val opsSub = Subscription(NAME, SubscriptionFilter(Ledger.OPS_CONTEXT)) { error("ops broken") }
        val opsRuntime = SubscriptionRuntime(
            testGroup("ops-group"),
            opsLog,
            InMemoryCheckpointStore(),
            opsLedger,
            listOf(opsSub),
            testOptions(maxAttempts = 1).copyWith(parked = ParkedRetryOptions(spec, scanInterval = 1.hours)),
        )
        val opsParked = ParkedOps { listOf(ParkedOps.Scope.of(opsRuntime)) }
        val opsSent = CopyOnWriteArrayList<CommandWire>()
        val opsPublisher = LedgerPublisher("ops-service", LedgerPublishing(), opsParked, { opsSent += it }, clock)
        val opsCommands = LedgerCommands(opsParked, Ledger.OPS_CONTEXT) { opsPublisher }
        try {
            val opsRef = me.ahoo.wow.api.aggregate.AggregateType(Ledger.OPS_CONTEXT, Ledger.PARKED).ref("t", "o1")
            Appender(opsLog).append("o1", opsRef.type)
            opsRuntime.start(setOf(0))
            val opsSubId = SubscriptionId(Ledger.OPS_CONTEXT, NAME)
            eventually { opsLedger.list(opsSubId).size == 1 }
            val opsParkingId = opsLedger.parked(opsSubId, opsRef)!!.parkingId
            opsCommands.execute(wire(SkipParked.of(NAME, opsRef, "park-seen")))!!.code.assert()
                .isEqualTo(FrameworkCodes.LEDGER_STALE)
            opsSent.single().type.assert().isEqualTo("ops.parked.RecordParked")
            ClusterCodec.mapper.treeToValue(opsSent.single().record, LedgerEntry::class.java)
                .parkingId.assert().isEqualTo(opsParkingId)
        } finally {
            opsRuntime.stop()
        }
        (ledger.parked(SubscriptionId("shop", NAME), X1) != null).assert().isTrue()
        // The parking it holds is acted on.
        commands.execute(wire(SkipParked.of(NAME, X1, parkingId))).assert().isNull()
        lastRecord()["outcome"].asString().assert().isEqualTo(LedgerResolution.SKIPPED)
        runtime.stop()
    }

    @Test
    fun `an action refused as stale on an entry resolved just then publishes its parking as not parked`(): Unit =
        runBlocking {
            parkAll("x1", start = false)
            val id = SubscriptionId("shop", NAME)
            // Read three times by the refusal of a mark: to mark it, to tell why it was missed, and to publish it.
            val reads = AtomicInteger()
            val vanishing = object : FailureLedger by ledger {
                override suspend fun parked(subscription: SubscriptionId, ref: AggregateRef): ParkedAggregate? =
                    if (reads.incrementAndGet() > 2) null else ledger.parked(subscription, ref)
            }
            val racing = SubscriptionRuntime(
                testGroup("group"),
                log,
                InMemoryCheckpointStore(),
                vanishing,
                listOf(subscription),
                testOptions(maxAttempts = 1),
            )
            val racingOps = ParkedOps { listOf(ParkedOps.Scope.of(racing)) }
            val racingCommands = LedgerCommands(racingOps, Ledger.OPS_CONTEXT) { publisher }

            val mark = MarkParkedRecoverable.of(NAME, X1, "park-seen", Recoverable.UNRECOVERABLE)
            val refused = racingCommands.execute(wire(mark))!!
            refused.code.assert().isEqualTo(FrameworkCodes.LEDGER_STALE)
            refused.message.assert().contains("park-seen").doesNotContain("null")
            val answer = ClusterCodec.mapper.treeToValue(lastRecord(), LedgerResolution::class.java)
            answer.outcome.assert().isEqualTo(LedgerResolution.NOT_PARKED)
            answer.parkingId.assert().isEqualTo("park-seen")
            ledger.parked(id, X1)!!.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
        }

    @Test
    fun `a payload that names a failure time, a blank parking or none is malformed, whichever the command`(): Unit =
        runBlocking {
            parkAll("x1", start = false)
            val held = ledger.parked(SubscriptionId("shop", NAME), X1)!!
            commandsOn(X1, held.parkingId).forEach { command ->
                val type = Ledger.nameOf(command.javaClass)!!
                fun body() = ClusterCodec.mapper.valueToTree<ObjectNode>(command)
                val dated = body().apply { remove("parkingId") }.put("failedAt", held.failedAt)
                listOf(dated, body().put("parkingId", ""), body().put("parkingId", "  "), body().putNull("parkingId"))
                    .forEach { payload ->
                        commands.execute(wire(type, payload, X1))!!.code.assert().describedAs("$type $payload")
                            .isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
                    }
            }
            ledger.parked(SubscriptionId("shop", NAME), X1).assert().isEqualTo(held)
            sent.assert().isEmpty()
        }

    @Test
    fun `a mark or a spec of another parking than the entry's is refused as stale, and the one it holds is changed`():
        Unit = runBlocking {
        parkAll("x1", start = false)
        val id = SubscriptionId("shop", NAME)
        val before = ledger.parked(id, X1)!!

        commands.execute(wire(MarkParkedRecoverable.of(NAME, X1, "park-seen", Recoverable.UNRECOVERABLE)))!!
            .code.assert().isEqualTo(FrameworkCodes.LEDGER_STALE)
        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, X1, "park-seen", maxRetries = 0)))!!
            .code.assert().isEqualTo(FrameworkCodes.LEDGER_STALE)
        ledger.parked(id, X1).assert().isEqualTo(before)

        commands.execute(wire(MarkParkedRecoverable.of(NAME, X1, before.parkingId, Recoverable.UNRECOVERABLE)))
            .assert().isNull()
        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, X1, before.parkingId, maxRetries = 0))).assert().isNull()
        ledger.parked(id, X1)!!.let {
            it.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
            it.retrySpec!!.maxRetries.assert().isEqualTo(0)
        }
    }

    @Test
    fun `a skip resolves the entry, and one of a partition another node runs is left as a request`(): Unit =
        runBlocking {
            parkAll("x1", "x2")
            commands.execute(wire(skipOf(X1))).assert().isNull()
            lastRecord()["outcome"].asString().assert().isEqualTo(LedgerResolution.SKIPPED)
            runtime.stop()
            commands.execute(wire(retryOf(cart("x2")))).assert().isNull()
            ledger.parked(SubscriptionId("shop", NAME), cart("x2"))!!.request.assert().isEqualTo(LedgerRequest.RETRY)
            lastRecord()["request"].asString().assert().isEqualTo("retry")
        }

    @Test
    fun `an entry is marked and given a spec, each published as it now stands`(): Unit = runBlocking {
        parkAll("x1", start = false)
        val parkingId = parkingOf(X1)
        fun markOf(recoverable: Recoverable) = MarkParkedRecoverable.of(NAME, X1, parkingId, recoverable)
        commands.execute(wire(markOf(Recoverable.UNRECOVERABLE))).assert().isNull()
        lastRecord()["status"].asString().assert().isEqualTo("unrecoverable")
        // A mark of no known spelling is refused, never read as `unknown` as an older reader reads a newer value.
        val maybe = ClusterCodec.mapper.valueToTree<ObjectNode>(markOf(Recoverable.UNKNOWN))
            .put("recoverable", "maybe")
        commands.execute(wire(Ledger.MARK_PARKED_RECOVERABLE, maybe, X1))!!.code.assert()
            .isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        ledger.parked(SubscriptionId("shop", NAME), X1)!!.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        commands.execute(wire(markOf(Recoverable.RECOVERABLE))).assert().isNull()
        ledger.parked(
            SubscriptionId("shop", NAME),
            cart("x1")
        )!!.recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)

        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, X1, parkingId, initialBackoff = "PT5M", claimTtl = "30s")))
            .assert().isNull()
        ledger.parked(SubscriptionId("shop", NAME), cart("x1"))!!.retrySpec.assert()
            .isEqualTo(ParkedRetrySpec(maxRetries = 2, initialBackoff = 5.minutes, claimTtl = 30.seconds))
        lastRecord()["retrySpec"]["applied"].asBoolean().assert().isTrue()
        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, X1, parkingId, maxRetries = 0))).assert().isNull()
        ledger.parked(SubscriptionId("shop", NAME), cart("x1"))!!.retrySpec!!.maxRetries.assert().isEqualTo(0)
        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, X1, parkingId, initialBackoff = "soon")))!!.code.assert()
            .isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, X1, parkingId, maxRetries = -1)))!!.code.assert()
            .isEqualTo(FrameworkCodes.COMMAND_MALFORMED)

        val absent = cart("absent")
        sent.clear()
        commands.execute(wire(MarkParkedRecoverable.of(NAME, absent, "park-1", Recoverable.RECOVERABLE))).assert()
            .isNull()
        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, absent, "park-1", maxRetries = 1))).assert().isNull()
        sent.map { it.record["outcome"].asString() }.assert().containsExactly(
            LedgerResolution.NOT_PARKED,
            LedgerResolution.NOT_PARKED,
        )
    }

    @Test
    fun `a command the ops context's saga did not derive is refused, whoever its operator (D226)`(): Unit =
        runBlocking {
            parkAll("x1", start = false)
            // From another context's saga, or from no saga at all (a command written to the topic by hand).
            listOf(
                wire(skipOf(X1), source = "shop"),
                wire(skipOf(X1), source = null),
                wire(skipOf(X1), source = Ledger.OPS_CONTEXT, causation = null),
            ).forEach { refused ->
                val error = commands.execute(refused)!!
                error.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                error.message.assert().contains("ops")
            }
            ledger.parked(SubscriptionId("shop", NAME), cart("x1"))!!.request.assert().isNull()
            sent.assert().isEmpty()
            // Another ops context, as wow.ops.publish.context names it.
            val elsewhere = LedgerCommands(ops, "platform-ops") { publisher }
            elsewhere.execute(wire(skipOf(X1), source = Ledger.OPS_CONTEXT))!!.code.assert()
                .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            elsewhere.execute(wire(skipOf(X1), source = "platform-ops")).assert().isNull()
            ledger.parked(SubscriptionId("shop", NAME), cart("x1"))!!.request.assert().isEqualTo(LedgerRequest.SKIP)
        }

    @Test
    fun `a command that is unknown or does not read is a rejection`(): Unit = runBlocking {
        parkAll("x1", start = false)
        commands.execute(wire(Ledger.NAMESPACE + ".Unknown", ClusterCodec.mapper.createObjectNode()))!!.code
            .assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        commands.execute(wire(Ledger.RETRY_PARKED, ClusterCodec.mapper.createObjectNode()))!!.code
            .assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        val secret = "secret-12a4"
        val badBody = ClusterCodec.mapper.createObjectNode().apply {
            put("subscription", NAME)
            put("context", X1.type.context)
            put("aggregate", X1.type.name)
            put("tenantId", X1.tenantId)
            put("id", X1.id)
            putObject("parkingId").put("secret", secret)
        }
        val badError = commands.execute(wire(Ledger.SKIP_PARKED, badBody))!!
        badError.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        badError.message.assert().contains("parkingId").doesNotContain(secret)
        val blank = ClusterCodec.mapper.valueToTree<JsonNode>(
            RetryParked.of(NAME, X1.type.context, X1.type.name, X1.tenantId, " ", "park-1")
        )
        commands.execute(wire(Ledger.RETRY_PARKED, blank))!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        // A command from the ops saga is taken by its source, with or without an operator, whatever its roles.
        commands.execute(wire(skipOf(X1), operator = null)).assert().isNull()
        // The partition is another node's: the skip is left for it.
        ledger.parked(SubscriptionId("shop", NAME), cart("x1"))!!.request.assert().isEqualTo(LedgerRequest.SKIP)
    }

    @Test
    fun `a node that does not publish its ledger still runs the commands`(): Unit = runBlocking {
        parkAll("x1", "x2", start = false)
        val quiet = LedgerCommands(ops)
        quiet.execute(wire(MarkParkedRecoverable.of(NAME, X1, parkingOf(X1), Recoverable.RECOVERABLE))).assert()
            .isNull()
        quiet.execute(wire(skipOf(X1))).assert().isNull()
        ledger.parked(SubscriptionId("shop", NAME), cart("x1"))!!.request.assert().isEqualTo(LedgerRequest.SKIP)
        sent.assert().isEmpty()
    }

    private class SettableClock(private val now: AtomicLong = AtomicLong(1_000)) : Clock() {
        fun advance(duration: Duration) {
            now.addAndGet(duration.inWholeMilliseconds)
        }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = Instant.ofEpochMilli(now.incrementAndGet())
    }

    private companion object {
        val CAUSATION = Causation("root-1", "ops.parked/(platform)/entry-1@2")
        val PARKED_ENTRY: AggregateRef =
            me.ahoo.wow.api.aggregate.AggregateType("ops", "parked").ref("(platform)", "entry-1")
        const val NAME = "Projector.onCart"
        val ALICE = Operator("alice", "t")
        val X1 = cart("x1")
    }
}
