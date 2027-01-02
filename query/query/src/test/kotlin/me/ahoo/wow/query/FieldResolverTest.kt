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

package me.ahoo.wow.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.IsNotEmptyStringFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryFieldBindingTemplate
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryValueBindings
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.query.schema.arrayFixture
import me.ahoo.wow.query.schema.boundSchemaFixture
import me.ahoo.wow.query.schema.objectFixture
import me.ahoo.wow.query.schema.scalarFixture
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class FieldResolverTest {
    private val schema = boundSchemaFixture(
        objectFixture(
            "aggregateId" to scalarFixture(),
            "tenantId" to scalarFixture(),
            "name" to scalarFixture(),
            "alias" to scalarFixture(),
            "price" to scalarFixture(QueryValueType.INTEGER),
            "orders" to arrayFixture(
                objectFixture(
                    "price" to scalarFixture(QueryValueType.INTEGER),
                    "lines" to arrayFixture(objectFixture("qty" to scalarFixture(QueryValueType.INTEGER))),
                ),
            ),
        ),
    )

    @Test
    fun `one reused field instance resolves separately in each element scope`() {
        val price = QueryField("price")
        val admitted = QueryAdmission.Trusted.count(
            CountQuery(
                AndFilter(
                    listOf(
                        EqualFilter(price, 1),
                        ElementMatchFilter(QueryField("orders"), EqualFilter(price, 1)),
                    ),
                ),
            ),
            schema,
        )
        val (root, element) = (admitted.query.filter as AndFilter).operands
        val rootPrice = admitted.field((root as EqualFilter).field)
        val container = admitted.field((element as ElementMatchFilter).field)
        val predicate = element.predicate as EqualFilter
        val elementPrice = admitted.field(predicate.field)

        (root.field === price).assert().isFalse()
        (root.field === predicate.field).assert().isFalse()
        rootPrice.logicalField.assert().isEqualTo(QueryField("price"))
        rootPrice.physicalField.assert().isEqualTo(QueryField("native.price"))
        rootPrice.physicalParent.assert().isNull()
        rootPrice.relativePhysicalField.assert().isEqualTo(QueryField("native.price"))
        container.capability.assert().isEqualTo(QueryCapability.ELEMENT_SCOPE)
        container.physicalField.assert().isEqualTo(QueryField("native.orders"))
        elementPrice.logicalField.assert().isEqualTo(QueryField("orders.price"))
        elementPrice.capability.assert().isEqualTo(QueryCapability.EXACT_MATCH)
        elementPrice.physicalParent.assert().isEqualTo(QueryField("native.orders"))
        elementPrice.physicalField.assert().isEqualTo(QueryField("native.orders.price"))
        elementPrice.relativePhysicalField.assert().isEqualTo(QueryField("price"))
        elementPrice.elementAncestors.assert().containsExactly(QueryField("orders"))
        admitted.physicalPath(root.field).assert().isEqualTo("native.price")
        admitted.physicalPath(predicate.field).assert().isEqualTo("native.orders.price")
    }

    @Test
    fun `lowered operators resolve each fresh node for its own capability`() {
        val admitted = QueryAdmission.Trusted.count(CountQuery(IsNotEmptyStringFilter(QueryField("name"))), schema)
        val (present, notEmpty) = (admitted.query.filter as AndFilter).operands
        admitted.field((present as IsNotNullFilter).field).capability.assert().isEqualTo(QueryCapability.PRESENCE)
        admitted.field((notEmpty as NotEqualFilter).field).capability.assert().isEqualTo(QueryCapability.EXACT_MATCH)
    }

    @Test
    fun `exists of a field every stream's record holds is true, and not-exists false`() {
        val root = objectFixture(
            "aggregateId" to scalarFixture(),
            "ownerId" to scalarFixture(),
            "access" to objectFixture("region" to scalarFixture()),
            "name" to scalarFixture(),
            "lines" to arrayFixture(objectFixture("ownerId" to scalarFixture())),
            "events" to arrayFixture(objectFixture("name" to scalarFixture())),
        )
        val events = boundSchemaFixture(root, model = QueryModel.EVENTS)
        fun filter(filter: FilterExpression) = QueryAdmission.Trusted.count(CountQuery(filter), events).query.filter
        filter(ExistsFilter(QueryField("ownerId"))).assert().isEqualTo(MatchAllFilter)
        filter(NotExistsFilter(QueryField("ownerId"))).assert().isEqualTo(MatchNoneFilter)
        filter(ExistsFilter(QueryField("access"))).assert().isEqualTo(MatchAllFilter)
        // A path below one, a payload field and an element's field of the same name keep their presence.
        (filter(ExistsFilter(QueryField("access.region"))) is ExistsFilter).assert().isTrue()
        (filter(NotExistsFilter(QueryField("name"))) is NotExistsFilter).assert().isTrue()
        val element = ElementMatchFilter(QueryField("lines"), ExistsFilter(QueryField("ownerId")))
        (filter(element) is ElementMatchFilter).assert().isTrue()
        // The field is checked first, and refused as any other: one the model lacks, one it cannot ask presence of.
        assertThrows<QuerySchemaValidationException> { filter(NotExistsFilter(QueryField("nosuch"))) }
            .violation.assert().isEqualTo(QueryViolation.UnknownField(QueryField("nosuch")))
        val absent =
            boundSchemaFixture(root, model = QueryModel.EVENTS, fieldCapabilities = setOf(QueryCapability.SORT))
        assertThrows<QuerySchemaValidationException> {
            QueryAdmission.Trusted.count(CountQuery(ExistsFilter(QueryField("ownerId"))), absent)
        }
        // A metric filter still names no array field, the events among them, as on `main`.
        val metric = AggregationQuery(
            metrics = listOf(AggregationMetric.Count("c", ExistsFilter(QueryField("events"))))
        )
        assertThrows<QuerySchemaValidationException> { QueryAdmission.Trusted.aggregate(metric, events) }
            .violation.assert().isEqualTo(QueryViolation.MetricFilterArrayField(QueryField("events")))
        // Metric filters on built-in system fields resolve to match-all / match-none on both models (#8033).
        val eventMetric = QueryAdmission.Trusted.aggregate(
            AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Count("ex", ExistsFilter(QueryField("ownerId"))),
                    AggregationMetric.Count("nex", NotExistsFilter(QueryField("access"))),
                ),
            ),
            events,
        )
        eventMetric.query.metrics.map { it.filter }.assert().containsExactly(MatchAllFilter, MatchNoneFilter)
        // The snapshot model folds its built-in system fields alike (#8033), keeping paths below and payload fields.
        val snapshots = boundSchemaFixture(root)
        fun snapFilter(filter: FilterExpression) =
            QueryAdmission.Trusted.count(CountQuery(filter), snapshots).query.filter
        snapFilter(ExistsFilter(QueryField("ownerId"))).assert().isEqualTo(MatchAllFilter)
        snapFilter(NotExistsFilter(QueryField("ownerId"))).assert().isEqualTo(MatchNoneFilter)
        snapFilter(ExistsFilter(QueryField("access"))).assert().isEqualTo(MatchAllFilter)
        (snapFilter(ExistsFilter(QueryField("access.region"))) is ExistsFilter).assert().isTrue()
        (snapFilter(NotExistsFilter(QueryField("name"))) is NotExistsFilter).assert().isTrue()
        val snapMetric = QueryAdmission.Trusted.aggregate(
            AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Count("ex", ExistsFilter(QueryField("ownerId"))),
                    AggregationMetric.Count("nex", NotExistsFilter(QueryField("access"))),
                ),
            ),
            snapshots,
        )
        snapMetric.query.metrics.map { it.filter }.assert().containsExactly(MatchAllFilter, MatchNoneFilter)
    }

    @Test
    fun `system filters resolve by node identity`() {
        val admitted = QueryAdmission.Trusted.count(CountQuery(TenantIdFilter("tenant")), schema)
        val tenant = admitted.systemField(admitted.query.filter)
        tenant.logicalField.assert().isEqualTo(QueryField("tenantId"))
        tenant.physicalField.assert().isEqualTo(QueryField("native.tenantId"))
        admitted.systemPath(admitted.query.filter).assert().isEqualTo("native.tenantId")
        // A node admission did not resolve is a server fault that does not echo the node's values.
        assertThrows<QueryExecutionException> { admitted.systemField(TenantIdFilter("tenant")) }
            .message.assert().isEqualTo("A [TenantIdFilter] node is not a node of this admitted query.")
        assertThrows<QueryExecutionException> { admitted.field(QueryField("tenantId")) }
    }

    @Test
    fun `a resolved field states the facts a backend reads`() {
        val admitted = QueryAdmission.Trusted.count(
            CountQuery(ElementMatchFilter(QueryField("orders"), EqualFilter(QueryField("price"), 1))),
            schema,
        )
        val element = admitted.query.filter as ElementMatchFilter
        admitted.field((element.predicate as EqualFilter).field).run {
            cardinality.assert().isEqualTo(me.ahoo.wow.query.schema.QueryCardinality.SINGLE)
            temporal.assert().isNull()
            physicalScope.assert().isNull()
            storageTypes.assert().isNull()
            responseField.assert().isEqualTo(QueryField("orders.price"))
            toString().assert().isEqualTo(
                "ResolvedField(logical=orders.price, physical=native.orders.price, capability=EXACT_MATCH)"
            )
        }
        admitted.field(element.field).cardinality.assert().isEqualTo(me.ahoo.wow.query.schema.QueryCardinality.MANY)
    }

    @Test
    fun `sort and projection resolve at the root`() {
        val admitted = QueryAdmission.Trusted.list(
            ListQuery(
                filter = GreaterThanFilter(QueryField("price"), 1),
                projection = Projection(include = listOf(QueryField("name"))),
                sort = listOf(Sort(QueryField("name"), Sort.Direction.DESC)),
            ),
            schema,
        )
        val query = admitted.query
        admitted.field(query.sort.single().field).run {
            capability.assert().isEqualTo(QueryCapability.SORT)
            physicalField.assert().isEqualTo(QueryField("native.name"))
        }
        admitted.field(query.projection.include.single()).run {
            capability.assert().isNull()
            physicalField.assert().isEqualTo(QueryField("native.name"))
        }
        admitted.field((query.filter as GreaterThanFilter).field).capability.assert().isEqualTo(QueryCapability.RANGE)
    }

    @Test
    fun `cursor resolves the appended tie-breaker and rejects shared physical fields`() {
        val admitted = QueryAdmission.Trusted.cursor(CursorQuery(filter = MatchAllFilter), schema)
        // The snapshot's unique key: the tenant, then the aggregate id.
        admitted.query.sort.map { it.field }.assert().containsExactly(QueryField("tenantId"), QueryField("aggregateId"))
        val tieBreaker = admitted.query.sort.last()
        admitted.field(tieBreaker.field).run {
            capability.assert().isEqualTo(QueryCapability.CURSOR_SORT)
            physicalField.assert().isEqualTo(QueryField("native.aggregateId"))
        }

        val shared = QueryPathTemplate(listOf(QueryPathSegment.Property("native"), QueryPathSegment.Property("name")))
        val aliased = schema.rebind(listOf(QueryPathSegment.Property("alias"))) { path, _ ->
            QueryValueBindings(
                QueryCapability.entries.associateWith { QueryFieldBindingTemplate(shared, null) },
                shared,
                path,
            )
        }
        assertThrows<QuerySchemaValidationException> {
            QueryAdmission.Trusted.cursor(
                CursorQuery(
                    filter = MatchAllFilter,
                    sort = listOf(
                        Sort(QueryField("name"), Sort.Direction.ASC),
                        Sort(QueryField("alias"), Sort.Direction.ASC)
                    ),
                ),
                aliased,
            )
        }
    }

    @Test
    fun `a field bound outside its physical element container is rejected`() {
        val outside = QueryPathTemplate(listOf(QueryPathSegment.Property("other"), QueryPathSegment.Property("price")))
        val escaped = schema.rebind(
            listOf(QueryPathSegment.Property("orders"), QueryPathSegment.Item, QueryPathSegment.Property("price")),
        ) { path, _ ->
            QueryValueBindings(
                QueryCapability.entries.associateWith { QueryFieldBindingTemplate(outside, null) },
                outside,
                path,
            )
        }
        assertThrows<QuerySchemaValidationException> {
            QueryAdmission.Trusted.count(
                CountQuery(ElementMatchFilter(QueryField("orders"), EqualFilter(QueryField("price"), 1))),
                escaped,
            )
        }
    }

    @Test
    fun `aggregation references resolve under the innermost element scope`() {
        val admitted = QueryAdmission.Trusted.aggregate(
            AggregationQuery(
                filter = EqualFilter(QueryField("name"), "n"),
                elements = listOf(
                    AggregationElement(
                        QueryField("orders"),
                        GreaterThanFilter(QueryField("price"), 0)
                    ),
                    AggregationElement(QueryField("lines")),
                ),
                groupBy = listOf(AggregationGroup.Terms(QueryField("qty"), "qty")),
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Binary(
                            AggregationExpressionOperator.MULTIPLY,
                            AggregationExpression.Field(QueryField("qty")),
                            AggregationExpression.Constant(2.0),
                        ),
                        "total",
                        filter = GreaterThanFilter(QueryField("qty"), 1),
                    ),
                    AggregationMetric.DistinctCount(AggregationExpression.Field(QueryField("qty")), "distinct"),
                    AggregationMetric.AnyValue(QueryField("qty"), "any"),
                ),
            ),
            schema,
        )
        val query = admitted.query
        val (orders, lines) = query.elements
        admitted.field(orders.path).physicalField.assert().isEqualTo(QueryField("native.orders"))
        admitted.field((orders.filter as GreaterThanFilter).field).run {
            logicalField.assert().isEqualTo(QueryField("orders.price"))
            physicalParent.assert().isEqualTo(QueryField("native.orders"))
        }
        admitted.field(lines.path).run {
            logicalField.assert().isEqualTo(QueryField("orders.lines"))
            physicalParent.assert().isEqualTo(QueryField("native.orders"))
            physicalField.assert().isEqualTo(QueryField("native.orders.lines"))
        }
        admitted.field(checkNotNull(query.groupBy.single().field)).run {
            capability.assert().isEqualTo(QueryCapability.AGGREGATE_TERMS)
            physicalField.assert().isEqualTo(QueryField("native.orders.lines.qty"))
        }
        val (total, distinct, any) = query.metrics
        total as AggregationMetric.Numeric
        val left = (total.expression as AggregationExpression.Binary).left as AggregationExpression.Field
        admitted.field(left.field).capability.assert().isEqualTo(QueryCapability.AGGREGATE_NUMERIC)
        admitted.field((total.filter as GreaterThanFilter).field).physicalParent
            .assert().isEqualTo(QueryField("native.orders.lines"))
        distinct as AggregationMetric.DistinctCount
        admitted.field((distinct.expression as AggregationExpression.Field).field).capability
            .assert().isEqualTo(QueryCapability.AGGREGATE_TERMS)
        admitted.field((any as AggregationMetric.AnyValue).field).capability
            .assert().isEqualTo(QueryCapability.AGGREGATE_TERMS)
    }

    @Test
    fun `a storage that cannot sort parallel arrays rejects two independent array sort fields`() {
        val arrays = boundSchemaFixture(
            objectFixture(
                "aggregateId" to scalarFixture(),
                "tags" to arrayFixture(scalarFixture()),
                "codes" to arrayFixture(scalarFixture()),
            ),
        )
        val parallel = QueryModelSchema(
            arrays.model,
            arrays.capabilities,
            arrays.definition,
            arrays.bindings,
            storage = StorageSupport(
                parallelArraySort = SupportMode.NONE,
            ),
        )
        fun sort(vararg fields: String) =
            ListQuery(MatchAllFilter, sort = fields.map { Sort(QueryField(it), Sort.Direction.ASC) })

        QueryAdmission.Trusted.list(sort("tags", "codes"), arrays).query.sort.assert().hasSize(2)
        QueryAdmission.Trusted.list(sort("tags", "aggregateId"), parallel).query.sort.assert().hasSize(2)
        assertThrows<QuerySchemaValidationException> { QueryAdmission.Trusted.list(sort("tags", "codes"), parallel) }
            .violation.assert().isEqualTo(
                QueryViolation.ParallelArraySort(QueryField("codes"), QueryField("tags")),
            )
    }

    @Test
    fun `a storage that cannot compare arrays rejects an array equality operand`() {
        val tags = boundSchemaFixture(
            objectFixture(
                "aggregateId" to scalarFixture(),
                "tags" to arrayFixture(scalarFixture()),
            ),
        )
        val scalarOnly = QueryModelSchema(
            tags.model,
            tags.capabilities,
            tags.definition,
            tags.bindings,
            storage = StorageSupport(
                arrayEquality = SupportMode.NONE,
            ),
        )
        val array = listOf("a", "b")
        val field = QueryField("tags")

        QueryAdmission.Trusted.count(CountQuery(EqualFilter(field, array)), tags).query.filter.assert()
            .isInstanceOf(EqualFilter::class.java)
        QueryAdmission.Trusted.count(CountQuery(EqualFilter(field, "a")), scalarOnly).query.filter.assert()
            .isInstanceOf(EqualFilter::class.java)
        listOf(
            EqualFilter(field, array),
            NotEqualFilter(field, array),
        ).forEach { filter ->
            assertThrows<QuerySchemaValidationException> {
                QueryAdmission.Trusted.count(
                    CountQuery(filter),
                    scalarOnly
                )
            }
                .violation.assert().isEqualTo(QueryViolation.ArrayEquality(field))
        }
    }

    private fun QueryModelSchema.rebind(
        segments: List<QueryPathSegment>,
        bindings: (QueryPathTemplate, QueryValueBindings) -> QueryValueBindings,
    ) = QueryModelSchema(
        model,
        capabilities,
        definition,
        this.bindings.mapValues { (path, current) ->
            if (path.segments == segments) bindings(path, current) else current
        },
    )
}
