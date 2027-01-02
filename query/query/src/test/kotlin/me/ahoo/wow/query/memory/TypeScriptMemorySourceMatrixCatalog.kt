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
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RunningFunction
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.ALL
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.AMOUNT
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.AggregateCase
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.CaseSpec
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.NAME
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.QUANTITY
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.STATUS
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.allOf
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.numeric
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.snapshot
import me.ahoo.wow.spi.snapshot.SnapshotRecord

/** `SnapshotMatrixCases` (ties, elements, histograms, HAVING) entries for #10459. */
internal object TypeScriptMemorySourceMatrixCatalog {
    private const val SRC = "SnapshotMatrixCases"
    private const val TWO_POW_53 = 9.007199254740992E15
    private const val ONE_THIRD = 0.3333333333333333
    private const val FOUR_THIRDS = 1.3333333333333333
    private val LINES = listOf(AggregationElement(QueryField("state.lines")))
    private val COUNT_N = AggregationMetric.Count("n")
    private val STATUS_GROUP = listOf(AggregationGroup.Terms(STATUS, "status"))

    fun addAll(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        addElementExpansionCases(cases, records)
        addNullGroupCases(cases, records)
        addTieCases(cases, records)
        addDecimalHistogramCases(cases, records)
        addHavingExactnessCases(cases, records)
        addHavingSpreadAndDecimalOperandCases(cases, records)
    }

    private fun addElementExpansionCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val elemRecs = records(
            "matrix-element-expansion",
            listOf(
                snapshot("a", """{"name":"A","lines":[{"sku":"A","price":1,"quantity":1}]}"""),
                snapshot("b", """{"name":"B","lines":[null]}"""),
                snapshot("f", """{"name":"F","lines":[7,{"sku":"F","price":2,"quantity":1}]}"""),
            ),
        )
        val tck = "matrix - element expansion over a null and a scalar element"
        cases += AggregateCase(
            "matrix/element-expansion-terms",
            SRC,
            tck,
            elemRecs,
            AggregationQuery(ALL, elements = LINES, groupBy = listOf(AggregationGroup.Terms(QueryField("sku"), "sku")), metrics = listOf(COUNT_N)),
        )
        cases += AggregateCase(
            "matrix/element-expansion-count",
            SRC,
            tck,
            elemRecs,
            AggregationQuery(ALL, elements = LINES, metrics = listOf(COUNT_N)),
        )
    }

    private fun addNullGroupCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val recs = records(
            "matrix-null-group",
            listOf(
                snapshot("n1", """{"name":"N1","lines":[{"sku":"A","price":12},{"price":3}]}"""),
                snapshot("n2", """{"name":"N2","status":null,"lines":[{"sku":"A"},{"sku":"B","price":4}]}"""),
                snapshot("n3", """{"name":"N3","lines":[{"price":25}]}"""),
                snapshot("n4", """{"name":"N4","status":"NEW","lines":[]}"""),
                snapshot("n5", """{"name":"N5","status":"NEW","lines":[{"sku":"B","price":7}]}"""),
                snapshot("n6", """{"name":"N6","status":"PAID"}"""),
            ),
        )
        val rootStatus = AggregationGroup.Terms(STATUS, "status", scope = AggregationGroupScope.ROOT)
        val tckTop = "matrix - the null group of a top-N by count and of element groups under a root group"
        Sort.Direction.entries.forEach { dir ->
            cases += AggregateCase(
                "matrix/null-group-top-${dir.name.lowercase()}",
                SRC,
                tckTop,
                recs,
                AggregationQuery(ALL, groupBy = STATUS_GROUP, metrics = listOf(COUNT_N), sort = listOf(Sort(QueryField("n"), dir)), limit = 2),
            )
        }
        listOf(
            "terms" to AggregationGroup.Terms(QueryField("sku"), "sku"),
            "histogram" to AggregationGroup.Histogram(QueryField("price"), "bucket", 10.0),
        ).forEach { (label, group) ->
            cases += AggregateCase(
                "matrix/null-group-inner-$label",
                SRC,
                tckTop,
                recs,
                AggregationQuery(
                    filter = ALL,
                    elements = LINES,
                    groupBy = listOf(rootStatus, group),
                    metrics = listOf(COUNT_N),
                    sort = listOf(
                        Sort(QueryField("status"), Sort.Direction.ASC),
                        Sort(QueryField(group.alias), Sort.Direction.ASC),
                    ),
                ),
            )
        }
        addNullGroupDerivedCases(cases, recs, rootStatus)
    }

    private fun addNullGroupDerivedCases(
        cases: MutableList<CaseSpec>,
        recs: String,
        rootStatus: AggregationGroup,
    ) {
        val doubled = AggregationMetric.Derived(
            "d",
            DerivedExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                DerivedExpression.MetricRef("n"),
                DerivedExpression.Constant(2.0),
            ),
        )
        val tck = "matrix - the null group under a derived metric, and of two element groups in descending order"
        cases += AggregateCase(
            "matrix/null-group-derived-top",
            SRC,
            tck,
            recs,
            AggregationQuery(
                filter = ALL,
                groupBy = STATUS_GROUP,
                metrics = listOf(COUNT_N, doubled),
                sort = listOf(Sort(QueryField("n"), Sort.Direction.DESC)),
                limit = 2,
            ),
        )
        cases += AggregateCase(
            "matrix/null-group-derived-inner-desc",
            SRC,
            tck,
            recs,
            AggregationQuery(
                filter = ALL,
                elements = LINES,
                groupBy = listOf(
                    rootStatus,
                    AggregationGroup.Terms(QueryField("sku"), "sku"),
                    AggregationGroup.Histogram(QueryField("price"), "bucket", 10.0),
                ),
                metrics = listOf(COUNT_N, doubled),
                sort = listOf("status", "sku", "bucket").map { Sort(QueryField(it), Sort.Direction.DESC) },
            ),
        )
    }

    private fun addTieCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val tiesRecs = records(
            "matrix-ties-by-key",
            listOf(
                snapshot("c", """{"name":"A","status":"S3","quantity":5}"""),
                snapshot("e", """{"name":"E","quantity":5}"""),
                snapshot("b", """{"name":"Z","status":"S2","quantity":5}"""),
                snapshot("a", """{"name":"N","status":"S1","quantity":5}""", tenantId = "tenant2"),
                snapshot("a", """{"name":"M","status":"S0","quantity":5}"""),
                snapshot("d", """{"name":"A","status":"S4","quantity":5}"""),
                snapshot("d", """{"name":"A","status":"S5","quantity":5}""", tenantId = "tenant2"),
                snapshot("0", """{"name":null,"quantity":5}"""),
            ),
        )
        cases += AggregateCase(
            "matrix/ties-by-key",
            SRC,
            "matrix - ANY, FIRST and LAST answer a tie by the record's key, the aggregate id first",
            tiesRecs,
            AggregationQuery(
                filter = ALL,
                metrics = listOf(
                    AggregationMetric.AnyValue(NAME, "any"),
                    AggregationMetric.First(STATUS, "first", orderBy = QUANTITY),
                    AggregationMetric.Last(STATUS, "last", orderBy = QUANTITY),
                ),
            ),
        )
        addElementTieCases(cases, records)
    }

    private fun addElementTieCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val anyElemRecs = records(
            "matrix-any-in-elements",
            listOf(
                snapshot("c", """{"name":"C","lines":[{"sku":"P","price":1},{"sku":"P","price":1}]}"""),
                snapshot("a", """{"name":"A","lines":[{"sku":"Q","price":1}]}"""),
            ),
        )
        cases += AggregateCase(
            "matrix/any-in-elements",
            SRC,
            "matrix - ANY inside elements is the first element by the record's key",
            anyElemRecs,
            AggregationQuery(ALL, elements = LINES, metrics = listOf(AggregationMetric.AnyValue(QueryField("sku"), "any"))),
        )
        val elemTiesRecs = records(
            "matrix-element-ties",
            listOf(
                snapshot("c", """{"name":"C","lines":[{"sku":"P","price":1}]}"""),
                snapshot("a", """{"name":"A","lines":[{"sku":"Q","price":1}]}"""),
            ),
        )
        cases += AggregateCase(
            "matrix/edge-ties-in-elements",
            SRC,
            "matrix - FIRST and LAST inside elements answer a tie by the record's key",
            elemTiesRecs,
            AggregationQuery(
                filter = ALL,
                elements = LINES,
                metrics = listOf(
                    AggregationMetric.First(QueryField("sku"), "first", orderBy = QueryField("price")),
                    AggregationMetric.Last(QueryField("sku"), "last", orderBy = QueryField("price")),
                ),
            ),
        )
    }

    private fun addDecimalHistogramCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val histRecs = records(
            "matrix-decimal-histogram",
            listOf(
                snapshot("a", """{"name":"A","amount":10.50}"""),
                snapshot("b", """{"name":"B","amount":0.3}"""),
                snapshot("c", """{"name":"C","quantity":7}"""),
                snapshot("d", """{"name":"D","quantity":1}"""),
                snapshot("e", """{"name":"E","amount":29.9999999999999999}"""),
            ),
        )
        val histTck = "matrix - a histogram over a decimal field at a fractional interval"
        listOf(
            "amount-0.07" to AggregationGroup.Histogram(AMOUNT, "bucket", 0.07),
            "amount-0.1" to AggregationGroup.Histogram(AMOUNT, "bucket", 0.1),
            "amount-3.0" to AggregationGroup.Histogram(AMOUNT, "bucket", 3.0),
            "quantity-0.07" to AggregationGroup.Histogram(QUANTITY, "bucket", 0.07),
            "expression-0.07" to AggregationGroup.Histogram(
                alias = "bucket",
                interval = 0.07,
                expression = AggregationExpression.Field(AMOUNT),
            ),
        ).forEach { (label, group) ->
            cases += AggregateCase(
                "matrix/decimal-histogram-$label",
                SRC,
                histTck,
                histRecs,
                AggregationQuery(ALL, groupBy = listOf(group), metrics = listOf(COUNT_N)),
            )
        }
    }

    private fun addHavingExactnessCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val recs = records(
            "matrix-having-exactness",
            listOf(
                snapshot("a", """{"name":"A","status":"BIG","quantity":9007199254740993,"amount":1}"""),
                snapshot("b", """{"name":"B","status":"THIRD","quantity":1,"amount":1}"""),
                snapshot("c", """{"name":"C","status":"THIRD","quantity":1,"amount":0}"""),
                snapshot("d", """{"name":"D","status":"THIRD","quantity":1,"amount":0}"""),
                snapshot("e", """{"name":"E","status":"TENTH","quantity":1,"amount":0.1}"""),
                snapshot("f", """{"name":"F","status":"FIFTH","quantity":1,"amount":0.2}"""),
                snapshot("g", """{"name":"G","status":"FOUR_THIRDS","quantity":1,"amount":1}"""),
                snapshot("h", """{"name":"H","status":"FOUR_THIRDS","quantity":1,"amount":1}"""),
                snapshot("i", """{"name":"I","status":"FOUR_THIRDS","quantity":1,"amount":2}"""),
            ),
        )
        val tck = "matrix - a HAVING at a sum past 2^53 and at a decimal boundary"
        val avg = listOf(numeric(AggregationFunction.AVG, "mean"))
        cases += AggregateCase(
            "matrix/having-exactness-past-double",
            SRC,
            tck,
            recs,
            AggregationQuery(ALL, groupBy = STATUS_GROUP, metrics = listOf(numeric(AggregationFunction.SUM, "total", QUANTITY)), having = HavingExpression.Condition.of("total", ComparisonOperator.GT, TWO_POW_53)),
        )
        cases += AggregateCase(
            "matrix/having-exactness-one-third-eq",
            SRC,
            tck,
            recs,
            AggregationQuery(ALL, groupBy = STATUS_GROUP, metrics = avg, having = HavingExpression.Condition.of("mean", ComparisonOperator.EQ, ONE_THIRD)),
        )
        cases += AggregateCase(
            "matrix/having-exactness-four-thirds-eq",
            SRC,
            tck,
            recs,
            AggregationQuery(ALL, groupBy = STATUS_GROUP, metrics = avg, having = HavingExpression.Condition.of("mean", ComparisonOperator.EQ, FOUR_THIRDS)),
        )
        cases += AggregateCase(
            "matrix/having-exactness-four-thirds-gt",
            SRC,
            tck,
            recs,
            AggregationQuery(ALL, groupBy = STATUS_GROUP, metrics = avg, having = HavingExpression.Condition.of("mean", ComparisonOperator.GT, FOUR_THIRDS)),
        )
        addHavingDerivedAndWindowCases(cases, recs, tck)
    }

    private fun addHavingDerivedAndWindowCases(cases: MutableList<CaseSpec>, recs: String, tck: String) {
        cases += AggregateCase(
            "matrix/having-exactness-derived-tripled",
            SRC,
            tck,
            recs,
            AggregationQuery(
                filter = ALL,
                groupBy = STATUS_GROUP,
                metrics = listOf(
                    numeric(AggregationFunction.AVG, "mean"),
                    AggregationMetric.Derived(
                        "d",
                        DerivedExpression.Binary(
                            AggregationExpressionOperator.MULTIPLY,
                            DerivedExpression.MetricRef("mean"),
                            DerivedExpression.Constant(3.0),
                        ),
                    ),
                ),
                having = HavingExpression.Condition.of("d", ComparisonOperator.GTE, 1.0),
            ),
        )
        cases += AggregateCase(
            "matrix/having-exactness-windows",
            SRC,
            tck,
            recs,
            AggregationQuery(
                filter = allOf(InFilter(STATUS, listOf("TENTH", "FIFTH"))),
                groupBy = STATUS_GROUP,
                metrics = listOf(
                    numeric(AggregationFunction.SUM, "sum"),
                    numeric(AggregationFunction.AVG, "mean"),
                    AggregationMetric.Derived("total", DerivedExpression.Total("sum")),
                    AggregationMetric.Derived(
                        "running",
                        DerivedExpression.Running(
                            "mean",
                            Sort(QueryField("status"), Sort.Direction.ASC),
                            function = RunningFunction.AVG,
                        ),
                    ),
                ),
                having = HavingExpression.Condition.of("total", ComparisonOperator.EQ, 0.30000000000000004),
            ),
        )
    }

    private fun addHavingSpreadAndDecimalOperandCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val spreadRecs = records(
            "matrix-having-spread",
            listOf(
                snapshot("a", """{"name":"A","status":"BIG","quantity":9007199254740993}"""),
                snapshot("b", """{"name":"B","status":"PAIR","quantity":9007199254740992}"""),
                snapshot("c", """{"name":"C","status":"PAIR","quantity":9007199254740993}"""),
                snapshot("d", """{"name":"D","status":"SPREAD","quantity":1}"""),
                snapshot("e", """{"name":"E","status":"SPREAD","quantity":3}"""),
            ),
        )
        val spreadTck = "matrix - a HAVING on percentile, variance and stddev compares in doubles"
        val qtyExpr = AggregationExpression.Field(QUANTITY)
        listOf(
            "percentile-gt" to AggregationQuery(ALL, groupBy = STATUS_GROUP, metrics = listOf(AggregationMetric.Percentile(qtyExpr, 50.0, "p")), having = HavingExpression.Condition.of("p", ComparisonOperator.GT, TWO_POW_53)),
            "percentile-eq" to AggregationQuery(ALL, groupBy = STATUS_GROUP, metrics = listOf(AggregationMetric.Percentile(qtyExpr, 50.0, "p")), having = HavingExpression.Condition.of("p", ComparisonOperator.EQ, TWO_POW_53)),
            "percentile-unfiltered" to AggregationQuery(ALL, groupBy = STATUS_GROUP, metrics = listOf(AggregationMetric.Percentile(qtyExpr, 50.0, "p"))),
            "variance-gt" to AggregationQuery(ALL, groupBy = STATUS_GROUP, metrics = listOf(AggregationMetric.Numeric(AggregationFunction.VARIANCE, qtyExpr, "v")), having = HavingExpression.Condition.of("v", ComparisonOperator.GT, 0.0)),
            "stddev-gt" to AggregationQuery(ALL, groupBy = STATUS_GROUP, metrics = listOf(AggregationMetric.Numeric(AggregationFunction.STDDEV, qtyExpr, "sd")), having = HavingExpression.Condition.of("sd", ComparisonOperator.GT, 0.0)),
        ).forEach { (label, query) ->
            cases += AggregateCase("matrix/having-spread-$label", SRC, spreadTck, spreadRecs, query)
        }

        val decOpRecs = records(
            "matrix-having-decimal-operand",
            listOf(
                snapshot("e", """{"name":"E","status":"TENTH","quantity":1,"amount":0.1}"""),
                snapshot("f", """{"name":"F","status":"FIFTH","quantity":1,"amount":0.2}"""),
            ),
        )
        val decOpTck = "matrix - a HAVING at a sum equal to a decimal operand"
        listOf(ComparisonOperator.EQ, ComparisonOperator.GT).forEach { op ->
            cases += AggregateCase(
                "matrix/having-decimal-operand-${op.name.lowercase()}",
                SRC,
                decOpTck,
                decOpRecs,
                AggregationQuery(ALL, groupBy = STATUS_GROUP, metrics = listOf(numeric(AggregationFunction.SUM, "total")), having = HavingExpression.Condition.of("total", op, 0.1)),
            )
        }
    }
}
