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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.access.AccessValues
import org.junit.jupiter.api.Test

/**
 * A node of an earlier release computes a state without a field a later one's event holds. What it derives from that
 * state decides its own commands, and is never recorded as the aggregate's access attributes: its streams carry none,
 * for a node that computes the whole state to stamp.
 */
class PartialStateAccessTest {
    class Document(val id: String) {
        var department: String? = null
        var notes: Int = 0
    }

    data class Move(val department: String, val effective: String? = null)
    data class Moved(val department: String, val effective: String? = null)
    data class MovedBefore(val department: String)
    data class Note(val text: String)
    data class Noted(val text: String)

    private val department = AccessAttribute.single<Document, String>("department", String::class.java)

    private val newer = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Move>(Creation.ALLOWED) { _, command ->
            Decision.events(Moved(command.department, command.effective))
        }
        evolve<Moved>("office.document.Moved") { department = it.effective ?: it.department }
        evolve<Noted>("office.document.Noted") { notes++ }
        access(department) { it.department }
    }

    private val older = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Note>(Creation.ALLOWED) { _, command -> Decision.events(Noted(command.text)) }
        evolve<MovedBefore>("office.document.Moved") { department = it.department }
        evolve<Noted>("office.document.Noted") { notes++ }
        access(department) { it.department }
    }

    /** The same, declaring no access attribute: its streams record the owner and the space alone. */
    private val plain = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        decide<Note>(Creation.ALLOWED) { _, command -> Decision.events(Noted(command.text)) }
        evolve<MovedBefore>("office.document.Moved") { department = it.department }
        evolve<Noted>("office.document.Noted") { notes++ }
    }

    private val log = InMemoryEventLog(partitions = 1)
    private val ref = newer.type.ref("t", "d-1")
    private val scope = Scope("alice")

    private fun command(id: Int, body: Any, caller: Caller? = null) =
        Command("c-$id", "r-$id", ref, body, scope = scope, caller = caller)

    private fun streams(ref: AggregateRef = this.ref) = runBlocking { log.read(ref).toList() }

    @Test
    fun `a stream on a state that lacks a field of its events records no attributes, cached or loaded`(): Unit =
        runBlocking {
            Kernel(log).execute(newer, command(1, Move("legal", effective = "finance")))
            val states = LruStates()
            val kernel = Kernel(log, states = states, accessEpochs = { 3 })
            repeat(2) { kernel.execute(older, command(it + 2, Note("n"))) }

            states.last!!.whole.assert().isFalse()
            val (first, second, third) = streams()
            first.access.assert().isEqualTo(AccessValues.ofStream(mapOf("department" to "finance"), scope))
            first.accessVersion.assert().isEqualTo(1)
            listOf(second, third).forEach { stream ->
                stream.access.assert().isNull()
                stream.accessVersion.assert().isNull()
                stream.accessEpoch.assert().isZero()
                stream.scope.assert().isEqualTo(scope)
            }
        }

    @Test
    fun `a whole state's stream records its attributes, of its version and the claim's epoch`(): Unit = runBlocking {
        val kernel = Kernel(log, accessEpochs = { 3 })
        kernel.execute(newer, command(1, Move("legal")))
        val stream = streams().single()
        stream.access.assert().isEqualTo(AccessValues.ofStream(mapOf("department" to "legal"), scope))
        stream.accessVersion.assert().isEqualTo(1)
        stream.accessEpoch.assert().isEqualTo(3)
    }

    @Test
    fun `a model that declares no attribute records the owner and the space, whatever its state lacks`(): Unit =
        runBlocking {
            Kernel(log).execute(newer, command(1, Move("legal", effective = "finance")))
            Kernel(log).execute(plain, command(2, Note("n")))
            val stream = streams().last()
            stream.access.assert().isEqualTo(AccessValues.ofStream(emptyMap(), scope))
            stream.accessVersion.assert().isEqualTo(2)
        }

    @Test
    fun `what a partial state derives still decides who may write the aggregate`(): Unit = runBlocking {
        Kernel(log).execute(newer, command(1, Move("legal", effective = "finance")))
        val caller = Caller.of("t", scope, "bob")
        fun admitting(admitted: String) = Kernel(
            log,
            policies = WritePolicies.of(
                listOf(
                    accessPolicy(Document::class.java) {
                        read { department eq admitted }
                        write { department eq admitted }
                    },
                ),
                listOf(older),
            ),
        )

        runCatching { admitting("sales").execute(older, command(2, Note("n"), caller)) }
        streams().assert().hasSize(1)
        // The department this node computes, not the one the later release does.
        admitting("legal").execute(older, command(3, Note("n"), caller))
        streams().assert().hasSize(2)
        streams().last().access.assert().isNull()
    }

    /** Keeps the state it was given last. */
    private class LruStates : StateCache {
        var last: CachedState? = null

        override fun take(ref: AggregateRef): CachedState? = last.also { last = null }

        override fun put(ref: AggregateRef, state: CachedState) {
            last = state
        }
    }
}
