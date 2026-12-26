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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.dataset.DatasetColumnSpec
import me.ahoo.wow.query.dataset.DatasetQueryModelProfile
import me.ahoo.wow.query.dataset.DatasetSchemaBinding
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.descriptor.ConstraintDescriptor
import me.ahoo.wow.query.descriptor.NumericRoundingDescriptor
import me.ahoo.wow.query.policy.ColumnAction
import me.ahoo.wow.query.policy.DatasetPolicyDecision
import me.ahoo.wow.query.policy.EffectiveDataset
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** Tests descriptor capability facts: `analysis.rounding`, `overlong-keyword-skipped`, `computed-overflow-omitted`, `exactNumber`, and policy filtering. */
class DescriptorRoundingAndOverflowTest {
    private val plainCaps = setOf(
        QueryCapability.PRESENCE,
        QueryCapability.EXACT_MATCH,
        QueryCapability.RANGE,
        QueryCapability.SORT,
        QueryCapability.AGGREGATE_NUMERIC,
        QueryCapability.AGGREGATE_TERMS,
    )

    private fun logicalOf(declaration: QuerySchemaDeclaration): LogicalQuerySchema =
        QuerySchemaMerger().merge(declaration, emptyList(), extensionRoots = null)

    private fun bindOf(
        p: QueryPathTemplate,
        rounding: Map<AggregationFunction, NumericArithmetic> = emptyMap(),
        skipsOverlong: Boolean = false,
    ) = QueryValueBindings.of(
        plainCaps.associateWith { QueryFieldBindingTemplate.of(p, null) },
        p,
        p,
        rounding = rounding,
        skipsOverlong = skipsOverlong,
    )

    @Test
    fun `computed-overflow-omitted is present iff storage omits overflow and expensive operators are allowed`() {
        val logical = logicalOf(querySchema { field("state.amount") { types(QueryValueType.DECIMAL) } })
        val path = QueryPathTemplate.fromField(QueryField("state.amount"))
        val binding = bindOf(path)

        val defaultSchema = QueryStorageFacts.build {
            binding(path, binding)
        }.compile(QueryModel.SNAPSHOT, logical)
        defaultSchema.storage.omitsComputedOverflow.assert().isFalse()
        defaultSchema.describe(null, null).constraints.none {
            it.type == ConstraintDescriptor.COMPUTED_OVERFLOW_OMITTED
        }.assert().isTrue()

        val omittingSchema = QueryStorageFacts.build {
            binding(path, binding)
            storage(StorageSupport.of(omitsComputedOverflow = true))
        }.compile(QueryModel.SNAPSHOT, logical)
        omittingSchema.describe(null, null).constraints.single {
            it.type == ConstraintDescriptor.COMPUTED_OVERFLOW_OMITTED
        }.fields.assert().isNull()

        val cheapBudget = QueryBudget(label = "cheap", allowExpensiveOperators = false)
        omittingSchema.describe(cheapBudget, null).constraints.none {
            it.type == ConstraintDescriptor.COMPUTED_OVERFLOW_OMITTED
        }.assert().isTrue()
    }

    @Test
    fun `analysis rounding groups fields and dynamic patterns, validates functions, and updates schema version`() {
        val state = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "amount" to mapOf("type" to "number"),
                "tax" to mapOf("type" to "number"),
                "quantity" to mapOf("type" to "integer", "format" to "int64"),
                "title" to mapOf("type" to "string"),
                "metrics" to mapOf("type" to "object", "additionalProperties" to mapOf("type" to "number")),
            ),
        )
        val decl = ManifestSchemaReader(emptyMap(), "shop", MaskStrategyResolver.NONE)
            .declaration(state, QueryField("state"))
        val logical = logicalOf(QuerySchemaDeclaration(mapOf(QueryField("state") to decl)))

        val doubleAll = mapOf(
            AggregationFunction.SUM to NumericArithmetic.DOUBLE,
            AggregationFunction.AVG to NumericArithmetic.DOUBLE,
            AggregationFunction.MIN to NumericArithmetic.DOUBLE,
            AggregationFunction.MAX to NumericArithmetic.DOUBLE,
        )
        val dec128 = mapOf(
            AggregationFunction.SUM to NumericArithmetic.DECIMAL128,
            AggregationFunction.AVG to NumericArithmetic.DECIMAL128,
        )
        assertThrows<IllegalArgumentException> {
            QueryValueBindings.of(emptyMap(), rounding = mapOf(AggregationFunction.STDDEV to NumericArithmetic.DOUBLE))
        }

        fun path(p: String) = QueryPathTemplate.fromField(QueryField(p))
        val dynamicPath = logical.values.keys.single { it.keyCount == 1 }
        val exactSchema = QueryStorageFacts.build {
            listOf("state.amount", "state.tax", "state.quantity", "state.title").forEach { name ->
                val p = path(name)
                binding(p, bindOf(p))
            }
            binding(dynamicPath, bindOf(dynamicPath))
        }.compile(QueryModel.SNAPSHOT, logical)
        exactSchema.describe(null, null).analysis.rounding.assert().isNull()

        val roundedSchema = QueryStorageFacts.build {
            binding(path("state.amount"), bindOf(path("state.amount"), rounding = doubleAll))
            binding(path("state.tax"), bindOf(path("state.tax"), rounding = doubleAll))
            binding(path("state.quantity"), bindOf(path("state.quantity"), rounding = dec128))
            binding(path("state.title"), bindOf(path("state.title"), skipsOverlong = true))
            binding(dynamicPath, bindOf(dynamicPath, rounding = doubleAll))
        }.compile(QueryModel.SNAPSHOT, logical)

        roundedSchema.version.assert().isNotEqualTo(exactSchema.version)
        val descriptor = roundedSchema.describe(null, null)
        descriptor.analysis.rounding.assert().containsExactly(
            NumericRoundingDescriptor(
                "double",
                listOf("sum", "avg", "min", "max"),
                listOf("state.amount", "state.tax", "state.metrics.{key}"),
            ),
            NumericRoundingDescriptor("decimal128", listOf("sum", "avg"), listOf("state.quantity")),
        )
        descriptor.constraints.single { it.type == ConstraintDescriptor.OVERLONG_KEYWORD_SKIPPED }.fields
            .assert().containsExactly("state.title")
    }

    @Test
    fun `coarserArithmetic prefers DOUBLE over DECIMAL128`() {
        coarserArithmetic(NumericArithmetic.DOUBLE, NumericArithmetic.DECIMAL128).assert()
            .isEqualTo(NumericArithmetic.DOUBLE)
        coarserArithmetic(NumericArithmetic.DECIMAL128, NumericArithmetic.DOUBLE).assert()
            .isEqualTo(NumericArithmetic.DOUBLE)
        coarserArithmetic(NumericArithmetic.DECIMAL128, NumericArithmetic.DECIMAL128).assert()
            .isEqualTo(NumericArithmetic.DECIMAL128)
    }

    @Test
    fun `float dataset column sets exactNumber false and policy hides protected fields from rounding`() {
        val dataset = floatDataset()
        val logical = logicalOf(dataset.declaration)
        val bound = DatasetSchemaBinding.bind(dataset, logical, "table [metrics]", floatSpecs()::get).toMutableMap()
        val notePath = QueryPathTemplate.fromField(QueryField("note"))
        val noteBinding = bound.getValue(notePath)
        bound[notePath] = QueryValueBindings.of(
            noteBinding.bindings,
            noteBinding.projectionPath,
            noteBinding.responsePath,
            skipsOverlong = true,
        )
        val descriptor = QueryStorageFacts(bindings = bound)
            .compile(QueryModel.DATASET, logical, DatasetQueryModelProfile(dataset))
            .describe(null, null)

        descriptor.fields.single { it.path == "ratio" }.exactNumber.assert().isEqualTo(false)
        descriptor.analysis.rounding.assert().containsExactly(
            NumericRoundingDescriptor("double", listOf("sum", "avg"), listOf("ratio", "secret_ratio")),
        )

        val filtered = EffectiveDataset.of(
            dataset,
            DatasetPolicyDecision(
                columnActions = mapOf(
                    "secret_ratio" to ColumnAction.DENY,
                    "note" to ColumnAction.MASK,
                ),
            ),
            logical,
        ).applyDescriptor(descriptor)
        filtered.analysis.rounding.assert().containsExactly(
            NumericRoundingDescriptor("double", listOf("sum", "avg"), listOf("ratio")),
        )
        filtered.constraints.none { it.type == ConstraintDescriptor.OVERLONG_KEYWORD_SKIPPED }.assert().isTrue()

        val allHidden = EffectiveDataset.of(
            dataset,
            DatasetPolicyDecision(
                columnActions = mapOf(
                    "ratio" to ColumnAction.MASK,
                    "secret_ratio" to ColumnAction.DENY,
                ),
            ),
            logical,
        ).applyDescriptor(descriptor)
        allHidden.analysis.rounding.assert().isNull()
    }

    private fun floatDataset() = QueryDataset.of(AggregateType("demo", "metrics")) {
        tenant("tenant_id")
        identity("id")
        field("tenant_id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("id") {
            types(QueryValueType.STRING)
            nullable(false)
        }
        field("ratio") {
            types(QueryValueType.DECIMAL)
            semantic(NumericFormat.Decimal(2))
        }
        exactNumber("ratio", true)
        field("secret_ratio") { types(QueryValueType.DECIMAL) }
        field("note") { types(QueryValueType.STRING) }
    }

    private fun floatSpecs(): Map<String, DatasetColumnSpec> = mapOf(
        "tenant_id" to DatasetColumnSpec("tenant_id", "text", "STRING", QueryValueType.STRING, false, true, false, false, plainCaps),
        "id" to DatasetColumnSpec("id", "text", "STRING", QueryValueType.STRING, false, true, false, false, plainCaps),
        "ratio" to DatasetColumnSpec("ratio", "float8", "FLOAT", QueryValueType.DECIMAL, false, true, false, true, plainCaps),
        "secret_ratio" to DatasetColumnSpec("secret_ratio", "float8", "FLOAT", QueryValueType.DECIMAL, false, true, false, true, plainCaps),
        "note" to DatasetColumnSpec("note", "text", "STRING", QueryValueType.STRING, false, true, false, true, plainCaps),
    )

    @Test
    fun `ManifestSchemaReader preserves int32, int64, and unbounded integer widths`() {
        val state = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "small" to mapOf("type" to "integer", "format" to "int32"),
                "wide" to mapOf("type" to "integer", "format" to "int64"),
                "huge" to mapOf("type" to "integer", "format" to "bigint"),
                "plain" to mapOf("type" to "integer"),
            ),
        )
        val decl = ManifestSchemaReader(emptyMap(), "shop", MaskStrategyResolver.NONE)
            .declaration(state, QueryField("state"))
        val logical = logicalOf(QuerySchemaDeclaration(mapOf(QueryField("state") to decl)))
        val stateObj = logical.root.properties.getValue("state")
        stateObj.properties.getValue("small").integerWidth.assert().isEqualTo(IntegerWidth.INT32)
        stateObj.properties.getValue("small").bigInteger.assert().isFalse()
        stateObj.properties.getValue("wide").integerWidth.assert().isEqualTo(IntegerWidth.INT64)
        stateObj.properties.getValue("wide").bigInteger.assert().isFalse()
        stateObj.properties.getValue("huge").integerWidth.assert().isEqualTo(IntegerWidth.UNBOUNDED)
        stateObj.properties.getValue("huge").bigInteger.assert().isTrue()
        stateObj.properties.getValue("plain").integerWidth.assert().isEqualTo(IntegerWidth.UNBOUNDED)
        stateObj.properties.getValue("plain").bigInteger.assert().isTrue()
    }
}
