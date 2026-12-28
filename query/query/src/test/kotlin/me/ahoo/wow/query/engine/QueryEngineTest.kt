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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryBulkhead
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryDatasetUnavailableException
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.events.UnpinnedEvents
import me.ahoo.wow.query.events.UnpinnedEventsPolicy
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.observe.QueryAudit
import me.ahoo.wow.query.observe.QueryObserver
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.state.SnapshotPolicyGateway
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.observation.Observation
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode

/** The read side composed once (decision D237): which gateways the builder gives, and its fail-closed rules (R3.3-3). */
class QueryEngineTest {
    private val order = AggregateType("shop", "order")
    private val cart = AggregateType("shop", "cart")
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(aggregate("order"), aggregate("cart")),
            ),
        ),
        // The cart's state schema, open: its state is answered as stored. The order's is not held.
        defs = mapOf("cart" to mapOf("type" to "object")),
    )

    private fun aggregate(name: String) = AggregateManifest(
        name,
        state = StateManifest(Manifest.schemaRef(name)),
        queries = listOf(QueryManifest(QueryRoutes.SNAPSHOT), QueryManifest(QueryRoutes.EVENTS)),
    )

    /** Only the orders' snapshots are queried; the carts' are not, as `snapshot = false` would leave them. */
    private fun builder() = QueryEngine.Builder(manifest).snapshots(InMemoryQueryStorage()) { it == order }

    private fun state(
        type: AggregateType,
        region: String,
        ref: AggregateRef = type.ref(
            "acme",
            "x-1"
        )
    ) = Snapshot.of<JsonNode>(
        ref = ref,
        version = 1,
        scope = Scope("alice", null),
        deleted = false,
        access = mapOf("region" to listOf(region)),
        operator = null,
        firstEventTime = 0,
        lastEventTime = 0,
        state = WowJson.mapper.createObjectNode().put("items", 2),
    )

    private val alice = QueryCaller(Caller(subject = "alice", tenantId = "acme", scope = Scope("alice", null)))

    @Test
    fun `without an application policy, the scope alone decides and no policy gateway is built`(): Unit =
        runBlocking {
            val engine = builder().build()
            engine.snapshots.map { it.ref.aggregate }.assert().containsExactly(order)
            engine.events.assert().isEmpty()
            engine.policies.assert().isEmpty()
            engine.visibility(cart).assert().isNull()
            engine.datasets.assert().isSameAs(DatasetQueryGateways.NONE)
            engine.reads.admitted(alice, state(cart, "east"))!!["items"].asInt().assert().isEqualTo(2)
        }

    @Test
    fun `an application policy makes the policy gateways too, and the facade reads through them`(): Unit =
        runBlocking {
            val denying =
                QueryPolicy { caller, _ -> if (caller.subject == "admin") MatchAllFilter else MatchNoneFilter }
            val engine = builder().policies(listOf(denying)).build()
            engine.policies.map { it.ref.aggregate }.assert().containsExactly(cart)
            engine.visibility(cart).assert().isInstanceOf(SnapshotPolicyGateway::class.java)
            engine.visibility(order).assert().isSameAs(engine.snapshots.single())
            engine.reads.admitted(alice, state(order, "east")).assert().isNull()
            val admin = QueryCaller(Caller(subject = "admin", tenantId = "acme", scope = Scope("alice", null)))
            val cartState = state(cart, "east")
            engine.reads.read(alice, { cartState }, { it }).assert().isSameAs(ReadFacade.Read.Hidden)
            engine.reads.read(alice, {
                null
            }, { committed: Snapshot<JsonNode> -> committed }).assert().isSameAs(ReadFacade.Read.Missing)
            val visible = engine.reads.read(admin, { cartState }, { it }) as ReadFacade.Read.Visible
            visible.view.assert().isSameAs(cartState)
            visible.state["items"].asInt().assert().isEqualTo(2)
        }

    @Test
    fun `the events of a type an events backend serves are queried, hidden as its snapshots are`(): Unit =
        runBlocking {
            val events = InMemoryEventQueryStorage({ emptyList() })
            val engine = builder()
                .contexts(setOf("shop"))
                .events { type -> events.binding(type).takeIf { type == cart } }
                .policies(listOf(QueryPolicy { _, _ -> MatchNoneFilter }))
                .datasets(QueryDatasets.NONE, null)
                .build()
            engine.events.map { it.ref.aggregate }.assert().containsExactly(cart)
            engine.catalog.assert().isNotNull()
        }

    @Test
    fun `the snapshot queries of a type whose table was removed should be refused by name, its state reads kept`():
        Unit = runBlocking {
        var removed = false
        val engine = builder().snapshotsRemoved { type -> "es".takeIf { type == order && removed } }.build()
        val gateway = engine.snapshots(order)!!
        gateway.count(CountQuery(MatchAllFilter), alice).count.assert().isZero()
        removed = true
        val counted = assertThrows<QueryDatasetUnavailableException> {
            runBlocking { gateway.count(CountQuery(MatchAllFilter), alice) }
        }
        counted.errorCode.assert().isEqualTo(FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
        // The caller is told the rule, never the store or its keys: those are the operator's, in the log.
        counted.message.assert().isEqualTo(
            "Dataset [$order] cannot be queried now: its snapshots were removed from their store, and are not " +
                "served until they are filled again from the log.",
        )
        assertThrows<QueryDatasetUnavailableException> {
            runBlocking { gateway.list(ListQuery(MatchAllFilter, limit = 10), alice).toList() }
        }
        assertThrows<QueryDatasetUnavailableException> {
            runBlocking { gateway.stream(ListQuery(MatchAllFilter, limit = 10), alice).toList() }
        }
        // A state read is the log's: its visibility is still decided.
        engine.reads.admitted(alice, state(order, "east"))!!["items"].asInt().assert().isEqualTo(2)
    }

    @Test
    fun `the snapshot and events queries of one store should share its bulkhead, whichever model asks`(): Unit =
        runBlocking {
            val bulkhead = QueryBulkhead("main", 1)
            val events = InMemoryEventQueryStorage({ emptyList() })
            val engine = QueryEngine.Builder(manifest)
                .snapshots(InMemoryQueryStorage())
                .events { type -> events.binding(type) }
                .bulkheads { ref -> bulkhead.takeIf { ref is QueryModelRef.Snapshot || ref is QueryModelRef.Events } }
                .build()
            val caller = QueryCaller(Caller(tenantId = "acme"))
            val snapshots = engine.snapshots.first { it.ref.aggregate == order }
            val orderEvents = engine.events.first { it.ref.aggregate == order }
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val held = async(Dispatchers.Default) {
                bulkhead.run {
                    entered.complete(Unit)
                    gate.await()
                }
            }
            entered.await()
            listOf(
                runCatching { snapshots.list(ListQuery(MatchAllFilter, limit = 10), caller).toList() },
                runCatching { orderEvents.count(CountQuery(AggregateIdFilter("o-1")), caller) },
            ).forEach { refused ->
                (refused.exceptionOrNull() as QueryError).errorCode.assert().isEqualTo(FrameworkCodes.QUERY_BUSY)
            }
            gate.complete(Unit)
            held.await()
            snapshots.list(ListQuery(MatchAllFilter, limit = 10), caller).toList().assert().isEmpty()
            orderEvents.count(CountQuery(AggregateIdFilter("o-1")), caller).count.assert().isZero()
        }

    @Test
    fun `an events query that names no aggregate should be refused where the type refuses it`(): Unit = runBlocking {
        val events = InMemoryEventQueryStorage({ emptyList() })
        val engine = builder()
            .events { type -> events.binding(type) }
            .unpinnedEvents { type -> if (type == cart) UnpinnedEvents.REFUSE else UnpinnedEvents.ALLOW }
            .build()
        val caller = QueryCaller(Caller(tenantId = "acme"))
        val carts = engine.events.first { it.ref.aggregate == cart }
        val orders = engine.events.first { it.ref.aggregate == order }
        val refused = runCatching { carts.list(ListQuery(MatchAllFilter, limit = 10), caller).toList() }
            .exceptionOrNull() as QueryError
        refused.errorCode.assert().isEqualTo(FrameworkCodes.QUERY_INVALID)
        refused.violations.single().code.assert().isEqualTo(QueryErrorCodes.STORAGE_UNSUPPORTED)
        refused.violations.single().path.assert().isEqualTo("aggregateId")
        carts.list(ListQuery(AggregateIdFilter("c-1"), limit = 10), caller).toList().assert().isEmpty()
        orders.list(ListQuery(MatchAllFilter, limit = 10), caller).toList().assert().isEmpty()
        val described = carts.describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS)
        described.constraints.single { it.type == UnpinnedEventsPolicy.AGGREGATE_REQUIRED }
            .fields.assert().containsExactly("aggregateId")
        val allowed = orders.describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS)
        allowed.constraints.none { it.type == UnpinnedEventsPolicy.AGGREGATE_REQUIRED }.assert().isTrue()
        described.version.assert().isNotEqualTo(allowed.version)
    }

    @Test
    fun `a query policy filters the streams, and pins no events query`(): Unit = runBlocking {
        val events = InMemoryEventQueryStorage({ emptyList() })
        val orders = builder()
            .events { type -> events.binding(type) }
            .policies(
                listOf(QueryPolicy { caller, _ -> if (caller.subject == "admin") MatchAllFilter else MatchNoneFilter })
            )
            .build()
            .events.first { it.ref.aggregate == order }
        val alice = QueryCaller(Caller(subject = "alice", tenantId = "acme"))
        orders.list(ListQuery(MatchAllFilter, limit = 10), alice).toList().assert().isEmpty()
        orders.describe(QueryEntry.HTTP, QueryCaller.IN_PROCESS).constraints
            .none { it.type == UnpinnedEventsPolicy.AGGREGATE_REQUIRED }.assert().isTrue()
    }

    @Test
    fun `the facade with no policy reads every state as it is`(): Unit = runBlocking {
        val facade = ReadFacade({ null })
        val read = facade.read(QueryCaller.IN_PROCESS, { state(cart, "east") }, { it })
        (read as ReadFacade.Read.Visible).state["items"].asInt().assert().isEqualTo(2)
        val body = WowJson.mapper.createObjectNode()
        facade.event(QueryCaller.IN_PROCESS, cart, "added", 1, body).isEmpty.assert().isTrue()
        ManifestTypes.hosted(manifest, setOf("shop")).assert().containsExactly(order, cart)
        ManifestTypes.hosted(manifest, emptySet()).assert().isEmpty()
        ManifestStateSchemas(manifest).declares(order).assert().isFalse()
        ManifestStateSchemas(manifest).declares(AggregateType("shop", "none")).assert().isFalse()
        // An aggregate without its state schema, and a dataset (DX gap G31), declare nothing; only the first is warned.
        val schemas = ManifestStateSchemas(manifest)
        runBlocking { schemas.load(QuerySchemaContext(QueryModelRef.Snapshot(order))) }.assert().isEmpty()
        runBlocking { schemas.load(QuerySchemaContext(QueryModelRef.Snapshot(order))) }.assert().isEmpty()
        runBlocking {
            schemas.load(
                QuerySchemaContext(QueryModelRef.Dataset(DatasetName.of("shop", "sales")))
            )
        }.assert()
            .isEmpty()
        runBlocking { schemas.load(QuerySchemaContext(QueryModelRef.Dataset(DatasetName.of("crm", "leads")))) }.assert()
            .isEmpty()
    }

    @Test
    fun `observer failures during snapshot queries are recorded on QueryEngine observerFailures`(): Unit = runBlocking {
        val broken = object : QueryObserver {
            override val audits: Boolean = true
            override fun start(ref: QueryModelRef, queryType: QueryType): Observation =
                throw IllegalStateException("secret start failure")

            override fun onComplete(ref: QueryModelRef, queryType: QueryType) =
                throw IllegalArgumentException("secret complete failure")

            override fun onAudit(audit: QueryAudit) =
                throw UnsupportedOperationException("secret audit failure")
        }
        val engine = builder().observers(listOf(broken)).build()
        engine.observerFailures.failures.assert().isEqualTo(0L)
        engine.observerFailures.lastFailure.assert().isNull()

        engine.snapshots(order)!!.count(CountQuery(MatchAllFilter), QueryCaller.IN_PROCESS).count.assert().isEqualTo(0L)
        engine.observerFailures.failures.assert().isEqualTo(3L)
        engine.observerFailures.lastFailure.assert().isEqualTo(UnsupportedOperationException::class.java.name)
    }
}
