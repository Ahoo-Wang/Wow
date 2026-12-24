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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryReservationStore
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test

/** #10880: what a log that breaks an unwritten rule does to the kernel, each beside the log that keeps it. */
class LogRulesTest {
    data class Register(val name: String)
    data class Registered(val name: String)
    data class Withdraw(val amount: Int)
    data class Deposit(val amount: Int)
    data class Changed(val by: Int)

    class User {
        var name: String? = null
        var balance = 0
    }

    private val model = aggregate<User>("test", "user") {
        initial { User() }
        decideSuspending<Register>(Creation.ALLOWED) { _, body ->
            if (reserve("names", body.name)) {
                Decision.events(Registered(body.name))
            } else {
                Decision.reject("name.taken", body.name)
            }
        }
        decide<Deposit> { _, body -> Decision.events(Changed(body.amount)) }
        decide<Withdraw> { state, body ->
            if (state.balance < body.amount) {
                Decision.reject("too.little", "${state.balance}")
            } else {
                Decision.events(Changed(-body.amount))
            }
        }
        evolve<Registered> { name = it.name }
        evolve<Changed> { balance += it.by }
    }
    private val stored = InMemoryEventLog(partitions = 1)
    private var sequence = 0

    private suspend fun Kernel.send(user: String, body: Any): CommandOutcome {
        sequence++
        return execute(model, Command("c-$sequence", "r-$sequence", model.type.ref("t", user), body))
    }

    private suspend fun namesHeld(): List<String> = listOf("a", "b").filter { user ->
        stored.read(model.type.ref("t", user)).toList().any { it.events.any { event -> "ahoo" in event.body } }
    }

    /** The write of the first append lands, then [answer] says how the store tells that no answer came in time. */
    private fun landsUnanswered(
        lookupFails: Boolean,
        answer: (Throwable) -> AppendOutcome,
    ): EventLog = object : EventLog by stored {
        private var lost = false
        private val timeout = StorageTimeoutException(java.time.Duration.ofSeconds(1))
        override suspend fun append(stream: EventStreamRecord, transport: ByteArray?): AppendOutcome {
            val outcome = stored.append(stream, transport)
            if (lost) return outcome
            lost = true
            return answer(timeout)
        }

        override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? {
            if (lookupFails && lost && ref.id == "a") throw timeout
            return stored.findByRequestId(ref, requestId)
        }
    }

    private suspend fun twoOfOneName(log: EventLog) {
        val kernel = Kernel(log, reservations = InMemoryReservationStore())
        runCatching { kernel.send("a", Register("ahoo")) }
        runCatching { kernel.send("b", Register("ahoo")) }
        namesHeld().assert().describedAs("the users whose committed stream holds the name").containsExactly("a")
    }

    @Test
    fun `an append that lands and throws leaves the name to one user`() = runTest {
        twoOfOneName(landsUnanswered(lookupFails = false) { throw it })
    }

    @Test
    fun `an append that lands and throws leaves the name to one user, the store still not answering`() = runTest {
        twoOfOneName(landsUnanswered(lookupFails = true) { throw it })
    }

    @Test
    fun `control - an append that lands and answers unknown leaves the name to one user`() = runTest {
        twoOfOneName(landsUnanswered(lookupFails = false) { AppendOutcome.Unknown.of(it) })
    }

    @Test
    fun `control - an append that lands and answers unknown leaves the name to one user, the store still not answering`() =
        runTest { twoOfOneName(landsUnanswered(lookupFails = true) { AppendOutcome.Unknown.of(it) }) }

    /** Keeps every state, as the executor's cache does. */
    private class Keeping : StateCache {
        private val states = HashMap<AggregateRef, CachedState>()
        override fun take(ref: AggregateRef): CachedState? = states.remove(ref)
        override fun put(ref: AggregateRef, state: CachedState) {
            states[ref] = state
        }
    }

    /** The log's reads come from a replica that has not the deposit yet, or, [current], from where it was written. */
    private suspend fun refusedOnAnOldState(current: Boolean): CommandOutcome {
        val served = object : EventLog by stored {
            override fun read(ref: AggregateRef, fromVersion: Int, toVersion: Int): Flow<EventStreamRecord> =
                stored.read(ref, fromVersion, if (current) toVersion else minOf(toVersion, 1))
        }
        val here = Kernel(served, reservations = InMemoryReservationStore(), states = Keeping())
        here.send("a", Register("ahoo")).assert().isInstanceOf(CommandOutcome.Committed::class.java)
        // Another node commits the deposit: this one's cached state is behind the log.
        Kernel(stored, reservations = InMemoryReservationStore()).send("a", Deposit(10))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        return here.send("a", Withdraw(5))
    }

    @Test
    fun `a refusal on a cached state stands when a lagging log hides a later commit`() = runTest {
        refusedOnAnOldState(false).assert().isInstanceOf(CommandOutcome.Rejected::class.java)
    }

    @Test
    fun `control - a refusal on a cached state is decided again where the log read is current`() = runTest {
        refusedOnAnOldState(true).assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }
}
