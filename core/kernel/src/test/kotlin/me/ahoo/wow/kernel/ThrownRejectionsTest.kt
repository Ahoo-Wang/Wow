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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.decide.reject
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.suborigin.DomainSubpackageGuard
import me.ahoo.wow.stateorigin.ExternalState
import me.ahoo.wow.thirdparty.ThirdPartyGuards
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.URI
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * What a decide function or after hook throws: a refusal answered as the rejection it stands for, or a failure
 * (D311, D314, #8442).
 */
class ThrownRejectionsTest {
    data class Open(val by: String)
    data class Throw(val label: String)
    data class ThrowSync(val label: String)
    data class Opened(val by: String)

    class Account(val id: String)

    /** A library's own exception that happens to extend IllegalStateException: not a refusal. */
    class LibraryStateException(message: String) : IllegalStateException(message)

    private val throwing = mutableMapOf<String, () -> Nothing>()
    private val appended = mutableListOf<Any>()
    private val compensated = mutableListOf<String>()

    private val model = aggregate<Account>("bank", "account") {
        initial { Account(it.id) }
        decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.by)) }
        decide<ThrowSync> { _, body ->
            onAppendFailure { compensated += body.label }
            throwing.getValue(body.label)()
        }
        decideSuspending<Throw> { _, body ->
            onAppendFailure { compensated += body.label }
            when (body.label) {
                "scope" -> reject("insufficient-funds", "Only 5 left.")
                "timeout" -> withTimeout(1) { delay(1_000) }
                "blank schedule key" -> schedule(" ", ScheduleRule.after(1.minutes), Open("x"))
                "blank cancelled key" -> cancelSchedule(" ")
                "a returned framework code" -> return@decideSuspending Decision.reject(
                    FrameworkCodes.COMMAND_INVALID,
                    "Taken.",
                )
                "a thrown framework code" -> reject(FrameworkCodes.AGGREGATE_NOT_FOUND, "Gone.")
                else -> throwing.getValue(body.label)()
            }
            Decision.events(Opened(body.label))
        }
        evolve<Opened> { appended += it }
    }

    private val ref = AggregateType("bank", "account").ref("t", "a-1")
    private var sequence = 0

    private fun command(body: Any) = Command("c-${++sequence}", "r-$sequence", ref, body)

    /**
     * The refusal, by [code], a call to the stock service ends with at [hop]: of the called command `call-1` itself, or
     * of [commandId], which a saga derived from it.
     */
    private fun refusedAt(
        hop: Hop,
        code: String = "stock.item.out-of-stock",
        commandId: String = "call-1",
    ) = CommandRejectedException(
        CommandResult(
            commandId = commandId,
            requestId = "request-of-$commandId",
            correlationId = "call-1",
            ref = AggregateType("stock", "item").ref("t", "i-1"),
            hop = hop,
            function = FunctionInfo(FunctionKind.COMMAND, "stock", "item", "Take"),
            status = CommandResult.Status.REJECTED,
            error = ErrorInfo(code, "None left.", extensions = mapOf("left" to 0)),
            signalTime = 1L,
        ),
    )

    private val remote = refusedAt(Hop.committed("stock"))

    private fun rejectionOf(thrown: Throwable): Rejection? =
        ThrownRejections.rejectionOf(thrown, ThrownRejectionsTest::class.java, Account::class.java)

    /** Each exception kind and the rejection code it is answered with; null for a failure, which is thrown. */
    private val cases: List<Triple<String, () -> Nothing, String?>> = listOf(
        Triple(
            "RejectedException",
            { throw RejectedException(Rejection.of("frozen", "The account is frozen.")) },
            "bank.account.frozen",
        ),
        Triple(
            "require with message",
            {
                require(false) { "The amount must be positive." }
                throw AssertionError("unreachable")
            },
            FrameworkCodes.COMMAND_INVALID,
        ),
        Triple(
            "require without message",
            {
                require(false)
                throw AssertionError("unreachable")
            },
            FrameworkCodes.COMMAND_INVALID,
        ),
        Triple(
            "requireNotNull with message",
            { requireNotNull(null) { "No currency." } },
            FrameworkCodes.COMMAND_INVALID,
        ),
        Triple("requireNotNull without message", { requireNotNull(null) }, FrameworkCodes.COMMAND_INVALID),
        Triple(
            "direct IllegalArgumentException",
            { throw IllegalArgumentException("Bad input.") },
            FrameworkCodes.COMMAND_INVALID,
        ),
        Triple(
            "domain subpackage require",
            {
                DomainSubpackageGuard.requirePositive(0)
                throw AssertionError("unreachable")
            },
            FrameworkCodes.COMMAND_INVALID,
        ),
        Triple("remote rejection", { throw remote }, "stock.item.out-of-stock"),
        // Refused at admission, it does not say what an earlier attempt of the same request did.
        Triple("remote rejection at admission", { throw refusedAt(Hop.accepted("stock")) }, null),
        // The called command has committed: its rejection would invite a new request, which takes the stock twice.
        Triple("remote rejection past its commit", { throw refusedAt(Hop.handled("order.saga", "stock")) }, null),
        // IllegalStateException (check, checkNotNull, error, direct throw, library) is always a failure (#8442).
        Triple(
            "check",
            {
                check(false) { "The account is closed." }
                throw AssertionError("unreachable")
            },
            null,
        ),
        Triple("checkNotNull", { checkNotNull(null) { "Missing state." } }, null),
        Triple("error", { error("unreachable") }, null),
        Triple("direct IllegalStateException", { throw IllegalStateException("invariant broken") }, null),
        // Non-domain IllegalArgumentException (JDK, Kotlin stdlib, third-party library) is a failure (#8442).
        Triple(
            "JDK URI.create IllegalArgumentException",
            {
                URI.create("://bad uri")
                throw AssertionError("unreachable")
            },
            null,
        ),
        Triple(
            "JDK UUID.fromString IllegalArgumentException",
            {
                UUID.fromString("not-a-uuid")
                throw AssertionError("unreachable")
            },
            null,
        ),
        Triple(
            "Kotlin stdlib Duration.parse IllegalArgumentException",
            {
                Duration.parse("not-a-duration")
                throw AssertionError("unreachable")
            },
            null,
        ),
        Triple(
            "third-party IllegalArgumentException",
            { ThirdPartyGuards.throwIllegalArgument("secret db url") },
            null,
        ),
        Triple(
            "third-party require",
            { ThirdPartyGuards.requireInsideLibrary("secret internal token") },
            null,
        ),
        Triple(
            "third-party IllegalStateException",
            { ThirdPartyGuards.throwIllegalState("connection pool closed") },
            null,
        ),
        Triple(
            "stackless IllegalArgumentException",
            { throw IllegalArgumentException("no stack").apply { stackTrace = emptyArray() } },
            null,
        ),
        Triple("IllegalStateException subclass", { throw LibraryStateException("pool exhausted") }, null),
        Triple("NumberFormatException", { throw NumberFormatException("x") }, null),
        Triple("IOException", { throw IOException("connection reset") }, null),
        Triple("UnsupportedOperationException", { throw UnsupportedOperationException("no") }, null),
        // The kernel's own guards inside the scope are faults, not refusals, as a Wow API's misuse is.
        Triple("blank schedule key", { throw AssertionError("unreachable") }, null),
        Triple("blank cancelled key", { throw AssertionError("unreachable") }, null),
        Triple("a Wow API's argument misuse", { throw Misuse.Argument("No aggregate has a state of X.") }, null),
        Triple("a Wow API's state misuse", { throw Misuse.State("No URL calls context x.") }, null),
        // A domain rejecting with the framework's code misuses Wow's API: the command fails, it is not refused.
        Triple("a returned framework code", { throw AssertionError("unreachable") }, null),
        Triple("a thrown framework code", { throw AssertionError("unreachable") }, null),
    )

    @TestFactory
    fun `every kind of thrown exception should be answered as a refusal or a failure`(): List<DynamicTest> =
        cases.map { (label, throwIt, code) ->
            DynamicTest.dynamicTest(label) {
                runTest {
                    throwing[label] = throwIt
                    val log = InMemoryEventLog()
                    Kernel(log).execute(model, command(Open("me")))
                    appended.clear()
                    val result = runCatching { Kernel(log).execute(model, command(Throw(label))) }
                    if (code == null) {
                        result.exceptionOrNull().assert().isNotNull()
                    } else {
                        val rejected = result.getOrThrow() as CommandOutcome.Rejected
                        rejected.rejection.code.assert().isEqualTo(code)
                    }
                    // Refused or failed, nothing is appended, and the attempt's compensations run.
                    appended.filterNot { it == Opened("me") }.assert().isEmpty()
                    compensated.assert().contains(label)
                }
            }
        }

    @Test
    fun `a sync decide function should apply the same origin and failure rules`() = runTest {
        val log = InMemoryEventLog()
        Kernel(log).execute(model, command(Open("me")))

        throwing["sync-require"] = {
            require(false) { "Amount must be positive." }
            throw AssertionError("unreachable")
        }
        val rejected = Kernel(log).execute(model, command(ThrowSync("sync-require"))) as CommandOutcome.Rejected
        rejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        rejected.rejection.message.assert().isEqualTo("Amount must be positive.")

        throwing["sync-error"] = { error("unreachable") }
        runCatching { Kernel(log).execute(model, command(ThrowSync("sync-error"))) }
            .exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java)

        throwing["sync-third-party"] = { ThirdPartyGuards.throwIllegalArgument("secret") }
        runCatching { Kernel(log).execute(model, command(ThrowSync("sync-third-party"))) }
            .exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a require thrown from a state class in another package should remain a domain refusal`() = runTest {
        val externalModel = aggregate<ExternalState>("bank", "external") {
            initial { ExternalState(it.id) }
            decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.by)) }
            decide<Throw> { state, _ ->
                state.requireValid(0)
                Decision.NoOp
            }
            evolve<Opened> { }
        }
        val externalRef = externalModel.type.ref("t", "e-1")
        val log = InMemoryEventLog()
        Kernel(log).execute(externalModel, Command("c-1", "r-1", externalRef, Open("me")))

        val rejected = Kernel(log).execute(
            externalModel,
            Command("c-2", "r-2", externalRef, Throw("state")),
        ) as CommandOutcome.Rejected
        rejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        rejected.rejection.message.assert().isEqualTo("State guard rejected 0.")
    }

    @Test
    fun `a lifecycle override decider should keep its domain origin for require`() = runTest {
        val syncOverride = aggregate<ExternalState>("bank", "sync-override") {
            initial { ExternalState(it.id) }
            decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.by)) }
            decide<DeleteAggregate> { _, _ ->
                require(false) { "Cannot delete active account." }
                Decision.NoOp
            }
            evolve<Opened> { }
        }
        val syncRef = syncOverride.type.ref("t", "s-1")
        val syncLog = InMemoryEventLog()
        Kernel(syncLog).execute(syncOverride, Command("c-1", "r-1", syncRef, Open("me")))
        val syncRejected = Kernel(syncLog).execute(
            syncOverride,
            Command("c-2", "r-2", syncRef, DeleteAggregate()),
        ) as CommandOutcome.Rejected
        syncRejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        syncRejected.rejection.message.assert().isEqualTo("Cannot delete active account.")

        val suspendingOverride = aggregate<ExternalState>("bank", "suspending-override") {
            initial { ExternalState(it.id) }
            decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.by)) }
            decideSuspending<DeleteAggregate> { _, _ ->
                require(false) { "Cannot delete pending account." }
                Decision.NoOp
            }
            evolve<Opened> { }
        }
        val suspRef = suspendingOverride.type.ref("t", "s-2")
        val suspLog = InMemoryEventLog()
        Kernel(suspLog).execute(suspendingOverride, Command("c-3", "r-3", suspRef, Open("me")))
        val suspRejected = Kernel(suspLog).execute(
            suspendingOverride,
            Command("c-4", "r-4", suspRef, DeleteAggregate()),
        ) as CommandOutcome.Rejected
        suspRejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        suspRejected.rejection.message.assert().isEqualTo("Cannot delete pending account.")
    }

    @Test
    fun `a suspending after hook should apply the same origin and failure rules`() = runTest {
        val hooked = aggregate<Account>("bank", "hooked") {
            initial { Account(it.id) }
            decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.by)) }
            decide<Throw> { _, _ -> Decision.NoOp }
            afterSuspending(include = setOf(Throw::class.java)) { _, body ->
                when ((body as Throw).label) {
                    "require" -> require(false) { "Hook refused." }
                    "error" -> error("Hook unreachable.")
                    "third-party" -> ThirdPartyGuards.throwIllegalArgument("Hook secret.")
                }
                emptyList()
            }
            evolve<Opened> { }
        }
        val hookedRef = hooked.type.ref("t", "h-1")
        val log = InMemoryEventLog()
        Kernel(log).execute(hooked, Command("c-1", "r-1", hookedRef, Open("me")))

        val rejected = Kernel(log).execute(
            hooked,
            Command("c-2", "r-2", hookedRef, Throw("require")),
        ) as CommandOutcome.Rejected
        rejected.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_INVALID)
        rejected.rejection.message.assert().isEqualTo("Hook refused.")

        runCatching { Kernel(log).execute(hooked, Command("c-3", "r-3", hookedRef, Throw("error"))) }
            .exceptionOrNull().assert().isInstanceOf(IllegalStateException::class.java)
        runCatching { Kernel(log).execute(hooked, Command("c-4", "r-4", hookedRef, Throw("third-party"))) }
            .exceptionOrNull().assert().isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a rejection with the framework's code should be a misuse of the API, not a refusal`() {
        listOf(
            { Rejection.of(FrameworkCodes.COMMAND_INVALID, "Taken.") },
            { Decision.reject(FrameworkCodes.AGGREGATE_NOT_FOUND, "Gone.") },
            { reject("wow.anything", "No.") },
        ).forEach { reject ->
            runCatching { reject() }.exceptionOrNull().assert().isInstanceOf(Misuse.Argument::class.java)
                .hasMessageContaining("which the framework reserves for its own codes")
        }
        runCatching { Rejection.of(" ", "No code.") }.exceptionOrNull().assert()
            .isInstanceOf(Misuse.Argument::class.java).hasMessage("A rejection needs a code.")
    }

    @Test
    fun `DecideScope reject should be answered as the rejection it names`() = runTest {
        val log = InMemoryEventLog()
        Kernel(log).execute(model, command(Open("me")))
        val rejected = Kernel(log).execute(model, command(Throw("scope"))) as CommandOutcome.Rejected
        rejected.rejection.code.assert().isEqualTo("bank.account.insufficient-funds")
        rejected.rejection.message.assert().isEqualTo("Only 5 left.")
    }

    @Test
    fun `a cancellation inside a decide function should never be a refusal, and its own should be a failure`() = runTest {
        throwing["cancel"] = { throw CancellationException("cancelled") }
        val log = InMemoryEventLog()
        Kernel(log).execute(model, command(Open("me")))
        // Its own cancellation, its caller still waiting (#6737): a failure of the command, as a remote call's timeout
        // is (decision D314 ②). The caller's own cancellation stays one (KernelCancellationTest).
        // Only a timeout of its own is the decision's timeout (#8484); any other is a plain failure.
        val cancelled = runCatching { Kernel(log).execute(model, command(Throw("cancel"))) }.exceptionOrNull()
        cancelled.assert().isNotNull().isNotInstanceOf(DecideTimeoutException::class.java)
            .isNotInstanceOf(CancellationException::class.java)
        // Its cause, under the copy coroutines' stack-trace recovery may make of the failure.
        generateSequence(cancelled) { it.cause }.any { it is CancellationException }.assert().isTrue()
        val late = runCatching { Kernel(log).execute(model, command(Throw("timeout"))) }.exceptionOrNull()
        late.assert().isInstanceOf(DecideTimeoutException::class.java)
        late!!.cause.assert().isInstanceOf(TimeoutCancellationException::class.java)
        ThrownRejections.rejectionOf(
            CancellationException("x"),
            ThrownRejectionsTest::class.java,
            Account::class.java,
        ).assert().isNull()
    }

    @Test
    fun `a domain IllegalArgumentException without a message should still be classified, while IllegalStateException is a failure`() {
        ThrownRejections.rejectionOf(
            IllegalArgumentException(),
            ThrownRejectionsTest::class.java,
            Account::class.java,
        )!!.message.assert().isEmpty()
        ThrownRejections.rejectionOf(
            IllegalStateException(),
            ThrownRejectionsTest::class.java,
            Account::class.java,
        ).assert().isNull()
        // Excluded JDK/Kotlin prefixes never count as a domain refusal even if an origin class were in java.lang.
        val jdkException = runCatching { URI.create("://bad uri") }.exceptionOrNull()!!
        ThrownRejections.isFromDomain(jdkException, URI::class.java, String::class.java).assert().isFalse()
        // A class without a package (such as a primitive/default) never matches an arbitrary frame.
        ThrownRejections.isFromDomain(IllegalArgumentException(), Int::class.java, Int::class.java).assert().isFalse()
        // isRefusal matches only the exception classes that may be refused.
        ThrownRejections.isRefusal(IllegalArgumentException("x")).assert().isTrue()
        ThrownRejections.isRefusal(RejectedException(Rejection.of("x", "y"))).assert().isTrue()
        ThrownRejections.isRefusal(remote).assert().isTrue()
        ThrownRejections.isRefusal(IllegalStateException("x")).assert().isFalse()
        ThrownRejections.isRefusal(CancellationException("x")).assert().isFalse()
        ThrownRejections.isRefusal(NumberFormatException("x")).assert().isFalse()
    }

    @Test
    fun `a call's refusal in the called command's lane, or of its voided request, should be relayed as it is`() {
        val voided = FrameworkCodes.COMMAND_REQUEST_VOIDED
        listOf(
            refusedAt(Hop.committed("stock")),
            refusedAt(Hop.accepted("stock"), voided),
            refusedAt(Hop.committed("stock"), voided),
        ).forEach { refused ->
            val rejection = rejectionOf(refused)
            rejection.assert().describedAs(refused.result.toString()).isNotNull()
            rejection!!.code.assert().isEqualTo(refused.code)
            rejection.message.assert().isEqualTo("None left.")
            rejection.extensions.assert().isEqualTo(mapOf("left" to 0))
        }
    }

    @Test
    fun `a call's refusal at admission, or past the called command's commit, should be a failure, never relayed`() {
        val handled = Hop.handled("order.saga", "stock")
        val later = Hop(Stage.UNKNOWN, "stock")
        listOf(
            // It speaks of this attempt alone: an earlier one under the same request id may have committed.
            refusedAt(Hop.accepted("stock")),
            refusedAt(Hop.accepted("stock"), FrameworkCodes.COMMAND_INVALID),
            refusedAt(handled),
            refusedAt(later),
            // A command a saga derived from the called one's commit: refused in its own lane, or by its topic's intake.
            refusedAt(Hop.committed("stock"), commandId = "derived-1"),
            refusedAt(Hop.accepted("stock"), commandId = "derived-1"),
            // The voided request is the derived command's, told at the saga's hop or its own: the called one committed.
            refusedAt(handled, FrameworkCodes.COMMAND_REQUEST_VOIDED),
            refusedAt(Hop.committed("stock"), FrameworkCodes.COMMAND_REQUEST_VOIDED, commandId = "derived-1"),
        ).forEach { refused ->
            rejectionOf(refused).assert().describedAs(refused.result.toString()).isNull()
        }
    }

    @Test
    fun `a thrown rejection should carry no stack trace and its message`() {
        val thrown = RejectedException(Rejection.of("frozen", "The account is frozen."))
        thrown.stackTrace.assert().isEmpty()
        thrown.message.assert().isEqualTo("The account is frozen.")
    }

    @Test
    fun `a thrown rejection logged at debug omits the exception message`() {
        val marker = "MARKER-THROWN-SECRET-4422"
        val logger = LoggerFactory.getLogger("me.ahoo.wow.kernel.ThrownRejections") as Logger
        val previous = logger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            ThrownRejections.rejectionOf(
                RejectedException(Rejection.of("frozen", "Secret: $marker")),
                ThrownRejectionsTest::class.java,
                Account::class.java,
            ).assert().isNotNull()
        } finally {
            logger.detachAppender(appender)
            logger.level = previous
        }
        val debug = appender.list.filter { it.level == Level.DEBUG }
        debug.assert().hasSize(1)
        debug.single().formattedMessage.assert()
            .contains(RejectedException::class.java.name, "frozen")
            .doesNotContain(marker)
        debug.single().throwableProxy.assert().isNull()
    }
}
