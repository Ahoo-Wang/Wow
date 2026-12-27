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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReference
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.SourceReference
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test

class RelationScopeTest {
    private val orderId = "ch.shop.order"
    private val invoiceId = "ch.shop.invoice"

    private fun wowSource(
        id: String,
        table: String,
        aggregate: String,
        columns: List<SourceColumn>,
        describedColumns: List<SourceColumn> = columns,
        sensitivity: List<FieldSensitivity> = emptyList(),
        references: List<SourceReference> = emptyList(),
        declaredPaths: List<String> = emptyList(),
        pathTypes: List<SourcePathType> = emptyList(),
    ): Pair<String, SourceState> = id to SourceState().apply {
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = table,
                tableUuid = "uuid-$aggregate",
                tableEngine = "ReplacingMergeTree",
                columns = columns,
                enrichment = WowEnrichment(
                    service = "shop",
                    context = "shop",
                    aggregate = aggregate,
                    role = "state",
                    ownership = "TENANT",
                    fingerprint = "fp-$aggregate",
                    writer = "wow_sink",
                    writtenAt = "2026-01-01T00:00:00Z",
                    access = "default",
                ),
                tenantColumn = "tenant_id",
                sensitivity = sensitivity,
                references = references,
                declaredPaths = declaredPaths,
                pathTypes = pathTypes,
                describedColumns = describedColumns,
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }

    private fun fixtures(): Map<String, SourceState> {
        val orders = wowSource(
            id = orderId,
            table = "shop__order__state",
            aggregate = "order",
            columns = listOf(
                SourceColumn("tenant_id", "String"),
                SourceColumn("aggregate_id", "String"),
                SourceColumn("customer_phone", "String"),
                SourceColumn("note", "Nullable(String)"),
                SourceColumn("state", "String"),
                SourceColumn("meta", "JSON(city Nullable(String), count Int64)"),
            ),
            sensitivity = listOf(
                FieldSensitivity("customer_phone", SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 4),
                FieldSensitivity(
                    path = "state.items.sku_secret",
                    level = SensitivityLevel.CONFIDENTIAL,
                    keepPrefix = 2,
                    keepSuffix = 2,
                ),
            ),
            references = listOf(
                SourceReference("state.items.product_id", "catalog", "product"),
            ),
            declaredPaths = listOf(
                "state.items",
                "state.items.product_id",
                "state.items.qty",
                "state.items.sku_secret",
            ),
            pathTypes = listOf(
                SourcePathType("state.items", SourcePathType.ARRAY, arrayDepth = 0),
                SourcePathType("state.items.product_id", SourcePathType.SCALAR, "string", arrayDepth = 1),
                SourcePathType("state.items.qty", SourcePathType.SCALAR, "integer", "int64", arrayDepth = 1),
                SourcePathType("state.items.sku_secret", SourcePathType.SCALAR, "string", arrayDepth = 1),
            ),
        )
        val invoices = wowSource(
            id = invoiceId,
            table = "shop__invoice__state",
            aggregate = "invoice",
            columns = listOf(
                SourceColumn("tenant_id", "String"),
                SourceColumn("aggregate_id", "String"),
                SourceColumn("order_id", "String"),
                SourceColumn("total", "Decimal(76, 38)"),
                SourceColumn("tax_code", "String"),
                SourceColumn("buyer_phone", "String"),
            ) + DatasetFixtures.ACCESS_COLUMNS,
            sensitivity = listOf(
                FieldSensitivity("buyer_phone", SensitivityLevel.DISPLAY, keepPrefix = 3, keepSuffix = 2),
            ),
            references = listOf(
                SourceReference("order_id", "shop", "order"),
            ),
        )
        return mapOf(orders, invoices)
    }

    private fun definition(rollupJoinKind: DatasetJoinKind): DatasetDefinition = DatasetDefinition(
        sources = listOf(DatasetSource("o", orderId)),
        subject = "o",
        unnests = listOf(DatasetUnnest("item", "o.state.items")),
        rollups = listOf(
            DatasetRollup(
                alias = "inv",
                sourceId = invoiceId,
                groupBy = listOf(
                    DatasetRollupKey("tenant_id", "inv.tenant_id"),
                    DatasetRollupKey("order_id", "inv.order_id"),
                    DatasetRollupKey("buyer_phone", "inv.buyer_phone"),
                ),
                metrics = listOf(
                    DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT),
                    DatasetRollupMetric("sum_total", DatasetRollupFunction.SUM, from = "inv.total"),
                    DatasetRollupMetric("double_total", DatasetRollupFunction.SUM, expression = "inv.total * 2"),
                    DatasetRollupMetric(
                        "pos_total",
                        DatasetRollupFunction.SUM,
                        expression = "if(inv.total > 0, inv.total, 0)",
                    ),
                    DatasetRollupMetric("max_phone", DatasetRollupFunction.MAX, from = "inv.buyer_phone"),
                ),
            ),
        ),
        joins = listOf(
            DatasetJoin(
                alias = "inv",
                kind = rollupJoinKind,
                on = listOf(
                    DatasetJoinKey("o.tenant_id", "inv.tenant_id"),
                    DatasetJoinKey("o.aggregate_id", "inv.order_id"),
                    DatasetJoinKey("o.customer_phone", "inv.buyer_phone"),
                ),
            ),
        ),
        columns = listOf(
            DatasetColumn("order_id", from = "o.aggregate_id"),
            DatasetColumn("phone", from = "o.customer_phone"),
            DatasetColumn("item_qty", from = "item.qty"),
            DatasetColumn("inv_cnt", from = "inv.cnt"),
        ),
    )

    private fun bind(kind: DatasetJoinKind): BoundDataset =
        (DatasetBinder.bind(definition(kind), fixtures()) as DatasetBinder.Result.Bound).dataset

    @Test
    fun `table and unnest relations resolve type, nullability, inputs, sensitivity, and reference`() {
        val scope = bind(DatasetJoinKind.INNER).scope

        val tableId = scope[DatasetExpression.Ref("o", "aggregate_id")]
        tableId.relation.assert().isInstanceOf(Relation.Table::class.java)
        tableId.type.assert().isEqualTo("String")
        tableId.nullable.assert().isFalse()
        tableId.sensitivity.assert().isNull()
        tableId.reference.assert().isEqualTo(DatasetReference("shop", "order"))
        scope.inputsOf(tableId.ref).assert().containsExactly("$orderId/aggregate_id")

        val tablePhone = scope[DatasetExpression.Ref("o", "customer_phone")]
        tablePhone.sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY, 3, 4))
        tablePhone.reference.assert().isNull()
        scope[DatasetExpression.Ref("o", "note")].nullable.assert().isTrue()

        val jsonTyped = scope[DatasetExpression.Ref("o", "meta", listOf("count"))]
        jsonTyped.type.assert().isEqualTo("Int64")
        jsonTyped.nullable.assert().isFalse()

        val jsonUntyped = scope[DatasetExpression.Ref("o", "meta", listOf("other"))]
        jsonUntyped.type.assert().isEqualTo("JSON")
        jsonUntyped.nullable.assert().isTrue()

        val unnestQty = scope[DatasetExpression.Ref("item", "qty")]
        unnestQty.relation.assert().isInstanceOf(Relation.Elements::class.java)
        unnestQty.type.assert().isEqualTo(DatasetPathTypes.CH_INT64)
        unnestQty.nullable.assert().isTrue()
        unnestQty.sensitivity.assert().isNull()
        scope.inputsOf(unnestQty.ref).assert().containsExactly("$orderId/state.items.qty")
        scope.rootAlias("item").assert().isEqualTo("o")

        val unnestProduct = scope[DatasetExpression.Ref("item", "product_id")]
        unnestProduct.type.assert().isEqualTo(DatasetPathTypes.CH_STRING)
        unnestProduct.nullable.assert().isFalse()
        unnestProduct.reference.assert().isEqualTo(DatasetReference("catalog", "product"))
        scope.inputsOf(unnestProduct.ref).assert().containsExactly("$orderId/state.items.product_id")

        val unnestSecret = scope[DatasetExpression.Ref("item", "sku_secret")]
        unnestSecret.sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL, 2, 2))
    }

    @Test
    fun `rollup keys and metrics preserve type, nullability, inputs, sensitivity, and reference parity`() {
        val innerScope = bind(DatasetJoinKind.INNER).scope

        val rollupKeyRef = innerScope[DatasetExpression.Ref("inv", "order_id")]
        rollupKeyRef.relation.assert().isInstanceOf(Relation.Totals::class.java)
        rollupKeyRef.type.assert().isEqualTo("String")
        rollupKeyRef.nullable.assert().isFalse()
        rollupKeyRef.reference.assert().isEqualTo(DatasetReference("shop", "order"))
        innerScope.inputsOf(rollupKeyRef.ref).assert().containsExactly("$invoiceId/order_id")

        val rollupSensitiveKey = innerScope[DatasetExpression.Ref("inv", "buyer_phone")]
        rollupSensitiveKey.sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY, 3, 2))
        innerScope.inputsOf(rollupSensitiveKey.ref).assert().containsExactly("$invoiceId/buyer_phone")

        val rollupCount = innerScope[DatasetExpression.Ref("inv", "cnt")]
        rollupCount.type.assert().isEqualTo("UInt64")
        rollupCount.nullable.assert().isFalse()
        rollupCount.origins.assert().isEmpty()
        rollupCount.reference.assert().isNull()
        innerScope.inputsOf(rollupCount.ref).assert().containsExactly("$invoiceId/*")

        val rollupSum = innerScope[DatasetExpression.Ref("inv", "sum_total")]
        rollupSum.type.assert().isEqualTo("Decimal(76, 38)")
        rollupSum.nullable.assert().isFalse()
        rollupSum.origins.single().exact.assert().isFalse()
        innerScope.inputsOf(rollupSum.ref).assert().containsExactly("$invoiceId/total")

        val rollupExprMetric = innerScope[DatasetExpression.Ref("inv", "double_total")]
        rollupExprMetric.type.assert().isEqualTo(DatasetPathTypes.CH_FLOAT64)
        rollupExprMetric.nullable.assert().isTrue()

        val rollupDecimalExprMetric = innerScope[DatasetExpression.Ref("inv", "pos_total")]
        rollupDecimalExprMetric.type.assert().isEqualTo("Nullable(Decimal(76, 38))")
        rollupDecimalExprMetric.nullable.assert().isTrue()

        val rollupSensitiveMetric = innerScope[DatasetExpression.Ref("inv", "max_phone")]
        rollupSensitiveMetric.sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.DISPLAY))
        rollupSensitiveMetric.reference.assert().isNull()

        val leftScope = bind(DatasetJoinKind.LEFT).scope
        leftScope.isLeftJoined("inv").assert().isTrue()
        leftScope[DatasetExpression.Ref("inv", "cnt")].nullable.assert().isTrue()
        leftScope[DatasetExpression.Ref("inv", "order_id")].nullable.assert().isTrue()
        leftScope.isLeftJoined("o").assert().isFalse()
    }

    private fun partialScope(): RelationScope {
        val sources = fixtures()
        val orders = sources.getValue(orderId)
        val unlistedColState = wowSource(
            id = orderId,
            table = "shop__order__state",
            aggregate = "order",
            columns = orders.columns + SourceColumn("secret_extra", "String"),
            describedColumns = orders.columns,
            declaredPaths = orders.declaredPaths,
            pathTypes = orders.pathTypes,
        ).second
        val def = DatasetDefinition(
            sources = listOf(DatasetSource("o", orderId), DatasetSource("missing_src", "ch.shop.missing")),
            subject = "o",
            unnests = listOf(DatasetUnnest("item", "o.state.items")),
            rollups = listOf(
                DatasetRollup(
                    alias = "inv",
                    sourceId = invoiceId,
                    groupBy = listOf(DatasetRollupKey("tenant_id", "inv.tenant_id")),
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                ),
            ),
            columns = listOf(DatasetColumn("id", from = "o.aggregate_id")),
        )
        val boundOrder = BoundSource("o", orderId, unlistedColState)
        val boundInvoice = BoundSource("inv", invoiceId, sources.getValue(invoiceId))
        val boundUnnest = BoundUnnest("item", "o", "o", "state", listOf("items"), listOf("items"), depth = 1)
        val keyRef = DatasetExpression.Ref("inv", "tenant_id")
        val boundRollup = BoundRollup(
            source = boundInvoice,
            groupBy = listOf(BoundRollupKey("tenant_id", keyRef, keyRef, emptyList())),
            metrics = listOf(
                BoundRollupMetric("cnt", DatasetRollupFunction.COUNT, null, null, emptyList(), null, emptyList()),
            ),
            filters = emptyList(),
            unnests = emptyList(),
        )
        return RelationScope.of(
            definition = def,
            aliases = mapOf("o" to boundOrder, "inv" to boundInvoice),
            unnests = mapOf("item" to boundUnnest),
            rollups = mapOf("inv" to boundRollup),
        )
    }

    @Test
    fun `resolve distinguishes Value, absent Refused, hard Refused, and Unbound`() {
        val scope = partialScope()
        val visible = setOf("o", "item")

        scope.resolve(DatasetExpression.Ref("o", "aggregate_id"), visible, "The column x")
            .assert().isEqualTo(Resolution.Value)

        val unknown = scope.resolve(DatasetExpression.Ref("ghost", "id"), visible, "The column x") as Resolution.Refused
        unknown.absent.assert().isFalse()
        unknown.problem.assert().contains("not an alias of the sources")

        scope.resolve(DatasetExpression.Ref("missing_src", "id"), visible, "The column x")
            .assert().isEqualTo(Resolution.Unbound)

        val beforeJoin = scope.resolve(
            DatasetExpression.Ref("inv", "cnt"),
            visible,
            "The column x",
        ) as Resolution.Refused
        beforeJoin.absent.assert().isFalse()
        beforeJoin.problem.assert().contains("before inv is joined")

        val rollupPath = scope.resolve(
            DatasetExpression.Ref("inv", "cnt", listOf("sub")),
            visible + "inv",
            "The column x",
        ) as Resolution.Refused
        rollupPath.absent.assert().isFalse()
        rollupPath.problem.assert().contains("has no sub-path")

        val rollupMissingOut = scope.resolve(
            DatasetExpression.Ref("inv", "nope"),
            visible + "inv",
            "The column x",
        ) as Resolution.Refused
        rollupMissingOut.absent.assert().isFalse()
        rollupMissingOut.problem.assert().contains("not an output of rollup inv")

        val missingCol = scope.resolve(
            DatasetExpression.Ref("o", "gone"),
            visible,
            "The column x",
        ) as Resolution.Refused
        missingCol.absent.assert().isTrue()

        val unlistedCol = scope.resolve(
            DatasetExpression.Ref("o", "secret_extra"),
            visible,
            "The column x",
        ) as Resolution.Refused
        unlistedCol.absent.assert().isFalse()
        unlistedCol.problem.assert().contains("not listed by the adopted wow_catalog row")

        val crossArray = scope.resolve(
            DatasetExpression.Ref("o", "state", listOf("items", "qty")),
            visible,
            "The column x",
        ) as Resolution.Refused
        crossArray.absent.assert().isFalse()
        crossArray.problem.assert().contains("crosses an array without unnesting it")
    }

    @Test
    fun `known skips missing and unbound references while returning valid ones`() {
        val scope = partialScope()
        val known = scope.known(
            listOf(
                DatasetExpression.Ref("missing_src", "id"),
                DatasetExpression.Ref("o", "gone"),
                DatasetExpression.Ref("o", "aggregate_id"),
                DatasetExpression.Ref("item", "qty"),
                DatasetExpression.Ref("inv", "cnt"),
                DatasetExpression.Ref("inv", "cnt", listOf("bad")),
            ),
        )
        known.map { it.ref.toString() }.assert().containsExactly("o.aggregate_id", "item.qty", "inv.cnt")
    }
}
