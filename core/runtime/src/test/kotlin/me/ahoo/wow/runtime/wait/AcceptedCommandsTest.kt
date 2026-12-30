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

package me.ahoo.wow.runtime.wait

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.cancelledByFatal
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.ledger.SkipLedger
import me.ahoo.wow.runtime.overflown
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Unit tests for [AcceptedCommands]: retry bounds, `skipOnly` parking, reason merging/fencing, and ledger outages
 * (#10414).
 */
@Suppress("LargeClass") // One fixture over every bound of the detached commands.
class AcceptedCommandsTest {
    private data class SecretPayload(val secret: String)
    private data class SecretRecorded(val secret: String)
    private class VaultState {
        val secrets = mutableListOf<String>()
    }

    private val vaultType = AggregateType("vault", "item")

    private val model: AggregateModel<VaultState> = aggregate("vault", "item") {
        initial { VaultState() }
        decide<SecretPayload>(Creation.ALLOWED) { _, body -> Decision.events(SecretRecorded(body.secret)) }
        evolve<SecretRecorded> { secrets += it.secret }
    }

    private fun ref(id: String = "v-1"): AggregateRef = vaultType.ref("(0)", id)

    private fun command(
        id: String,
        requestId: String = "req-$id",
        ref: AggregateRef = ref(),
        secret: String = "TOP-SECRET-BODY-$id",
    ): Command<SecretPayload> = Command(
        id = id,
        requestId = requestId,
        ref = ref,
        body = SecretPayload(secret),
        wait = WaitPlan.ACCEPTED,
        caller = Caller.of("(0)", subject = "alice"),
    )

    private fun fastOptions(
        retryWindow: Duration = 60.milliseconds,
        maxRetrying: Int = 64,
        maxWaitingForLedger: Int = 64,
        ledgerInitialBackoff: Duration = 20.milliseconds,
    ): AcceptedCommands.Options = AcceptedCommands.Options(
        retryWindow = retryWindow,
        initialBackoff = 5.milliseconds,
        maxBackoff = 20.milliseconds,
        maxRetrying = maxRetrying,
        maxWaitingForLedger = maxWaitingForLedger,
        ledgerInitialBackoff = ledgerInitialBackoff,
        ledgerMaxBackoff = 50.milliseconds,
    )

    private fun succeededSettlement(command: Command<*>): Settlement = Settlement(
        CommandResult(
            commandId = command.id,
            requestId = command.requestId,
            correlationId = command.id,
            ref = command.ref,
            hop = Hop.committed("vault"),
            function = FunctionInfo(FunctionKind.COMMAND, "vault", "item", "SecretPayload"),
            status = CommandResult.Status.SUCCEEDED,
            version = 1,
            signalTime = 1L,
        ),
    )

    private fun failedSettlement(
        command: Command<*>,
        code: String,
        cause: Throwable? = null,
        status: CommandResult.Status = CommandResult.Status.FAILED,
    ): Settlement = Settlement(
        CommandResult(
            commandId = command.id,
            requestId = command.requestId,
            correlationId = command.id,
            ref = command.ref,
            hop = Hop.committed("vault"),
            function = FunctionInfo(FunctionKind.COMMAND, "vault", "item", "SecretPayload"),
            status = status,
            error = if (status == CommandResult.Status.UNKNOWN) null else ErrorInfo(code, "sensitive-msg"),
            signalTime = 1L,
        ),
        cause = cause,
    )

    @Test
    fun `two lost commands of one aggregate merge by repark with a new parkingId and skip fencing`(): Unit =
        runBlocking {
            val ledger = InMemoryFailureLedger()
            val accepted = AcceptedCommands("vault", { SkipLedger(ledger, 4) }, options = fastOptions())
            val first = command("cmd-1", requestId = "req-1\t\nline", secret = "SECRET-ONE")
            val second = command("cmd-2", requestId = "req-2", secret = "SECRET-TWO")

            accepted.run(model, first) {
                failedSettlement(first, FrameworkCodes.STORAGE_UNAVAILABLE, StorageUnavailableException("db-secret"))
            }
            val sub = SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION)
            val parked1 = ledger.parked(sub, first.ref)!!
            parked1.skipOnly.assert().isTrue()
            parked1.fromVersion.assert().isEqualTo(1)
            parked1.reason.assert()
                .contains("cmd-1")
                .contains("req-1  line")
                .contains(FrameworkCodes.STORAGE_UNAVAILABLE)
                .contains("StorageUnavailableException")
                .doesNotContain("SECRET-ONE")
                .doesNotContain("db-secret")

            accepted.run(model, second) {
                failedSettlement(second, FrameworkCodes.COMMAND_UNKNOWN, IllegalStateException("peer-secret"))
            }
            val parked2 = ledger.parked(sub, first.ref)!!
            parked2.parkingId.assert().isNotEqualTo(parked1.parkingId)
            parked2.skipOnly.assert().isTrue()
            parked2.reason.assert()
                .contains("cmd-1")
                .contains("cmd-2")
                .contains("req-2")
                .doesNotContain("SECRET-TWO")
                .doesNotContain("peer-secret")

            accepted.skip(first.ref, parked1.parkingId).assert().isFalse()
            ledger.parked(sub, first.ref).assert().isNotNull()
            accepted.skip(first.ref, parked2.parkingId).assert().isTrue()
            ledger.parked(sub, first.ref).assert().isNull()
        }

    @Test
    fun `reason merge caps length with trailing count and concurrent reparks keep every command`(): Unit =
        runBlocking {
            var merged = "item c1 (request r1): wow.command.unknown"
            repeat(40) { i ->
                merged = AcceptedCommands.mergeReasons(
                    merged,
                    "item c${i + 2} (request r${i + 2}): wow.command.unknown",
                    120,
                )
            }
            merged.length.assert().isLessThanOrEqualTo(120)
            merged.assert().contains("; and ").endsWith(" more")

            val ledger = InMemoryFailureLedger()
            val accepted = AcceptedCommands("vault", { SkipLedger(ledger, 2) }, options = fastOptions())
            val c1 = command("conc-1", ref = ref("v-conc"))
            val c2 = command("conc-2", ref = ref("v-conc"))
            listOf(
                async(Dispatchers.Default) {
                    accepted.run(model, c1) { failedSettlement(c1, FrameworkCodes.COMMAND_UNDECLARED_EVENT) }
                },
                async(Dispatchers.Default) {
                    accepted.run(model, c2) { failedSettlement(c2, FrameworkCodes.COMMAND_UNDECLARED_EVENT) }
                },
            ).awaitAll()
            val combined = ledger.parked(SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION), ref("v-conc"))!!
            combined.reason.assert().contains("conc-1").contains("conc-2")
        }

    @Test
    fun `unrecoverable failures park immediately, while foreign cancels, unknown status, and fatal errors behave`(): Unit =
        runBlocking {
            val ledger = InMemoryFailureLedger()
            val sub = SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION)
            val accepted = AcceptedCommands("vault", { SkipLedger(ledger, 2) }, options = fastOptions())

            val attempts = AtomicInteger()
            val unrec = command("unrec-1", ref = ref("v-unrec"))
            accepted.run(model, unrec) {
                attempts.incrementAndGet()
                throw StorageRefusedException("schema refused")
            }
            attempts.get().assert().isEqualTo(1)
            ledger.parked(sub, unrec.ref)!!.skipOnly.assert().isTrue()

            var foreignThrows = 1
            val foreignCmd = command("foreign-1", ref = ref("v-foreign"))
            accepted.run(model, foreignCmd) {
                if (foreignThrows-- > 0) throw CancellationException("peer closed")
                succeededSettlement(foreignCmd)
            }
            foreignThrows.assert().isEqualTo(-1)

            var unknownStatus = 1
            val unkCmd = command("unk-1", ref = ref("v-unk"))
            accepted.run(model, unkCmd) {
                if (unknownStatus-- > 0) {
                    failedSettlement(unkCmd, FrameworkCodes.COMMAND_UNKNOWN, status = CommandResult.Status.UNKNOWN)
                } else {
                    succeededSettlement(unkCmd)
                }
            }
            unknownStatus.assert().isEqualTo(-1)

            assertThrows<OutOfMemoryError> {
                accepted.run(model, command("fatal-1")) { throw OutOfMemoryError("fatal") }
            }
        }

    @Test
    fun `a fatal error below what an attempt failed with is thrown, any other failure parked`(): Unit = runBlocking {
        val ledger = InMemoryFailureLedger()
        val sub = SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION)
        val accepted = AcceptedCommands("vault", { SkipLedger(ledger, 2) }, options = fastOptions())
        carrying(OutOfMemoryError("heap")).forEachIndexed { index, failure ->
            val cmd = command("fatal-$index", ref = ref("v-fatal-$index"))
            runCatching { accepted.run(model, cmd) { throw failure } }.exceptionOrNull().assert()
                .describedAs(failure.toString()).isInstanceOf(OutOfMemoryError::class.java).hasMessage("heap")
            ledger.parked(sub, cmd.ref).assert().isNull()
        }
        listOf(overflown(), cancelledByFatal()).forEachIndexed { index, failure ->
            val cmd = command("harmless-$index", ref = ref("v-harmless-$index"))
            accepted.run(model, cmd) { throw failure }
            ledger.parked(sub, cmd.ref).assert().describedAs(failure.toString()).isNotNull()
        }
    }

    @Test
    fun `a fatal error below what parking a command failed with is thrown, any other failure written later`(): Unit =
        runBlocking {
            val backing = InMemoryFailureLedger()
            val failures = ConcurrentLinkedQueue<Throwable>()
            val failing = object : FailureLedger by backing {
                override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                    failures.poll()?.let { throw it }
                    return backing.replace(before, after)
                }
            }
            val accepted = AcceptedCommands("vault", { SkipLedger(failing, 2) }, options = fastOptions())
            suspend fun parking(id: String, failure: Throwable): Boolean {
                val cmd = command(id, ref = ref("v-$id"))
                // Whatever tries the write is given: each fails the same way before one succeeds.
                failures.clear()
                repeat(4) { failures += failure }
                accepted.run(model, cmd) { failedSettlement(cmd, FrameworkCodes.COMMAND_UNDECLARED_EVENT) }
                return backing.parked(SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION), cmd.ref) != null
            }
            carrying(OutOfMemoryError("heap")).forEachIndexed { index, failure ->
                runCatching { parking("fatal-$index", failure) }.exceptionOrNull().assert()
                    .describedAs(failure.toString()).isInstanceOf(OutOfMemoryError::class.java).hasMessage("heap")
            }
            listOf(overflown(), cancelledByFatal()).forEachIndexed { index, failure ->
                parking("harmless-$index", failure).assert().describedAs(failure.toString()).isTrue()
            }
        }

    @Test
    fun `commands beyond maxRetrying park immediately without retrying`(): Unit = runBlocking {
        val ledger = InMemoryFailureLedger()
        val sub = SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val bounded = AcceptedCommands(
            "vault",
            { SkipLedger(ledger, 2) },
            options = fastOptions(retryWindow = 5.seconds, maxRetrying = 1),
        )
        val holder = launch(Dispatchers.Default) {
            val c = command("hold-1", ref = ref("v-hold"))
            bounded.run(model, c) {
                if (entered.complete(Unit)) {
                    failedSettlement(c, FrameworkCodes.STORAGE_UNAVAILABLE)
                } else {
                    release.await()
                    failedSettlement(c, FrameworkCodes.COMMAND_UNDECLARED_EVENT)
                }
            }
        }
        entered.await()
        eventually { bounded.stats().retrying == 1 }
        val extraAttempts = AtomicInteger()
        val extra = command("extra-1", ref = ref("v-extra"))
        bounded.run(model, extra) {
            extraAttempts.incrementAndGet()
            failedSettlement(extra, FrameworkCodes.STORAGE_UNAVAILABLE)
        }
        extraAttempts.get().assert().isEqualTo(1)
        ledger.parked(sub, extra.ref)!!.skipOnly.assert().isTrue()
        release.complete(Unit)
        holder.join()
    }

    @Test
    fun `lost repark answer stays idempotent, stop wakes unreachable ledger wait, and missing ledger degrades`(): Unit =
        runBlocking {
            val backing = InMemoryFailureLedger()
            val sub = SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION)
            val targetRef = ref("v-lost-ans")
            ParkedAggregates(backing).park(
                ParkedAggregate.of(
                    subscription = sub,
                    ref = targetRef,
                    partition = 0,
                    fromVersion = 1,
                    reason = "x".repeat(AcceptedCommands.MAX_REASON),
                    failedAt = 100L,
                    skipOnly = true,
                ),
            )
            val dropFirstRepark = AtomicBoolean(true)
            val lostAnswerLedger = object : FailureLedger by backing {
                override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                    val saved = backing.replace(before, after)
                    if (before != null && after != null && dropFirstRepark.compareAndSet(true, false)) {
                        throw StorageUnavailableException("answer lost after write")
                    }
                    return saved
                }
            }
            val accepted = AcceptedCommands(
                "vault",
                { SkipLedger(lostAnswerLedger, 2) },
                options = fastOptions(ledgerInitialBackoff = 10.milliseconds),
            )
            val cmd = command("lost-\nrepark", requestId = "req-\t1", ref = targetRef)
            val anonymousCause = object : RuntimeException("secret") {}
            accepted.run(model, cmd) {
                failedSettlement(cmd, FrameworkCodes.COMMAND_UNDECLARED_EVENT, cause = anonymousCause)
            }
            val stored = backing.parked(sub, targetRef)!!
            stored.reason.assert().endsWith("; and 1 more")

            val formatted = AcceptedCommands.formatReason(model, cmd, FrameworkCodes.COMMAND_FAILED, anonymousCause)
            formatted.assert().doesNotContain("\n").doesNotContain("\t").doesNotEndWith(", ")

            val noLedger = AcceptedCommands("vault", { null }, options = fastOptions())
            noLedger.run(model, cmd) { failedSettlement(cmd, FrameworkCodes.COMMAND_UNDECLARED_EVENT) }
            noLedger.skip(targetRef, "park-1").assert().isFalse()

            val alwaysDown = object : FailureLedger by InMemoryFailureLedger() {
                override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean =
                    throw StorageUnavailableException("always down")
            }
            val stoppingAccepted = AcceptedCommands(
                "vault",
                { SkipLedger(alwaysDown, 2) },
                options = AcceptedCommands.Options(
                    retryWindow = 10.milliseconds,
                    initialBackoff = 5.milliseconds,
                    maxBackoff = 10.milliseconds,
                    ledgerInitialBackoff = 30.seconds,
                    ledgerMaxBackoff = 30.seconds,
                ),
            )
            val waitingJob = launch(Dispatchers.Default) {
                stoppingAccepted.run(model, cmd) { failedSettlement(cmd, FrameworkCodes.COMMAND_UNDECLARED_EVENT) }
            }
            eventually { stoppingAccepted.stats().waitingForLedger == 1 }
            stoppingAccepted.stop()
            withTimeout(2.seconds) { waitingJob.join() }
            stoppingAccepted.stats().waitingForLedger.assert().isEqualTo(0)
        }

    @Test
    fun `retry stops on rejection or unrecoverable failure, and stop skips ledger buffering`(): Unit = runBlocking {
        val ledger = InMemoryFailureLedger()
        val sub = SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION)
        val zeroBackoff = AcceptedCommands(
            "vault",
            { SkipLedger(ledger, 2) },
            options = AcceptedCommands.Options(
                retryWindow = 200.milliseconds,
                initialBackoff = Duration.ZERO,
                maxBackoff = Duration.ZERO,
            ),
        )
        var attempts = 0
        val rejectedLater = command("rej-later", ref = ref("v-rej-later"))
        zeroBackoff.run(model, rejectedLater) {
            if (attempts++ == 0) {
                failedSettlement(rejectedLater, FrameworkCodes.STORAGE_UNAVAILABLE)
            } else {
                failedSettlement(rejectedLater, "domain.refused", status = CommandResult.Status.REJECTED)
            }
        }
        attempts.assert().isEqualTo(2)
        ledger.parked(sub, rejectedLater.ref).assert().isNull()

        var unrecAttempts = 0
        val unrecLater = command("unrec-later", ref = ref("v-unrec-later"))
        zeroBackoff.run(model, unrecLater) {
            if (unrecAttempts++ == 0) {
                failedSettlement(unrecLater, FrameworkCodes.STORAGE_UNAVAILABLE)
            } else {
                failedSettlement(unrecLater, FrameworkCodes.COMMAND_UNDECLARED_EVENT)
            }
        }
        unrecAttempts.assert().isEqualTo(2)
        ledger.parked(sub, unrecLater.ref)!!.reason.assert().contains(FrameworkCodes.COMMAND_UNDECLARED_EVENT)

        val downLedger = object : FailureLedger by InMemoryFailureLedger() {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean =
                throw StorageUnavailableException("down")
        }
        val stopped = AcceptedCommands("vault", { SkipLedger(downLedger, 2) }, options = fastOptions())
        stopped.stop()
        val stoppedCmd = command("already-stopped")
        stopped.run(model, stoppedCmd) { failedSettlement(stoppedCmd, FrameworkCodes.STORAGE_UNAVAILABLE) }
        stopped.stats().waitingForLedger.assert().isEqualTo(0)
    }

    @Test
    fun `lost park answer stays idempotent and CAS exhaustion defers cleanly`(): Unit = runBlocking {
        val backing = InMemoryFailureLedger()
        val sub = SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION)
        val dropPark = AtomicBoolean(true)
        val lostParkLedger = object : FailureLedger by backing {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                val saved = backing.replace(before, after)
                if (before == null && dropPark.compareAndSet(true, false)) {
                    throw StorageUnavailableException("park answer lost")
                }
                return saved
            }
        }
        val accepted = AcceptedCommands(
            "vault",
            { SkipLedger(lostParkLedger, 2) },
            options = fastOptions(ledgerInitialBackoff = 10.milliseconds),
        )
        val lostParkCmd = command("lost-park-1", ref = ref("v-lost-park"))
        accepted.run(model, lostParkCmd) { failedSettlement(lostParkCmd, FrameworkCodes.COMMAND_UNDECLARED_EVENT) }
        backing.parked(sub, lostParkCmd.ref)!!.reason.assert().contains("lost-park-1")

        val casBacking = InMemoryFailureLedger()
        val casRef = ref("v-cas-fail")
        ParkedAggregates(casBacking).park(ParkedAggregate.of(sub, casRef, 0, 1, "existing", 10L, skipOnly = true))
        val failingCas = object : FailureLedger by casBacking {
            override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean = false
        }
        val casAccepted = AcceptedCommands("vault", { SkipLedger(failingCas, 2) }, options = fastOptions())
        casAccepted.stop()
        val casCmd = command("cas-1", ref = casRef)
        casAccepted.run(model, casCmd) { failedSettlement(casCmd, FrameworkCodes.COMMAND_UNDECLARED_EVENT) }
        casBacking.parked(sub, casRef)!!.reason.assert().isEqualTo("existing")
    }

    @Test
    fun `undeclared command name, tight reason cap, and invalid options are handled`() {
        val undeclared = Command(
            id = "u-1",
            requestId = "r-1",
            ref = ref("v-u"),
            body = "plain-body",
            wait = WaitPlan.ACCEPTED,
            caller = Caller.of("(0)"),
        )
        AcceptedCommands.formatReason(model, undeclared, FrameworkCodes.COMMAND_UNKNOWN, null)
            .assert().startsWith("String u-1 (request r-1): wow.command.unknown")

        val nine = "a".repeat(28) + "; and 9 more"
        val ten = AcceptedCommands.mergeReasons(nine, "extra", maxLength = nine.length)
        ten.length.assert().isLessThanOrEqualTo(nine.length)
        ten.assert().endsWith("; and 10 more")

        assertThrows<IllegalArgumentException> { AcceptedCommands.Options(retryWindow = (-1).milliseconds) }
        assertThrows<IllegalArgumentException> { AcceptedCommands.Options(initialBackoff = (-1).milliseconds) }
        assertThrows<IllegalArgumentException> {
            AcceptedCommands.Options(initialBackoff = 10.milliseconds, maxBackoff = 5.milliseconds)
        }
        assertThrows<IllegalArgumentException> { AcceptedCommands.Options(maxRetrying = 0) }
        assertThrows<IllegalArgumentException> { AcceptedCommands.Options(maxWaitingForLedger = 0) }
        assertThrows<IllegalArgumentException> { AcceptedCommands.Options(ledgerInitialBackoff = (-1).milliseconds) }
        assertThrows<IllegalArgumentException> {
            AcceptedCommands.Options(ledgerInitialBackoff = 10.milliseconds, ledgerMaxBackoff = 5.milliseconds)
        }
    }

    @Test
    fun `competing reparks under fixed clock preserve CAS fence, mint fresh parkingIds, and never undercount`(): Unit =
        runBlocking {
            val backing = InMemoryFailureLedger()
            val sub = SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION)
            val targetRef = ref("v-compete")
            val initialFailedAt = 1_000L
            val baseReason = "x".repeat(AcceptedCommands.MAX_REASON - 12) + "; and 1 more"
            val initial = ParkedAggregate.of(sub, targetRef, 0, 1, baseReason, initialFailedAt, skipOnly = true)
            ParkedAggregates(backing).park(initial)

            val arrived = AtomicInteger()
            val bothReady = CompletableDeferred<Unit>()
            val reparkCalls = AtomicInteger()
            val barrierLedger = object : FailureLedger by backing {
                override suspend fun replace(before: ParkedAggregate?, after: ParkedAggregate?): Boolean {
                    if (before != null && after != null) {
                        // CAS fence must always pass the standing entry and mint a fresh parkingId + advance revision.
                        after.parkingId.assert().isNotEqualTo(before.parkingId)
                        after.revision.assert().isEqualTo(before.revision + 1)
                        if (reparkCalls.incrementAndGet() <= 2) {
                            if (arrived.incrementAndGet() == 2) bothReady.complete(Unit)
                            bothReady.await()
                        }
                    }
                    return backing.replace(before, after)
                }
            }
            val fixedClock = Clock.fixed(Instant.ofEpochMilli(initialFailedAt), ZoneOffset.UTC)
            val accepted = AcceptedCommands(
                "vault",
                { SkipLedger(barrierLedger, 2) },
                clock = fixedClock,
                options = fastOptions(),
            )
            val c1 = command("cmp-1", ref = targetRef)
            val c2 = command("cmp-2", ref = targetRef)
            listOf(
                async(Dispatchers.Default) {
                    accepted.run(model, c1) { failedSettlement(c1, FrameworkCodes.COMMAND_UNDECLARED_EVENT) }
                },
                async(Dispatchers.Default) {
                    accepted.run(model, c2) { failedSettlement(c2, FrameworkCodes.COMMAND_UNDECLARED_EVENT) }
                },
            ).awaitAll()
            val stored = backing.parked(sub, targetRef)!!
            stored.reason.assert().endsWith("; and 3 more")
            stored.failedAt.assert().isEqualTo(initialFailedAt + 2)
            stored.parkingId.assert().isNotEqualTo(initial.parkingId)
            reparkCalls.get().assert().isGreaterThanOrEqualTo(3)
        }

    @Test
    fun `first-attempt rejection never retries or parks, and coroutine cancellation propagates cleanly`(): Unit =
        runBlocking {
            val ledger = InMemoryFailureLedger()
            val sub = SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION)
            val accepted = AcceptedCommands("vault", { SkipLedger(ledger, 2) }, options = fastOptions(5.seconds))
            val attempts = AtomicInteger()
            val rej = command("rej-first", ref = ref("v-rej-first"))
            accepted.run(model, rej) {
                attempts.incrementAndGet()
                failedSettlement(rej, "domain.refused", status = CommandResult.Status.REJECTED)
            }
            attempts.get().assert().isEqualTo(1)
            ledger.parked(sub, rej.ref).assert().isNull()

            val slow = AcceptedCommands(
                "vault",
                { SkipLedger(ledger, 2) },
                options = AcceptedCommands.Options(
                    retryWindow = 60.seconds,
                    initialBackoff = 30.seconds,
                    maxBackoff = 30.seconds,
                ),
            )
            val c = command("cancel-me", ref = ref("v-cancel"))
            val job = launch(Dispatchers.Default) {
                slow.run(model, c) { failedSettlement(c, FrameworkCodes.STORAGE_UNAVAILABLE) }
            }
            eventually { slow.stats().retrying == 1 }
            job.cancel()
            job.join()
            job.isCancelled.assert().isTrue()
            slow.stats().retrying.assert().isEqualTo(0)
        }

    @Test
    fun `detached command rejection logs code and identity without the rejection message on first and retried attempts`(): Unit =
        runBlocking {
            val markerFirst = "MARKER-DETACHED-FIRST-8811"
            val markerRetry = "MARKER-DETACHED-RETRY-8822"
            val ledger = InMemoryFailureLedger()
            val accepted = AcceptedCommands("vault", { SkipLedger(ledger, 2) }, options = fastOptions(5.seconds))
            val c1 = command("rej-log-1", ref = ref("v-rej-log-1"))
            val c2 = command("rej-log-2", ref = ref("v-rej-log-2"))

            fun rejectedSettlement(cmd: Command<*>, code: String, message: String) = Settlement(
                CommandResult(
                    commandId = cmd.id,
                    requestId = cmd.requestId,
                    correlationId = cmd.id,
                    ref = cmd.ref,
                    hop = Hop.committed("vault"),
                    function = FunctionInfo(FunctionKind.COMMAND, "vault", "item", "SecretPayload"),
                    status = CommandResult.Status.REJECTED,
                    error = ErrorInfo(code, message),
                    signalTime = 1L,
                ),
            )

            val logger = LoggerFactory.getLogger(AcceptedCommands::class.java) as Logger
            val previous = logger.level
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.level = Level.DEBUG
            logger.addAppender(appender)
            try {
                accepted.run(model, c1) { rejectedSettlement(c1, "vault.denied", "Secret: $markerFirst") }
                val attempts = AtomicInteger()
                accepted.run(model, c2) {
                    if (attempts.incrementAndGet() == 1) {
                        failedSettlement(c2, FrameworkCodes.STORAGE_UNAVAILABLE)
                    } else {
                        rejectedSettlement(c2, "vault.locked", "Secret: $markerRetry")
                    }
                }
            } finally {
                logger.detachAppender(appender)
                logger.level = previous
            }
            val messages = appender.list.map { it.formattedMessage }
            messages.assert().hasSize(2)
            messages[0].assert().contains(c1.id, "${c1.ref}", "vault.denied").doesNotContain(markerFirst)
            messages[1].assert().contains(c2.id, "${c2.ref}", "vault.locked").doesNotContain(markerRetry)
        }

    @Test
    fun `unproven ACCEPTED-hop and UNKNOWN-hop refusals retry and park skipOnly instead of vanishing`(): Unit =
        runBlocking {
            val ledger = InMemoryFailureLedger()
            val sub = SubscriptionId("vault", AcceptedCommands.SUBSCRIPTION)

            fun unprovenSettlement(cmd: Command<*>, hop: Hop, code: String, message: String) = Settlement(
                CommandResult(
                    commandId = cmd.id,
                    requestId = cmd.requestId,
                    correlationId = cmd.id,
                    ref = cmd.ref,
                    hop = hop,
                    function = FunctionInfo(FunctionKind.COMMAND, "vault", "item", "SecretPayload"),
                    status = CommandResult.Status.REJECTED,
                    error = ErrorInfo(code, message),
                    signalTime = 1L,
                ),
            )

            // Transient unproven ACCEPTED refusal twice, then succeeds on 3rd attempt: a wide window, which a slow
            // machine does not use up before that attempt.
            val recovering = AcceptedCommands("vault", { SkipLedger(ledger, 2) }, options = fastOptions(5.seconds))
            val recovered = command("unproven-ok", ref = ref("v-unproven-ok"))
            val recoveredAttempts = AtomicInteger()
            recovering.run(model, recovered) {
                if (recoveredAttempts.incrementAndGet() <= 2) {
                    unprovenSettlement(
                        recovered,
                        Hop.accepted("vault"),
                        FrameworkCodes.COMMAND_MALFORMED,
                        "secret-body-msg",
                    )
                } else {
                    succeededSettlement(recovered)
                }
            }
            recoveredAttempts.get().assert().isEqualTo(3)
            ledger.parked(sub, recovered.ref).assert().isNull()

            // Persistent unproven ACCEPTED refusal exhausts retries and parks skipOnly without leaking message/body.
            val parking = AcceptedCommands(
                "vault",
                { SkipLedger(ledger, 2) },
                options = fastOptions(retryWindow = 40.milliseconds),
            )
            val persistent = command("unproven-park", ref = ref("v-unproven-park"), secret = "SECRET-PAYLOAD-7711")
            val persistentAttempts = AtomicInteger()
            parking.run(model, persistent) {
                persistentAttempts.incrementAndGet()
                unprovenSettlement(
                    persistent,
                    Hop.accepted("vault"),
                    FrameworkCodes.COMMAND_MALFORMED,
                    "SECRET-MSG-7711",
                )
            }
            persistentAttempts.get().assert().isGreaterThan(1)
            val parkedAccepted = ledger.parked(sub, persistent.ref)!!
            parkedAccepted.skipOnly.assert().isTrue()
            parkedAccepted.reason.assert()
                .contains(FrameworkCodes.COMMAND_UNKNOWN, FrameworkCodes.COMMAND_MALFORMED)
                .doesNotContain("SECRET-MSG-7711", "SECRET-PAYLOAD-7711")

            // Persistent UNKNOWN-stage refusal also retries and parks skipOnly.
            val unknownStage = command("unproven-unknown", ref = ref("v-unproven-unknown"))
            parking.run(model, unknownStage) {
                unprovenSettlement(
                    unknownStage,
                    Hop(Stage.UNKNOWN, "vault", null),
                    FrameworkCodes.COMMAND_INVALID,
                    "SECRET-UNKNOWN-MSG",
                )
            }
            val parkedUnknown = ledger.parked(sub, unknownStage.ref)!!
            parkedUnknown.skipOnly.assert().isTrue()
            parkedUnknown.reason.assert()
                .contains(FrameworkCodes.COMMAND_UNKNOWN, FrameworkCodes.COMMAND_INVALID)
                .doesNotContain("SECRET-UNKNOWN-MSG")
        }
}
