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

package me.ahoo.wow.query.policy

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.ScopeAccess
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.AccessFixtures.LEDGER
import me.ahoo.wow.query.policy.AccessFixtures.MANIFEST
import me.ahoo.wow.query.policy.AccessFixtures.NOTE
import me.ahoo.wow.query.policy.AccessFixtures.record
import me.ahoo.wow.query.policy.AccessFixtures.state
import me.ahoo.wow.query.policy.AccessFixtures.stream
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.json.query.SnapshotFields
import org.junit.jupiter.api.Test

/**
 * The default rule ([ScopeAccess]) is one rule (D390 E): what the kernel evaluates on the aggregate a command changes
 * is what the engine's compiled filter reads of its snapshots, its state and its events, for every caller and every
 * aggregate scope, of an aggregate of its owner and of one of its tenant.
 */
class ScopeAccessMatrixTest {
    private val owners = listOf(null, "alice", "zed")
    private val spaces = listOf(null, "s1", "s2")
    private val aggregates = owners.flatMap { owner -> spaces.map { space -> Scope(owner, space) } }

    private fun idOf(scope: Scope) = "${scope.ownerId ?: "nobody"}-${scope.spaceId ?: "none"}"

    private val records = listOf(NOTE, LEDGER).flatMap { type ->
        aggregates.map { record(type, idOf(it), owner = it.ownerId, space = it.spaceId) }
    }
    private val storage = InMemoryQueryStorage().apply { records.forEach(::save) }

    /** One stream of every aggregate, and one not stamped with its scope yet, which says nothing of its owner. */
    private val streams = aggregates.map {
        stream(NOTE, idOf(it), emptyMap(), owner = it.ownerId, space = it.spaceId)
    } + stream(NOTE, UNSTAMPED, access = null, owner = null)
    private val engine = QueryEngine.Builder(MANIFEST)
        .snapshots(storage)
        .events(InMemoryEventQueryStorage({ type -> streams.filter { it.ref.type == type } }))
        // The documents' policy, which the Manifest requires: notes and ledgers read by the default rule.
        .accessPolicies(listOf(AccessFixtures.documents), AccessFixtures::aggregatesOf)
        .build()

    /** Every owner state a caller may be in, with and without a space: none, an owner's, and a whole tenant's. */
    private val callers = listOf(
        Scope.NONE,
        Scope("alice"),
        Scope("zed"),
        Scope(spaceId = "s1"),
        Scope("alice", "s1"),
        Scope("alice", "s2"),
        Scope("bob"),
    ).map { Caller.of("acme", it, it.ownerId ?: "guest") } + listOf(
        Caller.of("acme", subject = "clerk", tenantLevel = true),
        Caller.of("acme", Scope(spaceId = "s1"), "clerk", tenantLevel = true),
        Caller.of("acme", subject = "admin", crossScope = true),
        Caller.of("acme", Scope("alice"), "admin", crossScope = true),
        Caller.of("acme", subject = "shipping", service = true),
        Caller.of("acme", Scope("alice"), "shipping", service = true),
    )

    private fun ownershipOf(type: AggregateType) = if (type == LEDGER) Ownership.TENANT else Ownership.OWNER

    /** The aggregates of [type] the kernel lets [caller] change, by the rule it evaluates. */
    private fun reached(type: AggregateType, caller: Caller): List<String> {
        val ownership = ownershipOf(type)
        val rule = ScopeAccess.of(caller, ownership)
        // An aggregate of its tenant records no owner.
        return aggregates.filter { ScopeAccess.allows(rule, ownership.scopeOf(it)) }.map(::idOf)
    }

    @Test
    fun `a caller should read the snapshots, states and events of the aggregates the kernel lets it change`(): Unit =
        runBlocking {
            for (caller in callers) {
                val asking = QueryCaller(caller)
                for (type in listOf(NOTE, LEDGER)) {
                    val reached = reached(type, caller)
                    engine.snapshots(type)!!.list(ListQuery(MatchAllFilter, limit = 100), asking).toList()
                        .map { it[SnapshotFields.AGGREGATE_ID].stringValue() }
                        .assert().describedAs("$type snapshots of $caller").containsExactlyInAnyOrderElementsOf(reached)
                    records.filter { it.ref.type == type && engine.reads.admitted(asking, state(it)) != null }
                        .map { it.ref.id }
                        .assert().describedAs("$type states of $caller").containsExactlyInAnyOrderElementsOf(reached)
                }
                // Its owner is not known yet, so it shows only to a caller the rule compares nothing for.
                val unstamped = listOf(UNSTAMPED)
                    .filter { ScopeAccess.of(caller, Ownership.OWNER) == AccessPredicate.Allowed }
                engine.events(NOTE)!!.list(ListQuery(MatchAllFilter, limit = 100), asking).toList()
                    .map { it[EventStreamFields.AGGREGATE_ID].stringValue() }
                    .assert().describedAs("events of $caller")
                    .containsExactlyInAnyOrderElementsOf(reached(NOTE, caller) + unstamped)
            }
        }

    @Test
    fun `a caller with no owner should reach what records none, and a whole tenant only when that is stated`() {
        val guest = Caller.of("acme", subject = "guest")
        val clerk = Caller.of("acme", subject = "clerk", tenantLevel = true)
        reached(NOTE, guest).assert().containsExactly("nobody-none", "nobody-s1", "nobody-s2")
        reached(NOTE, clerk).assert().hasSize(aggregates.size)
        // An aggregate of its tenant has no owner to compare, for either.
        reached(LEDGER, guest).assert().hasSize(aggregates.size)
    }

    private companion object {
        const val UNSTAMPED = "unstamped"
    }
}
