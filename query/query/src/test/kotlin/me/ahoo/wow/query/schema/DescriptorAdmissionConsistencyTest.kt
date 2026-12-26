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

package me.ahoo.wow.query.schema

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AfterNowFilter
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BeforeNowFilter
import me.ahoo.wow.api.query.BeforeTodayFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EarlierDaysFilter
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsEmptyStringFilter
import me.ahoo.wow.api.query.IsNotEmptyStringFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LastMonthFilter
import me.ahoo.wow.api.query.LastWeekFilter
import me.ahoo.wow.api.query.LastYearFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NextMonthFilter
import me.ahoo.wow.api.query.NextWeekFilter
import me.ahoo.wow.api.query.NextYearFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.Pagination
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.RecentDaysFilter
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.ThisMonthFilter
import me.ahoo.wow.api.query.ThisWeekFilter
import me.ahoo.wow.api.query.ThisYearFilter
import me.ahoo.wow.api.query.TodayFilter
import me.ahoo.wow.api.query.TomorrowFilter
import me.ahoo.wow.api.query.TotalMode
import me.ahoo.wow.api.query.WindowFunction
import me.ahoo.wow.api.query.YesterdayFilter
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.admission.QueryOperation
import me.ahoo.wow.query.dataset.DatasetQueryModelProfile
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.descriptor.ConstraintDescriptor
import me.ahoo.wow.query.descriptor.FieldDescriptor
import me.ahoo.wow.query.descriptor.QueryModelDescriptor
import me.ahoo.wow.query.descriptor.SemanticMetricDescriptor
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.policy.parts
import me.ahoo.wow.query.spec.OperatorTarget
import me.ahoo.wow.query.spec.ValueRule
import me.ahoo.wow.query.spec.spec
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.util.concurrent.TimeUnit

/**
 * The descriptor is a verifiable contract (§10, §13): every capability it lists is admitted on its own, and every
 * field operator, sort, group and metric it leaves out is rejected. For each schema and entry budget below, each
 * listed or unlisted item becomes a minimal query and is run through the entry gate and admission. Both read the
 * field's compiled capability record and the specs' cost classes, so this guards that they keep reading the same.
 */
class DescriptorAdmissionConsistencyTest {
    private val root = objectFixture(
        "aggregateId" to scalarFixture(),
        "tenantId" to scalarFixture(),
        "deleted" to scalarFixture(QueryValueType.BOOLEAN),
        "lastEventTime" to scalarFixture(QueryValueType.INTEGER, Temporal.Epoch(TimeUnit.MILLISECONDS)),
        "state" to objectFixture(
            "name" to scalarFixture(),
            "count" to scalarFixture(QueryValueType.INTEGER),
            "amount" to scalarFixture(QueryValueType.DECIMAL),
            "active" to scalarFixture(QueryValueType.BOOLEAN),
            "createdAt" to scalarFixture(QueryValueType.INTEGER, Temporal.Epoch(TimeUnit.MILLISECONDS)),
            "tags" to arrayFixture(scalarFixture()),
            "items" to arrayFixture(
                objectFixture(
                    "sku" to scalarFixture(),
                    "qty" to scalarFixture(QueryValueType.INTEGER),
                    "attrs" to mapFixture(scalarFixture()),
                ),
            ),
            // An element scope whose items are a union of objects (a sealed class), as on every storage.
            "shapes" to arrayFixture(
                QueryValueSchema(
                    QueryValueKind.UNION,
                    alternatives = listOf(
                        objectFixture("kind" to scalarFixture(), "radius" to scalarFixture(QueryValueType.INTEGER)),
                        objectFixture("kind" to scalarFixture(), "side" to scalarFixture(QueryValueType.INTEGER)),
                    ),
                ),
            ),
            "phone" to masked(SensitivityLevel.DISPLAY),
            "idCard" to masked(SensitivityLevel.CONFIDENTIAL),
            "attributes" to mapFixture(scalarFixture()),
            "secrets" to mapFixture(masked(SensitivityLevel.CONFIDENTIAL)),
        ),
    )

    /** Compiled through [QueryStorageFacts.compile], so the Catalog's storage-independent rules apply. */
    private val schemas: Map<String, QueryModelSchema> = mapOf(
        "full capabilities" to compiled(boundSchemaFixture(root)),
        "exact match and presence only" to compiled(
            boundSchemaFixture(root, fieldCapabilities = setOf(QueryCapability.PRESENCE, QueryCapability.EXACT_MATCH)),
        ),
        "indexed and unindexed sorts" to compiled(
            boundSchemaFixture(
                root,
                sortIndexed = mapOf(
                    "state.name" to true,
                    "state.count" to false,
                    "state.attributes.{key}" to false,
                ),
            ),
        ),
        "storage without keyset, HAVING, top-N, dense fill, PERCENTILE, DISTINCT_COUNT, FIRST/LAST or root groups" to
            compiled(
                boundSchemaFixture(root),
                StorageSupport(
                    paging = PagingSupport(keyset = SupportMode.NONE),
                    aggregation = AggregationSupport(
                        having = SupportMode.NONE,
                        topN = SupportMode.NONE,
                        denseFill = SupportMode.NONE,
                        percentile = SupportMode.NONE,
                        distinctCount = SupportMode.NONE,
                        firstLast = SupportMode.NONE,
                        rootGroups = SupportMode.NONE,
                    ),
                ),
            ),
    )

    private fun compiled(bound: QueryModelSchema, storage: StorageSupport = StorageSupport.NATIVE): QueryModelSchema =
        QueryStorageFacts(bound.bindings, storage = storage).compile(bound.model, bound.definition)

    private val budgets: Map<String, QueryBudget> = mapOf(
        "HTTP" to QueryBudget.HTTP_DEFAULT,
        "HTTP without expensive operators" to QueryBudget(QueryBudget.HTTP_LABEL, allowExpensiveOperators = false),
        "HTTP without expensive operators or unindexed sorts" to QueryBudget(
            QueryBudget.HTTP_LABEL,
            allowExpensiveOperators = false,
            unindexedSortExpensive = true,
        ),
    )

    /** Every field operator has a sample node here, so a listed operator can never be skipped. */
    @Test
    fun `every field operator has a sample filter`() {
        FilterOperator.entries.filter { it.isFieldOperator() }.forEach { operator ->
            construct(operator, "state.name", setOf(QueryValueType.STRING)).operator.assert().isEqualTo(operator)
        }
    }

    @TestFactory
    fun `listed filter operators are admitted and unlisted ones rejected`(): List<DynamicTest> =
        cases { schema, budget, field ->
            FilterOperator.entries.filter { it.isFieldOperator() }.mapNotNull { operator ->
                val listed = operator in field.filter.operators
                val filter = fieldFilter(operator, field.path, field.scope, field.types, listed)
                    ?: return@mapNotNull null
                Case("${field.path} ${operator.name}", listed) {
                    val query = ListQuery(filter, limit = 1)
                    budget.check(query)
                    QueryAdmission.Trusted.list(query, schema)
                }
            }
        }

    /**
     * A leading sort is admitted when the field lists that paging sort and either `sort-starts-indexed` is absent or
     * the field is not known unindexed (`indexed != false`). Uses entry admission with `TotalMode.NONE` so
     * `count-requires-filter` does not mask the sort check (#10439).
     */
    @TestFactory
    fun `listed sorts are admitted and unlisted ones rejected`(): List<DynamicTest> =
        cases { schema, budget, field ->
            val descriptor = schema.describe(budget, defaultListSize = null)
            val requiresIndexed = descriptor.constraints.any { it.type == ConstraintDescriptor.SORT_STARTS_INDEXED }
            val blockedByIndex = requiresIndexed && field.sort.indexed == false
            val sort = listOf(Sort(QueryField(field.path), Sort.Direction.ASC))
            val admission = entryAdmission(budget)
            val http = QueryCaller(entry = QueryEntry.HTTP)
            listOf(
                Case("${field.path} paged sort", field.sort.paged && !blockedByIndex) {
                    runBlocking {
                        admission.admit(
                            QueryOperation.PAGED,
                            PagedQuery(
                                MatchAllFilter,
                                sort = sort,
                                pagination = Pagination(1, 1),
                                total = TotalMode.NONE,
                            ),
                            http,
                            { schema },
                        )
                    }
                },
                Case("${field.path} cursor sort", field.sort.cursor && !blockedByIndex) {
                    runBlocking {
                        admission.admit(
                            QueryOperation.CURSOR,
                            CursorQuery(MatchAllFilter, sort = sort, size = 1),
                            http,
                            { schema },
                        )
                    }
                },
            )
        }

    /** `nor` is admitted in root, element, and metric filters exactly when `nor-refused` is absent (#10439). */
    @TestFactory
    fun `nor is admitted exactly when nor-refused is absent`(): List<DynamicTest> =
        schemas.flatMap { (schemaName, schema) ->
            budgets.flatMap { (budgetName, budget) ->
                val descriptor = schema.describe(budget, defaultListSize = null)
                val norAllowed = descriptor.constraints.none { it.type == ConstraintDescriptor.NOR_REFUSED }
                val admission = entryAdmission(budget)
                val http = QueryCaller(entry = QueryEntry.HTTP)
                val rootNor = NorFilter(listOf(EqualFilter(QueryField("state.name"), "a")))
                val elementNor = ElementMatchFilter(
                    QueryField("state.items"),
                    NorFilter(listOf(EqualFilter(QueryField("sku"), "a"))),
                )
                listOf(
                    Case("root NOR", norAllowed) {
                        runBlocking {
                            admission.admit(QueryOperation.LIST, ListQuery(rootNor, limit = 1), http, { schema })
                        }
                    },
                    Case("element NOR", norAllowed, items(descriptor)) {
                        runBlocking {
                            admission.admit(QueryOperation.LIST, ListQuery(elementNor, limit = 1), http, { schema })
                        }
                    },
                    Case("metric filter NOR", norAllowed) {
                        runBlocking {
                            admission.admit(
                                QueryOperation.AGGREGATION,
                                AggregationQuery(metrics = listOf(AggregationMetric.Count("c", rootNor))),
                                http,
                                { schema },
                            )
                        }
                    },
                ).filter { it.applies }.map { test("$schemaName, $budgetName", it) }
            }
        }

    /** A dynamic pattern's leading sort obeys `sort-starts-indexed`, while an unindexed second key stays admitted. */
    @TestFactory
    fun `dynamic leading sorts obey sort-starts-indexed and an unindexed second key stays admitted`(): List<DynamicTest> =
        schemas.flatMap { (schemaName, schema) ->
            budgets.flatMap { (budgetName, budget) ->
                val descriptor = schema.describe(budget, defaultListSize = null)
                val requiresIndexed = descriptor.constraints.any { it.type == ConstraintDescriptor.SORT_STARTS_INDEXED }
                val admission = entryAdmission(budget)
                val http = QueryCaller(entry = QueryEntry.HTTP)
                val dynamic = descriptor.dynamic.firstOrNull { it.pattern == "state.attributes.{key}" }
                val count = descriptor.fields.first { it.path == "state.count" }
                val name = descriptor.fields.first { it.path == "state.name" }
                buildList {
                    if (dynamic != null) {
                        val blocked = requiresIndexed && dynamic.sort.indexed == false
                        val sort = listOf(Sort(QueryField("state.attributes.k"), Sort.Direction.ASC))
                        add(
                            Case("state.attributes.k paged sort", dynamic.sort.paged && !blocked) {
                                runBlocking {
                                    admission.admit(
                                        QueryOperation.PAGED,
                                        PagedQuery(
                                            MatchAllFilter,
                                            sort = sort,
                                            pagination = Pagination(1, 1),
                                            total = TotalMode.NONE,
                                        ),
                                        http,
                                        { schema },
                                    )
                                }
                            },
                        )
                    }
                    if (name.sort.paged && count.sort.paged) {
                        val secondKeySort = listOf(
                            Sort(QueryField("state.name"), Sort.Direction.ASC),
                            Sort(QueryField("state.count"), Sort.Direction.ASC),
                        )
                        add(
                            Case("state.name then unindexed state.count", true) {
                                runBlocking {
                                    admission.admit(
                                        QueryOperation.LIST,
                                        ListQuery(MatchAllFilter, sort = secondKeySort, limit = 1),
                                        http,
                                        { schema },
                                    )
                                }
                            },
                        )
                    }
                }.map { test("$schemaName, $budgetName", it) }
            }
        }

    @TestFactory
    fun `listed groups and metrics are admitted and unlisted ones rejected`(): List<DynamicTest> =
        cases { schema, budget, field ->
            if (field.scope != null) return@cases emptyList()
            val aggregate = field.aggregate
            val path = QueryField(field.path)
            val count = AggregationMetric.Count("count")
            val groups = mapOf(
                "terms" to AggregationGroup.Terms(path, "g"),
                "histogram" to AggregationGroup.Histogram(path, "g", interval = 1.0),
                "date-histogram" to AggregationGroup.DateHistogram(path, "g", AggregationDateUnit.DAY),
                "date-part" to AggregationGroup.DatePart(path, "g", AggregationDatePart.HOUR_OF_DAY),
            ).map { (name, group) ->
                Case("${field.path} group $name", aggregate?.groups?.contains(name) == true) {
                    aggregate(AggregationQuery(groupBy = listOf(group), metrics = listOf(count)), schema, budget)
                }
            }
            val input = AggregationExpression.Field(path)
            val metrics = AggregationFunction.entries.map { function ->
                WireNames.of(function) to (aggregate?.functions?.contains(WireNames.of(function)) == true) to
                    AggregationMetric.Numeric(function, input, "m")
            } + listOf(
                "distinct-count" to (aggregate?.distinctCount == true) to AggregationMetric.DistinctCount(input, "m"),
                "percentile" to (aggregate?.percentile == true) to AggregationMetric.Percentile(input, 50.0, "m"),
                "any" to (aggregate?.any == true) to AggregationMetric.Any(path, "m"),
                "first" to (aggregate?.firstLast == true) to AggregationMetric.First(path, "m"),
            )
            groups + metrics.map { (named, metric) ->
                val (name, listed) = named
                Case("${field.path} metric $name", listed) {
                    aggregate(AggregationQuery(metrics = listOf(metric)), schema, budget)
                }
            }
        }

    /**
     * A dynamic pattern lists what a concrete key admits: its operators come from the key's compiled record, so a
     * protected key or one inside an element that grants no scope lists none.
     */
    @TestFactory
    fun `listed dynamic operators are admitted for a concrete key and unlisted ones rejected`(): List<DynamicTest> =
        schemas.flatMap { (schemaName, schema) ->
            budgets.flatMap { (budgetName, budget) ->
                schema.describe(budget, defaultListSize = null).dynamic.flatMap { dynamic ->
                    val path = dynamic.pattern.replace("{key}", "k")
                    val scope = schema.field(QueryField(path))?.elementAncestors?.lastOrNull()?.path
                    FilterOperator.entries.filter { it.isFieldOperator() }.mapNotNull { operator ->
                        val listed = operator in dynamic.filter.operators
                        val filter = fieldFilter(operator, path, scope, dynamic.types, listed) ?: return@mapNotNull null
                        test(
                            "$schemaName, $budgetName",
                            Case("${dynamic.pattern} ${operator.name}", listed) {
                                val query = ListQuery(filter, limit = 1)
                                budget.check(query)
                                QueryAdmission.Trusted.list(query, schema)
                            },
                        )
                    }
                }
            }
        }

    /** An element is listed exactly when `ELEMENT_MATCH` on it is admitted: an array of objects, unions included. */
    @TestFactory
    fun `listed elements are admitted and unlisted arrays rejected`(): List<DynamicTest> =
        cases { schema, budget, field ->
            if (field.kind != QueryValueKind.ARRAY || field.scope != null) return@cases emptyList()
            val descriptor = schema.describe(budget, defaultListSize = null)
            val elements = descriptor.elements.map { it.path }
            val child = descriptor.fields.firstOrNull { it.scope == field.path } ?: return@cases emptyList()
            val predicate = ExistsFilter(QueryField(child.path.removePrefix("${field.path}.")))
            listOf(
                Case("${field.path} element", field.path in elements) {
                    val query = ListQuery(ElementMatchFilter(QueryField(field.path), predicate), limit = 1)
                    budget.check(query)
                    QueryAdmission.Trusted.list(query, schema)
                },
            )
        }

    /**
     * The model-wide analysis features: a metric type, HAVING, a metric sort and a dense DATE_HISTOGRAM are listed
     * exactly when the storage and the entry admit them, on a field whose own capabilities admit the rest of the query.
     */
    @TestFactory
    fun `listed analysis features are admitted and unlisted ones rejected`(): List<DynamicTest> =
        schemas.flatMap { (schemaName, schema) ->
            budgets.flatMap { (budgetName, budget) ->
                val descriptor = schema.describe(budget, defaultListSize = null)
                val analysis = descriptor.analysis
                val aggregates = descriptor.fields.associate { it.path to it.aggregate }
                val numeric = aggregates["state.count"]?.functions?.isNotEmpty() == true
                val grouped = aggregates["state.name"]?.groups?.contains("terms") == true
                val dated = aggregates["state.createdAt"]?.groups?.contains("date-histogram") == true
                val count = AggregationMetric.Count("count")
                val terms = listOf(AggregationGroup.Terms(QueryField("state.name"), "name"))
                val input = AggregationExpression.Field(QueryField("state.count"))
                val day = AggregationGroup.DateHistogram(
                    QueryField("state.createdAt"),
                    "d",
                    AggregationDateUnit.DAY,
                    dense = true,
                )
                val having = HavingExpression.Condition.of("count", ComparisonOperator.GT, 1.0)
                val metricSort = listOf(Sort(QueryField("count"), Sort.Direction.DESC))
                fun admits(query: AggregationQuery): () -> Any = { aggregate(query, schema, budget) }
                val metrics = listOf(
                    "percentile" to AggregationMetric.Percentile(input, 50.0, "m"),
                    "distinct-count" to AggregationMetric.DistinctCount(input, "m"),
                    "first" to AggregationMetric.First(QueryField("state.count"), "m"),
                ).map { (name, metric) ->
                    Case(
                        "metric $name",
                        name in analysis.metrics,
                        numeric,
                        admits(AggregationQuery(metrics = listOf(metric))),
                    )
                }
                val features = listOf(
                    Case(
                        "HAVING on COUNT",
                        "count" in analysis.having.metrics,
                        grouped,
                        admits(AggregationQuery(groupBy = terms, metrics = listOf(count), having = having)),
                    ),
                    Case(
                        "metric sort",
                        analysis.sort.metrics,
                        grouped,
                        admits(AggregationQuery(groupBy = terms, metrics = listOf(count), sort = metricSort)),
                    ),
                    Case(
                        "dense DATE_HISTOGRAM",
                        analysis.dense,
                        dated,
                        admits(AggregationQuery(groupBy = listOf(day), metrics = listOf(count))),
                    ),
                    Case("ROOT group", analysis.rootGroups, grouped && items(descriptor), admits(rootGroupQuery)),
                )
                (metrics + features).filter { it.applies }.map { test("$schemaName, $budgetName", it) }
            }
        }

    /**
     * DERIVED is listed exactly where the entry admits it (an expensive metric, refused without expensive operators);
     * a dense DATE_PART exactly where the field lists the `date-part` group, since the core fills its fixed domain on
     * every storage, whatever `analysis.dense` says of DATE_HISTOGRAM.
     */
    @TestFactory
    fun `a derived metric and a dense date part are listed exactly when admitted`(): List<DynamicTest> =
        schemas.flatMap { (schemaName, schema) ->
            budgets.flatMap { (budgetName, budget) ->
                val descriptor = schema.describe(budget, defaultListSize = null)
                val count = AggregationMetric.Count("count")
                val derived = AggregationMetric.Derived("d", DerivedExpression.MetricRef("count"))
                val hour = AggregationGroup.DatePart(
                    QueryField("state.createdAt"),
                    "h",
                    AggregationDatePart.HOUR_OF_DAY,
                    dense = true,
                )
                val datePart = descriptor.fields.first { it.path == "state.createdAt" }.aggregate?.groups
                    ?.contains("date-part") == true
                listOf(
                    Case("metric derived", "derived" in descriptor.analysis.metrics) {
                        aggregate(AggregationQuery(metrics = listOf(count, derived)), schema, budget)
                    },
                    Case("dense DATE_PART", datePart) {
                        aggregate(AggregationQuery(groupBy = listOf(hour), metrics = listOf(count)), schema, budget)
                    },
                ).map { test("$schemaName, $budgetName", it) }
            }
        }

    /** Dataset KPIs are listed on an entry exactly when the storage and the entry's budget admit them. */
    @TestFactory
    fun `listed dataset metrics are admitted and unlisted ones rejected`(): List<DynamicTest> {
        val kpiDataset = kpiDatasetFixture()
        val kpiRoot = objectFixture(
            "tenantId" to scalarFixture(),
            "aggregateId" to scalarFixture(),
            "name" to scalarFixture(),
            "count" to scalarFixture(QueryValueType.INTEGER),
            "amount" to scalarFixture(QueryValueType.DECIMAL),
            "createdAt" to scalarFixture(QueryValueType.INTEGER, Temporal.Epoch(TimeUnit.MILLISECONDS)),
        )
        val base = boundSchemaFixture(kpiRoot, model = QueryModel.DATASET)
        val profile = DatasetQueryModelProfile(kpiDataset)
        val noTotal = WindowFunction.entries.filterNot { it == WindowFunction.TOTAL }
            .associateWith { SupportMode.RESIDUAL }
        val restricted = StorageSupport(
            aggregation = AggregationSupport(
                percentile = SupportMode.NONE,
                firstLast = SupportMode.NONE,
                windows = noTotal,
            ),
        )
        val datasetSchemas = mapOf(
            "full" to QueryStorageFacts(base.bindings).compile(QueryModel.DATASET, base.definition, profile),
            "restricted" to QueryStorageFacts(base.bindings, storage = restricted)
                .compile(QueryModel.DATASET, base.definition, profile),
        )
        val tight = QueryBudget(QueryBudget.HTTP_LABEL, maxFilterNodes = 2, maxFilterValues = 1)
        val unlimited = QueryBudget(QueryBudget.HTTP_LABEL, maxFilterNodes = 0, maxFilterValues = 0)
        val percentileOnly = QueryStorageFacts(base.bindings, storage = restricted)
            .compile(QueryModel.DATASET, base.definition, DatasetQueryModelProfile(percentileOnlyDatasetFixture()))
        percentileOnly.describe(null, null).metrics.assert().isNull()
        val byAlias = kpiDataset.metrics.map { it.metric }.associateBy { it.alias }
        return datasetSchemas.flatMap { (schemaName, schema) ->
            schema.describe(null, null).metrics.orEmpty().assert().isNotEmpty()
            (budgets + ("tight" to tight) + ("unlimited" to unlimited)).flatMap { (budgetName, budget) ->
                val listed = schema.describe(budget, null).metrics.orEmpty().mapTo(hashSetOf()) { it.name }
                kpiDataset.metrics.map { declared ->
                    val metrics = declared.metric.parts(byAlias).toList().reversed()
                    test(
                        "$schemaName, $budgetName",
                        Case("kpi ${declared.name}", declared.name in listed) {
                            aggregate(AggregationQuery(metrics = metrics, limit = 1), schema, budget)
                        },
                    )
                }
            }
        }
    }

    /** The elements of `state.items` counted by a field of their root record (`AggregationGroup.scope`). */
    private val rootGroupQuery = AggregationQuery(
        elements = listOf(AggregationElement(QueryField("state.items"))),
        groupBy = listOf(AggregationGroup.Terms(QueryField("state.name"), "name", scope = AggregationGroupScope.ROOT)),
        metrics = listOf(AggregationMetric.Count("count")),
    )

    /** Whether `state.items` may be expanded, which the ROOT group case needs. */
    private fun items(descriptor: QueryModelDescriptor): Boolean = descriptor.elements.any { it.path == "state.items" }

    private fun entryAdmission(budget: QueryBudget): QueryAdmission =
        QueryAdmission(AggregateType("sales", "order"), entryPolicy = QueryEntryPolicy(http = budget))

    private fun aggregate(query: AggregationQuery, schema: QueryModelSchema, budget: QueryBudget): Any {
        budget.check(query)
        return QueryAdmission.Trusted.aggregate(query, schema)
    }

    /** One listed or unlisted item as a minimal query; it [applies] where the rest of that query is admissible. */
    private class Case(val name: String, val listed: Boolean, val applies: Boolean = true, val admit: () -> Any)

    private fun cases(build: (QueryModelSchema, QueryBudget, FieldDescriptor) -> List<Case>): List<DynamicTest> =
        schemas.flatMap { (schemaName, schema) ->
            budgets.flatMap { (budgetName, budget) ->
                schema.describe(budget, defaultListSize = null).fields.map { budgetName to it }
            }.flatMap { (budgetName, field) ->
                build(schema, budgets.getValue(budgetName), field).map { test("$schemaName, $budgetName", it) }
            }
        }

    private fun test(context: String, case: Case): DynamicTest =
        DynamicTest.dynamicTest("$context: ${case.name} (${if (case.listed) "listed" else "unlisted"})") {
            val outcome = runCatching { case.admit() }
            if (case.listed) {
                outcome.exceptionOrNull()?.let { throw AssertionError("listed but rejected: ${it.message}", it) }
            } else {
                outcome.isFailure.assert().describedAs("unlisted but admitted").isTrue()
            }
        }

    private fun FilterOperator.isFieldOperator(): Boolean =
        spec.target == OperatorTarget.FIELD && spec.valueRule != ValueRule.ELEMENT_SCOPE

    /**
     * A minimal filter applying [operator] to [absolute], wrapped in the field's element scope. `null` when no
     * well-formed node exists for this pair (an unlisted combination the AST itself cannot express), which counts
     * as rejected; a listed pair must always build.
     */
    private fun fieldFilter(
        operator: FilterOperator,
        absolute: String,
        scope: String?,
        types: Set<QueryValueType>,
        listed: Boolean,
    ): FilterExpression? {
        val path = if (scope == null) absolute else absolute.removePrefix("$scope.")
        // An operator whose node takes only JSON literals cannot carry an object operand: it gets a string instead.
        val node = runCatching { construct(operator, path, types) }.recoverCatching {
            if (types.firstOrNull() != QueryValueType.OBJECT) throw it
            construct(operator, path, setOf(QueryValueType.STRING))
        }
        if (node.isFailure) {
            if (listed) {
                throw AssertionError("cannot build a listed ${operator.name} on $absolute", node.exceptionOrNull())
            }
            return null
        }
        val predicate = node.getOrThrow()
        return if (scope == null) predicate else ElementMatchFilter(QueryField(scope), predicate)
    }

    @Suppress("CyclomaticComplexMethod")
    private fun construct(operator: FilterOperator, path: String, types: Set<QueryValueType>): FilterExpression {
        val field = QueryField(path)
        val value = valueOf(types)
        return when (operator) {
            FilterOperator.EQ -> EqualFilter(field, value)
            FilterOperator.NE -> NotEqualFilter(field, value)
            FilterOperator.GT -> GreaterThanFilter(field, value)
            FilterOperator.GTE -> GreaterThanOrEqualFilter(field, value)
            FilterOperator.LT -> LessThanFilter(field, value)
            FilterOperator.LTE -> LessThanOrEqualFilter(field, value)
            FilterOperator.CONTAINS -> ContainsFilter(field, "a")
            FilterOperator.STARTS_WITH -> StartsWithFilter(field, "a")
            FilterOperator.ENDS_WITH -> EndsWithFilter(field, "a")
            FilterOperator.IN -> InFilter(field, listOf(value))
            FilterOperator.NOT_IN -> NotInFilter(field, listOf(value))
            FilterOperator.BETWEEN -> BetweenFilter(field, value, value)
            FilterOperator.CONTAINS_ALL -> ContainsAllFilter(field, listOf(value))
            FilterOperator.IS_EMPTY -> IsEmptyFilter(field)
            FilterOperator.IS_EMPTY_STRING -> IsEmptyStringFilter(field)
            FilterOperator.IS_NOT_EMPTY_STRING -> IsNotEmptyStringFilter(field)
            FilterOperator.IS_NULL -> IsNullFilter(field)
            FilterOperator.IS_NOT_NULL -> IsNotNullFilter(field)
            FilterOperator.EXISTS -> ExistsFilter(field)
            FilterOperator.NOT_EXISTS -> NotExistsFilter(field)
            FilterOperator.TODAY -> TodayFilter(field)
            FilterOperator.BEFORE_TODAY -> BeforeTodayFilter(field, "00:00")
            FilterOperator.TOMORROW -> TomorrowFilter(field)
            FilterOperator.THIS_WEEK -> ThisWeekFilter(field)
            FilterOperator.NEXT_WEEK -> NextWeekFilter(field)
            FilterOperator.LAST_WEEK -> LastWeekFilter(field)
            FilterOperator.THIS_MONTH -> ThisMonthFilter(field)
            FilterOperator.LAST_MONTH -> LastMonthFilter(field)
            FilterOperator.RECENT_DAYS -> RecentDaysFilter(field, 1)
            FilterOperator.EARLIER_DAYS -> EarlierDaysFilter(field, 1)
            FilterOperator.YESTERDAY -> YesterdayFilter(field)
            FilterOperator.NEXT_MONTH -> NextMonthFilter(field)
            FilterOperator.LAST_YEAR -> LastYearFilter(field)
            FilterOperator.THIS_YEAR -> ThisYearFilter(field)
            FilterOperator.NEXT_YEAR -> NextYearFilter(field)
            FilterOperator.BEFORE_NOW -> BeforeNowFilter(field, "PT1H")
            FilterOperator.AFTER_NOW -> AfterNowFilter(field, "PT1H")
            else -> error("No sample filter for [$operator].")
        }
    }

    /**
     * A value of the field's first type. An object-valued field gets an object, a runtime value an in-process caller
     * may pass to EQ and NE: admission rejects every domain operator on it, as the descriptor lists none.
     */
    private fun valueOf(types: Set<QueryValueType>): Any = when (types.firstOrNull()) {
        QueryValueType.INTEGER -> 1
        QueryValueType.DECIMAL -> 1.5
        QueryValueType.BOOLEAN -> true
        QueryValueType.OBJECT -> ObjectOperand("a")
        else -> "a"
    }

    private fun masked(level: SensitivityLevel) = QueryValueSchema(
        QueryValueKind.SCALAR,
        valueTypes = setOf(QueryValueType.STRING),
        nullable = false,
        maskRule = MaskRule(level),
    )

    /** A runtime value that serializes as a JSON object. */
    private data class ObjectOperand(val a: String)
}

private fun kpiDatasetFixture(): QueryDataset {
    val amount = AggregationExpression.Field(QueryField("amount"))
    val gross = AggregationExpression.Binary(
        AggregationExpressionOperator.MULTIPLY,
        AggregationExpression.Field(QueryField("count")),
        amount,
    )
    val rev = DerivedExpression.MetricRef("revenue")
    val eqPaid = EqualFilter(QueryField("name"), "paid")
    val metrics = listOf(
        AggregationMetric.Count("orders"),
        AggregationMetric.Numeric(AggregationFunction.SUM, amount, "revenue"),
        AggregationMetric.Numeric(AggregationFunction.SUM, gross, "gross"),
        AggregationMetric.Percentile(amount, 95.0, "p95"),
        AggregationMetric.First(QueryField("amount"), "firstAmount"),
        AggregationMetric.Count("paid", eqPaid),
        AggregationMetric.Count("vip", ContainsFilter(QueryField("name"), "vip")),
        AggregationMetric.Count("two", InFilter(QueryField("name"), listOf("a", "b"))),
        AggregationMetric.Count("deep", AndFilter(listOf(eqPaid, EqualFilter(QueryField("count"), 1)))),
        AggregationMetric.Derived(
            "aov",
            DerivedExpression.Binary(AggregationExpressionOperator.DIVIDE, rev, DerivedExpression.MetricRef("orders")),
        ),
        AggregationMetric.Derived(
            "share",
            DerivedExpression.Binary(AggregationExpressionOperator.DIVIDE, rev, DerivedExpression.Total("revenue")),
        ),
        AggregationMetric.Derived(
            "p95Ratio",
            DerivedExpression.Binary(AggregationExpressionOperator.DIVIDE, DerivedExpression.MetricRef("p95"), rev),
        ),
    )
    return QueryDataset.of(AggregateType("sales", "kpis")) {
        tenant("tenantId")
        identity("aggregateId")
        eventTime("createdAt")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding("kpis"))
        listOf("tenantId", "aggregateId", "name").forEach { field(it) { types(QueryValueType.STRING) } }
        field("count") { types(QueryValueType.INTEGER) }
        field("amount") { types(QueryValueType.DECIMAL) }
        field("createdAt") {
            types(QueryValueType.INTEGER)
            temporalEpoch()
        }
        metrics.forEach { metric(SemanticMetricDescriptor.of(it.alias, it)) }
    }
}

private fun percentileOnlyDatasetFixture(): QueryDataset = QueryDataset.of(AggregateType("sales", "p95-only")) {
    tenant("tenantId")
    identity("aggregateId")
    lineage(QueryDatasetLineage.NONE)
    storage(InMemoryDatasetStorage.binding("p95-only"))
    listOf("tenantId", "aggregateId").forEach { field(it) { types(QueryValueType.STRING) } }
    field("amount") { types(QueryValueType.DECIMAL) }
    val p95 = AggregationMetric.Percentile(AggregationExpression.Field(QueryField("amount")), 95.0, "p95")
    metric(SemanticMetricDescriptor.of(p95.alias, p95))
}
