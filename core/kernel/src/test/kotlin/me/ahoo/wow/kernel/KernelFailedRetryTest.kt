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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.IOException

/**
 * A pure command retried past its aggregate's recent requests is decided again (#7505). When that decision, or its
 * append, fails with nothing appended, the request id is looked up: a committed request is answered as its duplicate,
 * from the stored record; one not committed fails as before.
 */
class KernelFailedRetryTest {
    data class Open(val by: String)
    data class Add(val amount: Int)
    data class Mark(val note: String)
    data class Check(val note: String)
    data class Opened(val by: String)
    data class Added(val amount: Int, val poisoned: Boolean = false)

    class Counter(val id: String) {
        var total = 0
    }

    /** A failure of a decision that is not a refusal (not exactly IllegalStateException/IllegalArgumentException). */
    class DecideFailure(message: String) : RuntimeException(message)

    /** A backend's cancellation, not copyable: coroutines' stack-trace recovery keeps its identity as it leaves a lookup. */
    private class BackendCancelled(val code: Int, message: String) : CancellationException(message)

    /** Runs as each Add, Mark and Check is decided, in its scope: throws to fail the decision. */
    private var deciding: DecideScope.() -> Unit = {}

    /** Whether the next Add's event fails evolving the state, once it changed it. */
    private var poisoned = false

    private val model = aggregate<Counter>("test", "counter") {
        initial { Counter(it.id) }
        decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.by)) }
        decide<Add> { _, body ->
            deciding()
            Decision.events(Added(body.amount, poisoned))
        }
        decide<Mark> { _, _ ->
            deciding()
            Decision.events(Added(0))
        }
        decideSuspending<Check> { _, _ ->
            deciding()
            Decision.events(Added(0))
        }
        evolve<Opened> { }
        evolve<Added> {
            total += it.amount
            if (it.poisoned) throw UnsupportedOperationException("evolved part way")
        }
    }
    private val ref = model.type.ref("tenant", "counter-1")
    private var sequence = 0
    private val log = FailingLog()
    private val states = MapCache()

    private fun kernel(recentRequests: Int = 2) =
        Kernel(log, states = states, options = KernelOptions(recentRequests = recentRequests))

    private fun command(body: Any, requestId: String = "request-${++sequence}") =
        Command("command-${++sequence}", requestId, ref, body)

    /**
     * Opens the counter, commits Add(1) under the request id "retry", and pushes it past the two recent requests with
     * three more commits: the original's Committed. The log's counts start from zero.
     */
    private suspend fun retried(kernel: Kernel): CommandOutcome.Committed {
        kernel.execute(model, command(Open("alice")))
        val first = kernel.execute(model, command(Add(1), requestId = "retry")) as CommandOutcome.Committed
        repeat(3) { kernel.execute(model, command(Add(1))) }
        states.states.getValue(ref).recentVersionOf("retry").assert().isNull()
        log.reset()
        return first
    }

    private suspend fun Kernel.failure(command: Command<*>): Throwable? =
        runCatching { execute(model, command) }.exceptionOrNull()

    /** Counts the request lookups; fails them, or the appends, when set. */
    private class FailingLog(private val delegate: EventLog = InMemoryEventLog()) : EventLog by delegate {
        var lookups = 0
        var lookupFailure: Throwable? = null

        /** What the kernel asked the log, and what the test's compensations did, in order. */
        val trail = mutableListOf<String>()

        /** What an append answers instead of appending, or throws; null appends. */
        var appending: (() -> AppendOutcome)? = null

        /** What [read] throws instead of reading; null delegates. */
        var readFailure: Throwable? = null

        fun reset() {
            lookups = 0
        }

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            lookups++
            trail += "lookup"
            lookupFailure?.let { throw it }
            return delegate.findByRequestId(ref, requestId)
        }

        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int) =
            readFailure?.let { throw it } ?: delegate.read(ref, fromVersion, toVersion)

        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome =
            appending?.invoke() ?: delegate.append(stream, transport)
    }

    private class MapCache : StateCache {
        val states = HashMap<AggregateRef, CachedState>()

        override fun take(ref: AggregateRef): CachedState? = states.remove(ref)

        override fun put(ref: AggregateRef, state: CachedState) {
            states[ref] = state
        }
    }

    /** How an append writes nothing of the retry's stream. */
    enum class NotWritten(val outcome: (Exception) -> AppendOutcome) {
        REJECTED({ AppendOutcome.Rejected(it) }),
        UNWRITABLE({ AppendOutcome.Unwritable.of(it) }),
    }

    @Test
    fun `a retry whose decision throws is answered as the duplicate of the stored record`(): Unit = runTest {
        val kernel = kernel()
        val first = retried(kernel)
        deciding = { throw DecideFailure("decided on a later state") }
        val retry = kernel.execute(model, command(Add(1), requestId = "retry"))
        retry.assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        val stream = (retry as CommandOutcome.AlreadyCommitted).stream
        stream.version.assert().isEqualTo(first.stream.version)
        stream.ref.assert().isEqualTo(first.stream.ref)
        log.lookups.assert().isEqualTo(1)
    }

    @Test
    fun `a retry whose event fails evolving is a duplicate, and the next command decides on the committed state`(): Unit =
        runTest {
            val kernel = kernel()
            val first = retried(kernel)
            poisoned = true
            kernel.execute(model, command(Add(100), requestId = "retry"))
                .assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
            // The state it changed part way is not cached again.
            states.states[ref].assert().isNull()
            poisoned = false
            val next = kernel.execute(model, command(Add(10))) as CommandOutcome.Committed
            next.stream.version.assert().isEqualTo(6)
            // Four committed, plus this one's ten: not the retry's hundred.
            (next.state as Counter).total.assert().isEqualTo(14)
        }

    @ParameterizedTest(name = "{displayName}: {0}")
    @EnumSource(NotWritten::class)
    fun `a retry whose append writes nothing is answered as the duplicate`(notWritten: NotWritten): Unit = runTest {
        val kernel = kernel()
        val first = retried(kernel)
        log.appending = { notWritten.outcome(IOException("The store takes nothing.")) }
        kernel.execute(model, command(Add(1), requestId = "retry"))
            .assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        log.lookups.assert().isEqualTo(1)
        // The state it evolved is not cached again: the next command reloads it.
        states.states[ref].assert().isNull()
        log.appending = null
        (kernel.execute(model, command(Add(1))) as CommandOutcome.Committed).stream.version.assert().isEqualTo(6)
    }

    @Test
    fun `a failed command whose request is not committed fails with its own failure, after one lookup`(): Unit =
        runTest {
            val kernel = kernel()
            retried(kernel)
            deciding = { throw DecideFailure("not committed") }
            val failure = kernel.failure(command(Add(1), requestId = "never"))
            failure.assert().isInstanceOf(DecideFailure::class.java)
            failure?.message.assert().isEqualTo("not committed")
            log.lookups.assert().isEqualTo(1)
        }

    @Test
    fun `a failed append of a request not committed fails with its own failure`(): Unit = runTest {
        val kernel = kernel()
        retried(kernel)
        log.appending = { AppendOutcome.Unwritable.of(IOException("The store is unreachable.")) }
        val failure = kernel.failure(command(Add(1), requestId = "never"))
        failure.assert().isInstanceOf(IOException::class.java)
        failure?.message.assert().isEqualTo("The store is unreachable.")
        log.lookups.assert().isEqualTo(1)
    }

    @Test
    fun `a retry whose append throws is unknown, not failed, and is answered when it is sent again`(): Unit = runTest {
        val kernel = kernel()
        val first = retried(kernel)
        val failure = IOException("The connection is gone.")
        log.appending = { throw failure }
        val unknown = kernel.execute(model, command(Add(1), requestId = "retry")) as CommandOutcome.Unknown
        unknown.cause.assert().isSameAs(failure)
        log.lookups.assert().describedAs("a throw says nothing of the request").isZero()
        // The state it evolved is not cached again, so the next attempt meets the original commit.
        states.states[ref].assert().isNull()
        log.appending = null
        kernel.execute(model, command(Add(1), requestId = "retry"))
            .assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
    }

    @Test
    fun `a caller cancelled while its retry fails deciding sees its cancellation, and nothing is looked up`(): Unit =
        runBlocking {
            val kernel = kernel()
            retried(kernel)
            lateinit var caller: Job
            deciding = {
                caller.cancel()
                throw CancellationException("The caller is gone.")
            }
            var outcome: CommandOutcome? = null
            caller = launch { outcome = kernel.execute(model, command(Add(1), requestId = "retry")) }
            caller.join()
            caller.isCancelled.assert().isTrue()
            outcome.assert().isNull()
            log.lookups.assert().isZero()
        }

    @Test
    fun `a fatal error deciding a retry is thrown, and nothing is looked up`(): Unit = runTest {
        val kernel = kernel()
        retried(kernel)
        deciding = { throw OutOfMemoryError("not really") }
        val failure = kernel.failure(command(Add(1), requestId = "retry"))
        failure.assert().isInstanceOf(OutOfMemoryError::class.java)
        failure?.message.assert().isEqualTo("not really")
        log.lookups.assert().isZero()
    }

    @Test
    fun `a command whose request id was looked up already fails without a second lookup`(): Unit = runTest {
        // A decide that does I/O looks its request id up before deciding.
        val kernel = kernel()
        retried(kernel)
        deciding = { throw DecideFailure("checked") }
        val impure = kernel.failure(command(Check("x"), requestId = "never"))
        impure.assert().isInstanceOf(DecideFailure::class.java)
        impure?.message.assert().isEqualTo("checked")
        log.lookups.assert().isEqualTo(1)
        // Without recent requests every command looks its request id up before waiting for its slot.
        log.reset()
        val failure = kernel(recentRequests = 0).failure(command(Add(1), requestId = "never"))
        failure.assert().isInstanceOf(DecideFailure::class.java)
        failure?.message.assert().isEqualTo("checked")
        log.lookups.assert().isEqualTo(1)
    }

    @Test
    fun `a retry that decides and appends again costs no lookup`(): Unit = runTest {
        val kernel = kernel()
        val first = retried(kernel)
        // The append meets the request key: the duplicate, without a lookup.
        kernel.execute(model, command(Add(1), requestId = "retry"))
            .assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        (kernel.execute(model, command(Add(1))) as CommandOutcome.Committed).stream.version.assert().isEqualTo(6)
        log.lookups.assert().isZero()
    }

    @Test
    fun `a failed retry whose lookup fails answers unknown, its own failure suppressed in the cause`(): Unit =
        runTest {
            val kernel = kernel()
            retried(kernel)
            val lookup = IOException("The store does not answer.")
            deciding = { throw DecideFailure("decided on a later state") }
            log.lookupFailure = lookup
            val outcome = kernel.execute(model, command(Add(1), requestId = "retry")) as CommandOutcome.Unknown
            outcome.cause.assert().isSameAs(lookup)
            // The decision's failure, as it reached the lookup (a debug run's recovered copy of it).
            lookup.suppressed.map { "${it.javaClass.simpleName}: ${it.message}" }
                .assert().containsExactly("DecideFailure: decided on a later state")
            log.lookups.assert().isEqualTo(1)
        }

    @Test
    fun `a failed retry whose lookup meets StorageUnavailableException throws it with its own failure suppressed`(): Unit =
        runTest {
            val kernel = kernel()
            retried(kernel)
            val unavailable = StorageUnavailableException("The store is unavailable.")
            deciding = { throw DecideFailure("decided on a later state") }
            log.lookupFailure = unavailable
            val failure = kernel.failure(command(Add(1), requestId = "retry"))
            failure.assert().isInstanceOf(StorageUnavailableException::class.java)
            failure?.message.assert().isEqualTo("The store is unavailable.")
            unavailable.suppressed.map { "${it.javaClass.simpleName}: ${it.message}" }
                .assert().containsExactly("DecideFailure: decided on a later state")
            log.lookups.assert().isEqualTo(1)
        }

    @Test
    fun `a failed command whose request id another command type committed is refused as a reused request`(): Unit =
        runTest {
            val kernel = kernel()
            retried(kernel)
            deciding = { throw DecideFailure("decided on a later state") }
            val reused = kernel.execute(model, command(Mark("x"), requestId = "retry")) as CommandOutcome.Rejected
            reused.rejection.code.assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)
            log.lookups.assert().isEqualTo(1)
        }

    @Test
    fun `a failed retry is compensated before its request id is looked up`(): Unit = runTest {
        val kernel = kernel()
        val first = retried(kernel)
        deciding = {
            onAppendFailure { log.trail += "compensated" }
            throw DecideFailure("decided on a later state")
        }
        log.trail.clear()
        kernel.execute(model, command(Add(1), requestId = "retry"))
            .assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        log.trail.assert().containsExactly("compensated", "lookup")
    }

    @Test
    fun `a failed retry whose compensation fails too is answered as the duplicate`(): Unit = runTest {
        val kernel = kernel()
        val first = retried(kernel)
        val compensated = mutableListOf<String>()
        deciding = {
            onAppendFailure { compensated += "undone" }
            onAppendFailure { throw IOException("The undo failed.") }
            throw DecideFailure("decided on a later state")
        }
        kernel.execute(model, command(Add(1), requestId = "retry"))
            .assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        compensated.assert().containsExactly("undone")
        log.lookups.assert().isEqualTo(1)
    }

    @Test
    fun `a lookup cancelled by its backend after a failed retry answers unknown without suppressing the failure`(): Unit =
        runTest {
            val kernel = kernel()
            retried(kernel)
            val cancelled = BackendCancelled(1, "The lookup is cancelled.")
            deciding = { throw DecideFailure("decided on a later state") }
            log.lookupFailure = cancelled
            val outcome = kernel.execute(model, command(Add(1), requestId = "retry")) as CommandOutcome.Unknown
            outcome.cause.assert().isSameAs(cancelled)
            // A cancellation may be shared by a job's coroutines: nothing of this command's is added to it.
            cancelled.suppressed.toList().assert().isEmpty()
            log.lookups.assert().isEqualTo(1)
        }

    @Test
    fun `a caller cancelled during a request lookup or confirmation sees its cancellation`(): Unit = runBlocking {
        val kernel = kernel()
        retried(kernel)
        deciding = { throw DecideFailure("decided on a later state") }
        lateinit var lookupCaller: Job
        val cancellingLookupLog = object : EventLog by log {
            override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
                lookupCaller.cancel(CancellationException("caller cancelled lookup"))
                throw CancellationException("lookup interrupted")
            }
        }
        val lookupKernel = Kernel(cancellingLookupLog, states = states, options = KernelOptions(recentRequests = 2))
        var lookupOutcome: CommandOutcome? = null
        lookupCaller = launch { lookupOutcome = lookupKernel.execute(model, command(Add(1), requestId = "retry")) }
        lookupCaller.join()
        lookupCaller.isCancelled.assert().isTrue()
        lookupOutcome.assert().isNull()

        deciding = {}
        kernel.execute(model, command(Add(1), requestId = "recent-cancel"))
        lateinit var confirmCaller: Job
        val cancellingReadLog = object : EventLog by log {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int) =
                if (fromVersion == toVersion) {
                    flow {
                        confirmCaller.cancel(CancellationException("caller cancelled confirmation"))
                        throw CancellationException("confirmation interrupted")
                    }
                } else {
                    log.read(ref, fromVersion, toVersion)
                }
        }
        val confirmKernel = Kernel(cancellingReadLog, states = states, options = KernelOptions(recentRequests = 2))
        var confirmOutcome: CommandOutcome? = null
        confirmCaller = launch {
            confirmOutcome = confirmKernel.execute(model, command(Add(1), requestId = "recent-cancel"))
        }
        confirmCaller.join()
        confirmCaller.isCancelled.assert().isTrue()
        confirmOutcome.assert().isNull()
    }

    @Test
    fun `a lookup that meets an error short of fatal after a failed retry answers unknown, the failure suppressed in it`(): Unit =
        runTest {
            val kernel = kernel()
            retried(kernel)
            val lookup = LinkageError("A class the lookup needs is missing.")
            deciding = { throw DecideFailure("decided on a later state") }
            log.lookupFailure = lookup
            val outcome = kernel.execute(model, command(Add(1), requestId = "retry")) as CommandOutcome.Unknown
            outcome.cause.assert().isSameAs(lookup)
            lookup.suppressed.map { "${it.javaClass.simpleName}: ${it.message}" }
                .assert().containsExactly("DecideFailure: decided on a later state")
            log.lookups.assert().isEqualTo(1)
        }

    @Test
    fun `a lookup that fails at every lookup site answers unknown instead of throwing`(): Unit = runTest {
        // #8159: a scheduled command's slot wait, beforeDeciding (recent confirmation, impure lookup, every lookup
        // without recent requests), standing (refusal),
        // and settleConflict (non-fatal Error) never answer "committed nothing" when the lookup fails.
        val kernel = kernel()
        retried(kernel)
        val lookup = IOException("corrupt index record")
        log.lookupFailure = lookup

        // 1. beforeDeciding without recent requests (recentRequests = 0), and a scheduled command not yet due, looked
        // up before it waits for its slot.
        val unkept = kernel(recentRequests = 0).execute(model, command(Add(1), requestId = "retry"))
        (unkept as CommandOutcome.Unknown).cause.assert().isSameAs(lookup)
        val slot = ScheduleContext("$ref#add@1", "add", 1, Long.MAX_VALUE).headers()
        val early = kernel.execute(model, Command("scheduled", "retry", ref, Add(1), headers = slot))
        (early as CommandOutcome.Unknown).cause.assert().isSameAs(lookup)

        // 2. beforeDeciding (impure command triggers lookup on cached state miss).
        val impure = kernel.execute(model, command(Check("x"), requestId = "retry"))
        (impure as CommandOutcome.Unknown).cause.assert().isSameAs(lookup)

        // 3. standing (admission refusal on cached state triggers lookup).
        val standing = kernel.execute(model, command(Open("bob"), requestId = "retry"))
        (standing as CommandOutcome.Unknown).cause.assert().isSameAs(lookup)

        // 4. beforeDeciding recent-request confirmation read fails: non-unavailable (including backend cancel) -> Unknown; unavailable throws.
        val recentRequestId = "recent-hit"
        log.lookupFailure = null
        kernel.execute(model, command(Add(1), requestId = recentRequestId)) as CommandOutcome.Committed
        val readBoom = IOException("corrupt event payload")
        log.readFailure = readBoom
        val confirmed = kernel.execute(model, command(Add(1), requestId = recentRequestId))
        (confirmed as CommandOutcome.Unknown).cause.assert().isSameAs(readBoom)

        val readCancelled = BackendCancelled(2, "read cancelled")
        log.readFailure = readCancelled
        val cancelledConfirmed = kernel.execute(model, command(Add(1), requestId = recentRequestId))
        (cancelledConfirmed as CommandOutcome.Unknown).cause.assert().isSameAs(readCancelled)

        log.readFailure = StorageUnavailableException("read unavailable")
        kernel.failure(command(Add(1), requestId = recentRequestId))
            .assert().isInstanceOf(StorageUnavailableException::class.java)
        log.readFailure = null

        // 5. Appends.settleConflict meeting a non-fatal Error leaves the conflict standing (retries and commits),
        // while a fatal error is rethrown immediately.
        log.lookupFailure = LinkageError("missing class during conflict lookup")
        log.appending = {
            log.appending = null
            AppendOutcome.Conflict(1)
        }
        // First attempt hits Conflict -> settleConflict catches LinkageError -> returns Conflict -> second attempt appends.
        val afterConflict = kernel.execute(model, command(Add(1), requestId = "after-conflict"))
        afterConflict.assert().isInstanceOf(CommandOutcome.Committed::class.java)

        log.lookupFailure = OutOfMemoryError("fatal conflict lookup")
        log.appending = {
            log.appending = null
            AppendOutcome.Conflict(1)
        }
        kernel.failure(command(Add(1), requestId = "fatal-conflict"))
            .assert().isInstanceOf(OutOfMemoryError::class.java)
        log.lookupFailure = null
    }

    @Test
    fun `a lookup that meets a fatal error after a failed retry throws it as it is`(): Unit = runTest {
        val kernel = kernel()
        retried(kernel)
        val fatal = OutOfMemoryError("not really")
        deciding = { throw DecideFailure("decided on a later state") }
        log.lookupFailure = fatal
        val failure = kernel.failure(command(Add(1), requestId = "retry"))
        failure.assert().isInstanceOf(OutOfMemoryError::class.java)
        failure?.message.assert().isEqualTo("not really")
        fatal.suppressed.toList().assert().isEmpty()
        log.lookups.assert().isEqualTo(1)
    }

    private fun governedFixture(failWhen: (Counter) -> Throwable?): Triple<AggregateModel<Counter>, Kernel, (Any, String) -> Command<*>> {
        val tier = AccessAttribute.single<Counter, String>("tier", String::class.java)
        val governed = aggregate<Counter>("test", "governed") {
            initial { Counter(it.id) }
            decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.by)) }
            decide<Add> { _, body -> Decision.events(Added(body.amount)) }
            evolve<Opened> { }
            evolve<Added> { total += it.amount }
            access(tier) { state ->
                failWhen(state)?.let { throw it }
                "open"
            }
        }
        val policy = accessPolicy(Counter::class.java) {
            read { tier eq "open" }
            write { tier eq "open" }
        }
        val governedRef = governed.type.ref("tenant", "g-1")
        val caller = Caller.of(tenantId = "tenant", subject = "alice")
        val cmd: (Any, String) -> Command<*> = { body, requestId ->
            Command("g-cmd-${++sequence}", requestId, governedRef, body, caller = caller)
        }
        val governedKernel = Kernel(
            log,
            states = states,
            policies = WritePolicies.of(listOf(policy), listOf(governed)),
            options = KernelOptions(recentRequests = 2),
        )
        return Triple(governed, governedKernel, cmd)
    }

    @Test
    fun `a retry whose admission attribute evaluation throws is answered as the duplicate on single and batch paths`():
        Unit = runTest {
        // #8163: an access attribute getter throwing during admission on a newer state must still look up the request
        // id on both execute() and executeBatch() rather than answering "committed nothing" or aborting earlier batch
        // members.
        var failAtTotal = Int.MAX_VALUE
        val (governed, governedKernel, cmd) = governedFixture { state ->
            if (state.total >= failAtTotal) DecideFailure("attribute evaluation failed") else null
        }
        governedKernel.execute(governed, cmd(Open("alice"), "g-open"))
        val first = governedKernel.execute(governed, cmd(Add(1), "retry-g")) as CommandOutcome.Committed
        repeat(3) { governedKernel.execute(governed, cmd(Add(1), "g-pad-$it")) }
        failAtTotal = 4
        log.reset()

        // Single path: committed request -> duplicate; uncommitted -> rethrows admission failure after 1 lookup.
        governedKernel.execute(governed, cmd(Add(1), "retry-g"))
            .assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        log.lookups.assert().isEqualTo(1)
        log.reset()
        runCatching { governedKernel.execute(governed, cmd(Add(1), "never-g")) }.exceptionOrNull()
            .assert().isInstanceOf(DecideFailure::class.java)
        log.lookups.assert().isEqualTo(1)

        // Batch path (first member throws): runs alone -> duplicate; second is Again.
        log.reset()
        val firstFailed = governedKernel.executeBatch(
            governed,
            listOf(QueuedCommand(cmd(Add(1), "retry-g")), QueuedCommand(cmd(Add(1), "g-next"))),
        )
        (firstFailed[0] as BatchOutcome.Done).outcome.assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        firstFailed[1].assert().isEqualTo(BatchOutcome.Again)
        log.lookups.assert().isEqualTo(1)

        // Batch path (second member throws): first commits cleanly, second returns Again without aborting first.
        failAtTotal = Int.MAX_VALUE
        val secondFailed = governedKernel.executeBatch(
            governed,
            listOf(QueuedCommand(cmd(Add(1), "ok-5")), QueuedCommand(cmd(Add(1), "retry-g"))),
            appending = { _, _ -> failAtTotal = 5 },
        )
        val firstOutcome = (secondFailed[0] as BatchOutcome.Done).outcome as CommandOutcome.Committed
        firstOutcome.stream.version.assert().isEqualTo(6)
        secondFailed[1].assert().isEqualTo(BatchOutcome.Again)
    }

    @Test
    fun `batch admission rethrows CancellationException and fatal errors immediately`(): Unit = runTest {
        var admissionFailure: Throwable? = null
        val (governed, governedKernel, cmd) = governedFixture { admissionFailure }
        governedKernel.execute(governed, cmd(Open("alice"), "g-open-2"))

        admissionFailure = CancellationException("admission cancelled")
        runCatching {
            governedKernel.executeBatch(governed, listOf(QueuedCommand(cmd(Add(1), "cancel-g"))))
        }.exceptionOrNull().assert().isInstanceOf(CancellationException::class.java)

        val fatal = OutOfMemoryError("fatal admission")
        listOf(fatal, IOException("w", fatal), IOException("s").apply { addSuppressed(fatal) }).forEach { failure ->
            admissionFailure = failure
            runCatching {
                governedKernel.executeBatch(governed, listOf(QueuedCommand(cmd(Add(1), "fatal-g"))))
            }.exceptionOrNull().assert().describedAs("$failure").isInstanceOf(OutOfMemoryError::class.java)
        }
    }
}
