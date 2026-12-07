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

package me.ahoo.wow.query.read

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.ReadAuthorization
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode

/**
 * The node's own queries admit their caller as every read entry does:
 *
 * - a caller acting in a target its entry admitted (`TenantQueryApi.of` a target, #7641), as a service route's call
 *   reads: each read of a type held to the read side's one rule of a target, so a type whose tenant is fixed refuses a
 *   target naming another, as a query route does, where a caller acting in its own tenant reads the fixed one;
 * - a caller that is no service and carries a subject the framework reserves is refused every read (#7642), as the
 *   edge and the write side's admission refuse it.
 *
 * A refused caller learns nothing of what it asked for: a missing aggregate's state is refused as an existing one's.
 */
class InProcessReadAdmissionTest {
    private val cart = AggregateType("shop", "cart")
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "cart",
                        state = StateManifest(Manifest.schemaRef("cart")),
                        queries = listOf(QueryManifest(QueryRoutes.SNAPSHOT)),
                    ),
                ),
            ),
        ),
    )
    private val storage = InMemoryQueryStorage().apply {
        save(
            SnapshotRecord(
                ref = cart.ref("warehouse", "c-1"),
                version = 1,
                schemaFingerprint = "f",
                state = "{}",
                firstEventTime = 1,
                lastEventTime = 1,
            ),
        )
    }

    /** The cart's state reads: its one snapshot, of the fixed tenant. */
    private fun latest(ref: AggregateRef): Snapshot<JsonNode>? = Snapshot.of<JsonNode>(
        ref = ref,
        version = 1,
        scope = Scope.NONE,
        deleted = false,
        access = emptyMap(),
        operator = null,
        firstEventTime = 0,
        lastEventTime = 0,
        state = WowJson.mapper.createObjectNode(),
    ).takeIf { ref == cart.ref("warehouse", "c-1") }

    private val api = InProcessQueryApi(
        QueryEngine.Builder(manifest)
            .snapshots(storage)
            .tenants(TenantPolicy.fixed(mapOf(cart to "warehouse")))
            .build(),
        ReadModels.NONE,
        latest = { latest(it) },
    )

    /** An operator of tenant `acme` that may act across scopes, acting in [tenant] as its target names it. */
    private fun acting(tenant: String) = Caller(tenantId = tenant, subject = "ops", crossScope = true)

    private fun listed(queries: Queries) =
        runBlocking { queries.snapshots(cart).list(ListQuery(MatchAllFilter)).toList() }.map { it.ref.tenantId }

    @Test
    fun `a target naming another tenant than a type's fixed one is refused, its state reads too`() {
        val queries = api.of(acting("other"), acting("other"), TargetScope.of("other"))
        val expected = "The tenant of shop.cart is fixed to warehouse; the request names other."
        listOf<suspend () -> Unit>(
            { queries.snapshots(cart).list(ListQuery(MatchAllFilter)).toList() },
            { queries.snapshots(cart).state("c-1") },
            // Refused before the state is read: an aggregate that is missing is refused alike.
            { queries.snapshots(cart).state("c-missing") },
        ).forEach { read ->
            val refused = assertThrows<WowProblemException> { runBlocking { read() } }
            refused.code.assert().isEqualTo(FrameworkCodes.QUERY_MALFORMED)
            refused.message.assert().isEqualTo(expected)
        }
    }

    @Test
    fun `a target naming the fixed tenant, or no tenant, reads in it`() {
        listed(
            api.of(acting("warehouse"), acting("warehouse"), TargetScope.of("warehouse"))
        ).assert().containsExactly("warehouse")
        listed(
            api.of(acting("acme"), acting("acme"), TargetScope.of(scope = Scope("bob")))
        ).assert().containsExactly("warehouse")
        runBlocking {
            api.of(acting("warehouse"), acting("warehouse"), TargetScope.of("warehouse")).snapshots(cart).state("c-1")
        }
            .assert().isNotNull()
    }

    @Test
    fun `a caller acting in its own tenant reads a type's fixed one, as before`() {
        listed(api.of(acting("other"))).assert().containsExactly("warehouse")
    }

    @Test
    fun `a caller whose subject the framework reserves is refused every read, a missing state as an existing one`() {
        listOf("service:billing", "SYSTEM:importer").forEach { subject ->
            val queries = api.of(Caller.of(tenantId = "warehouse", subject = subject))
            val expected = "The caller's subject $subject starts with ${subject.substringBefore(':').lowercase()}:, " +
                "which the framework reserves for its own (a service identity, or a component of its own): a caller " +
                "of a request may not take it."
            listOf<suspend () -> Unit>(
                { queries.snapshots(cart).list(ListQuery(MatchAllFilter)).toList() },
                { queries.snapshots(cart).state("c-1") },
                { queries.snapshots(cart).state("c-missing") },
            ).forEach { read ->
                val refused = assertThrows<WowProblemException> { runBlocking { read() } }
                refused.code.assert().describedAs(subject).isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                refused.message.assert().isEqualTo(expected)
            }
        }
        // A service identity, and trusted code, read as before.
        listed(api.of(Caller.ofService("billing", "warehouse"))).assert().containsExactly("warehouse")
        val trusted = runBlocking { api.trusted().snapshots(cart).list(ListQuery(MatchAllFilter)).toList() }
        trusted.size.assert().isEqualTo(1)
    }

    @Test
    fun `in-process stream refuses an unauthorized caller before checking sort resumability (#7570)`() {
        val sensitiveManifest = Manifest(
            contexts = manifest.contexts,
            defs = mapOf(
                "cart" to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "secret" to mapOf(
                            "type" to "string",
                            "x-wow-sensitive" to mapOf("level" to "confidential"),
                        ),
                    ),
                ),
            ),
        )
        val guarded = InProcessQueryApi(
            QueryEngine.Builder(sensitiveManifest)
                .snapshots(storage)
                .tenants(TenantPolicy.fixed(mapOf(cart to "warehouse")))
                .readAuthorizers(listOf(ReadAuthorizer { _, _ -> ReadAuthorization.Denied.of("Not allowed.") }))
                .build(),
            ReadModels.NONE,
        )
        val bySecret = ListQuery(
            MatchAllFilter,
            sort = listOf(Sort(QueryField("state.secret"), Sort.Direction.ASC)),
        )
        val queries = guarded.of(Caller.of(tenantId = "warehouse", subject = "alice"))
        listOf<String?>(null, "cursor-token").forEach { after ->
            val refused = assertThrows<WowProblemException> {
                runBlocking { queries.snapshots(cart).stream(bySecret, after).toList() }
            }
            refused.status.assert().isEqualTo(403)
            refused.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
    }
}
