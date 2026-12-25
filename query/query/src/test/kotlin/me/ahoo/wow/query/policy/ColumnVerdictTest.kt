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

@file:OptIn(InternalWowApi::class)

package me.ahoo.wow.query.policy

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AfterNowFilter
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BeforeNowFilter
import me.ahoo.wow.api.query.BeforeTodayFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.EarlierDaysFilter
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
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
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NextMonthFilter
import me.ahoo.wow.api.query.NextWeekFilter
import me.ahoo.wow.api.query.NextYearFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.RecentDaysFilter
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.query.ThisMonthFilter
import me.ahoo.wow.api.query.ThisWeekFilter
import me.ahoo.wow.api.query.ThisYearFilter
import me.ahoo.wow.api.query.TodayFilter
import me.ahoo.wow.api.query.TomorrowFilter
import me.ahoo.wow.api.query.YesterdayFilter
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.QueryFieldDeclaration
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.ObjectNode

/**
 * Verifies the [ColumnVerdict] lattice laws, non-text dynamic masking (`Nulled`), `CONFIDENTIAL` static floor
 * preservation, descriptor `ETag` isolation, and exhaustive coverage of every position a column can be named in.
 */
class ColumnVerdictTest {
    private val allVerdicts: List<ColumnVerdict> = buildList {
        for (comparable in listOf(true, false)) {
            for (shown in ColumnVerdict.Shown.entries) {
                add(ColumnVerdict(comparable, shown))
            }
        }
    }

    @Test
    fun `ColumnVerdict join satisfies commutativity, associativity, idempotence, identity, absorption, and monotonicity`() {
        for (a in allVerdicts) {
            // Identity and absorption
            (a join ColumnVerdict.PLAIN).assert().isEqualTo(a)
            (ColumnVerdict.PLAIN join a).assert().isEqualTo(a)
            (a join ColumnVerdict.ABSENT).assert().isEqualTo(ColumnVerdict.ABSENT)
            (ColumnVerdict.ABSENT join a).assert().isEqualTo(ColumnVerdict.ABSENT)
            // Idempotence
            (a join a).assert().isEqualTo(a)

            for (b in allVerdicts) {
                val joined = a join b
                // Commutativity
                joined.assert().isEqualTo(b join a)
                // Monotonicity: never looser than either operand
                if (!a.comparable || !b.comparable) joined.comparable.assert().isFalse()
                (joined.shown.rank >= a.shown.rank).assert().isTrue()
                (joined.shown.rank >= b.shown.rank).assert().isTrue()

                for (c in allVerdicts) {
                    // Associativity
                    ((a join b) join c).assert().isEqualTo(a join (b join c))
                }
            }
        }
    }

    @Test
    fun `static CONFIDENTIAL floor holds even under revealsDisplay and dynamic ALLOW`() {
        ColumnVerdict.fromStatic(
            SensitivityLevel.CONFIDENTIAL,
            displayComparable = true,
            revealsDisplay = true,
        ).assert().isEqualTo(ColumnVerdict.MASKED)
        ColumnVerdict.fromStatic(
            SensitivityLevel.CONFIDENTIAL,
            displayComparable = true,
            revealsDisplay = true,
            redacted = true,
        ).assert().isEqualTo(ColumnVerdict.NULLED)
        ColumnVerdict.fromStatic(
            SensitivityLevel.DISPLAY,
            displayComparable = false,
            revealsDisplay = true,
        ).assert().isEqualTo(ColumnVerdict.PLAIN)
        ColumnVerdict.fromStatic(
            SensitivityLevel.DISPLAY,
            displayComparable = true,
            revealsDisplay = false,
            redacted = true,
        ).assert().isEqualTo(ColumnVerdict(comparable = true, shown = ColumnVerdict.Shown.NULLED))
        ColumnVerdict.fromStatic(null).assert().isEqualTo(ColumnVerdict.PLAIN)
        ColumnVerdict.fromStatic(SensitivityLevel.DISPLAY).assert().isEqualTo(ColumnVerdict.MASKED)
        ColumnVerdict.fromDynamic(ColumnAction.MASK, textValued = true).assert().isEqualTo(ColumnVerdict.MASKED)
        ColumnVerdict.fromDynamic(ColumnAction.MASK, textValued = false).assert().isEqualTo(ColumnVerdict.NULLED)

        val ds = typedDataset()
        EffectiveDataset.unrestricted(ds).verdictOf("amount").assert().isEqualTo(ColumnVerdict.PLAIN)
        val effective = EffectiveDataset.of(
            ds,
            DatasetPolicyDecision.of(columnActions = mapOf("secret" to ColumnAction.ALLOW)),
        )
        effective.verdictOf("secret").assert().isEqualTo(ColumnVerdict.MASKED)
        effective.verdictOf("name").assert().isEqualTo(ColumnVerdict.PLAIN)
        assertThrows<ReadDeniedException> {
            effective.validateQuery(ListQuery(EqualFilter(QueryField("secret"), "x")))
        }
    }

    @Test
    fun `isTextValued and fieldDeclarationOf handle nested properties, maps, unions, and absent paths`() {
        val base = QueryDataset.of(AggregateType("analytics", "shapes")) {
            tenant("tenant_id")
            lineage(QueryDatasetLineage.NONE)
            storage(InMemoryDatasetStorage.binding("shapes"))
            field("tenant_id") { types(QueryValueType.STRING) }
            field("scalar_str") {
                kind(QueryValueKind.SCALAR)
                types(QueryValueType.STRING)
            }
            field("map_field") { values { types(QueryValueType.STRING) } }
        }
        val strDecl = QueryFieldDeclaration(valueTypes = DeclarationValue.Set(setOf(QueryValueType.STRING)))
        val intDecl = QueryFieldDeclaration(valueTypes = DeclarationValue.Set(setOf(QueryValueType.INTEGER)))
        val extraFields = mapOf(
            QueryField("union_text") to QueryFieldDeclaration(alternatives = DeclarationValue.Set(listOf(strDecl, strDecl))),
            QueryField("union_mixed") to QueryFieldDeclaration(alternatives = DeclarationValue.Set(listOf(strDecl, intDecl))),
            QueryField("union_obj") to QueryFieldDeclaration(
                alternatives = DeclarationValue.Set(
                    listOf(
                        QueryFieldDeclaration(properties = DeclarationValue.Set(mapOf("code" to strDecl))),
                        QueryFieldDeclaration(properties = DeclarationValue.Set(mapOf("num" to intDecl))),
                    ),
                ),
            ),
        )
        val ds = base.withDeclaration(QuerySchemaDeclaration(base.declaration.fields + extraFields))
        isTextValued(fieldDeclarationOf(ds, "scalar_str")).assert().isTrue()
        isTextValued(fieldDeclarationOf(ds, "map_field")).assert().isFalse()
        isTextValued(fieldDeclarationOf(ds, "union_text")).assert().isTrue()
        isTextValued(fieldDeclarationOf(ds, "union_mixed")).assert().isFalse()
        isTextValued(fieldDeclarationOf(ds, "union_obj.code")).assert().isTrue()
        isTextValued(fieldDeclarationOf(ds, "union_obj.num")).assert().isFalse()
        fieldDeclarationOf(ds, "union_obj.missing").assert().isNull()
        fieldDeclarationOf(ds, "absent.child").assert().isNull()
        fieldDeclarationOf(ds, "absent").assert().isNull()

        // Non-dataset system filters and MatchNoneFilter pass without error against denied columns.
        val effective = EffectiveDataset.of(
            ds,
            DatasetPolicyDecision.of(columnActions = mapOf("scalar_str" to ColumnAction.DENY)),
        )
        listOf(
            MatchNoneFilter,
            AggregateIdFilter("a1"),
            AggregateIdsFilter(listOf("a1")),
            DeletionFilter(DeletionState.ACTIVE),
        ).forEach { effective.validateQuery(ListQuery(it)) }
    }

    @Test
    fun `dynamic MASK turns non-text columns into null while keeping text columns masked and isolating ETag versions`() {
        val ds = typedDataset()
        val maskedAll = DatasetPolicyDecision.of(
            columnActions = mapOf(
                "name" to ColumnAction.MASK,
                "amount" to ColumnAction.MASK,
                "rate" to ColumnAction.MASK,
                "active" to ColumnAction.MASK,
                "tags" to ColumnAction.MASK,
                "meta" to ColumnAction.MASK,
                "untyped" to ColumnAction.MASK,
            ),
        )
        val effective = EffectiveDataset.of(ds, maskedAll)
        effective.verdictOf("name").assert().isEqualTo(ColumnVerdict.MASKED)
        listOf("amount", "rate", "active", "tags", "meta", "untyped").forEach { col ->
            effective.verdictOf(col).assert().describedAs(col).isEqualTo(ColumnVerdict.NULLED)
        }

        val row = WowJson.mapper.readTree(
            """{"tenant_id":"t1","id":"1","name":"Alice","amount":42,"rate":1.25,"active":true,""" +
                """"tags":["vip"],"meta":{"tier":"gold"},"untyped":99,"secret":"masked-by-schema"}""",
        ) as ObjectNode
        val shaped = effective.applyRecord(row)
        shaped["name"].asString().assert().isEqualTo("***")
        shaped["amount"].isNull.assert().isTrue()
        shaped["rate"].isNull.assert().isTrue()
        shaped["active"].isNull.assert().isTrue()
        shaped["tags"].isNull.assert().isTrue()
        shaped["meta"].isNull.assert().isTrue()
        shaped["untyped"].isNull.assert().isTrue()

        // Even if a runtime row holds a non-string value in a string-declared column, MASK writes null instead of text.
        val mismatchedRow = WowJson.mapper.readTree("""{"name":123}""") as ObjectNode
        effective.applyRecord(mismatchedRow)["name"].isNull.assert().isTrue()

        // Descriptor ETag reflects verdict differences cleanly (ALLOW vs MASK vs DENY on non-text column).
        val storage = InMemoryDatasetStorage().apply { put("typed", emptyList()) }
        val engine = QueryEngine.Builder(Manifest()).datasets(QueryDatasets(listOf(ds)), storage).build()
        val base = kotlinx.coroutines.runBlocking {
            engine.datasets[ds.name]!!.describe(QueryEntry.HTTP, QueryCaller.of(null))
        }
        val allowDesc = EffectiveDataset.of(
            ds,
            DatasetPolicyDecision.of(columnActions = mapOf("amount" to ColumnAction.ALLOW)),
        ).applyDescriptor(base)
        val maskDesc = EffectiveDataset.of(
            ds,
            DatasetPolicyDecision.of(columnActions = mapOf("amount" to ColumnAction.MASK)),
        ).applyDescriptor(base)
        val denyDesc = EffectiveDataset.of(
            ds,
            DatasetPolicyDecision.of(columnActions = mapOf("amount" to ColumnAction.DENY)),
        ).applyDescriptor(base)

        allowDesc.version.assert().isNotEqualTo(maskDesc.version)
        maskDesc.version.assert().isNotEqualTo(denyDesc.version)
        allowDesc.version.assert().isNotEqualTo(denyDesc.version)
        maskDesc.fields.single { it.path == "amount" }.sensitivity!!.level.assert()
            .isEqualTo(SensitivityLevel.CONFIDENTIAL)
        maskDesc.fields.single { it.path == "amount" }.filter.operators.assert().isEmpty()
    }

    @Test
    @Suppress("LongMethod")
    fun `one verdict covers every position a column can be named in across filters, groups, metrics, sort, and projection`() {
        val ds = typedDataset()
        val field = QueryField("amount")
        val decision = DatasetPolicyDecision.of(
            columnActions = mapOf(
                "amount" to ColumnAction.DENY,
                "id" to ColumnAction.DENY,
                "tenant_id" to ColumnAction.DENY,
                "owner_id" to ColumnAction.DENY,
                "space_id" to ColumnAction.DENY,
            ),
        )
        val effective = EffectiveDataset.of(ds, decision)

        val filters: List<FilterExpression> = listOf(
            EqualFilter(field, 1),
            NotEqualFilter(field, 1),
            GreaterThanFilter(field, 1),
            GreaterThanOrEqualFilter(field, 1),
            LessThanFilter(field, 1),
            LessThanOrEqualFilter(field, 1),
            BetweenFilter(field, 1, 2),
            InFilter(field, listOf(1, 2)),
            NotInFilter(field, listOf(1, 2)),
            ContainsFilter(field, "x"),
            StartsWithFilter(field, "x"),
            EndsWithFilter(field, "x"),
            ContainsAllFilter(field, listOf("x")),
            IsEmptyFilter(field),
            IsEmptyStringFilter(field),
            IsNotEmptyStringFilter(field),
            IsNullFilter(field),
            IsNotNullFilter(field),
            ExistsFilter(field),
            NotExistsFilter(field),
            TodayFilter(field),
            BeforeTodayFilter(field, "00:00:00"),
            TomorrowFilter(field),
            YesterdayFilter(field),
            ThisWeekFilter(field),
            NextWeekFilter(field),
            LastWeekFilter(field),
            ThisMonthFilter(field),
            NextMonthFilter(field),
            LastMonthFilter(field),
            ThisYearFilter(field),
            NextYearFilter(field),
            LastYearFilter(field),
            RecentDaysFilter(field, 7),
            EarlierDaysFilter(field, 7),
            BeforeNowFilter(field),
            AfterNowFilter(field),
            ElementMatchFilter(field, MatchAllFilter),
            SearchFilter("q", setOf(field)),
            SearchFilter("q"),
            ExpressionFilter(AggregationExpression.Field(field), ComparisonOperator.GT, 0.0),
            AndFilter(listOf(EqualFilter(field, 1))),
            OrFilter(listOf(EqualFilter(field, 1))),
            NorFilter(listOf(EqualFilter(field, 1))),
            IdFilter("1"),
            IdsFilter(listOf("1")),
            TenantIdFilter("t1"),
            OwnerIdFilter("o1"),
            SpaceIdFilter("s1"),
        )
        filters.forEach { filter ->
            assertThrows<ReadDeniedException>(filter.operator.name) {
                effective.validateQuery(ListQuery(filter))
            }
        }

        // Projection and sort
        assertThrows<ReadDeniedException> {
            effective.validateQuery(ListQuery(MatchAllFilter, projection = Projection(include = listOf(field))))
        }
        assertThrows<ReadDeniedException> {
            effective.validateQuery(ListQuery(MatchAllFilter, sort = listOf(Sort(field, Sort.Direction.ASC))))
        }

        // Every AggregationGroup and AggregationMetric kind
        val aggQueries: List<AggregationQuery> = listOf(
            AggregationQuery(
                elements = listOf(AggregationElement(field)),
                metrics = listOf(AggregationMetric.Count("c")),
            ),
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms.of(field, "g")),
                metrics = listOf(AggregationMetric.Count("c")),
            ),
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms.of(AggregationExpression.Field(field), "g")),
                metrics = listOf(AggregationMetric.Count("c")),
            ),
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Histogram.of(field, "g", 10.0)),
                metrics = listOf(AggregationMetric.Count("c")),
            ),
            AggregationQuery(
                groupBy = listOf(AggregationGroup.Histogram.of(AggregationExpression.Field(field), "g", 10.0)),
                metrics = listOf(AggregationMetric.Count("c")),
            ),
            AggregationQuery(
                groupBy = listOf(AggregationGroup.DateHistogram.of(field, "g", AggregationDateUnit.DAY)),
                metrics = listOf(AggregationMetric.Count("c")),
            ),
            AggregationQuery(
                groupBy = listOf(AggregationGroup.DatePart.of(field, "g", AggregationDatePart.DAY_OF_MONTH)),
                metrics = listOf(AggregationMetric.Count("c")),
            ),
            AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Binary(
                            AggregationExpressionOperator.ADD,
                            AggregationExpression.Field(field),
                            AggregationExpression.Constant(1.0),
                        ),
                        "s",
                    ),
                ),
            ),
            AggregationQuery(
                metrics = listOf(
                    AggregationMetric.Numeric(
                        AggregationFunction.AVG,
                        AggregationExpression.DateDiff(QueryField("name"), field, DateDiffUnit.DAY),
                        "d",
                    ),
                ),
            ),
            AggregationQuery(
                metrics = listOf(AggregationMetric.DistinctCount(AggregationExpression.Field(field), "dc")),
            ),
            AggregationQuery(
                metrics = listOf(AggregationMetric.Percentile(AggregationExpression.Field(field), 95.0, "p")),
            ),
            AggregationQuery(metrics = listOf(AggregationMetric.Any(field, "a"))),
            AggregationQuery(metrics = listOf(AggregationMetric.First(field, "f"))),
            AggregationQuery(metrics = listOf(AggregationMetric.Last(QueryField("name"), "l", orderBy = field))),
            AggregationQuery(metrics = listOf(AggregationMetric.Count("c", EqualFilter(field, 1)))),
        )
        aggQueries.forEach { query ->
            assertThrows<ReadDeniedException> { effective.validateQuery(query) }
        }
    }

    private fun typedDataset(): QueryDataset = QueryDataset.of(AggregateType("analytics", "typed")) {
        tenant("tenant_id")
        owner("owner_id")
        space("space_id")
        identity("id")
        lineage(QueryDatasetLineage.NONE)
        storage(InMemoryDatasetStorage.binding("typed"))
        field("tenant_id") { types(QueryValueType.STRING) }
        field("owner_id") { types(QueryValueType.STRING) }
        field("space_id") { types(QueryValueType.STRING) }
        field("id") { types(QueryValueType.STRING) }
        field("name") { types(QueryValueType.STRING) }
        field("amount") { types(QueryValueType.INTEGER) }
        field("rate") { types(QueryValueType.DECIMAL) }
        field("active") { types(QueryValueType.BOOLEAN) }
        field("tags") {
            kind(QueryValueKind.ARRAY)
            items { types(QueryValueType.STRING) }
        }
        field("meta") {
            kind(QueryValueKind.OBJECT)
            property("tier") { types(QueryValueType.STRING) }
        }
        field("untyped") {}
        field("secret") { types(QueryValueType.STRING) }
        sensitive("secret", SensitivityLevel.CONFIDENTIAL, QueryMask.FULL)
    }
}
