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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.Queryable
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.read.FreshnessSignal
import me.ahoo.wow.api.read.ReadFreshness
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.aggregate
import me.ahoo.wow.api.read.datasets
import me.ahoo.wow.api.read.dynamic
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.backend.BackendPage
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.QueryBindings
import me.ahoo.wow.query.backend.RebuildingTracker
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.freshness.ReadFreshnessSource
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.memory.InMemoryQueryStorageAdapter
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.schema.LogicalQuerySchema
import me.ahoo.wow.query.schema.PagingSupport
import me.ahoo.wow.query.schema.QueryStorageAdapter
import me.ahoo.wow.query.schema.QueryStorageFacts
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/** In-process [InProcessQueryApi] freshness observation across snapshots, events, datasets, and chained views. */
class InProcessQueryFreshnessTest {
    private object NoKeyset : QueryStorageAdapter {
        override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
            val facts = InMemoryQueryStorageAdapter.facts(logicalSchema)
            return QueryStorageFacts(
                bindings = facts.bindings,
                capabilities = facts.capabilities,
                storage = StorageSupport(paging = PagingSupport(keyset = SupportMode.NONE)),
            )
        }
    }

    data class CartState(val items: Int = 0)
    data class UnreadableRow(val missingRequired: Int)
    data class ItemAdded(val sku: String)
    data class SalesRow(val id: String = "", val tenantId: String = "", val total: Long = 0L)

    private class FailingFlowBackend(private val delegate: QueryBackend) : QueryBackend by delegate {
        override fun stream(query: AdmittedQuery<ListQuery>): Flow<ObjectNode> = flow {
            error("backend list down")
        }

        override suspend fun page(query: AdmittedQuery<Queryable<*>>, window: PageWindow): BackendPage =
            error("backend page down")

        override fun aggregate(query: AdmittedQuery<AggregationQuery>, window: GroupWindow): Flow<ObjectNode> = flow {
            error("backend aggregate down")
        }
    }

    private val cart = AggregateType("shop", "cart")
    private val salesName = DatasetName.of("shop", "sales")
    private val alice = Caller.of(tenantId = "acme", scope = Scope("alice"), subject = "alice")
    private val tenantCaller = Caller.of(tenantId = "acme", tenantLevel = true)
    private val operator = Operator.of("alice", "acme")
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "cart",
                        state = StateManifest(Manifest.schemaRef("cart")),
                        queries = listOf(QueryManifest(QueryRoutes.SNAPSHOT), QueryManifest(QueryRoutes.EVENTS)),
                        events = listOf(EventManifest("item_added", schema = Manifest.schemaRef("ItemAdded"))),
                    ),
                ),
            ),
        ),
        defs = listOf("cart", "ItemAdded").associateWith { mapOf("type" to "object") },
    )

    private class MutableFreshnessSource(
        var snapshot: FreshnessSignal = FreshnessSignal.CURRENT,
        var events: FreshnessSignal = FreshnessSignal.CURRENT,
        var dataset: FreshnessSignal = FreshnessSignal.CURRENT,
    ) : ReadFreshnessSource {
        override fun snapshots(type: AggregateType): FreshnessSignal = snapshot
        override fun events(type: AggregateType): FreshnessSignal = events
        override fun dataset(dataset: QueryDataset): FreshnessSignal = this.dataset
    }

    private fun salesDatasetFixture(): Pair<QueryDataset, InMemoryDatasetStorage> {
        val salesDataset = QueryDataset.of(salesName) {
            tenant("tenantId")
            identity("id")
            title("Sales")
            storage(InMemoryDatasetStorage.binding("shop.sales"))
            field("id") { types(QueryValueType.STRING) }
            field("tenantId") { types(QueryValueType.STRING) }
            field("total") { types(QueryValueType.INTEGER) }
        }
        val datasetStorage = InMemoryDatasetStorage()
        datasetStorage.put(
            "shop.sales",
            listOf(WowJson.mapper.valueToTree(SalesRow("s-1", "acme", 100L)) as ObjectNode),
        )
        return salesDataset to datasetStorage
    }

    private fun fixture(
        freshness: ReadFreshnessSource,
        adapter: QueryStorageAdapter = InMemoryQueryStorageAdapter,
        defaultListSize: Int = InProcessQueryApi.DEFAULT_LIST_SIZE,
        wrapBackend: (QueryBackend) -> QueryBackend = { it },
    ): InProcessQueryApi {
        val storage = InMemoryQueryStorage()
        listOf("c-1" to 1, "c-2" to 2).forEach { (id, items) ->
            storage.save(
                SnapshotRecord(
                    ref = cart.ref("acme", id),
                    version = 1,
                    schemaFingerprint = "f",
                    state = """{"items":$items}""",
                    scope = Scope("alice"),
                    firstEventTime = 10,
                    lastEventTime = 20,
                    access = emptyMap(),
                    operator = operator,
                ),
            )
        }
        val snapshots = QueryBindings<AggregateType> {
            QueryBackendBinding(wrapBackend(storage.binding(it).backend), adapter)
        }
        val streams = listOf(
            EventStreamRecord(
                ref = cart.ref("acme", "c-1"),
                version = 1,
                commandId = "cmd-1",
                requestId = "req-1",
                commandType = "shop.cart.add",
                commitTime = 30,
                events = listOf(EventRecord("item_added", 1, """{"sku":"s-1"}""")),
                scope = Scope("alice"),
                operator = operator,
                access = AccessValues.ofStream(emptyMap(), Scope("alice")),
            ),
        )
        val events = InMemoryEventQueryStorage({ type -> if (type == cart) streams else emptyList() })
        val (salesDataset, datasetStorage) = salesDatasetFixture()
        val engine = QueryEngine.Builder(manifest)
            .snapshots(snapshots) { it == cart }
            .events { type -> events.binding(type).takeIf { type == cart } }
            .datasets(QueryDatasets(listOf(salesDataset)), datasetStorage)
            .entryPolicy(QueryEntryPolicy(inProcess = QueryBudget.IN_PROCESS_DEFAULT))
            .freshness(freshness)
            .build()
        val models = ReadModels(
            listOf(ReadModels.Model(cart, CartState::class.java, mapOf("item_added" to ItemAdded::class.java)::get)),
        )
        val committed = Snapshot.of<JsonNode>(
            ref = cart.ref("acme", "c-1"),
            version = 2,
            scope = Scope("alice"),
            deleted = false,
            access = emptyMap(),
            operator = null,
            firstEventTime = 10,
            lastEventTime = 20,
            state = WowJson.mapper.readTree("""{"items":9}"""),
        )
        return InProcessQueryApi(engine, models, latest = { committed }, defaultListSize = defaultListSize)
    }

    @Test
    fun `all seven in-process operations should report freshness strictly before emitting elements and never on state()`(): Unit =
        runBlocking {
            val source = MutableFreshnessSource()
            val api = fixture(source)
            val seen = mutableListOf<ReadFreshness>()
            val queries = api.of(alice).observing { seen += it }
            val carts = queries.snapshots<CartState>()

            source.snapshot = FreshnessSignal.CURRENT
            carts.single(SingleQuery(AggregateIdFilter("c-1")))!!.ref.id.assert().isEqualTo("c-1")

            // single() returning null still invokes listener.
            source.snapshot = FreshnessSignal.REBUILDING
            carts.single(SingleQuery(AggregateIdFilter("missing"))).assert().isNull()

            // list() with explicit limit and default-budget list() both report.
            source.snapshot = FreshnessSignal.LAGGING
            carts.list(ListQuery(MatchAllFilter, limit = 10)).toList().size.assert().isEqualTo(2)
            source.snapshot = FreshnessSignal.UNKNOWN
            carts.list(ListQuery(MatchAllFilter)).toList().size.assert().isEqualTo(2)

            // stream() reports strictly once before the first emitted element.
            source.snapshot = FreshnessSignal.REBUILDING
            val streamTimeline = mutableListOf<String>()
            api.of(alice).observing { streamTimeline += "freshness:${it.wire}" }
                .snapshots<CartState>()
                .stream(ListQuery(MatchAllFilter))
                .collect { streamTimeline += "row:${it.row.ref.id}" }
            streamTimeline.assert().containsExactly("freshness:rebuilding", "row:c-1", "row:c-2")

            // Empty stream still reports once on clean completion.
            val emptySeen = mutableListOf<ReadFreshness>()
            api.of(alice).observing { emptySeen += it }
                .snapshots<CartState>()
                .stream(ListQuery(AggregateIdFilter("missing")))
                .toList().assert().isEmpty()
            emptySeen.assert().containsExactly(ReadFreshness.REBUILDING)

            source.snapshot = FreshnessSignal.CURRENT
            carts.paged(PagedQuery(MatchAllFilter, pagination = Pagination.of(1, 10))).total.assert().isEqualTo(2L)

            source.snapshot = FreshnessSignal.HELD
            carts.cursor(CursorQuery(MatchAllFilter)).list.size.assert().isEqualTo(2)

            source.snapshot = FreshnessSignal.UNKNOWN
            carts.count(CountQuery(MatchAllFilter)).count.assert().isEqualTo(2L)

            // aggregate() reports strictly once before first emitted group.
            source.snapshot = FreshnessSignal.LAGGING
            val aggTimeline = mutableListOf<String>()
            api.of(alice).observing { aggTimeline += "freshness:${it.wire}" }
                .snapshots<CartState>()
                .aggregate<ObjectNode>(AggregationQuery(metrics = listOf(AggregationMetric.Count("n"))))
                .collect { aggTimeline += "group:${it["n"].asInt()}" }
            aggTimeline.assert().containsExactly("freshness:behind", "group:2")

            // Committed state() read does NOT invoke FreshnessListener.
            carts.state("c-1")!!.version.assert().isEqualTo(2)

            seen.assert().containsExactly(
                ReadFreshness.CURRENT,
                ReadFreshness.REBUILDING,
                ReadFreshness.BEHIND,
                ReadFreshness.UNKNOWN,
                ReadFreshness.CURRENT,
                ReadFreshness.BEHIND,
                ReadFreshness.UNKNOWN,
            )
        }

    @Test
    fun `observing should compose in order and propagate through targeted, revealed, trusted, unbounded, tenant, dynamic, events, and datasets`(): Unit =
        runBlocking {
            val source = MutableFreshnessSource(
                snapshot = FreshnessSignal.LAGGING,
                events = FreshnessSignal.REBUILDING,
                dataset = FreshnessSignal.CURRENT,
            )
            val api = fixture(source)

            val order = mutableListOf<String>()
            val base = api.of(alice)
            val observed = base
                .observing { order += "1:${it.wire}" }
                .observing { order += "2:${it.wire}" }

            // Unobserved handle is untouched.
            base.snapshots(cart).count(CountQuery(MatchAllFilter)).count.assert().isEqualTo(2L)
            order.assert().isEmpty()

            // Dynamic, events, datasets.
            observed.snapshots(cart).dynamic<ObjectNode>().count(CountQuery(MatchAllFilter))
            observed.events(cart).count(CountQuery(MatchAllFilter))
            api.of(tenantCaller)
                .observing { order += "1:${it.wire}" }
                .observing { order += "2:${it.wire}" }
                .datasets<SalesRow>(salesName)
                .count(CountQuery(MatchAllFilter))
            order.assert().containsExactly(
                "1:behind",
                "2:behind",
                "1:rebuilding",
                "2:rebuilding",
                "1:current",
                "2:current",
            )

            // Two-listener composition across Targeted, Trusted (unbounded + revealed), and TenantScoped (trusted + revealed).
            val chained = mutableListOf<String>()
            api.of(alice, TargetScope.of(tenantId = "acme"))
                .observing { chained += "a:${it.wire}" }
                .observing { chained += "b:${it.wire}" }
                .snapshots(cart).count(CountQuery(MatchAllFilter))
            api.trusted()
                .observing { chained += "a:${it.wire}" }
                .observing { chained += "b:${it.wire}" }
                .unbounded().revealed().snapshots(cart).count(CountQuery(MatchAllFilter))
            val tenant = api.tenant("acme")
                .observing { chained += "a:${it.wire}" }
                .observing { chained += "b:${it.wire}" }
            tenant.revealed().events(cart).count(CountQuery(MatchAllFilter))
            tenant.trusted().datasets<SalesRow>(salesName).count(CountQuery(MatchAllFilter))
            chained.assert().containsExactly(
                "a:behind",
                "b:behind",
                "a:behind",
                "b:behind",
                "a:rebuilding",
                "b:rebuilding",
                "a:current",
                "b:current",
            )
        }

    @Test
    fun `undecodable rows in single, default list, paged, and cursor should throw without notifying listener`(): Unit =
        runBlocking {
            val api = fixture(MutableFreshnessSource(snapshot = FreshnessSignal.CURRENT))
            val seen = mutableListOf<ReadFreshness>()
            val unreadable = api.of(alice).observing { seen += it }.snapshots(cart).dynamic<UnreadableRow>()

            assertThrows<RuntimeException> { unreadable.single(SingleQuery(AggregateIdFilter("c-1"))) }
            assertThrows<RuntimeException> { unreadable.list(ListQuery(MatchAllFilter)).toList() }
            assertThrows<RuntimeException> {
                unreadable.paged(PagedQuery(MatchAllFilter, pagination = Pagination.of(1, 10)))
            }
            assertThrows<RuntimeException> { unreadable.cursor(CursorQuery(MatchAllFilter)) }
            seen.assert().isEmpty()
        }

    @Test
    fun `backend failures before first emitted element in limited list, stream, and aggregate should not notify listener`(): Unit =
        runBlocking {
            val api = fixture(
                MutableFreshnessSource(snapshot = FreshnessSignal.CURRENT),
                wrapBackend = ::FailingFlowBackend,
            )
            val seen = mutableListOf<ReadFreshness>()
            val carts = api.of(alice).observing { seen += it }.snapshots<CartState>()

            assertThrows<WowProblemException> { carts.list(ListQuery(MatchAllFilter, limit = 10)).toList() }
            assertThrows<WowProblemException> { carts.stream(ListQuery(MatchAllFilter)).toList() }
            assertThrows<WowProblemException> {
                carts.aggregate<ObjectNode>(AggregationQuery(metrics = listOf(AggregationMetric.Count("n")))).toList()
            }
            seen.assert().isEmpty()
        }

    @Test
    fun `non-resumable stream, outer RebuildingTracker forwarding, and failed queries should behave cleanly`(): Unit =
        runBlocking {
            val source = MutableFreshnessSource(snapshot = FreshnessSignal.REBUILDING)
            val nonResumableApi = fixture(source, adapter = NoKeyset, defaultListSize = 1)
            val seen = mutableListOf<ReadFreshness>()

            // Non-resumable stream with explicit limit reports freshness and forwards to an enclosing RebuildingTracker.
            val outer = RebuildingTracker()
            withContext(outer) {
                nonResumableApi.of(alice).observing { seen += it }
                    .snapshots<CartState>()
                    .stream(ListQuery(MatchAllFilter, limit = 10))
                    .toList().size.assert().isEqualTo(2)
            }
            seen.assert().containsExactly(ReadFreshness.REBUILDING)
            outer.signal.assert().isEqualTo(FreshnessSignal.REBUILDING)

            // Also verify outer forwarding on single-response observeQuery.
            val outerSingle = RebuildingTracker()
            source.snapshot = FreshnessSignal.LAGGING
            withContext(outerSingle) {
                nonResumableApi.of(alice).observing { seen += it }
                    .snapshots<CartState>()
                    .count(CountQuery(MatchAllFilter))
            }
            outerSingle.signal.assert().isEqualTo(FreshnessSignal.LAGGING)

            // Failed default-budget list (defaultListSize = 1 with 2 matching rows) must NOT invoke listener.
            val failedSeen = mutableListOf<ReadFreshness>()
            assertThrows<WowProblemException> {
                nonResumableApi.of(alice).observing { failedSeen += it }
                    .snapshots<CartState>()
                    .list(ListQuery(MatchAllFilter))
                    .toList()
            }
            // Non-resumable stream without limit refuses before notifying.
            assertThrows<WowProblemException> {
                nonResumableApi.of(alice).observing { failedSeen += it }
                    .snapshots<CartState>()
                    .stream(ListQuery(MatchAllFilter))
                    .toList()
            }
            failedSeen.assert().isEmpty()
        }
}
