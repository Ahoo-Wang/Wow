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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test

/**
 * Whether the kernel would answer a command as the duplicate of the stream that committed its request
 * ([Kernel.retries], #10852): each answer is held to what executing the command then answers, since admission tells its
 * sender that the request committed on the word of the first alone.
 */
class KernelRetriesTest {
    data class Write(val text: String)
    data class Seal(val reason: String)
    data class Refuse(val reason: String)
    data class Written(val text: String)

    class Note {
        var text: String = ""
    }

    private val model = aggregate<Note>("test", "note") {
        initial { Note() }
        decide<Write>(Creation.ALLOWED) { _, body -> Decision.events(Written(body.text)) }
        decide<Seal> { _, _ -> Decision.NoOp }
        // A rejection its events record: its retry is answered with it, a duplicate.
        decide<Refuse> { _, body -> Decision.reject("refused", body.reason, listOf(Written(body.reason))) }
        evolve<Written> { text = it.text }
    }
    private val log = InMemoryEventLog(partitions = 1)
    private val kernel = Kernel(log)
    private val ref = model.type.ref("t", "n-1")
    private val alice = Scope("alice", "s-1")
    private val bob = Scope("bob", "s-1")

    private fun command(
        body: Any,
        requestId: String,
        scope: Scope = alice,
        ref: AggregateRef = this.ref,
        causation: Causation? = null,
        assigned: Boolean = false,
    ) = Command("c-$requestId", requestId, ref, body, scope = scope, causation = causation, assigned = assigned)

    private suspend fun committed(requestId: String): EventStreamRecord =
        checkNotNull(log.findByRequestId(ref, requestId) as? EventStreamRecord)

    /** Whether [command] retries its request's stream, by [Kernel.retries], which must be what executing it answers. */
    private suspend fun retries(command: Command<*>): Boolean {
        val retries = kernel.retries(model, command, committed(command.requestId))
        val answered = when (val outcome = kernel.execute(model, command)) {
            is CommandOutcome.AlreadyCommitted -> true
            is CommandOutcome.Rejected -> outcome.duplicate
            else -> error("The kernel answered ${command.id} with $outcome, though its request committed.")
        }
        retries.assert().describedAs("${command.body} in ${command.scope}").isEqualTo(answered)
        return retries
    }

    @Test
    fun `a retry of a commit, or of a rejection its events recorded, is answered as its duplicate`() = runTest {
        kernel.execute(model, command(Write("a"), "r-1")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        kernel.execute(model, command(Refuse("no"), "r-2"))
        checkNotNull(committed("r-2").rejection).code.assert().isEqualTo("test.note.refused")

        retries(command(Write("another text"), "r-1")).assert().isTrue()
        retries(command(Refuse("no"), "r-2")).assert().isTrue()
        // The server's own command, whatever its scope.
        retries(command(Write("a"), "r-1", bob, causation = Causation("root", "root"))).assert().isTrue()
    }

    @Test
    fun `a caller out of the aggregate's scope is not answered, nor another command or aggregate under the request`() =
        runTest {
            kernel.execute(model, command(Write("a"), "r-1"))
            val other = model.type.ref("t", "n-2")

            retries(command(Write("a"), "r-1", bob)).assert().isFalse()
            retries(command(Seal("a"), "r-1")).assert().isFalse()
            retries(command(Write("a"), "r-1", ref = other)).assert().isFalse()
            // Unless admission chose the aggregate: another attempt of the request was given another.
            retries(command(Write("a"), "r-1", ref = other, assigned = true)).assert().isTrue()
            // A command the model does not decide is no retry of anything.
            kernel.retries(model, command("unknown", "r-1"), committed("r-1")).assert().isFalse()
        }

    @Test
    fun `a transfer's retry is its sender's, who held the aggregate before it, and not its new owner's`() = runTest {
        kernel.execute(model, command(Write("a"), "r-1"))
        kernel.execute(model, command(TransferOwner("bob"), "r-2"))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)

        retries(command(TransferOwner("bob"), "r-2")).assert().isTrue()
        retries(command(TransferOwner("bob"), "r-2", bob)).assert().isFalse()
    }

    /** The log answers the read of the stream before a transfer with [reading]. */
    private class Reading(private val log: EventLog, private val reading: () -> Flow<EventStreamRecord>) :
        EventLog by log {
        override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> = reading()
    }

    @Test
    fun `what cannot be decided is thrown, never answered as no retry`() = runTest {
        kernel.execute(model, command(Write("a"), "r-1"))
        kernel.execute(model, command(TransferOwner("bob"), "r-2"))
        val transfer = command(TransferOwner("bob"), "r-2")

        suspend fun failure(reading: () -> Flow<EventStreamRecord>): Throwable? =
            runCatching { Kernel(Reading(log, reading)).retries(model, transfer, committed("r-2")) }.exceptionOrNull()

        failure { flow { throw StorageUnavailableException("The log is down.") } }
            .assert().isInstanceOf(StorageUnavailableException::class.java)
        // A history the log lost a part of: the request did commit, whoever sent it.
        val unknown = failure { emptyFlow() }
        unknown.assert().isInstanceOf(RetryCheckUnknownException::class.java)
        unknown!!.cause!!.message.assert().contains("and not the stream before it")
    }
}
