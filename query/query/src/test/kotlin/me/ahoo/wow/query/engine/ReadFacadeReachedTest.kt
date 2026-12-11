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
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.read.MinVersionNotReachedException
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.state.InvalidStateReadException
import me.ahoo.wow.query.state.StateNotFoundException
import me.ahoo.wow.query.state.StateNotFoundException.Reason
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode

/**
 * [ReadFacade.reached], the one rule of a read of a minimum version (#7538), over committed states that record what
 * they are asked: the caller checked on the latest state first, a caller it hides caught up once without waiting, a
 * caller who may see a state below the version waiting, each checked on the state it is answered or told the version
 * of.
 */
class ReadFacadeReachedTest {
    private val ref = AggregateType("shop", "cart").ref("acme", "c-1")
    private val caller = QueryCaller(Caller(tenantId = "acme", scope = Scope("alice", null)), QueryEntry.IN_PROCESS)
    private val facade = ReadFacade({ null })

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

    /** The latest state [latest], the catch-up result [catchUp] (or [failure]), and the state a wait ends at, [waited]. */
    private class States(
        val latest: Snapshot<JsonNode>?,
        val head: Snapshot<JsonNode>? = null,
        val waited: Snapshot<JsonNode>? = null,
        val failure: Exception? = null,
        val catchUp: CommittedStates.CatchUp =
            head?.let(CommittedStates.CatchUp::Head) ?: CommittedStates.CatchUp.NoSnapshot,
    ) : CommittedStates {
        val asked = mutableListOf<String>()

        override suspend fun committed(ref: AggregateRef): Snapshot<JsonNode>? = latest.also { asked += "latest" }

        override suspend fun committed(ref: AggregateRef, minVersion: Int): Snapshot<JsonNode>? =
            waited.also { asked += "wait:$minVersion" }

        override suspend fun caughtUp(ref: AggregateRef): CommittedStates.CatchUp {
            asked += "catch-up"
            failure?.let { throw it }
            return catchUp
        }
    }

    private suspend fun reached(states: States, minVersion: Int = 4) =
        facade.reached(caller, ref, minVersion, states, aliceOnly)

    @Test
    fun `a latest state the caller may see at the version is still verified through committed with minVersion`(): Unit =
        runBlocking {
            val states = States(state(4), waited = state(4))
            reached(states).view.version.assert().isEqualTo(4)
            reached(states, minVersion = 3).state["items"].asInt().assert().isEqualTo(4)
            states.asked.assert().containsExactly("latest", "wait:4", "latest", "wait:3")
            // A stale v4 snapshot is never short-circuited: the verified wait result (v4 or behind) decides.
            val stale = States(state(4), waited = state(3))
            assertThrows<MinVersionNotReachedException> { reached(stale) }.version.assert().isEqualTo(3)
            val staleEmpty = States(state(4), waited = null)
            assertThrows<StateNotFoundException> { reached(staleEmpty) }.reason.assert().isEqualTo(Reason.MISSING)
        }

    @Test
    fun `a caller who may see a state below the version waits, and is checked on the state the wait ends at`(): Unit =
        runBlocking {
            val reachedIt = States(state(3), waited = state(4))
            reached(reachedIt).view.version.assert().isEqualTo(4)
            reachedIt.asked.assert().containsExactly("latest", "wait:4")
            val behind = assertThrows<MinVersionNotReachedException> { reached(States(state(3), waited = state(3))) }
            behind.version.assert().isEqualTo(3)
            behind.minVersion.assert().isEqualTo(4)
            behind.ref.assert().isEqualTo(ref)
            // The wait ends at a state the caller may no longer see: not found, never told its version.
            val moved = States(state(3), waited = state(3, owner = "bob"))
            assertThrows<StateNotFoundException> { reached(moved) }.reason.assert().isEqualTo(Reason.OUT_OF_SCOPE)
            assertThrows<StateNotFoundException> { reached(States(state(3), waited = state(4, owner = "bob"))) }
        }

    @Test
    fun `a caller the latest state hides is caught up once, never waits, and sees what the commits since show it`():
        Unit = runBlocking {
        val shown = States(state(3, owner = "bob"), head = state(4))
        reached(shown).view.version.assert().isEqualTo(4)
        shown.asked.assert().containsExactly("latest", "catch-up")
        // Shown below the version, it waits as any caller who may see it.
        val waits = States(state(2, owner = "bob"), head = state(3), waited = state(4))
        reached(waits).view.version.assert().isEqualTo(4)
        waits.asked.assert().containsExactly("latest", "catch-up", "wait:4")
        listOf(
            States(state(3, owner = "bob"), head = state(4, owner = "bob")),
            States(state(3, owner = "bob")),
            States(
                state(3, owner = "bob"),
                failure = InvalidStateReadException("Too long.", QueryErrorCodes.REPLAY_TOO_LONG, "minVersion"),
            ),
        ).forEach { hidden ->
            assertThrows<StateNotFoundException> { reached(hidden) }.reason.assert().isEqualTo(Reason.OUT_OF_SCOPE)
            hidden.asked.assert().containsExactly("latest", "catch-up")
        }
    }

    @Test
    fun `a latest state at the version that hides the aggregate is not found with nothing more read`(): Unit =
        runBlocking {
            val states = States(state(4, owner = "bob"), head = state(5))
            assertThrows<StateNotFoundException> { reached(states) }
            states.asked.assert().containsExactly("latest")
        }

    @Test
    fun `a catch-up that fails otherwise than too long is that failure`(): Unit = runBlocking {
        val invalid = InvalidStateReadException("Busy.", QueryErrorCodes.INVALID_REQUEST, "minVersion")
        assertThrows<InvalidStateReadException> { reached(States(state(3, owner = "bob"), failure = invalid)) }
            .assert().isSameAs(invalid)
    }

    @Test
    fun `an aggregate with no commit yet is waited for by any caller`(): Unit = runBlocking {
        val none = States(null)
        assertThrows<StateNotFoundException> { reached(none) }.reason.assert().isEqualTo(Reason.MISSING)
        none.asked.assert().containsExactly("latest", "wait:4")
        reached(States(null, waited = state(4))).view.version.assert().isEqualTo(4)
        assertThrows<StateNotFoundException> { reached(States(null, waited = state(4, owner = "bob"))) }
    }

    @Test
    fun `a policy on a masked field decides on each state read alike, the port handing each read its own tree`():
        Unit = runBlocking {
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(AggregateManifest("cart", state = StateManifest(Manifest.schemaRef("Cart")))),
                ),
            ),
            defs = mapOf(
                "Cart" to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "phone" to mapOf(
                            "type" to "string",
                            "x-wow-sensitive" to mapOf("level" to "display"),
                            "x-wow-mask" to mapOf("keepPrefix" to 2, "keepSuffix" to 0),
                        ),
                    ),
                ),
            ),
        )
        // The policy restricts on the raw phone, which the read then masks in the tree it is handed.
        val phonePolicy = QueryPolicy { _, _ -> EqualFilter(QueryField("state.phone"), PHONE) }
        val engine = QueryEngine.Builder(manifest)
            .snapshots(InMemoryQueryStorage()) { true }
            .policies(listOf(phonePolicy))
            .build()
        // Stored at version 2, each answer a copy: the wait ends at the state the latest read saw, checked again.
        val stored = CommittedStates {
            Snapshot.of<JsonNode>(
                ref = ref,
                version = 2,
                scope = Scope.NONE,
                deleted = false,
                access = emptyMap(),
                operator = null,
                firstEventTime = 0,
                lastEventTime = 0,
                state = WowJson.mapper.createObjectNode().put("phone", PHONE),
            )
        }
        val trusted = QueryCaller(Caller(tenantId = "acme"), QueryEntry.IN_PROCESS)
        engine.reads.reached(trusted, ref, 2, stored) {}.state["phone"].asString().assert().isNotEqualTo(PHONE)
        assertThrows<MinVersionNotReachedException> { engine.reads.reached(trusted, ref, 3, stored) {} }
            .version.assert().isEqualTo(2)
    }

    @Test
    fun `by default the latest state answers as it is, and nothing is caught up`(): Unit = runBlocking {
        val latest = CommittedStates { state(3, owner = if (it.id == "bob") "bob" else "alice") }
        latest.caughtUp(ref).assert().isEqualTo(CommittedStates.CatchUp.NoSnapshot)
        latest.committed(ref, 4)!!.version.assert().isEqualTo(3)
        assertThrows<MinVersionNotReachedException> { facade.reached(caller, ref, 4, latest, aliceOnly) }
            .version.assert().isEqualTo(3)
        val bobs = ref.type.ref("acme", "bob")
        assertThrows<StateNotFoundException> { facade.reached(caller, bobs, 4, latest, aliceOnly) }
    }

    private companion object {
        const val PHONE = "13812345678"
    }
}
