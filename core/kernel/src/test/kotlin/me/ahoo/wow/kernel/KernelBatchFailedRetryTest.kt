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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import java.io.IOException

/**
 * A pure command retried past its aggregate's recent requests joins a batch (#7505). When its decision, or the batch's
 * append, fails with nothing of its stream appended, its request id is looked up: a committed request is answered as
 * its duplicate; and a failed batch sends no more lookups once one fails.
 */
class KernelBatchFailedRetryTest {
    data class Open(val by: String)
    data class Add(val amount: Int)
    data class Opened(val by: String)
    data class Added(val amount: Int)

    class Counter(val id: String) {
        var total = 0
    }

    /** A failure of a decision that is not a refusal (not exactly IllegalStateException/IllegalArgumentException). */
    class DecideFailure(message: String) : RuntimeException(message)

    /** A backend's cancellation, not copyable: coroutines' stack-trace recovery keeps its identity as it leaves a lookup. */
    private class BackendCancelled(val code: Int, message: String) : CancellationException(message)

    /** Runs as each Add is decided, with its amount: throws to fail the decision. */
    private var deciding: (Int) -> Unit = {}

    /** The amounts of the Adds whose attempts were compensated, in order. */
    private val undone = mutableListOf<Int>()

    private val model = aggregate<Counter>("test", "counter") {
        initial { Counter(it.id) }
        decide<Open>(Creation.REQUIRED) { _, body -> Decision.events(Opened(body.by)) }
        decide<Add> { _, body ->
            onAppendFailure {
                undone += body.amount
                log.trail += "compensated ${body.amount}"
            }
            deciding(body.amount)
            Decision.events(Added(body.amount))
        }
        evolve<Opened> { }
        evolve<Added> { total += it.amount }
    }
    private val ref = model.type.ref("tenant", "counter-1")
    private var sequence = 0
    private val log = FailingLog()
    private val states = MapCache()
    private val kernel = Kernel(log, states = states, options = KernelOptions(recentRequests = 2))

    private fun queued(body: Any, requestId: String = "request-${++sequence}") =
        QueuedCommand(Command("command-${++sequence}", requestId, ref, body))

    private suspend fun batch(vararg queued: QueuedCommand): List<BatchOutcome> =
        kernel.executeBatch(model, queued.toList())

    private fun BatchOutcome.outcome(): CommandOutcome = (this as BatchOutcome.Done).outcome

    /**
     * Opens the counter, commits Add(1) under each of [requestIds], and pushes them past the two recent requests with
     * three more commits: the originals' Committed, in order. The log's lookups start from zero.
     */
    private suspend fun retried(vararg requestIds: String = arrayOf("retry")): List<CommandOutcome.Committed> {
        kernel.execute(model, Command("open", "open", ref, Open("alice")))
        val originals = requestIds.map { kernel.execute(model, queued(Add(1), it).command) as CommandOutcome.Committed }
        repeat(3) { kernel.execute(model, queued(Add(1)).command) }
        requestIds.forEach { states.states.getValue(ref).recentVersionOf(it).assert().isNull() }
        log.lookups = 0
        return originals
    }

    private suspend fun versions(): List<Int> = log.read(ref).toList().map { it.version }

    /** Counts the request lookups; fails them, or answers each appendAll, when set. */
    private class FailingLog(private val delegate: EventLog = InMemoryEventLog()) : EventLog by delegate {
        var lookups = 0
        var lookupFailure: Throwable? = null

        /** What the kernel asked the log, and what the test's compensations did, in order. */
        val trail = mutableListOf<String>()

        /** What an appendAll answers instead of appending; null appends. */
        var appending: ((List<Append>) -> List<AppendOutcome>)? = null

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            lookups++
            trail += "lookup $requestId"
            lookupFailure?.let { throw it }
            return delegate.findByRequestId(ref, requestId)
        }

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
            appending?.invoke(streams) ?: delegate.appendAll(streams)
    }

    /** An append that wrote nothing of any stream, for [failure]. */
    private fun unwritten(failure: Throwable): (List<Append>) -> List<AppendOutcome> =
        { streams -> streams.map { AppendOutcome.Unwritable.of(failure) } }

    private class MapCache : StateCache {
        val states = HashMap<AggregateRef, CachedState>()

        override fun take(ref: AggregateRef): CachedState? = states.remove(ref)

        override fun put(ref: AggregateRef, state: CachedState) {
            states[ref] = state
        }
    }

    @Test
    fun `a retry whose decision throws in a batch is answered as the duplicate when it runs alone`() = runTest {
        val first = retried().single()
        deciding = { if (it == RETRIED) throw DecideFailure("decided on a later state") }
        // Behind a member, it ends the batch and runs again.
        val behind = batch(queued(Add(1)), queued(Add(RETRIED), "retry"))
        (behind[0].outcome() as CommandOutcome.Committed).stream.version.assert().isEqualTo(6)
        behind[1].assert().isEqualTo(BatchOutcome.Again)
        log.lookups.assert().isZero()
        // First in the lane, it runs alone: its failure looks its request id up.
        val alone = batch(queued(Add(RETRIED), "retry"), queued(Add(1)))
        alone[0].outcome().assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        alone[1].assert().isEqualTo(BatchOutcome.Again)
        log.lookups.assert().isEqualTo(1)
        versions().assert().containsExactly(1, 2, 3, 4, 5, 6)
    }

    @Test
    fun `an append that writes nothing answers a committed member's retry as its duplicate, and fails the others`() = runTest {
        val first = retried().single()
        val failure = IOException("unreachable")
        log.appending = unwritten(failure)
        val outcomes = batch(queued(Add(1), "retry"), queued(Add(2)))
        val duplicate = outcomes[0].outcome() as CommandOutcome.AlreadyCommitted
        duplicate.assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        duplicate.stream.version.assert().isEqualTo(first.stream.version)
        (outcomes[1] as BatchOutcome.Failed).failure.assert().isSameAs(failure)
        log.lookups.assert().isEqualTo(2)
        states.states[ref].assert().isNull()
    }

    @Test
    fun `a stream the store cannot take is answered as the duplicate when its request is committed`() = runTest {
        val first = retried().single()
        val cause = IOException("The collection does not exist.")
        log.appending = { streams -> streams.map { AppendOutcome.Unwritable.of(cause) } }
        val outcomes = batch(queued(Add(1), "retry"), queued(Add(2)))
        outcomes[0].outcome().assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        (outcomes[1] as BatchOutcome.Failed).failure.assert().isSameAs(cause)
        log.lookups.assert().isEqualTo(2)
        versions().assert().containsExactly(1, 2, 3, 4, 5)
    }

    @Test
    fun `a stream the backend refuses is answered as the duplicate when its request is committed`() = runTest {
        val first = retried().single()
        val refusal = IOException("The store refuses the stream.")
        log.appending = { streams -> streams.map { AppendOutcome.Rejected(refusal) } }
        val outcomes = batch(queued(Add(1), "retry"), queued(Add(2)))
        outcomes[0].outcome().assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        outcomes[1].assert().isEqualTo(BatchOutcome.Again)
        log.lookups.assert().isEqualTo(1)
        versions().assert().containsExactly(1, 2, 3, 4, 5)
    }

    @Test
    fun `a failed batch whose lookup fails sends no more lookups, and answers every member unknown`() =
        runTest {
            retried()
            val failure = IOException("unreachable")
            val lookup = IOException("The store does not answer.")
            log.appending = unwritten(failure)
            log.lookupFailure = lookup
            val outcomes = batch(queued(Add(1), "retry"), queued(Add(2)), queued(Add(3)), queued(Add(4)))
            outcomes.size.assert().isEqualTo(4)
            outcomes.forEach { (it.outcome() as CommandOutcome.Unknown).cause.assert().isSameAs(lookup) }
            log.lookups.assert().isEqualTo(1)
            // The members share the lookup's failure: the append's is not attached to it.
            lookup.suppressed.toList().assert().isEmpty()
            states.states[ref].assert().isNull()
        }

    @Test
    fun `streams the store cannot take, every request committed, are answered each as its duplicate`() = runTest {
        val originals = retried("retry-1", "retry-2", "retry-3")
        val cause = IOException("The collection does not exist.")
        log.appending = { streams -> streams.map { AppendOutcome.Unwritable.of(cause) } }
        val outcomes = batch(queued(Add(1), "retry-1"), queued(Add(2), "retry-2"), queued(Add(3), "retry-3"))
        outcomes.map { it.outcome() }
            .assert().containsExactlyElementsOf(originals.map { CommandOutcome.AlreadyCommitted(it.stream) })
        log.lookups.assert().isEqualTo(3)
    }

    @Test
    fun `streams the store cannot take whose lookup fails send one lookup, and every member is answered unknown without another's cause`() =
        runTest {
            // A group answers every stream of the type unwritable: one lookup's failure bounds the batch, not one each.
            // Unwritable members carry their own causes, so no member's cause is attached to the shared lookup failure (#8159).
            retried("retry-1", "retry-2", "retry-3")
            val causes = listOf(
                IOException("cause-1"),
                IOException("cause-2"),
                IOException("cause-3"),
            )
            val lookup = IOException("The store does not answer.")
            log.appending = { streams -> streams.indices.map { AppendOutcome.Unwritable.of(causes[it]) } }
            log.lookupFailure = lookup
            val outcomes = batch(queued(Add(1), "retry-1"), queued(Add(2), "retry-2"), queued(Add(3), "retry-3"))
            outcomes.size.assert().isEqualTo(3)
            outcomes.forEach { (it.outcome() as CommandOutcome.Unknown).cause.assert().isSameAs(lookup) }
            lookup.suppressed.toList().assert().isEmpty()
            log.lookups.assert().isEqualTo(1)
            undone.assert().containsExactly(1, 2, 3)
        }

    @Test
    fun `a failed batch whose lookup meets StorageUnavailableException fails every member with it without extra lookups`() =
        runTest {
            retried("retry-1", "retry-2")
            val causes = listOf(IOException("cause-1"), IOException("cause-2"))
            val unavailable = StorageUnavailableException("The store is unavailable.")
            log.appending = { streams -> streams.indices.map { AppendOutcome.Unwritable.of(causes[it]) } }
            log.lookupFailure = unavailable
            val outcomes = batch(queued(Add(1), "retry-1"), queued(Add(2), "retry-2"))
            outcomes.size.assert().isEqualTo(2)
            outcomes.forEach { (it as BatchOutcome.Failed).failure.assert().isSameAs(unavailable) }
            unavailable.suppressed.toList().assert().isEmpty()
            log.lookups.assert().isEqualTo(1)
            undone.assert().containsExactly(1, 2)
        }

    @Test
    fun `a lookup that meets an error short of fatal answers every member unknown, each compensated`() = runTest {
        retried()
        val failure = IOException("unreachable")
        val lookup = LinkageError("A class the lookup needs is missing.")
        log.appending = unwritten(failure)
        log.lookupFailure = lookup
        val outcomes = batch(queued(Add(1), "retry"), queued(Add(2)))
        (outcomes[0].outcome() as CommandOutcome.Unknown).cause.assert().isSameAs(lookup)
        (outcomes[1].outcome() as CommandOutcome.Unknown).cause.assert().isSameAs(lookup)
        lookup.suppressed.toList().assert().isEmpty()
        log.lookups.assert().isEqualTo(1)
        undone.assert().containsExactly(1, 2)
    }

    @Test
    fun `a lookup its backend cancels sends no more lookups, and answers every member unknown`() =
        runTest {
            retried()
            val failure = IOException("unreachable")
            val cancelled = BackendCancelled(1, "The backend cancelled the lookup.")
            log.appending = unwritten(failure)
            log.lookupFailure = cancelled
            val outcomes = batch(queued(Add(1), "retry"), queued(Add(2)), queued(Add(3)))
            outcomes.size.assert().isEqualTo(3)
            outcomes.forEach { (it.outcome() as CommandOutcome.Unknown).cause.assert().isSameAs(cancelled) }
            cancelled.suppressed.toList().assert().isEmpty()
            log.lookups.assert().isEqualTo(1)
            undone.assert().containsExactly(1, 2, 3)
        }

    @Test
    fun `a member of a failed batch is compensated before its request id is looked up`() = runTest {
        val first = retried().single()
        val failure = IOException("unreachable")
        log.appending = unwritten(failure)
        log.trail.clear()
        val outcomes = batch(queued(Add(1), "retry"), queued(Add(2), "fresh"))
        outcomes[0].outcome().assert().isEqualTo(CommandOutcome.AlreadyCommitted(first.stream))
        (outcomes[1] as BatchOutcome.Failed).failure.assert().isSameAs(failure)
        log.trail.assert().containsExactly("compensated 1", "lookup retry", "compensated 2", "lookup fresh")
    }

    @Test
    fun `an undecided command name on the first failed batch member does not block looking up later members`() = runTest {
        val originals = retried("retry-1", "retry-2")
        // Replace member 1's stored commandType with an unknown newer name while keeping member 2 as a known Add.
        val unknownStream = originals[0].stream.copyWith(commandType = "test.counter.RenamedAdd")
        val secondCommitted = originals[1].stream
        val logWithRenamed = object : EventLog by log {
            override suspend fun findByRequestId(ref: AggregateRef, requestId: String) =
                if (requestId == "retry-1") unknownStream else log.findByRequestId(ref, requestId)
        }
        val failingKernel = Kernel(logWithRenamed, options = KernelOptions(recentRequests = 2))
        val cause = IOException("The collection does not exist.")
        log.appending = { streams -> streams.map { AppendOutcome.Unwritable.of(cause) } }
        val outcomes = failingKernel.executeBatch(
            model,
            listOf(queued(Add(1), "retry-1"), queued(Add(2), "retry-2")),
        )
        val firstOutcome = outcomes[0].outcome() as CommandOutcome.Unknown
        firstOutcome.cause.assert().isInstanceOf(UndecidedRetryException::class.java)
        outcomes[1].outcome().assert().isEqualTo(CommandOutcome.AlreadyCommitted(secondCommitted))
    }

    @Test
    fun `a lookup that meets a fatal error ends the failed batch with it, and no more lookups are sent`() = runTest {
        retried()
        val fatal = OutOfMemoryError("not really")
        log.appending = unwritten(IOException("unreachable"))
        log.lookupFailure = fatal
        val thrown = runCatching { batch(queued(Add(1), "retry"), queued(Add(2)), queued(Add(3))) }.exceptionOrNull()
        thrown.assert().isInstanceOf(OutOfMemoryError::class.java)
        thrown?.message.assert().isEqualTo("not really")
        log.lookups.assert().isEqualTo(1)
    }

    private companion object {
        /** The amount of the retry whose decision throws. */
        const val RETRIED = 7
    }
}
