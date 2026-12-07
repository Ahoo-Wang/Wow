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
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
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
        states.states.getValue(ref).requests!!.complete.assert().isFalse()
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

        /** What an append answers instead of appending (or throws); null appends. */
        var appending: (() -> AppendOutcome)? = null

        fun reset() {
            lookups = 0
        }

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): EventStreamRecord? {
            lookups++
            trail += "lookup"
            lookupFailure?.let { throw it }
            return delegate.findByRequestId(ref, requestId)
        }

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
        THROWN({ throw it }),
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
        log.appending = { throw IOException("The store is unreachable.") }
        val failure = kernel.failure(command(Add(1), requestId = "never"))
        failure.assert().isInstanceOf(IOException::class.java)
        failure?.message.assert().isEqualTo("The store is unreachable.")
        log.lookups.assert().isEqualTo(1)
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
    fun `a failed retry whose lookup fails throws the lookup's failure, its own failure suppressed in it`(): Unit =
        runTest {
            val kernel = kernel()
            retried(kernel)
            val lookup = IOException("The store does not answer.")
            deciding = { throw DecideFailure("decided on a later state") }
            log.lookupFailure = lookup
            val failure = kernel.failure(command(Add(1), requestId = "retry"))
            failure.assert().isInstanceOf(IOException::class.java)
            failure?.message.assert().isEqualTo("The store does not answer.")
            // The decision's failure, as it reached the lookup (a debug run's recovered copy of it).
            lookup.suppressed.map { "${it.javaClass.simpleName}: ${it.message}" }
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
    fun `a lookup cancelled after a failed retry throws its cancellation as it is`(): Unit = runTest {
        val kernel = kernel()
        retried(kernel)
        val cancelled = CancellationException("The lookup is cancelled.")
        deciding = { throw DecideFailure("decided on a later state") }
        log.lookupFailure = cancelled
        val failure = kernel.failure(command(Add(1), requestId = "retry"))
        failure.assert().isInstanceOf(CancellationException::class.java)
        failure?.message.assert().isEqualTo("The lookup is cancelled.")
        // A cancellation may be shared by a job's coroutines: nothing of this command's is added to it.
        cancelled.suppressed.toList().assert().isEmpty()
        log.lookups.assert().isEqualTo(1)
    }

    @Test
    fun `a lookup that meets an error short of fatal after a failed retry throws it, the failure suppressed in it`(): Unit =
        runTest {
            val kernel = kernel()
            retried(kernel)
            val lookup = LinkageError("A class the lookup needs is missing.")
            deciding = { throw DecideFailure("decided on a later state") }
            log.lookupFailure = lookup
            val failure = kernel.failure(command(Add(1), requestId = "retry"))
            failure.assert().isInstanceOf(LinkageError::class.java)
            failure?.message.assert().isEqualTo("A class the lookup needs is missing.")
            lookup.suppressed.map { "${it.javaClass.simpleName}: ${it.message}" }
                .assert().containsExactly("DecideFailure: decided on a later state")
            log.lookups.assert().isEqualTo(1)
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

    @Test
    fun `a retry whose admission attribute evaluation throws is answered as the duplicate on single and batch paths`():
        Unit = runTest {
        // #8163: an access attribute getter throwing during admission on a newer state must still look up the request
        // id on both execute() and executeBatch() rather than answering "committed nothing" or aborting earlier batch
        // members.
        var failAtTotal = Int.MAX_VALUE
        val tier = AccessAttribute.single<Counter, String>("tier", String::class.java)
        val governed = aggregate<Counter>("test", "governed") {
            initial { Counter(it.id) }
            decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.by)) }
            decide<Add> { _, body -> Decision.events(Added(body.amount)) }
            evolve<Opened> { }
            evolve<Added> { total += it.amount }
            access(tier) { state ->
                if (state.total >= failAtTotal) throw DecideFailure("attribute evaluation failed")
                "open"
            }
        }
        val policy = accessPolicy(Counter::class.java) {
            read { tier eq "open" }
            write { tier eq "open" }
        }
        val governedRef = governed.type.ref("tenant", "g-1")
        val caller = Caller.of(tenantId = "tenant", subject = "alice")
        fun cmd(body: Any, requestId: String = "g-req-${++sequence}") =
            Command("g-cmd-${++sequence}", requestId, governedRef, body, caller = caller)

        val governedKernel = Kernel(
            log,
            states = states,
            policies = WritePolicies.of(listOf(policy), listOf(governed)),
            options = KernelOptions(recentRequests = 2),
        )
        governedKernel.execute(governed, cmd(Open("alice")))
        val first = governedKernel.execute(governed, cmd(Add(1), requestId = "retry-g")) as CommandOutcome.Committed
        repeat(3) { governedKernel.execute(governed, cmd(Add(1))) }
        // total == 4; retry-g is now past recentRequests (2). Make admission throw at total >= 4.
        failAtTotal = 4
        log.reset()

        // Single path: committed request is answered as duplicate.
        governedKernel.execute(governed, cmd(Add(1), requestId = "retry-g"))
            .assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        log.lookups.assert().isEqualTo(1)

        // Single path: uncommitted request rethrows the admission failure after one lookup.
        log.reset()
        val freshFailure = runCatching { governedKernel.execute(governed, cmd(Add(1), requestId = "never-g")) }
            .exceptionOrNull()
        freshFailure.assert().isInstanceOf(DecideFailure::class.java)
        freshFailure?.message.assert().isEqualTo("attribute evaluation failed")
        log.lookups.assert().isEqualTo(1)

        // Batch path (failing first member): runs alone, looks up request, returns duplicate; second is Again.
        log.reset()
        val firstFailed = governedKernel.executeBatch(
            governed,
            listOf(QueuedCommand(cmd(Add(1), requestId = "retry-g")), QueuedCommand(cmd(Add(1)))),
        )
        (firstFailed[0] as BatchOutcome.Done).outcome.assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        firstFailed[1].assert().isEqualTo(BatchOutcome.Again)
        log.lookups.assert().isEqualTo(1)

        // Batch path (failing second member): first member commits cleanly, second returns Again without aborting first.
        failAtTotal = Int.MAX_VALUE
        log.reset()
        val secondFailed = governedKernel.executeBatch(
            governed,
            listOf(QueuedCommand(cmd(Add(1), requestId = "ok-5")), QueuedCommand(cmd(Add(1), requestId = "retry-g"))),
            appending = { _, _ -> failAtTotal = 5 },
        )
        val firstOutcome = (secondFailed[0] as BatchOutcome.Done).outcome as CommandOutcome.Committed
        firstOutcome.stream.version.assert().isEqualTo(6)
        secondFailed[1].assert().isEqualTo(BatchOutcome.Again)
    }
}
