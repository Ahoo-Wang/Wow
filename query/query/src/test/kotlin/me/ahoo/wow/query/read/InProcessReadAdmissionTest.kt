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
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.DatasetVisibility
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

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
                .readAuthorizers(listOf(ReadAuthorizer { _, _ -> Authorization.Denied.of("Not allowed.") }))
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

    @Test
    fun `in-process read denial resolves undeclared, context-declared, and overridden application codes (#8562)`() {
        val contextManifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = manifest.contexts.single().aggregates,
                    errors = listOf(ErrorManifest("shop.cart.closed", 409, "Cart closed.")),
                ),
            ),
            defs = manifest.defs,
        )
        fun api(denial: Authorization.Denied, overrides: Map<String, Int> = emptyMap()) = InProcessQueryApi(
            QueryEngine.Builder(contextManifest)
                .snapshots(storage)
                .tenants(TenantPolicy.fixed(mapOf(cart to "warehouse")))
                .readAuthorizers(listOf(ReadAuthorizer { _, _ -> denial }))
                .build(),
            ReadModels.NONE,
            statusOverrides = overrides,
        ).of(Caller.of(tenantId = "warehouse", subject = "alice"))

        listOf(
            Triple(Authorization.Denied.of("Only clerks.", "shop.clerks-only"), emptyMap(), 422),
            Triple(Authorization.Denied.of("Cart is closed.", "shop.cart.closed"), emptyMap(), 409),
            Triple(
                Authorization.Denied.of("Cart is closed.", "shop.cart.closed"),
                mapOf("shop.cart.closed" to 403),
                403,
            ),
        ).forEach { (denial, overrides, expectedStatus) ->
            val queries = api(denial, overrides)
            val listRefused = assertThrows<WowProblemException> {
                runBlocking { queries.snapshots(cart).list(ListQuery(MatchAllFilter, limit = 10)).toList() }
            }
            listRefused.status.assert().isEqualTo(expectedStatus)
            listRefused.code.assert().isEqualTo(denial.code)
            listRefused.message.assert().isEqualTo(denial.message)

            val stateRefused = assertThrows<WowProblemException> {
                runBlocking { queries.snapshots(cart).state("c-1") }
            }
            stateRefused.status.assert().isEqualTo(expectedStatus)
            stateRefused.code.assert().isEqualTo(denial.code)
            stateRefused.message.assert().isEqualTo(denial.message)
        }
    }

    data class CartBody(val items: Int = 0)

    private val note = AggregateType("shop", "note")
    private val shared = TargetScope.of(scope = Scope("(shared)"))
    private val system = TargetScope.of("(platform)", Scope("(system)"))
    private val datasetName = DatasetName.of("shop", "sales")

    private fun targetedManifest(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "cart",
                        state = StateManifest(Manifest.schemaRef("cart")),
                        queries = listOf(
                            QueryManifest(QueryRoutes.SNAPSHOT),
                            QueryManifest(QueryRoutes.EVENTS),
                        ),
                        ownership = Ownership.OWNER,
                    ),
                    AggregateManifest(
                        "note",
                        state = StateManifest(Manifest.schemaRef("cart")),
                        queries = listOf(QueryManifest(QueryRoutes.SNAPSHOT)),
                        ownership = Ownership.TENANT,
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "cart" to mapOf(
                "type" to "object",
                "properties" to mapOf("items" to mapOf("type" to "integer")),
            ),
        ),
    )

    private fun targetedStorage(): InMemoryQueryStorage = InMemoryQueryStorage().apply {
        save(
            SnapshotRecord(
                ref = cart.ref("other", "c-2"),
                version = 2,
                schemaFingerprint = "f",
                state = """{"items":4}""",
                scope = Scope("bob"),
                firstEventTime = 1,
                lastEventTime = 2,
            ),
        )
        save(
            SnapshotRecord(
                ref = cart.ref("acme", "c-shared"),
                version = 1,
                schemaFingerprint = "f",
                state = """{"items":9}""",
                scope = Scope("(shared)"),
                firstEventTime = 1,
                lastEventTime = 1,
            ),
        )
        save(
            SnapshotRecord(
                ref = note.ref("(platform)", "n-1"),
                version = 1,
                schemaFingerprint = "f",
                state = """{"items":1}""",
                scope = Scope("(system)"),
                firstEventTime = 1,
                lastEventTime = 1,
            ),
        )
    }

    private fun targetedApi(visibility: DatasetVisibility = DatasetVisibility { _, _ -> true }): InProcessQueryApi {
        val mem = targetedStorage()
        val eventRecord = EventStreamRecord(
            ref = cart.ref("other", "c-2"),
            version = 1,
            commandId = "cmd-1",
            requestId = "req-1",
            commandType = "shop.cart.Add",
            commitTime = 10,
            events = listOf(EventRecord("added", 1, "{}")),
            scope = Scope("bob"),
            access = AccessValues.ofStream(emptyMap(), Scope("bob")),
        )
        val rows = InMemoryDatasetStorage()
        val dataset = QueryDataset.of(datasetName) {
            tenant("tenant_id")
            owner("owner_id")
            identity("row_id")
            val row = WowJson.mapper.readTree("""{"row_id":"r-1","tenant_id":"other","owner_id":"bob","total":42}""")
            storage(rows.put("sales", listOf(row as ObjectNode)))
            listOf("row_id", "tenant_id", "owner_id").forEach { field(it) { types(QueryValueType.STRING) } }
            field("total") { types(QueryValueType.INTEGER) }
        }
        val fullLatest: (AggregateRef) -> Snapshot<JsonNode>? = { ref ->
            if (ref == cart.ref("other", "c-2")) {
                Snapshot.of(
                    ref = ref,
                    version = 2,
                    scope = Scope("bob"),
                    deleted = false,
                    access = emptyMap(),
                    operator = null,
                    firstEventTime = 1,
                    lastEventTime = 2,
                    state = WowJson.mapper.readTree("""{"items":4}"""),
                )
            } else {
                null
            }
        }
        return InProcessQueryApi(
            QueryEngine.Builder(targetedManifest())
                .snapshots(mem)
                .events { type -> InMemoryEventQueryStorage({ listOf(eventRecord) }).binding(type) }
                .datasets(QueryDatasets(listOf(dataset)), rows)
                .datasetVisibility(visibility)
                .tenants(TenantPolicy.CALLERS.withReserved(listOf(shared, system)))
                .build(),
            ReadModels(listOf(ReadModels.Model(cart, CartBody::class.java))),
            latest = { fullLatest(it) },
        )
    }

    @Test
    fun `of(caller, target) reads snapshots, state, events and datasets in the admitted target (#7649)`(): Unit =
        runBlocking {
            val fullApi = targetedApi()
            val admin = Caller.of(tenantId = "acme", scope = Scope("admin"), subject = "admin", crossScope = true)
            val cross = fullApi.of(admin, TargetScope.of("other", Scope("bob")))
            val typed = cross.snapshots(CartBody::class.java)
            val raw = cross.snapshots(cart)
            typed.single(SingleQuery(MatchAllFilter))!!.state.items.assert().isEqualTo(4)
            raw.list(ListQuery(MatchAllFilter)).toList().map { it.ref.id }.assert().containsExactly("c-2")
            raw.stream(ListQuery(MatchAllFilter)).toList().map { it.row.ref.id }.assert().containsExactly("c-2")
            raw.paged(PagedQuery(MatchAllFilter)).list.map { it.ref.id }.assert().containsExactly("c-2")
            raw.cursor(CursorQuery(MatchAllFilter)).list.map { it.ref.id }.assert().containsExactly("c-2")
            raw.count(CountQuery(MatchAllFilter)).count.assert().isEqualTo(1)
            raw.aggregate(
                AggregationQuery(metrics = listOf(AggregationMetric.Count("n"))),
                Map::class.java,
            ).toList().single()["n"].assert().isEqualTo(1L)
            raw.dynamic(ObjectNode::class.java).count(CountQuery(MatchAllFilter)).count.assert().isEqualTo(1)
            typed.state("c-2")!!.state.items.assert().isEqualTo(4)
            typed.state(cart.ref("other", "c-2"))!!.state.items.assert().isEqualTo(4)
            typed.state("c-2", 2)!!.version.assert().isEqualTo(2)
            typed.state(cart.ref("other", "c-2"), 2)!!.version.assert().isEqualTo(2)
            typed.state(cart.ref("acme", "c-2")).assert().isNull()
            val events = cross.events(cart)
            events.list(ListQuery(MatchAllFilter)).toList().map { it.ref.id }.assert().containsExactly("c-2")
            events.dynamic(ObjectNode::class.java).count(CountQuery(MatchAllFilter)).count.assert().isEqualTo(1)
            cross.datasets(datasetName, ObjectNode::class.java).list(ListQuery(MatchAllFilter)).toList()
                .single()["total"].asInt().assert().isEqualTo(42)
            val missing = DatasetName.of("shop", "missing")
            val absent = assertThrows<IllegalArgumentException> { cross.datasets(missing, ObjectNode::class.java) }
            absent.message.assert().contains("of(caller)", "wow.peers.<context>.datasets")
            // A dataset hidden from the admitted caller by DatasetVisibility is not served, and is refused in the words
            // of an absent one, which do not tell that it exists.
            val hiddenApi = targetedApi(DatasetVisibility { _, _ -> false })
            val hidden = assertThrows<IllegalArgumentException> {
                hiddenApi.of(admin, TargetScope.of("other", Scope("bob")))
                    .datasets(datasetName, ObjectNode::class.java)
            }
            hidden.message.assert().isEqualTo(absent.message!!.replace("$missing", "$datasetName"))
        }

    @OptIn(ExperimentalWowApi::class)
    @Test
    fun `of(caller, target) enforces scope reach, reserved targets, reserved subjects and fixed tenants (#7649)`(): Unit =
        runBlocking {
            val fullApi = targetedApi()
            val admin = Caller.of(tenantId = "acme", scope = Scope("admin"), subject = "admin", crossScope = true)
            val user = Caller.of(tenantId = "acme", scope = Scope("alice"), subject = "alice")
            val target = TargetScope.of("other", Scope("bob"))

            val forbidden = fullApi.of(user, target)
            listOf<suspend () -> Unit>(
                { forbidden.snapshots(cart).list(ListQuery(MatchAllFilter)).toList() },
                { forbidden.snapshots(cart).state("c-2") },
                { forbidden.snapshots(cart).state(cart.ref("other", "c-2")) },
                { forbidden.events(cart).list(ListQuery(MatchAllFilter)).toList() },
                { forbidden.datasets(datasetName, ObjectNode::class.java) },
                { forbidden.datasets(DatasetName.of("shop", "missing"), ObjectNode::class.java) },
            ).forEach { read ->
                val refused = assertThrows<WowProblemException> { read() }
                refused.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                refused.message.assert().isEqualTo("The caller may not read in another scope.")
            }

            fullApi.of(user, shared).snapshots(cart).list(ListQuery(MatchAllFilter)).toList()
                .map { it.ref.id }.assert().containsExactly("c-shared")
            assertThrows<WowProblemException> {
                fullApi.of(user, system).snapshots(note).list(ListQuery(MatchAllFilter)).toList()
            }.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)

            val reservedSubject = Caller.of(tenantId = "acme", subject = "service:billing")
            assertThrows<WowProblemException> {
                fullApi.of(reservedSubject, target).snapshots(cart).list(ListQuery(MatchAllFilter)).toList()
            }.also {
                it.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                it.message.assert().contains("service:billing")
            }

            assertThrows<WowProblemException> {
                api.of(admin, TargetScope.of("other")).snapshots(cart).list(ListQuery(MatchAllFilter)).toList()
            }.also {
                it.code.assert().isEqualTo(FrameworkCodes.QUERY_MALFORMED)
                it.message.assert().isEqualTo("The tenant of shop.cart is fixed to warehouse; the request names other.")
            }
        }

    @Test
    fun `bounded cross-tenant state reads enforce allowed tenants before loading state (#9821)`(): Unit = runBlocking {
        val loaded = mutableListOf<AggregateRef>()
        val multiTenantApi = InProcessQueryApi(
            QueryEngine.Builder(manifest)
                .snapshots(storage)
                .tenants(TenantPolicy.CALLERS)
                .crossTenant(true)
                .build(),
            ReadModels.NONE,
            latest = { ref ->
                loaded += ref
                Snapshot.of<JsonNode>(
                    ref = ref,
                    version = 2,
                    scope = Scope.NONE,
                    deleted = false,
                    access = emptyMap(),
                    operator = null,
                    firstEventTime = 0,
                    lastEventTime = 0,
                    state = WowJson.mapper.createObjectNode(),
                )
            },
        )
        val operator = Caller.of(tenantId = "acme", subject = "ops", crossScope = true)
        val bounded = multiTenantApi.queriesOf(
            QueryCaller(operator, QueryEntry.IN_PROCESS, crossTenant = CrossTenant(setOf("acme", "other"))),
        )
        bounded.snapshots(cart).state(cart.ref("acme", "c-1")).assert().isNotNull()
        bounded.snapshots(cart).state(cart.ref("other", "c-2"), 2).assert().isNotNull()
        bounded.snapshots(cart).state(cart.ref("third", "c-3")).assert().isNull()
        bounded.snapshots(cart).state(cart.ref("third", "c-3"), 1).assert().isNull()
        // Refused before loading: latest was never called for the disallowed tenant.
        loaded.map { it.tenantId }.distinct().assert().containsExactly("acme", "other")

        val allTenants = multiTenantApi.queriesOf(
            QueryCaller(operator, QueryEntry.IN_PROCESS, crossTenant = CrossTenant.ALL),
        )
        allTenants.snapshots(cart).state(cart.ref("third", "c-3")).assert().isNotNull()
        allTenants.snapshots(cart).state(cart.ref("third", "c-3"), 2).assert().isNotNull()
    }
}
