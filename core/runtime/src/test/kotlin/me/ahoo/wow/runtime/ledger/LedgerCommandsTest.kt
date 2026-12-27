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

    /** This command under another id, as the ops saga sends each request. */
    private fun CommandWire.withId(id: String): CommandWire =
        CommandWire(type, id, requestId, ref, body, causation = causation, operator = operator, replyTo = replyTo)

    /** A skip of [ref]'s entry, naming the parking the ledger holds, as the ops saga sends one. */
    private suspend fun skipOf(ref: AggregateRef): SkipParked =
        SkipParked.of(NAME, ref, ledger.parked(SubscriptionId("shop", NAME), ref)!!.failedAt)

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
            commands.execute(wire(RetryParked.of(NAME, X1))).assert().isNull()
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
        commands.execute(wire(RetryParked.of(NAME, X1))).assert().isNull()
        sent.last().record["outcome"].assert().isNull()
        ClusterCodec.mapper.treeToValue(lastRecord(), LedgerEntry::class.java).fromVersion.assert().isEqualTo(1)
        failing.set(false)
        commands.execute(wire(RetryParked.of(NAME, X1))).assert().isNull()
        handled.assert().containsExactly("x1")
        ClusterCodec.mapper.treeToValue(lastRecord(), LedgerResolution::class.java).let {
            it.outcome.assert().isEqualTo(LedgerResolution.RETRIED)
            it.context.assert().isEqualTo("shop")
        }
        commands.execute(wire(RetryParked.of(NAME, X1))).assert().isNull()
        lastRecord()["outcome"].asString().assert().isEqualTo(LedgerResolution.NOT_PARKED)
        runtime.stop()
    }

    @Test
    fun `an action on a parking resolved already publishes not-parked of that parking, not of whatever ops holds`():
        Unit = runBlocking {
        // The ops saga names the parking it acts on; an undated resolution resolves the parking ops holds now,
        // which may be a later one another node recorded meanwhile (ops-console.md: a later parking reopens it).
        parkAll("x1")
        val failedAt = ledger.parked(SubscriptionId("shop", NAME), X1)!!.failedAt
        failing.set(false)
        commands.execute(wire(RetryParked.of(NAME, X1, failedAt))).assert().isNull()
        lastRecord()["outcome"].asString().assert().isEqualTo(LedgerResolution.RETRIED)
        commands.execute(wire(RetryParked.of(NAME, X1, failedAt))).assert().isNull()
        val notParked = ClusterCodec.mapper.treeToValue(lastRecord(), LedgerResolution::class.java)
        notParked.outcome.assert().isEqualTo(LedgerResolution.NOT_PARKED)
        notParked.failedAt.assert().describedAs("the parking the retry named").isEqualTo(failedAt)
        // A mark and a spec of it are answered so too.
        commands.execute(wire(MarkParkedRecoverable.of(NAME, X1, Recoverable.UNRECOVERABLE, failedAt))).assert()
            .isNull()
        lastRecord()["failedAt"].asLong().assert().isEqualTo(failedAt)
        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, X1, maxRetries = 0, failedAt = failedAt))).assert()
            .isNull()
        lastRecord()["failedAt"].asLong().assert().isEqualTo(failedAt)
        runtime.stop()
    }

    @Test
    fun `an unnamed action's resolution is dated with the parking it resolved, which this node never published`():
        Unit = runBlocking {
        // The entry was parked while another node owned the partition, so this one holds no record of it.
        parkAll("x1")
        val failedAt = ledger.parked(SubscriptionId("shop", NAME), X1)!!.failedAt
        failing.set(false)
        commands.execute(wire(RetryParked.of(NAME, X1))).assert().isNull()
        val resolved = ClusterCodec.mapper.treeToValue(lastRecord(), LedgerResolution::class.java)
        resolved.outcome.assert().isEqualTo(LedgerResolution.RETRIED)
        resolved.failedAt.assert().describedAs("the parking resolved").isEqualTo(failedAt)
        runtime.stop()
    }

    @Test
    fun `an action that leaves the entry as it was is published under a request id of its own to that action`():
        Unit = runBlocking {
        parkAll("x1")
        val failedAt = ledger.parked(SubscriptionId("shop", NAME), X1)!!.failedAt
        val spec = ApplyParkedRetrySpec.of(NAME, X1, maxRetries = 0, failedAt = failedAt)
        commands.execute(wire(spec)).assert().isNull()
        val applied = sent.last()
        // The same spec again, as the console sends a spec it shows unchanged: the entry stays as it was.
        commands.execute(wire(spec).withId("c-2")).assert().isNull()
        val answer = sent.last()
        answer.type.assert().isEqualTo(applied.type)
        (answer.record as ObjectNode).remove("recordedAt")
        (applied.record as ObjectNode).remove("recordedAt")
        answer.record.assert().describedAs("the entry as it was").isEqualTo(applied.record)
        answer.requestId.assert().describedAs("ops takes it as the answer, not a duplicate")
            .isNotEqualTo(applied.requestId)
        // Immediate scans skip the already-delivered entry; confirmation reverts to the entry's first publication id,
        // while 24h drift reconciliation sends under its period bucket id (not the operator answer's id).
        val countAfterAnswer = sent.size
        publisher.scan()
        sent.size.assert().isEqualTo(countAfterAnswer)
        clock.advance(LedgerPublisher.CONFIRM_DELAY)
        publisher.scan()
        sent.size.assert().isEqualTo(countAfterAnswer + 1)
        sent.last().requestId.assert().isEqualTo(applied.requestId)
        clock.advance(24.hours)
        publisher.scan()
        sent.size.assert().isEqualTo(countAfterAnswer + 2)
        sent.last().requestId.assert().isNotEqualTo(answer.requestId)
        sent.last().requestId.assert().isNotEqualTo(applied.requestId)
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
            val failedAt = ledger.parked(SubscriptionId("shop", NAME), X1)!!.failedAt
            val spec = ApplyParkedRetrySpec.of(NAME, X1, maxRetries = 0, failedAt = failedAt)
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

            // Once delivered, immediate scans skip the unchanged entry, confirmation reverts to the entry's first
            // publication request id, and 24h drift reconciliation sends under its period bucket id.
            val countAfterDelivery = delivered.size
            flakyPublisher.scan()
            delivered.size.assert().isEqualTo(countAfterDelivery)
            flakyClock.advance(LedgerPublisher.CONFIRM_DELAY)
            flakyPublisher.scan()
            delivered.size.assert().isEqualTo(countAfterDelivery + 1)
            delivered.last().requestId.assert().isEqualTo(applied.requestId)
            flakyClock.advance(24.hours)
            flakyPublisher.scan()
            delivered.size.assert().isEqualTo(countAfterDelivery + 2)
            delivered.last().requestId.assert().isNotEqualTo(answerRequestId)
            delivered.last().requestId.assert().isNotEqualTo(applied.requestId)
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `a retry or a skip of another parking than the entry's is refused as stale`(): Unit = runBlocking {
        parkAll("x1")
        val failedAt = ledger.parked(SubscriptionId("shop", NAME), X1)!!.failedAt
        // The parking the operator saw was resolved, and the aggregate parked again since: its time differs.
        commands.execute(wire(SkipParked.of(NAME, X1, failedAt - 1)))!!.code.assert()
            .isEqualTo(FrameworkCodes.LEDGER_STALE)
        // A stale refusal also publishes the current entry so ops refreshes to the newer parking immediately (#10711).
        sent.last().type.assert().isEqualTo("ops.parked.RecordParked")
        ClusterCodec.mapper.treeToValue(lastRecord(), LedgerEntry::class.java).failedAt.assert().isEqualTo(failedAt)
        commands.execute(wire(RetryParked.of(NAME, X1, failedAt + 1)))!!.code.assert()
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
            val opsFailedAt = opsLedger.parked(opsSubId, opsRef)!!.failedAt
            opsCommands.execute(wire(SkipParked.of(NAME, opsRef, opsFailedAt - 1)))!!.code.assert()
                .isEqualTo(FrameworkCodes.LEDGER_STALE)
            opsSent.single().type.assert().isEqualTo("ops.parked.RecordParked")
            ClusterCodec.mapper.treeToValue(opsSent.single().record, LedgerEntry::class.java)
                .failedAt.assert().isEqualTo(opsFailedAt)
        } finally {
            opsRuntime.stop()
        }
        (ledger.parked(SubscriptionId("shop", NAME), X1) != null).assert().isTrue()
        // The parking it holds is acted on.
        commands.execute(wire(SkipParked.of(NAME, X1, failedAt))).assert().isNull()
        lastRecord()["outcome"].asString().assert().isEqualTo(LedgerResolution.SKIPPED)
        runtime.stop()
    }

    @Test
    fun `a mark or a spec of another parking than the entry's is refused as stale, and the one it holds is changed`():
        Unit = runBlocking {
        parkAll("x1", start = false)
        val id = SubscriptionId("shop", NAME)
        val failedAt = ledger.parked(id, X1)!!.failedAt
        val before = ledger.parked(id, X1)!!

        commands.execute(wire(MarkParkedRecoverable.of(NAME, X1, Recoverable.UNRECOVERABLE, failedAt - 1)))!!
            .code.assert().isEqualTo(FrameworkCodes.LEDGER_STALE)
        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, X1, maxRetries = 0, failedAt = failedAt + 1)))!!
            .code.assert().isEqualTo(FrameworkCodes.LEDGER_STALE)
        ledger.parked(id, X1).assert().isEqualTo(before)

        commands.execute(wire(MarkParkedRecoverable.of(NAME, X1, Recoverable.UNRECOVERABLE, failedAt))).assert()
            .isNull()
        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, X1, maxRetries = 0, failedAt = failedAt))).assert()
            .isNull()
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
            commands.execute(wire(RetryParked.of(NAME, cart("x2")))).assert().isNull()
            ledger.parked(SubscriptionId("shop", NAME), cart("x2"))!!.request.assert().isEqualTo(LedgerRequest.RETRY)
            lastRecord()["request"].asString().assert().isEqualTo("retry")
        }

    @Test
    fun `an entry is marked and given a spec, each published as it now stands`(): Unit = runBlocking {
        parkAll("x1", start = false)
        commands.execute(wire(MarkParkedRecoverable.of(NAME, X1, Recoverable.UNRECOVERABLE))).assert().isNull()
        lastRecord()["status"].asString().assert().isEqualTo("unrecoverable")
        // A mark of no known spelling is refused, never read as `unknown` as an older reader reads a newer value.
        val maybe = ClusterCodec.mapper.valueToTree<ObjectNode>(MarkParkedRecoverable.of(NAME, X1, Recoverable.UNKNOWN))
            .put("recoverable", "maybe")
        commands.execute(wire(Ledger.MARK_PARKED_RECOVERABLE, maybe, X1))!!.code.assert()
            .isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        ledger.parked(SubscriptionId("shop", NAME), X1)!!.recoverable.assert().isEqualTo(Recoverable.UNRECOVERABLE)
        commands.execute(wire(MarkParkedRecoverable.of(NAME, X1, Recoverable.RECOVERABLE))).assert().isNull()
        ledger.parked(
            SubscriptionId("shop", NAME),
            cart("x1")
        )!!.recoverable.assert().isEqualTo(Recoverable.RECOVERABLE)

        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, X1, initialBackoff = "PT5M", claimTtl = "30s")))
            .assert().isNull()
        ledger.parked(SubscriptionId("shop", NAME), cart("x1"))!!.retrySpec.assert()
            .isEqualTo(ParkedRetrySpec(maxRetries = 2, initialBackoff = 5.minutes, claimTtl = 30.seconds))
        lastRecord()["retrySpec"]["applied"].asBoolean().assert().isTrue()
        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, X1, maxRetries = 0))).assert().isNull()
        ledger.parked(SubscriptionId("shop", NAME), cart("x1"))!!.retrySpec!!.maxRetries.assert().isEqualTo(0)
        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, X1, initialBackoff = "soon")))!!.code.assert()
            .isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, X1, maxRetries = -1)))!!.code.assert()
            .isEqualTo(FrameworkCodes.COMMAND_MALFORMED)

        val absent = cart("absent")
        sent.clear()
        commands.execute(wire(MarkParkedRecoverable.of(NAME, absent, Recoverable.RECOVERABLE))).assert().isNull()
        commands.execute(wire(ApplyParkedRetrySpec.of(NAME, absent, maxRetries = 1))).assert().isNull()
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
            put("failedAt", secret)
        }
        val badError = commands.execute(wire(Ledger.SKIP_PARKED, badBody))!!
        badError.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        badError.message.assert().contains("failedAt").doesNotContain(secret)
        val blank = ClusterCodec.mapper.valueToTree<JsonNode>(
            RetryParked.of(NAME, X1.type.context, X1.type.name, X1.tenantId, " ")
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
        quiet.execute(wire(MarkParkedRecoverable.of(NAME, X1, Recoverable.RECOVERABLE))).assert().isNull()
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
