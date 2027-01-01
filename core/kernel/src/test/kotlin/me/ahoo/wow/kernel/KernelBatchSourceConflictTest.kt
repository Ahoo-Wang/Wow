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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import java.io.IOException

/**
 * A command of another source commit in a batch fails alone, wherever it stands: it is its own, not the store's, so the
 * batch's later lookups are still made, and no neighbour is answered with its conflict.
 */
class KernelBatchSourceConflictTest {
    /** The log, whose group appends write nothing while [down], and whose lookups a test counts and fails. */
    private class DownLog(private val delegate: EventLog = InMemoryEventLog(partitions = 1)) : EventLog by delegate {
        var down: Throwable? = null
        var failingLookup: Pair<String, Throwable>? = null
        val lookups = mutableListOf<String>()

        override suspend fun appendAll(streams: List<Append>): List<AppendOutcome> =
            down?.let { failure -> streams.map { AppendOutcome.Unwritable.of(failure) } } ?: delegate.appendAll(streams)

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            lookups += requestId
            failingLookup?.takeIf { it.first == requestId }?.let { throw it.second }
            return delegate.findByRequestId(ref, requestId)
        }
    }

    private val log = DownLog()
    private val ref = cartModel.type.ref("tenant", "cart-1")

    // One recent request: the earlier ones are met at the request key, or at a lookup, as after an idle while.
    private val kernel = Kernel(log, options = KernelOptions(recentRequests = 1))
    private var sequence = 0

    private fun queued(request: String, source: String? = null) =
        QueuedCommand(Command("c-${++sequence}", request, ref, AddItem("a", 1), sourceAppendId = source))

    /** The cart, holding `held` from `append-a` and `mine` from no source, each past its recent requests. */
    private suspend fun prepare() {
        kernel.execute(cartModel, Command("create", "create", ref, CreateCart("alice")))
        kernel.execute(cartModel, queued("held", "append-a").command)
        kernel.execute(cartModel, queued("mine").command)
        kernel.execute(cartModel, queued("latest").command)
        log.lookups.clear()
    }

    private fun BatchOutcome.assertConflict(case: String) {
        val failure = (this as BatchOutcome.Failed).failure
        failure.assert().describedAs(case).isInstanceOf(SourceCommitConflictException::class.java)
        (failure as SourceCommitConflictException).run { sent to stored }.assert().describedAs(case)
            .isEqualTo("append-b" to "append-a")
    }

    @Test
    fun `a conflict first, in the middle or last leaves its neighbours their own lookups and answers`() = runTest {
        prepare()
        val down = IOException("The store wrote nothing.")
        log.down = down
        for (at in 0..2) {
            val case = "the conflict at $at"
            val batch = mutableListOf(queued("mine"), queued("new-$at")).apply { add(at, queued("held", "append-b")) }
            log.lookups.clear()

            val outcomes = kernel.executeBatch(cartModel, batch)

            log.lookups.assert().describedAs(case).isEqualTo(batch.map { it.command.requestId })
            outcomes.assert().describedAs(case).hasSize(batch.size)
            outcomes[at].assertConflict(case)
            val others = outcomes.filterIndexed { index, _ -> index != at }
            (others[0] as BatchOutcome.Done).outcome.assert().describedAs(case)
                .isInstanceOf(CommandOutcome.AlreadyCommitted::class.java)
            (others[1] as BatchOutcome.Failed).failure.assert().describedAs(case).isSameAs(down)
        }
    }

    /** The control: a failure that is the store's is remembered, and no later command looks its request up. */
    @Test
    fun `a lookup the store fails is made once, and answered to every later command`() = runTest {
        prepare()
        log.down = IOException("The store wrote nothing.")
        log.failingLookup = "mine" to StorageUnavailableException("down")

        val outcomes = kernel.executeBatch(cartModel, listOf(queued("held", "append-b"), queued("mine"), queued("new")))

        outcomes[0].assertConflict("before the store failed")
        val failures = outcomes.drop(1).map { (it as BatchOutcome.Failed).failure }
        failures[0].assert().isInstanceOf(StorageUnavailableException::class.java)
        failures[1].assert().isSameAs(failures[0])
        log.lookups.assert().containsExactly("held", "mine")
    }

    @Test
    fun `a conflict a group's append meets fails its command, those before it committed and those after run again`() =
        runTest {
            prepare()
            for (at in 0..2) {
                val case = "the conflict at $at"
                val batch = mutableListOf(
                    queued("x-$at"),
                    queued("y-$at")
                ).apply { add(at, queued("held", "append-b")) }

                val outcomes = kernel.executeBatch(cartModel, batch)

                outcomes.forEachIndexed { index, outcome ->
                    when {
                        index < at -> (outcome as BatchOutcome.Done).outcome.assert().describedAs(case)
                            .isInstanceOf(CommandOutcome.Committed::class.java)

                        index == at -> outcome.assertConflict(case)
                        else -> outcome.assert().describedAs(case).isEqualTo(BatchOutcome.Again)
                    }
                }
            }
        }
}
