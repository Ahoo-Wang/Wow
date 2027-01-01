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
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.CommandHookFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.reservation.ReservationStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.slf4j.LoggerFactory

class KernelHookFailureObservabilityTest {
    data class Open(val by: String)
    data class Touch(val failUndo: Boolean = false, val failAfter: Boolean = false)
    data class RejectPlain(val failUndo: Boolean = false)
    data class RejectWithEvents(val failUndo: Boolean = false)
    data class NoChange(val failUndo: Boolean = false)
    data class ThrowDecide(val failUndo: Boolean = false)
    data class ReserveThenReject(val key: String)
    data class ReserveThenReleaseCommit(val key: String)
    data class ReserveKey(val key: String)
    data class ReleaseKey(val key: String)
    class SharedFailure(val code: Int, text: String) : RuntimeException(text)

    data class NestedFail(val after: Boolean)
    data class FatalHook(val after: Boolean, val secondFatal: Boolean = false)
    data class RethrowSameCause(val cause: SharedFailure)

    data class Opened(val by: String)
    data class Touched(val seq: Int)
    data class RejectedNote(val note: String)

    class Box(val id: String) {
        var count = 0
    }

    private var siblingRuns = 0

    private val model = aggregate<Box>("shop", "box") {
        initial { Box(it.id) }
        decide<Open>(Creation.REQUIRED) { _, cmd -> Decision.events(Opened(cmd.by)) }
        decide<Touch> { state, cmd ->
            if (cmd.failUndo) onAppendFailure { error("undo failed") }
            if (cmd.failAfter) afterAppend { error("after-append failed") }
            Decision.events(Touched(state.count + 1))
        }
        decide<RejectPlain> { _, cmd ->
            if (cmd.failUndo) onAppendFailure { error("undo failed") }
            Decision.reject("denied", "nope")
        }
        decide<RejectWithEvents> { _, cmd ->
            if (cmd.failUndo) onAppendFailure { error("undo failed") }
            Decision.reject("denied", "nope", events = listOf(RejectedNote("recorded")))
        }
        decide<NoChange> { _, cmd ->
            if (cmd.failUndo) onAppendFailure { error("undo failed") }
            Decision.NoOp
        }
        decide<ThrowDecide> { _, cmd ->
            if (cmd.failUndo) onAppendFailure { error("undo failed") }
            throw IllegalStateException("decide boom")
        }
        decideSuspending<ReserveThenReject> { _, cmd ->
            reserve("code", cmd.key)
            Decision.reject("denied", "after reserve")
        }
        decideSuspending<ReserveThenReleaseCommit> { state, cmd ->
            reserve("code", cmd.key)
            release("code", cmd.key)
            Decision.events(Touched(state.count + 1))
        }
        decideSuspending<ReserveKey> { state, cmd ->
            reserve("code", cmd.key)
            Decision.events(Touched(state.count + 1))
        }
        decide<ReleaseKey> { state, cmd ->
            release("code", cmd.key)
            Decision.events(Touched(state.count + 1))
        }
        decide<NestedFail> { state, cmd ->
            if (cmd.after) {
                afterAppend { afterAppend { error("nested after failed") } }
                Decision.events(Touched(state.count + 1))
            } else {
                onAppendFailure { onAppendFailure { error("nested undo failed") } }
                Decision.reject("denied", "nested")
            }
        }
        decide<FatalHook> { state, cmd ->
            if (cmd.after) {
                afterAppend { throw OutOfMemoryError("after oom 1") }
                afterAppend { siblingRuns++ }
                if (cmd.secondFatal) afterAppend { throw InternalError("after fatal 2") }
                Decision.events(Touched(state.count + 1))
            } else {
                // Compensations run LIFO, so register the second fatal and sibling before the first fatal.
                if (cmd.secondFatal) onAppendFailure { throw InternalError("undo fatal 2") }
                onAppendFailure { siblingRuns++ }
                onAppendFailure { throw OutOfMemoryError("undo oom 1") }
                Decision.reject("denied", "oom")
            }
        }
        decide<RethrowSameCause> { _, cmd ->
            onAppendFailure { siblingRuns++ }
            onAppendFailure { throw cmd.cause }
            throw cmd.cause
        }
        evolve<Opened> { }
        evolve<Touched> { count = it.seq }
        evolve<RejectedNote> { }
    }

    private val ref = model.type.ref("t1", "b-1")

    private class RecordingObserver : Observer by Observer.NONE {
        val hookFailures = mutableListOf<CommandHookFailed>()
        override fun observed(event: ObservedEvent) {
            if (event is CommandHookFailed) hookFailures += event
        }
    }

    enum class Case(
        val expectedKind: CommandHookFailed.Kind,
        val expectedReason: String?,
        val commandType: String,
    ) {
        REJECTED_WITHOUT_EVENTS(CommandHookFailed.Kind.COMPENSATION, "rejected", "shop.box.RejectPlain"),
        REJECTED_WITH_EVENTS(
            CommandHookFailed.Kind.COMPENSATION,
            "rejected",
            "shop.box.RejectWithEvents",
        ),
        NOTHING_CHANGED(CommandHookFailed.Kind.COMPENSATION, "nothing changed", "shop.box.NoChange"),
        CONFLICT(CommandHookFailed.Kind.COMPENSATION, "conflict", "shop.box.Touch"),
        DUPLICATE(CommandHookFailed.Kind.COMPENSATION, "duplicate", "shop.box.Touch"),
        REFUSED_APPEND(CommandHookFailed.Kind.COMPENSATION, "refused", "shop.box.Touch"),
        VOIDED_REQUEST(CommandHookFailed.Kind.COMPENSATION, "voided", "shop.box.Touch"),
        DECIDE_THROWS(CommandHookFailed.Kind.COMPENSATION, null, "shop.box.ThrowDecide"),
        BATCH_NOT_APPENDED(CommandHookFailed.Kind.COMPENSATION, "not appended", "shop.box.Touch"),
        AFTER_APPEND(CommandHookFailed.Kind.AFTER_APPEND, null, "shop.box.Touch"),
    }

    @ParameterizedTest
    @EnumSource(Case::class)
    fun `every failing hook path counts once, preserves the answer, and logs command id, type, aggregate and reason`(
        case: Case,
    ) = runTest {
        val ok = runCase(case, failHook = false)
        val failed = runCase(case, failHook = true)

        failed.answerTag.assert().isEqualTo(ok.answerTag)
        ok.hookFailures.assert().isEmpty()
        failed.hookFailures.assert().containsExactly(CommandHookFailed(model.type, case.expectedKind))

        if (case != Case.DECIDE_THROWS) {
            val line = failed.warnings.single()
            line.assert().contains(failed.commandId)
            line.assert().contains(case.commandType)
            line.assert().contains(ref.toString())
            case.expectedReason?.let { reason ->
                line.assert().contains(reason)
            }
        }
    }

    @Test
    fun `a batch member whose decide throws counts its failing compensation`() = runTest {
        val log = InMemoryEventLog()
        val observer = RecordingObserver()
        val kernel = Kernel(log, observer = observer)
        kernel.execute(model, Command("c-open", "r-open", ref, Open("init")))

        val first = QueuedCommand(Command("c-1", "r-1", ref, Touch()))
        val throwing = QueuedCommand(Command("c-throw", "r-throw", ref, ThrowDecide(failUndo = true)))
        val outcomes = kernel.executeBatch(model, listOf(first, throwing))

        outcomes.first().assert().isInstanceOf(BatchOutcome.Done::class.java)
        outcomes.last().assert().isSameAs(BatchOutcome.Again)
        observer.hookFailures.assert().containsExactly(
            CommandHookFailed(model.type, CommandHookFailed.Kind.COMPENSATION),
        )
    }

    @Test
    fun `a reservation store failing in abandon or release does not move the hook failure counter`() = runTest {
        val backing = InMemoryReservationStore()
        var failDeletes = false
        var deleteFailures = 0
        val flaky = object : ReservationStore by backing {
            override suspend fun replace(
                scope: ReservationScope,
                digest: String,
                before: String?,
                after: String?,
            ): Boolean {
                if (failDeletes && before != null && after == null) {
                    deleteFailures++
                    throw IllegalStateException("reservation store down")
                }
                return backing.replace(scope, digest, before, after)
            }
        }
        val log = InMemoryEventLog()
        val observer = RecordingObserver()
        val kernel = Kernel(log, reservations = flaky, observer = observer)
        kernel.execute(model, Command("c-open", "r-open", ref, Open("init")))

        // 1. abandon fails on rejection (compensation path)
        failDeletes = true
        kernel.execute(model, Command("c-rej", "r-rej", ref, ReserveThenReject("k-rej")))
            .assert().isInstanceOf(CommandOutcome.Rejected::class.java)

        // 2. abandon fails on commit (key reserved then released in same decision -> after-append path)
        kernel.execute(model, Command("c-rr", "r-rr", ref, ReserveThenReleaseCommit("k-rr")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)

        // 3. release fails on commit (previously reserved key released -> after-append path)
        failDeletes = false
        kernel.execute(model, Command("c-res", "r-res", ref, ReserveKey("k-rel")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        failDeletes = true
        kernel.execute(model, Command("c-rel", "r-rel", ref, ReleaseKey("k-rel")))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)

        deleteFailures.assert().isEqualTo(3)
        observer.hookFailures.assert().isEmpty()
    }

    @Test
    fun `nested failing hooks and fatal JVM errors are counted while preserving remaining hooks and subsequent fatals`() =
        runTest {
            val log = InMemoryEventLog()
            val observer = RecordingObserver()
            val kernel = Kernel(log, observer = observer)
            kernel.execute(model, Command("c-open", "r-open", ref, Open("init")))

            kernel.execute(model, Command("c-nc", "r-nc", ref, NestedFail(after = false)))
            kernel.execute(model, Command("c-na", "r-na", ref, NestedFail(after = true)))
            observer.hookFailures.assert().containsExactly(
                CommandHookFailed(model.type, CommandHookFailed.Kind.COMPENSATION),
                CommandHookFailed(model.type, CommandHookFailed.Kind.AFTER_APPEND),
            )

            observer.hookFailures.clear()
            siblingRuns = 0
            val undoFatal = runCatching {
                kernel.execute(model, Command("c-fc", "r-fc", ref, FatalHook(after = false, secondFatal = true)))
            }.exceptionOrNull()!!
            undoFatal.assert().isInstanceOf(OutOfMemoryError::class.java)
            undoFatal.suppressed.single().assert().isInstanceOf(InternalError::class.java)
            siblingRuns.assert().isEqualTo(1)

            val afterFatal = runCatching {
                kernel.execute(model, Command("c-fa", "r-fa", ref, FatalHook(after = true, secondFatal = true)))
            }.exceptionOrNull()!!
            afterFatal.assert().isInstanceOf(OutOfMemoryError::class.java)
            afterFatal.suppressed.single().assert().isInstanceOf(InternalError::class.java)
            siblingRuns.assert().isEqualTo(2)

            observer.hookFailures.assert().containsExactly(
                CommandHookFailed(model.type, CommandHookFailed.Kind.COMPENSATION),
                CommandHookFailed(model.type, CommandHookFailed.Kind.COMPENSATION),
                CommandHookFailed(model.type, CommandHookFailed.Kind.AFTER_APPEND),
                CommandHookFailed(model.type, CommandHookFailed.Kind.AFTER_APPEND),
            )
        }

    @Test
    fun `a fatal hook still runs sibling hooks and rethrows even when reporting to the observer throws`() = runTest {
        val log = InMemoryEventLog()
        val failingObserver = object : Observer by Observer.NONE {
            override fun observed(event: ObservedEvent) {
                if (event is CommandHookFailed) throw IllegalStateException("observer OOM")
            }
        }
        val kernel = Kernel(log, observer = failingObserver)
        kernel.execute(model, Command("c-open", "r-open", ref, Open("init")))

        siblingRuns = 0
        val fatal = runCatching {
            kernel.execute(model, Command("c-obs", "r-obs", ref, FatalHook(after = false)))
        }.exceptionOrNull()!!
        fatal.assert().isInstanceOf(OutOfMemoryError::class.java)
        fatal.suppressed.single().message.assert().isEqualTo("observer OOM")
        siblingRuns.assert().isEqualTo(1)
    }

    @Test
    fun `a compensation rethrowing the same cause instance still counts and runs remaining compensations`() = runTest {
        val log = InMemoryEventLog()
        val observer = RecordingObserver()
        val kernel = Kernel(log, observer = observer)
        kernel.execute(model, Command("c-open", "r-open", ref, Open("init")))

        siblingRuns = 0
        val cause = SharedFailure(1, "shared failure")
        val thrown = runCatching {
            kernel.execute(model, Command("c-self", "r-self", ref, RethrowSameCause(cause)))
        }.exceptionOrNull()!!
        thrown.assert().isSameAs(cause)
        thrown.suppressed.assert().isEmpty()
        siblingRuns.assert().isEqualTo(1)
        observer.hookFailures.assert().containsExactly(
            CommandHookFailed(model.type, CommandHookFailed.Kind.COMPENSATION),
        )
    }

    private data class RunResult(
        val commandId: String,
        val answerTag: String,
        val hookFailures: List<CommandHookFailed>,
        val warnings: List<String>,
    )

    private suspend fun runCase(case: Case, failHook: Boolean): RunResult {
        val base = InMemoryEventLog()
        Kernel(base).execute(model, Command("c-open", "r-open", ref, Open("init")))
        val observer = RecordingObserver()
        val commandId = "cmd-${case.name.lowercase()}-${if (failHook) "fail" else "ok"}"
        val requestId = "req-$commandId"
        lateinit var answerTag: String
        val warnings = kernelWarnings {
            answerTag = executeCase(case, base, observer, commandId, requestId, failHook)
        }
        return RunResult(commandId, answerTag, observer.hookFailures, warnings)
    }

    private suspend fun executeCase(
        case: Case,
        base: InMemoryEventLog,
        observer: RecordingObserver,
        commandId: String,
        requestId: String,
        failHook: Boolean,
    ): String = when (case) {
        Case.REJECTED_WITHOUT_EVENTS ->
            tagOf(
                Kernel(
                    base,
                    observer = observer
                ).execute(model, Command(commandId, requestId, ref, RejectPlain(failHook)))
            )
        Case.REJECTED_WITH_EVENTS ->
            tagOf(
                Kernel(
                    base,
                    observer = observer
                ).execute(model, Command(commandId, requestId, ref, RejectWithEvents(failHook)))
            )
        Case.NOTHING_CHANGED ->
            tagOf(
                Kernel(base, observer = observer).execute(model, Command(commandId, requestId, ref, NoChange(failHook)))
            )
        Case.CONFLICT -> runConflict(base, observer, commandId, requestId, failHook)
        Case.DUPLICATE -> runDuplicate(base, observer, commandId, requestId, failHook)
        Case.REFUSED_APPEND -> runRefused(base, observer, commandId, requestId, failHook)
        Case.VOIDED_REQUEST -> runVoided(base, observer, commandId, requestId, failHook)
        Case.DECIDE_THROWS -> runDecideThrows(base, observer, commandId, requestId, failHook)
        Case.BATCH_NOT_APPENDED -> runBatchNotAppended(base, observer, commandId, requestId, failHook)
        Case.AFTER_APPEND ->
            tagOf(
                Kernel(
                    base,
                    observer = observer
                ).execute(model, Command(commandId, requestId, ref, Touch(failAfter = failHook)))
            )
    }

    private suspend fun runConflict(
        base: InMemoryEventLog,
        observer: RecordingObserver,
        commandId: String,
        requestId: String,
        failHook: Boolean,
    ): String {
        var conflicted = false
        val racing = object : EventLog by base {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
                if (!conflicted) {
                    conflicted = true
                    Kernel(base).execute(model, Command("c-rival", "r-rival", ref, Touch()))
                }
                return base.append(stream, transport)
            }
        }
        return tagOf(
            Kernel(racing, observer = observer).execute(model, Command(commandId, requestId, ref, Touch(failHook)))
        )
    }

    private suspend fun runDuplicate(
        base: InMemoryEventLog,
        observer: RecordingObserver,
        commandId: String,
        requestId: String,
        failHook: Boolean,
    ): String {
        val otherLog = InMemoryEventLog()
        Kernel(otherLog).execute(model, Command("c-open", "r-open", ref, Open("init")))
        val existing = (
            Kernel(otherLog).execute(model, Command("c-prev", requestId, ref, Touch())) as CommandOutcome.Committed
            ).stream
        val dupLog = object : EventLog by base {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                AppendOutcome.AlreadyCommitted(existing)
        }
        return tagOf(
            Kernel(dupLog, observer = observer).execute(model, Command(commandId, requestId, ref, Touch(failHook)))
        )
    }

    private suspend fun runRefused(
        base: InMemoryEventLog,
        observer: RecordingObserver,
        commandId: String,
        requestId: String,
        failHook: Boolean,
    ): String {
        val refused = IllegalArgumentException("append refused")
        val refusing = object : EventLog by base {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                AppendOutcome.Rejected(refused)
        }
        val failure = runCatching {
            Kernel(refusing, observer = observer).execute(model, Command(commandId, requestId, ref, Touch(failHook)))
        }.exceptionOrNull()!!
        return "throw:${failure.javaClass.simpleName}:${failure.message}"
    }

    private suspend fun runVoided(
        base: InMemoryEventLog,
        observer: RecordingObserver,
        commandId: String,
        requestId: String,
        failHook: Boolean,
    ): String {
        val voiding = object : EventLog by base {
            override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
                AppendOutcome.Voided.of(null)
        }
        return tagOf(
            Kernel(voiding, observer = observer).execute(model, Command(commandId, requestId, ref, Touch(failHook)))
        )
    }

    private suspend fun runDecideThrows(
        base: InMemoryEventLog,
        observer: RecordingObserver,
        commandId: String,
        requestId: String,
        failHook: Boolean,
    ): String {
        val failure = runCatching {
            Kernel(base, observer = observer).execute(model, Command(commandId, requestId, ref, ThrowDecide(failHook)))
        }.exceptionOrNull()!!
        if (failHook) {
            failure.suppressed.single().message.assert().isEqualTo("undo failed")
        }
        return "throw:${failure.javaClass.simpleName}:${failure.message}"
    }

    private suspend fun runBatchNotAppended(
        base: InMemoryEventLog,
        observer: RecordingObserver,
        commandId: String,
        requestId: String,
        failHook: Boolean,
    ): String {
        val conflicted = object : EventLog by base {
            override suspend fun appendAll(streams: List<me.ahoo.wow.spi.log.Append>): List<AppendOutcome> =
                List(streams.size) { AppendOutcome.Conflict(1) }
        }
        val first = QueuedCommand(Command("c-lead", "r-lead", ref, Touch()))
        val second = QueuedCommand(Command(commandId, requestId, ref, Touch(failHook)))
        val outcomes = Kernel(conflicted, observer = observer).executeBatch(model, listOf(first, second))
        return outcomes[1].javaClass.simpleName
    }

    private fun tagOf(outcome: CommandOutcome): String = when (outcome) {
        is CommandOutcome.Committed -> "committed:${outcome.stream.version}:${outcome.rejection?.code}"
        is CommandOutcome.Rejected -> "rejected:${outcome.rejection.code}:${outcome.version}"
        is CommandOutcome.Unchanged -> "unchanged:${outcome.version}"
        is CommandOutcome.AlreadyCommitted -> "duplicate:${outcome.stream.version}"
        else -> outcome.javaClass.simpleName
    }

    private suspend fun kernelWarnings(block: suspend () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(Kernel::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }
}
