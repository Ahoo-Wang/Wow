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

package me.ahoo.wow.query.engine

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.state.InvalidStateReadException
import me.ahoo.wow.query.state.StateNotFoundException
import me.ahoo.wow.query.state.StateNotFoundException.Reason
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode

/**
 * [ReadFacade.current], the one rule of a read of an aggregate's history (#7645), over committed states that record
 * what they are asked: the caller checked on the aggregate at its log's head, the latest state caught up once without
 * waiting whatever it shows the caller, and, when the catch-up is longer than the node replays, a caller the latest
 * state hides not found and one it shows refused.
 */
class ReadFacadeCurrentTest {
    private val ref = AggregateType("shop", "cart").ref("acme", "c-1")
    private val caller = QueryCaller(Caller(tenantId = "acme", scope = Scope("alice", null)), QueryEntry.IN_PROCESS)
    private val facade = ReadFacade({ null })
    private val tooLong = InvalidStateReadException("Too long.", QueryErrorCodes.REPLAY_TOO_LONG, "version")

    /** The entry's own check: the caller reads alice's cart only. */
    private val aliceOnly: (Snapshot<JsonNode>) -> Unit = {
        if (it.scope.ownerId != "alice") throw StateNotFoundException(it.ref, Reason.OUT_OF_SCOPE)
    }

    private fun state(version: Int, owner: String = "alice") = Snapshot.of<JsonNode>(
        ref = ref,
        version = version,
        scope = Scope(owner),
        deleted = false,
        access = emptyMap(),
        operator = null,
        firstEventTime = 0,
        lastEventTime = 0,
        state = WowJson.mapper.createObjectNode().put("items", version),
    )

    /** The latest state [latest], and the catch-up result [catchUp] (or [failure]). */
    private class States(
        val latest: Snapshot<JsonNode>?,
        val head: Snapshot<JsonNode>? = null,
        val failure: Exception? = null,
        val catchUp: CommittedStates.CatchUp =
            head?.let(CommittedStates.CatchUp::Head) ?: CommittedStates.CatchUp.NoSnapshot,
    ) : CommittedStates {
        val asked = mutableListOf<String>()

        override suspend fun committed(ref: AggregateRef): Snapshot<JsonNode>? = latest.also { asked += "latest" }

        override suspend fun committed(ref: AggregateRef, minVersion: Int): Snapshot<JsonNode>? =
            error("A read of the history waits for no version.")

        override suspend fun caughtUp(ref: AggregateRef): CommittedStates.CatchUp {
            asked += "catch-up"
            failure?.let { throw it }
            return catchUp
        }
    }

    private suspend fun current(states: States) = facade.current(caller, ref, states, aliceOnly)

    @Test
    fun `the caller is checked on the head, whatever the latest state shows it`(): Unit = runBlocking {
        // Shown on the snapshot, hidden at the head: not found.
        val moved = States(state(3), head = state(4, owner = "bob"))
        assertThrows<StateNotFoundException> { current(moved) }.reason.assert().isEqualTo(Reason.OUT_OF_SCOPE)
        moved.asked.assert().containsExactly("catch-up")
        // Hidden on the snapshot, shown at the head: the head is the answer.
        val shown = States(state(3, owner = "bob"), head = state(4))
        current(shown).view.version.assert().isEqualTo(4)
        shown.asked.assert().containsExactly("catch-up")
        current(States(state(3), head = state(3))).state["items"].asInt().assert().isEqualTo(3)
    }

    @Test
    fun `with no snapshot to catch up from, the latest state is the head`(): Unit = runBlocking {
        val log = States(state(3))
        current(log).view.version.assert().isEqualTo(3)
        log.asked.assert().containsExactly("catch-up", "latest")
        assertThrows<StateNotFoundException> { current(States(state(3, owner = "bob"))) }
        val none = States(null)
        assertThrows<StateNotFoundException> { current(none) }.reason.assert().isEqualTo(Reason.MISSING)
        none.asked.assert().containsExactly("catch-up", "latest")
    }

    @Test
    fun `a stale snapshot over an empty log is missing and never falls back to the stored snapshot`(): Unit =
        runBlocking {
            val staleEmpty = States(state(3), catchUp = CommittedStates.CatchUp.Missing)
            assertThrows<StateNotFoundException> { current(staleEmpty) }.reason.assert().isEqualTo(Reason.MISSING)
            staleEmpty.asked.assert().containsExactly("catch-up")
        }

    @Test
    fun `a catch-up past the bound is not found for a caller the latest state hides, refused to one it shows`():
        Unit = runBlocking {
        val hidden = States(state(3, owner = "bob"), failure = tooLong)
        assertThrows<StateNotFoundException> { current(hidden) }.reason.assert().isEqualTo(Reason.OUT_OF_SCOPE)
        hidden.asked.assert().containsExactly("catch-up", "latest")
        val shown = States(state(3), failure = tooLong)
        assertThrows<InvalidStateReadException> { current(shown) }.assert().isSameAs(tooLong)
        shown.asked.assert().containsExactly("catch-up", "latest")
        assertThrows<StateNotFoundException> { current(States(null, failure = tooLong)) }
            .reason.assert().isEqualTo(Reason.MISSING)
    }

    @Test
    fun `a catch-up that fails otherwise than too long is that failure, and nothing more is read`(): Unit =
        runBlocking {
            val invalid = InvalidStateReadException("Busy.", QueryErrorCodes.INVALID_REQUEST, "version")
            val states = States(state(3), failure = invalid)
            assertThrows<InvalidStateReadException> { current(states) }.assert().isSameAs(invalid)
            states.asked.assert().containsExactly("catch-up")
            // An access derivation that throws on the state at the head: no verdict, and no fallback on the latest.
            val derivation = IllegalStateException("The derivation threw.")
            val underived = States(state(3), failure = derivation)
            assertThrows<IllegalStateException> { current(underived) }.assert().isSameAs(derivation)
            underived.asked.assert().containsExactly("catch-up")
        }
}
