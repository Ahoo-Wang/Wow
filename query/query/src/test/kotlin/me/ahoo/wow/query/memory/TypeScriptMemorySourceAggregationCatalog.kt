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

package me.ahoo.wow.query.memory

import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.ACTIVE
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.ALL
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.AMOUNT
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.AggregateCase
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.CREATED_AT
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.CaseSpec
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.KEYWORDS
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.ListCase
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.NAME
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.PROBE_MIXED
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.PROBE_TAGS
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.QUANTITY
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.STATUS
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.allOf
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.keywordOrders
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.numeric
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.orders
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.snapshot
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.tenthAndFifth
import me.ahoo.wow.query.tck.QueryBackendSpec.Companion.DAY
import me.ahoo.wow.query.tck.QueryBackendSpec.Companion.T0
import me.ahoo.wow.spi.snapshot.SnapshotRecord

/** `SnapshotAggregationCases` entries for the shared `memorySource` conformance fixture (#10459). */
internal object TypeScriptMemorySourceAggregationCatalog {
    private const val SRC = "SnapshotAggregationCases"
    private const val OVER = 1.0E308
    private const val TINY = 1.0E-200

    fun addAll(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val ord = records("orders", orders())
        val kw = records("keyword-orders", keywordOrders())
        val tf = records("tenth-and-fifth", tenthAndFifth())
        addSummaryAndGroupCases(cases, records, ord, kw)
        addHavingCases(cases, ord)
        addMetricFilterCase(cases, ord)
        addMixedKindsCases(cases, records)
        addTooManyGroupsCases(cases, records, ord)
        addElementCases(cases, ord)
        addNullHistogramCases(cases, records)
        addDistinctEdgeAndDayCases(cases, records, ord)
        addDecimalAndExpressionCases(cases, records, tf)
        addOverflowAndSubnormalCases(cases, records)
    }

    private fun computed(operator: AggregationExpressionOperator, operand: Double): AggregationExpression =
        AggregationExpression.Binary(
            operator,
            AggregationExpression.Field(AMOUNT),
            AggregationExpression.Constant(operand),
        )

    private fun derivedOverflowQuery(
        operand: DerivedExpression,
        groupBy: List<AggregationGroup> = emptyList(),
    ): AggregationQuery = AggregationQuery(
        filter = ALL,
        groupBy = groupBy,
        metrics = listOf(
            numeric(AggregationFunction.SUM, "total"),
            AggregationMetric.Derived(
                "scaled",
                DerivedExpression.Binary(
                    AggregationExpressionOperator.MULTIPLY,
                    operand,
                    DerivedExpression.Constant(OVER),
                ),
            ),
        ),
    )

    private fun addSummaryAndGroupCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
        ord: String,
        kw: String,
    ) {
        cases += AggregateCase(
            "aggregation/summary-active",
            SRC,
            "aggregation summarizes every record with count, sum, avg, min and max",
            ord,
            AggregationQuery(
                filter = ACTIVE,
                metrics = listOf(
                    AggregationMetric.Count("count"),
                    numeric(AggregationFunction.SUM, "total"),
                    numeric(AggregationFunction.AVG, "average"),
                    numeric(AggregationFunction.MIN, "minimum"),
                    numeric(AggregationFunction.MAX, "maximum"),
                ),
            ),
        )
        cases += AggregateCase(
            "aggregation/empty-summary",
            SRC,
            "aggregation returns one empty summary row",
            ord,
            AggregationQuery(
                filter = AggregateIdFilter("none"),
                metrics = listOf(AggregationMetric.Count("count"), numeric(AggregationFunction.SUM, "total")),
            ),
        )
        cases += AggregateCase(
            "aggregation/terms-in-group-order",
            SRC,
            "aggregation groups by terms in group order",
            ord,
            AggregationQuery(
                filter = ALL,
                groupBy = listOf(AggregationGroup.Terms(STATUS, "status")),
                metrics = listOf(AggregationMetric.Count("count"), numeric(AggregationFunction.SUM, "total")),
            ),
        )
        addArrayAndWidthCases(cases, records, kw)
    }

    private fun addArrayAndWidthCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
        kw: String,
    ) {
        val widths = records(
            "number-widths",
            listOf(
                snapshot("q1", """{"quantity":1}"""),
                snapshot("q2", """{"quantity":1.0}"""),
                snapshot("q3", """{"quantity":2}"""),
            ),
        )
        cases += AggregateCase(
            "aggregation/numbers-by-value",
            SRC,
            "aggregation groups numbers by value, whatever their JSON form",
            widths,
            AggregationQuery(
                filter = ALL,
                groupBy = listOf(AggregationGroup.Terms(QUANTITY, "quantity")),
                metrics = listOf(AggregationMetric.Count("count")),
                sort = listOf(Sort(QueryField("quantity"), Sort.Direction.ASC)),
            ),
        )
        cases += AggregateCase(
            "aggregation/string-array-terms",
            SRC,
            "aggregation groups a string array by each of its values, or refuses it where storage cannot",
            kw,
            AggregationQuery(
                filter = ALL,
                groupBy = listOf(AggregationGroup.Terms(KEYWORDS, "keyword")),
                metrics = listOf(AggregationMetric.Count("count"), numeric(AggregationFunction.SUM, "total")),
            ),
        )
        cases += ListCase(
            "aggregation/string-array-sort",
            SRC,
            "a string array sorts by its least value ascending, or refuses the sort where storage cannot",
            kw,
            ListQuery(
                filter = allOf(AggregateIdsFilter(listOf("o1", "o2", "o6"))),
                sort = listOf(Sort(KEYWORDS, Sort.Direction.ASC), Sort(QueryField("aggregateId"), Sort.Direction.ASC)),
                limit = 100,
            ),
        )
        val arrayNull = records(
            "array-with-null",
            listOf(snapshot("n1", """{"probeTags":[null,"z"]}"""), snapshot("n2", """{"probeTags":["a"]}""")),
        )
        val arrayNullTck = "an array holding a null sorts first ascending, or the sort is refused where storage cannot"
        Sort.Direction.entries.forEach { dir ->
            cases += ListCase(
                "aggregation/array-with-null-sort-${dir.name.lowercase()}",
                SRC,
                arrayNullTck,
                arrayNull,
                ListQuery(allOf(AggregateIdsFilter(listOf("n1", "n2"))), sort = listOf(Sort(PROBE_TAGS, dir)), limit = 100),
            )
        }
    }

    private fun addHavingCases(cases: MutableList<CaseSpec>, ord: String) {
        val statusGroup = listOf(AggregationGroup.Terms(STATUS, "status"))
        cases += AggregateCase(
            "aggregation/top-n-by-metric",
            SRC,
            "aggregation sorts groups by a metric and takes the top N",
            ord,
            AggregationQuery(
                filter = ALL,
                groupBy = statusGroup,
                metrics = listOf(numeric(AggregationFunction.SUM, "total")),
                sort = listOf(Sort(QueryField("total"), Sort.Direction.DESC)),
                limit = 2,
            ),
        )
        cases += AggregateCase(
            "aggregation/having-keeps-matching",
            SRC,
            "aggregation HAVING keeps the matching groups",
            ord,
            AggregationQuery(
                filter = ALL,
                groupBy = statusGroup,
                metrics = listOf(AggregationMetric.Count("count")),
                having = HavingExpression.Condition.of("count", ComparisonOperator.GTE, 2.0),
            ),
        )
        val havingNoneTck = "aggregation HAVING that matches no group returns no row"
        val highHaving = HavingExpression.Condition.of("count", ComparisonOperator.GTE, 10.0)
        val countMetric = listOf(AggregationMetric.Count("count"))
        cases += AggregateCase(
            "aggregation/having-matches-none",
            SRC,
            havingNoneTck,
            ord,
            AggregationQuery(ALL, groupBy = statusGroup, metrics = countMetric, having = highHaving),
        )
        cases += AggregateCase(
            "aggregation/having-empty-input",
            SRC,
            havingNoneTck,
            ord,
            AggregationQuery(AggregateIdFilter("none"), groupBy = statusGroup, metrics = countMetric, having = highHaving),
        )
    }

    private fun addMetricFilterCase(cases: MutableList<CaseSpec>, ord: String) {
        cases += AggregateCase(
            "aggregation/metric-filters",
            SRC,
            "aggregation metric filters count a subset of each group",
            ord,
            AggregationQuery(
                filter = ALL,
                metrics = listOf(
                    AggregationMetric.Count("all"),
                    AggregationMetric.Count("paid", EqualFilter(STATUS, "PAID")),
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(AMOUNT),
                        "paidTotal",
                        InFilter(STATUS, listOf("PAID")),
                    ),
                ),
            ),
        )
    }

    private fun addMixedKindsCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val values = listOf("m1" to "\"text\"", "m2" to "42", "m3" to "7", "m4" to "true", "m5" to null, "m6" to "null")
        val key = records(
            "mixed-kinds",
            values.mapIndexed { index, (id, value) ->
                val mixed = value?.let { ""","probeMixed":$it""" }.orEmpty()
                snapshot(id, """{"name":"$id","createdAt":${T0 + index * DAY}$mixed}""")
            },
        )
        val ids = allOf(AggregateIdsFilter(values.map { it.first }))
        val tck = "groups ordered by a metric of values of several kinds come in the order a list gives them"
        Sort.Direction.entries.forEach { dir ->
            cases += ListCase(
                "aggregation/mixed-kinds-list-${dir.name.lowercase()}",
                SRC,
                tck,
                key,
                ListQuery(ids, sort = listOf(Sort(PROBE_MIXED, dir), Sort(QueryField("aggregateId"), Sort.Direction.ASC)), limit = 100),
            )
            addMixedKindsGroupCases(cases, key, ids, dir, values.size, tck)
        }
    }

    private fun addMixedKindsGroupCases(
        cases: MutableList<CaseSpec>,
        key: String,
        ids: me.ahoo.wow.api.query.FilterExpression,
        dir: Sort.Direction,
        size: Int,
        tck: String,
    ) {
        val groups = listOf(
            "terms" to AggregationGroup.Terms(NAME, "group"),
            "day" to AggregationGroup.DateHistogram(CREATED_AT, "group", AggregationDateUnit.DAY, dense = true),
        )
        val metrics = listOf(
            "any" to AggregationMetric.AnyValue(PROBE_MIXED, "value"),
            "first" to AggregationMetric.First(PROBE_MIXED, "value", CREATED_AT),
            "last" to AggregationMetric.Last(PROBE_MIXED, "value", CREATED_AT),
        )
        groups.forEach { (gLabel, group) ->
            metrics.forEach { (mLabel, metric) ->
                listOf(size, 3).forEach { limit ->
                    cases += AggregateCase(
                        "aggregation/mixed-kinds-$gLabel-$mLabel-${dir.name.lowercase()}-top$limit",
                        SRC,
                        tck,
                        key,
                        AggregationQuery(
                            filter = ids,
                            groupBy = listOf(group),
                            metrics = listOf(metric),
                            sort = listOf(
                                Sort(QueryField("value"), dir),
                                Sort(QueryField("group"), Sort.Direction.ASC),
                            ),
                            limit = limit,
                        ),
                    )
                }
            }
        }
    }

    private fun addTooManyGroupsCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
        ord: String,
    ) {
        val tck = "aggregation without a sort refuses more groups than its limit, and returns every group within it"
        val byStatus = listOf(AggregationGroup.Terms(STATUS, "status"))
        cases += AggregateCase(
            "aggregation/too-many-groups-unsorted-refused",
            SRC,
            tck,
            ord,
            AggregationQuery(ALL, groupBy = byStatus, metrics = listOf(AggregationMetric.Count("count")), limit = 2),
        )
        cases += AggregateCase(
            "aggregation/too-many-groups-within-limit",
            SRC,
            tck,
            ord,
            AggregationQuery(ALL, groupBy = byStatus, metrics = listOf(AggregationMetric.Count("count")), limit = 3),
        )
        val least = 1000
        val many = records(
            "many-groups-101",
            (least..least + AggregationQuery.DEFAULT_LIMIT).map { amount ->
                snapshot("g$amount", """{"name":"n$amount","amount":$amount}""")
            },
        )
        val filter = allOf(GreaterThanOrEqualFilter(AMOUNT, least))
        val wholeFilter = allOf(GreaterThanOrEqualFilter(AMOUNT, least + 1))
        val byName = listOf(AggregationGroup.Terms(NAME, "name"))
        val metrics = listOf(AggregationMetric.Count("count"), numeric(AggregationFunction.SUM, "total"))
        listOf("name", "count", "total").forEach { by ->
            val sort = listOf(Sort(QueryField(by), Sort.Direction.DESC))
            cases += AggregateCase(
                "aggregation/too-many-groups-sorted-no-limit-$by",
                SRC,
                tck,
                many,
                AggregationQuery(filter, groupBy = byName, metrics = metrics, sort = sort),
            )
            cases += AggregateCase(
                "aggregation/too-many-groups-sorted-whole-$by",
                SRC,
                tck,
                many,
                AggregationQuery(wholeFilter, groupBy = byName, metrics = metrics, sort = sort),
            )
            cases += AggregateCase(
                "aggregation/too-many-groups-sorted-top-n-$by",
                SRC,
                tck,
                many,
                AggregationQuery(filter, groupBy = byName, metrics = metrics, sort = sort, limit = AggregationQuery.DEFAULT_LIMIT),
            )
        }
    }

    private fun addElementCases(cases: MutableList<CaseSpec>, ord: String) {
        val lines = listOf(AggregationElement(QueryField("state.lines")))
        cases += AggregateCase(
            "aggregation/elements-sum",
            SRC,
            "aggregation expands elements and sums each element group",
            ord,
            AggregationQuery(
                filter = ALL,
                elements = lines,
                groupBy = listOf(AggregationGroup.Terms(QueryField("sku"), "sku")),
                metrics = listOf(
                    AggregationMetric.Count("lines"),
                    numeric(AggregationFunction.SUM, "quantity", QueryField("quantity")),
                ),
            ),
        )
        cases += AggregateCase(
            "aggregation/elements-root-group",
            SRC,
            "aggregation groups the elements by a field of their root record",
            ord,
            AggregationQuery(
                filter = ALL,
                elements = lines,
                groupBy = listOf(AggregationGroup.Terms(STATUS, "status", scope = AggregationGroupScope.ROOT)),
                metrics = listOf(AggregationMetric.Count("lines")),
            ),
        )
    }

    private fun addNullHistogramCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val histNull = records(
            "histogram-null",
            listOf(
                snapshot("h1", """{"amount":12,"quantity":2}"""),
                snapshot("h2", """{"amount":null,"quantity":1}"""),
                snapshot("h3", """{"quantity":1}"""),
                snapshot("h4", """{"amount":4,"quantity":0}"""),
            ),
        )
        val perUnit = AggregationExpression.Binary(
            AggregationExpressionOperator.DIVIDE,
            AggregationExpression.Field(AMOUNT),
            AggregationExpression.Field(QUANTITY),
        )
        val histNullTck = "a histogram and an expression group put the records without a value in the null group"
        listOf(
            "field-histogram" to AggregationGroup.Histogram(AMOUNT, "key", 10.0),
            "expr-histogram" to AggregationGroup.Histogram(alias = "key", interval = 5.0, expression = perUnit),
            "expr-terms" to AggregationGroup.Terms(alias = "key", expression = perUnit),
        ).forEach { (label, group) ->
            cases += AggregateCase(
                "aggregation/null-$label",
                SRC,
                histNullTck,
                histNull,
                AggregationQuery(
                    filter = ALL,
                    groupBy = listOf(group),
                    metrics = listOf(AggregationMetric.Count("count")),
                    sort = listOf(Sort(QueryField("key"), Sort.Direction.ASC)),
                ),
            )
        }
    }

    private fun addDistinctEdgeAndDayCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
        ord: String,
    ) {
        cases += AggregateCase(
            "aggregation/distinct-count",
            SRC,
            "aggregation counts distinct values",
            ord,
            AggregationQuery(
                filter = ALL,
                metrics = listOf(AggregationMetric.DistinctCount(AggregationExpression.Field(STATUS), "statuses")),
            ),
        )
        val edgeNull = records(
            "first-last-non-null",
            listOf(
                snapshot("e1", """{"name":null,"status":"PAID","createdAt":$T0}"""),
                snapshot("e2", """{"name":"Beta","status":"PAID","createdAt":${T0 + DAY}}"""),
                snapshot("e3", """{"status":"PAID","createdAt":${T0 + 2 * DAY}}"""),
                snapshot("e4", """{"name":null,"status":"NEW","createdAt":$T0}"""),
                snapshot("e5", """{"status":"NEW","createdAt":${T0 + DAY}}"""),
            ),
        )
        cases += AggregateCase(
            "aggregation/first-last-non-null",
            SRC,
            "aggregation FIRST and LAST pick among the records that hold a value",
            edgeNull,
            AggregationQuery(
                filter = ALL,
                groupBy = listOf(AggregationGroup.Terms(STATUS, "status")),
                metrics = listOf(
                    AggregationMetric.First(NAME, "first", CREATED_AT),
                    AggregationMetric.Last(NAME, "last", CREATED_AT),
                ),
                sort = listOf(Sort(QueryField("status"), Sort.Direction.ASC)),
            ),
        )
        cases += AggregateCase(
            "aggregation/epoch-day-histogram",
            SRC,
            "aggregation groups an epoch field by day",
            ord,
            AggregationQuery(
                filter = allOf(GreaterThanOrEqualFilter(CREATED_AT, T0 + DAY)),
                groupBy = listOf(AggregationGroup.DateHistogram(CREATED_AT, "day", AggregationDateUnit.DAY)),
                metrics = listOf(AggregationMetric.Count("count")),
            ),
        )
    }

    private fun addDecimalAndExpressionCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
        tf: String,
    ) {
        cases += AggregateCase(
            "aggregation/plain-decimal-sum-avg-min-max",
            SRC,
            "a plain decimal field's sum, average, least and greatest are in its decimals, or doubles where listed",
            tf,
            AggregationQuery(
                filter = ALL,
                metrics = listOf(
                    numeric(AggregationFunction.SUM, "sum"),
                    numeric(AggregationFunction.AVG, "avg"),
                    numeric(AggregationFunction.MIN, "min"),
                    numeric(AggregationFunction.MAX, "max"),
                ),
            ),
        )
        val threeTenths = records("tenth-fifth-three", tenthAndFifth() + snapshot("threeTenths", """{"amount":0.3}"""))
        val tripled = computed(AggregationExpressionOperator.MULTIPLY, 3.0)
        val tenths = computed(AggregationExpressionOperator.DIVIDE, 0.1)
        val cmpTck = "a computed comparison over a decimal field"
        val byId = listOf(Sort(QueryField("aggregateId"), Sort.Direction.ASC))
        cases += ListCase(
            "aggregation/computed-comparison-gt",
            SRC,
            cmpTck,
            threeTenths,
            ListQuery(allOf(ExpressionFilter(tripled, ComparisonOperator.GT, 0.3)), sort = byId, limit = 100),
        )
        cases += ListCase(
            "aggregation/computed-comparison-lt",
            SRC,
            cmpTck,
            threeTenths,
            ListQuery(allOf(ExpressionFilter(tenths, ComparisonOperator.LT, 3.0)), sort = byId, limit = 100),
        )
        cases += AggregateCase(
            "aggregation/expression-sum-avg-doubles",
            SRC,
            "a sum and an average over an expression are doubles on every backend",
            tf,
            AggregationQuery(
                filter = ALL,
                metrics = listOf(
                    AggregationMetric.Numeric(AggregationFunction.SUM, tripled, "sum"),
                    AggregationMetric.Numeric(AggregationFunction.AVG, tripled, "avg"),
                ),
            ),
        )
    }

    private fun addOverflowAndSubnormalCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val ov = records(
            "overflow-pair",
            listOf(
                snapshot("tenth", """{"status":"A","amount":0.1}"""),
                snapshot("two", """{"status":"A","amount":2}"""),
            ),
        )
        val beyond = computed(AggregationExpressionOperator.MULTIPLY, OVER)
        val under = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            computed(AggregationExpressionOperator.MULTIPLY, TINY),
            AggregationExpression.Constant(TINY),
        )
        val ovTck = "a computed value beyond a double is no value and an underflow 0, or the query is refused where listed"
        val byId = listOf(Sort(QueryField("aggregateId"), Sort.Direction.ASC))
        cases += ListCase(
            "aggregation/computed-overflow-filter",
            SRC,
            ovTck,
            ov,
            ListQuery(allOf(ExpressionFilter(beyond, ComparisonOperator.GT, 0.0)), sort = byId, limit = 100),
        )
        cases += ListCase(
            "aggregation/computed-underflow-filter",
            SRC,
            ovTck,
            ov,
            ListQuery(allOf(ExpressionFilter(under, ComparisonOperator.EQ, 0.0)), sort = byId, limit = 100),
        )
        cases += AggregateCase(
            "aggregation/computed-overflow-sum",
            SRC,
            ovTck,
            ov,
            AggregationQuery(ALL, metrics = listOf(AggregationMetric.Numeric(AggregationFunction.SUM, beyond, "sum"))),
        )
        addDerivedOverflowAndSubnormalCases(cases, ov, ovTck, byId)
    }

    private fun addDerivedOverflowAndSubnormalCases(
        cases: MutableList<CaseSpec>,
        ov: String,
        ovTck: String,
        byId: List<Sort>,
    ) {
        cases += AggregateCase(
            "aggregation/computed-derived-overflow",
            SRC,
            ovTck,
            ov,
            derivedOverflowQuery(DerivedExpression.MetricRef("total")),
        )
        cases += AggregateCase(
            "aggregation/computed-windowed-overflow",
            SRC,
            ovTck,
            ov,
            derivedOverflowQuery(DerivedExpression.Total("total"), listOf(AggregationGroup.Terms(STATUS, "status"))),
        )
        cases += ListCase(
            "aggregation/subnormal-constant",
            SRC,
            "a subnormal constant is computed, or the query refused where listed",
            ov,
            ListQuery(
                allOf(ExpressionFilter(AggregationExpression.Field(AMOUNT), ComparisonOperator.GT, Double.MIN_VALUE)),
                sort = byId,
                limit = 100,
            ),
        )
    }
}
