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
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.PagingMode
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.DatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.dataset.declaredDefinition
import me.ahoo.wow.query.descriptor.ConstraintDescriptor
import me.ahoo.wow.query.descriptor.SemanticMetricDescriptor
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/**
 * What a Layer 3 policy says of a column holds wherever the column is named or returned: below an object or in an
 * element, under an alias, as a system field, and in a position; and only a caller who may read at all is told of it.
 */
class DatasetColumnPolicyTest {
    private val name = DatasetName.of("sales", "orders_deep")

    private val dataset = QueryDataset.of(name) {
        tenant("tenant_id")
        owner("owner_id")
        identity("order_id")
        eventTime("placed_at")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding("orders_deep"))
        listOf("tenant_id", "owner_id", "order_id", "region").forEach { field(it) { types(QueryValueType.STRING) } }
        val lasting = AggregationMetric.Last(QueryField("region"), alias = "lasting")
        metric(SemanticMetricDescriptor.of("lasting", lasting))
        metric(
            SemanticMetricDescriptor.of(
                "spread",
                AggregationMetric.DistinctCount(AggregationExpression.Field(QueryField("address.zip")), "spread"),
            ),
        )
        field("placed_at") {
            types(QueryValueType.INTEGER)
            temporalEpoch()
        }
        field("address") {
            aliases("addr")
            property("city") {
                types(QueryValueType.STRING)
                aliases("town")
            }
            property("zip") { types(QueryValueType.STRING) }
        }
        field("lines") {
            items {
                property("sku") { types(QueryValueType.STRING) }
                property("price") {
                    types(QueryValueType.INTEGER)
                    aliases("lines.cost")
                }
            }
        }
        field("a") { kind(QueryValueKind.OBJECT) }
    }

    private fun gateway(
        actions: Map<String, ColumnAction>,
        minGroupCount: Int? = null,
        asked: MutableList<String> = mutableListOf(),
        refuse: Set<String> = emptySet(),
    ): DatasetQueryGateway {
        val storage = InMemoryDatasetStorage().apply {
            val rows = listOf("o1" to "Lyon", "o2" to "Nice").map { (id, city) ->
                WowJson.mapper.readTree(
                    """{"tenant_id":"t1","owner_id":"w1","order_id":"$id","region":"east","placed_at":1,""" +
                        """"address":{"city":"$city","zip":"1"},"lines":[{"sku":"a","price":7},{"sku":"b","price":9}]}""",
                ) as ObjectNode
            }
            put("orders_deep", rows)
        }
        return QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(dataset)), storage)
            .readAuthorizers(
                listOf(
                    ReadAuthorizer { caller, _ ->
                        asked += "authorizer"
                        val denied = Authorization.Denied.of("Not a reader.")
                        denied.takeIf { caller.subject in refuse } ?: Authorization.Allowed
                    },
                ),
            )
            .datasetPolicyResolvers(
                listOf(
                    DatasetPolicyResolver { _, _, _ ->
                        asked += "policy"
                        DatasetPolicyDecision.of(columnActions = actions, minGroupCount = minGroupCount)
                    },
                ),
            )
            .build().datasets[name]!!
    }

    private val ann = QueryCaller.of(Caller.of(subject = "ann", tenantId = "t1", tenantLevel = true))
    private val byId = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))
    private val count = listOf(AggregationMetric.Count("n"))

    @Test
    fun `an action on a column below an object or in an element applies to every record`(): Unit = runTest {
        val gateway = gateway(
            mapOf(
                "address.city" to ColumnAction.DENY,
                "addr.zip" to ColumnAction.REDACT,
                "lines.cost" to ColumnAction.DENY,
                "lines.sku" to ColumnAction.MASK,
            ),
        )
        val expected = """{"address":{"zip":null},"lines":[{"sku":"***"},{"sku":"***"}]}"""
        fun ObjectNode.protected() = """{"address":${get("address")},"lines":${get("lines")}}"""
        val records = gateway.list(ListQuery(MatchAllFilter), ann).toList() +
            gateway.listResult(ListQuery(MatchAllFilter), ann).list +
            gateway.paged(PagedQuery(MatchAllFilter, pagination = Pagination(1, 2)), ann).list +
            gateway.cursor(CursorQuery(MatchAllFilter, size = 2), ann).list +
            gateway.stream(ListQuery(MatchAllFilter), ann).toList().map { it.record } +
            listOfNotNull(gateway.single(SingleQuery(MatchAllFilter), ann))
        records.assert().hasSize(11)
        records.map { it.protected() }.distinct().assert().containsExactly(expected)

        val fields = gateway.describe(QueryEntry.HTTP, ann).fields.map { it.path }
        fields.assert().contains("address.zip", "lines.sku").doesNotContain("address.city", "lines.price")
    }

    @Test
    fun `a denied object's columns are in no descriptor`(): Unit = runTest {
        gateway(mapOf("address" to ColumnAction.DENY)).describe(QueryEntry.HTTP, ann).fields.map { it.path }
            .filter { it.startsWith("address") }.assert().isEmpty()
    }

    @Test
    fun `a protected column is refused by whatever name a query reaches it`(): Unit = runTest {
        val city = QueryField("addr.city")
        val price = QueryField("price")
        val lines = listOf(AggregationElement(QueryField("lines")))
        val sum = AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(price), "total")
        val gateway = gateway(
            mapOf(
                "address" to ColumnAction.DENY,
                "lines.price" to ColumnAction.REDACT,
                "owner_id" to ColumnAction.DENY,
                "order_id" to ColumnAction.DENY,
            ),
        )
        suspend fun refused(read: suspend () -> Any?) =
            runCatching { read() }.exceptionOrNull().assert().isInstanceOf(ReadDeniedException::class.java)
        refused { gateway.count(CountQuery(EqualFilter(city, "Lyon")), ann) }
        refused { gateway.count(CountQuery(EqualFilter(QueryField("town"), "Lyon")), ann) }
        refused { gateway.single(SingleQuery(MatchAllFilter, Projection(include = listOf(city))), ann) }
        refused { gateway.list(ListQuery(MatchAllFilter, sort = listOf(Sort(city, Sort.Direction.ASC))), ann).toList() }
        listOf(
            AggregationQuery(groupBy = listOf(AggregationGroup.Terms.of(city, "c")), metrics = count),
            AggregationQuery(groupBy = listOf(AggregationGroup.Terms.of(QueryField("town"), "c")), metrics = count),
            AggregationQuery(
                elements = lines,
                groupBy = listOf(AggregationGroup.Terms.of(QueryField("cost"), "p")),
                metrics = count,
            ),
            // Inside an expanded element a field is written relative to it.
            AggregationQuery(elements = lines, metrics = listOf(sum)),
            AggregationQuery(
                elements = lines,
                groupBy = listOf(AggregationGroup.Terms.of(price, "p")),
                metrics = count
            ),
            AggregationQuery(
                elements = listOf(AggregationElement(QueryField("lines"), EqualFilter(price, 7))),
                metrics = count,
            ),
            AggregationQuery(elements = lines, metrics = listOf(AggregationMetric.Count("n", EqualFilter(price, 7)))),
        ).forEach { query -> refused { gateway.aggregate(query, ann).toList() } }
        // A system field's filter compares the column the dataset keeps it in.
        refused { gateway.count(CountQuery(OwnerIdFilter("w1")), ann) }
        refused { gateway.count(CountQuery(IdFilter("o1")), ann) }

        // What is not protected is read, a group on the record the elements belong to among it.
        val region = AggregationGroup.Terms.of(QueryField("region"), "r").copy(scope = AggregationGroupScope.ROOT)
        gateway.aggregate(AggregationQuery(elements = lines, groupBy = listOf(region), metrics = count), ann).toList()
            .single().get("n").asInt().assert().isEqualTo(4)
        gateway.aggregate(
            AggregationQuery(
                elements = lines,
                groupBy = listOf(AggregationGroup.Terms.of(QueryField("sku"), "s")),
                metrics = count,
            ),
            ann,
        ).toList().assert().hasSize(2)
    }

    @Test
    fun `an order a metric takes from the dataset's event time is a comparison of that column`(): Unit = runTest {
        val last = AggregationQuery(metrics = listOf(AggregationMetric.Last(QueryField("region"), alias = "l")))
        gateway(mapOf("order_id" to ColumnAction.DENY)).aggregate(last, ann).toList().assert().hasSize(1)
        val gateway = gateway(mapOf("placed_at" to ColumnAction.DENY))
        assertThrows<ReadDeniedException> { gateway.aggregate(last, ann).toList() }
        gateway.describe(QueryEntry.HTTP, ann).analysis.firstLastOrderBy.assert().isNull()
    }

    @Test
    fun `the descriptor offers nothing the policy refuses`(): Unit = runTest {
        val whole = gateway(emptyMap()).describe(QueryEntry.HTTP, ann)
        val system = listOf(FilterOperator.ID, FilterOperator.IDS, FilterOperator.TENANT_ID, FilterOperator.OWNER_ID)
        whole.record.rootOperators.assert().containsAll(system)
        whole.constraints.map { it.type }.assert().contains(ConstraintDescriptor.CURSOR_UNIQUE_SORT)
        whole.elements.map { it.path }.assert().containsExactly("lines")
        whole.metrics!!.map { it.name }.assert().containsExactly("lasting", "spread")

        val described = gateway(
            mapOf(
                "order_id" to ColumnAction.DENY,
                "owner_id" to ColumnAction.REDACT,
                "lines" to ColumnAction.REDACT,
                "region" to ColumnAction.MASK,
            ),
        ).describe(QueryEntry.HTTP, ann)
        described.record.rootOperators.assert().contains(FilterOperator.TENANT_ID)
            .doesNotContain(FilterOperator.ID, FilterOperator.IDS, FilterOperator.OWNER_ID)
        described.constraints.map { it.type }.assert().doesNotContain(ConstraintDescriptor.CURSOR_UNIQUE_SORT)
        described.elements.assert().isEmpty()
        described.metrics!!.map { it.name }.assert().containsExactly("spread")
        described.fields.filter { it.path.startsWith("lines") || it.path in setOf("region", "owner_id") }
            .forEach { field ->
                field.filter.operators.assert().describedAs(field.path).isEmpty()
                field.sensitivity!!.comparable.assert().isFalse()
            }
        gateway(mapOf("region" to ColumnAction.DENY), refuse = setOf("sam")).let {
            it.allowsDescribe(ann).assert().isTrue()
            val sam = QueryCaller.of(Caller.of(subject = "sam", tenantId = "t1", tenantLevel = true))
            it.allowsDescribe(sam).assert().isFalse()
        }
    }

    /** A cursor's token and a streamed record's position hold the tenant and the identity of the last record. */
    @Test
    fun `no position is given while the policy protects a column of the unique key`(): Unit = runTest {
        listOf("order_id" to ColumnAction.DENY, "tenant_id" to ColumnAction.REDACT, "order_id" to ColumnAction.MASK)
            .forEach { action ->
                val gateway = gateway(mapOf(action))
                val query = ListQuery(MatchAllFilter)
                assertThrows<ReadDeniedException> { gateway.cursor(CursorQuery(MatchAllFilter, size = 1), ann) }
                    .message.assert().contains("unique key").contains("by page").doesNotContain(action.first)
                assertThrows<ReadDeniedException> { gateway.stream(query, ann).toList() }
                gateway.resumes(query, ann).assert().describedAs(action.toString()).isFalse()
                gateway.list(query, ann).toList().assert().hasSize(2)
                gateway.describe(QueryEntry.HTTP, ann).record.let {
                    it.paging.assert().doesNotContain(PagingMode.CURSOR)
                    it.stream.resumable.assert().isFalse()
                }
            }
        val other = gateway(mapOf("region" to ColumnAction.DENY))
        other.resumes(ListQuery(MatchAllFilter), ann).assert().isTrue()
        other.cursor(CursorQuery(MatchAllFilter, sort = byId, size = 1), ann).nextCursor.assert().isNotNull()
        other.describe(QueryEntry.HTTP, ann).record.paging.assert().contains(PagingMode.CURSOR)
    }

    @Test
    fun `a system field's filter is a comparison of the column that holds it, and of none where the dataset has none`() {
        val filters = mapOf(
            IdFilter("o1") to "order_id",
            IdsFilter(listOf("o1", "o2")) to "order_id",
            TenantIdFilter("t1") to "tenant_id",
            OwnerIdFilter("w1") to "owner_id",
            SpaceIdFilter("s1") to "space_id",
        )
        fun datasetOf(scoped: Boolean) = QueryDataset.of(name) {
            if (scoped) {
                tenant("tenant_id")
                owner("owner_id")
                space("space_id")
                identity("order_id")
            } else {
                tenantless()
            }
            lineage(QueryDatasetLineage.NONE)
            storage(InMemoryDatasetStorage.binding("orders_deep"))
            filters.values.toSet().forEach { field(it) { types(QueryValueType.STRING) } }
        }
        filters.forEach { (filter, column) ->
            val decision = DatasetPolicyDecision.of(columnActions = mapOf(column to ColumnAction.REDACT))
            val query = CountQuery(filter)
            val scoped = datasetOf(scoped = true)
            assertThrows<ReadDeniedException>(column) {
                EffectiveDataset.of(scoped, decision, scoped.declaredDefinition()).validateQuery(query)
            }
            val unscoped = datasetOf(scoped = false)
            EffectiveDataset.of(unscoped, decision, unscoped.declaredDefinition()).validateQuery(query)
        }
    }

    @Test
    fun `an action passes over a record that holds no such column`() {
        val actions = mapOf(
            "address.city" to ColumnAction.DENY,
            "lines.sku" to ColumnAction.MASK,
            "region" to ColumnAction.MASK,
            "a.b" to ColumnAction.DENY,
        )
        val effective = EffectiveDataset.of(
            dataset,
            DatasetPolicyDecision.of(columnActions = actions),
            dataset.declaredDefinition(),
        )
        fun applied(record: String) = effective.applyRecord(
            WowJson.mapper.readTree(record) as ObjectNode,
        ).toString()
        applied("""{"address":"Lyon","lines":[null,{"price":1},{"sku":null}],"region":null}""").assert()
            .isEqualTo("""{"address":"Lyon","lines":[null,{"price":1},{"sku":null}],"region":null}""")
        applied("""{"lines":null,"a.b":1,"region":"east"}""").assert().isEqualTo("""{"lines":null,"region":"***"}""")
    }

    @Test
    fun `a total over fewer records than the minimum is answered by no row, one over more as it is`(): Unit = runTest {
        val total = AggregationMetric.Numeric(
            AggregationFunction.MAX,
            AggregationExpression.Field(QueryField("placed_at")),
            "latest",
        )
        val query = AggregationQuery(metrics = listOf(total))
        val region = mapOf("region" to ColumnAction.DENY)
        gateway(region, minGroupCount = 3).aggregate(query, ann).toList().assert().isEmpty()
        gateway(region, minGroupCount = 2).aggregate(query, ann).toList().single().propertyNames().toList().assert()
            .containsExactly("latest")
        gateway(region).aggregate(query, ann).toList().assert().hasSize(1)
        mapOf(1 to 2L, 2 to 2L, 3 to 0L).forEach { (min, count) ->
            gateway(region, minGroupCount = min).count(CountQuery(MatchAllFilter), ann).count.assert().isEqualTo(count)
        }
    }

    /** A read that forgets to say which policy it runs under fails; it never runs without one. */
    @Test
    fun `a read outside a policy operation is refused`(): Unit = runTest {
        val action = ReadAction.of(QueryModelRef.Dataset(name), QueryType.LIST, QueryEntry.HTTP)
        assertThrows<IllegalStateException> {
            DatasetPolicyEnforcement.after(ReadAuthorizer.ALLOW_ALL).authorize(ann.caller!!, action)
        }
    }

    @Test
    fun `a caller the authorizer refuses is told that alone, and the policy is not asked`(): Unit = runTest {
        val asked = mutableListOf<String>()
        val gateway =
            gateway(mapOf("region" to ColumnAction.DENY), minGroupCount = 2, asked = asked, refuse = setOf("sam"))
        val sam = QueryCaller.of(Caller.of(subject = "sam", tenantId = "t1", tenantLevel = true))
        val filter = EqualFilter(QueryField("region"), "east")
        val list = ListQuery(filter)
        val reads: List<suspend (QueryCaller) -> Any?> = listOf(
            { gateway.single(SingleQuery(filter), it) },
            { gateway.list(list, it).toList() },
            { gateway.listResult(list, it) },
            { gateway.resumes(list, it) },
            { gateway.stream(list, it).toList() },
            { gateway.paged(PagedQuery(filter, pagination = Pagination(1, 2)), it) },
            { gateway.cursor(CursorQuery(filter, size = 1), it) },
            { gateway.count(CountQuery(filter), it) },
            { gateway.aggregate(AggregationQuery(filter, metrics = count), it).toList() },
        )
        val describe: suspend (QueryCaller) -> Any? = { gateway.describe(QueryEntry.HTTP, it) }
        (reads + describe).forEach { read ->
            asked.clear()
            runCatching { read(sam) }.exceptionOrNull()!!.message.assert().isEqualTo("Not a reader.")
            asked.assert().containsExactly("authorizer")
        }
        // A caller who may read is asked about once by each, and told what is protected.
        reads.forEach { read ->
            asked.clear()
            runCatching { read(ann) }.exceptionOrNull()!!.message.assert().contains("[region]")
            asked.assert().containsExactly("authorizer", "policy")
        }
    }

    private fun typedMaskDataset(typedName: DatasetName): QueryDataset = QueryDataset.of(typedName) {
        tenant("tenant_id")
        identity("order_id")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding("orders_typed"))
        field("tenant_id") { types(QueryValueType.STRING) }
        field("order_id") { types(QueryValueType.STRING) }
        field("note") { types(QueryValueType.STRING) }
        field("amount") { types(QueryValueType.DECIMAL) }
        field("vip") { types(QueryValueType.BOOLEAN) }
        field("code") { types(QueryValueType.STRING, QueryValueType.INTEGER) }
        field("tags") { items { types(QueryValueType.STRING) } }
        field("scores") { items { types(QueryValueType.INTEGER) } }
        field("contact") {
            property("phone") { types(QueryValueType.STRING) }
            property("age") { types(QueryValueType.INTEGER) }
        }
        field("size") {
            property("unit") { types(QueryValueType.STRING) }
            property("width") { types(QueryValueType.INTEGER) }
        }
    }

    @Test
    fun `MASK on non-string columns is treated as REDACT in both records and descriptors`(): Unit = runTest {
        val nulled = listOf("amount", "vip", "code", "tags", "scores", "size.width")
        val typedName = DatasetName.of("sales", "orders_typed")
        val typed = typedMaskDataset(typedName)
        val storage = InMemoryDatasetStorage().apply {
            put(
                "orders_typed",
                listOf(
                    WowJson.mapper.readTree(
                        """{"tenant_id":"t1","order_id":"o1","note":"secret","amount":12.34,"vip":true,"code":"c1",""" +
                            """"tags":["a"],"scores":[1,2],"contact":{"phone":"555","age":42},""" +
                            """"size":{"unit":"cm","width":3}}""",
                    ) as ObjectNode,
                ),
            )
        }
        val gw = QueryEngine.Builder(Manifest())
            .datasets(QueryDatasets(listOf(typed)), storage)
            .datasetPolicyResolvers(
                listOf(
                    DatasetPolicyResolver { _, _, _ ->
                        DatasetPolicyDecision.of(
                            columnActions = (listOf("note") + nulled + "contact").associateWith { ColumnAction.MASK },
                        )
                    },
                ),
            )
            .build().datasets[typedName]!!
        val row = gw.list(ListQuery(MatchAllFilter), ann).toList().single()
        row["note"].asString().assert().isEqualTo("***")
        (nulled + "contact").filterNot { row.at("/${it.replace('.', '/')}").isNull }.assert().isEmpty()
        row["size"]["unit"].asString().assert().isEqualTo("cm")

        val descriptor = gw.describe(QueryEntry.HTTP, ann)
        val fields = descriptor.fields.associateBy { it.path }
        fields.getValue("note").sensitivity!!.level.assert().isEqualTo(SensitivityLevel.DISPLAY)
        // A child of a masked object is nulled with it, whatever its own type.
        (nulled + listOf("contact", "contact.phone", "contact.age")).forEach { path ->
            val sensitivity = fields.getValue(path).sensitivity!!
            sensitivity.level.assert().describedAs(path).isEqualTo(SensitivityLevel.CONFIDENTIAL)
            sensitivity.mask.assert().describedAs(path).isNull()
        }
        fields.getValue("size.unit").sensitivity.assert().isNull()
    }
}
