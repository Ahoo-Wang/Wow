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
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.read.DatasetName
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
    private val stringCaps = setOf(
        QueryCapability.PRESENCE,
        QueryCapability.EXACT_MATCH,
        QueryCapability.RANGE,
        QueryCapability.SORT,
        QueryCapability.AGGREGATE_TERMS,
    )

    private val plainCaps = stringCaps + QueryCapability.AGGREGATE_NUMERIC

    private fun logicalOf(declaration: QuerySchemaDeclaration): LogicalQuerySchema =
        QuerySchemaMerger().merge(declaration, emptyList(), extensionRoots = null)

    private fun bindOf(
        p: QueryPathTemplate,
        rounding: Map<AggregationFunction, NumericArithmetic> = emptyMap(),
        skipsOverlong: Boolean = false,
        caps: Set<QueryCapability> = plainCaps,
    ) = QueryValueBindings.of(
        caps.associateWith { QueryFieldBindingTemplate.of(p, null) },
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

    private fun roundingStateLogical(): LogicalQuerySchema {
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
        return logicalOf(QuerySchemaDeclaration(mapOf(QueryField("state") to decl)))
    }

    @Test
    fun `analysis rounding groups fields and dynamic patterns, validates functions, and updates schema version`() {
        val logical = roundingStateLogical()
        val doubleAll = listOf(
            AggregationFunction.SUM,
            AggregationFunction.AVG,
            AggregationFunction.MIN,
            AggregationFunction.MAX,
        ).associateWith { NumericArithmetic.DOUBLE }
        val dec128 = mapOf(
            AggregationFunction.SUM to NumericArithmetic.DECIMAL128,
            AggregationFunction.AVG to NumericArithmetic.DECIMAL128,
        )
        assertThrows<IllegalArgumentException> {
            QueryValueBindings.of(emptyMap(), rounding = mapOf(AggregationFunction.STDDEV to NumericArithmetic.DOUBLE))
        }

        fun path(p: String) = QueryPathTemplate.fromField(QueryField(p))
        val dynamicPath = logical.values.keys.single { it.keyCount == 1 }
        val exactFields = listOf("state.amount", "state.tax", "state.quantity")
        val exactSchema = QueryStorageFacts.build {
            exactFields.forEach { binding(path(it), bindOf(path(it))) }
            binding(path("state.title"), bindOf(path("state.title"), caps = stringCaps))
            binding(dynamicPath, bindOf(dynamicPath))
        }.compile(QueryModel.SNAPSHOT, logical)
        val statsDouble = listOf("stddev", "variance", "percentile")
        val modelDouble = NumericRoundingDescriptor("double", listOf("expression", "derived"), emptyList())
        val allNumeric = listOf("state.amount", "state.quantity", "state.tax", "state.metrics.{key}")
        exactSchema.describe(null, null).analysis.rounding.assert().containsExactly(
            NumericRoundingDescriptor("double", statsDouble, allNumeric),
            modelDouble,
        )

        val roundedSchema = QueryStorageFacts.build {
            binding(path("state.amount"), bindOf(path("state.amount"), rounding = doubleAll))
            binding(path("state.tax"), bindOf(path("state.tax"), rounding = doubleAll))
            binding(path("state.quantity"), bindOf(path("state.quantity"), rounding = dec128))
            binding(path("state.title"), bindOf(path("state.title"), skipsOverlong = true, caps = stringCaps))
            binding(dynamicPath, bindOf(dynamicPath, rounding = doubleAll))
        }.compile(QueryModel.SNAPSHOT, logical)

        roundedSchema.version.assert().isNotEqualTo(exactSchema.version)
        val descriptor = roundedSchema.describe(null, null)
        descriptor.analysis.rounding.assert().containsExactly(
            NumericRoundingDescriptor(
                "double",
                listOf("sum", "avg", "min", "max") + statsDouble,
                listOf("state.amount", "state.tax", "state.metrics.{key}"),
            ),
            NumericRoundingDescriptor("decimal128", listOf("sum", "avg"), listOf("state.quantity")),
            NumericRoundingDescriptor("double", statsDouble, listOf("state.quantity")),
            modelDouble,
        )
        descriptor.constraints.single { it.type == ConstraintDescriptor.OVERLONG_KEYWORD_SKIPPED }.fields
            .assert().containsExactly("state.title")
    }

    @Test
    fun `analysis rounding omits percentile and model-level entries when not offered`() {
        val logical = logicalOf(
            querySchema {
                field("state.amount") { types(QueryValueType.DECIMAL) }
                field("state.title") { types(QueryValueType.STRING) }
            },
        )
        val amountPath = QueryPathTemplate.fromField(QueryField("state.amount"))
        val titlePath = QueryPathTemplate.fromField(QueryField("state.title"))
        val cheapBudget = QueryBudget(label = "cheap", allowExpensiveOperators = false)

        val noPercentileSchema = QueryStorageFacts.build {
            binding(amountPath, bindOf(amountPath))
            binding(titlePath, bindOf(titlePath, caps = stringCaps))
            storage(StorageSupport.of(aggregation = AggregationSupport.of(percentile = SupportMode.NONE)))
        }.compile(QueryModel.SNAPSHOT, logical)
        noPercentileSchema.describe(cheapBudget, null).analysis.rounding.assert().containsExactly(
            NumericRoundingDescriptor("double", listOf("stddev", "variance"), listOf("state.amount")),
        )

        val stringOnlySchema = QueryStorageFacts.build {
            binding(titlePath, bindOf(titlePath, caps = stringCaps))
        }.compile(QueryModel.SNAPSHOT, logical)
        stringOnlySchema.describe(null, null).analysis.rounding.assert().containsExactly(
            NumericRoundingDescriptor("double", listOf("expression", "derived"), emptyList()),
        )
        stringOnlySchema.describe(cheapBudget, null).analysis.rounding.assert().isNull()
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
            NumericRoundingDescriptor(
                "double",
                listOf("sum", "avg", "stddev", "variance", "percentile"),
                listOf("ratio", "secret_ratio"),
            ),
            NumericRoundingDescriptor("double", listOf("expression", "derived"), emptyList()),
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
            NumericRoundingDescriptor(
                "double",
                listOf("sum", "avg", "stddev", "variance", "percentile"),
                listOf("ratio"),
            ),
            NumericRoundingDescriptor("double", listOf("expression", "derived"), emptyList()),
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
        allHidden.analysis.rounding.assert().containsExactly(
            NumericRoundingDescriptor("double", listOf("expression", "derived"), emptyList()),
        )
    }

    @Test
    fun `policy hiding all numeric fields returns null rounding when expensive analyses are off`() {
        val dataset = floatDataset()
        val logical = logicalOf(dataset.declaration)
        val bound = DatasetSchemaBinding.bind(dataset, logical, "table [metrics]", floatSpecs()::get)
        val cheapDescriptor = QueryStorageFacts(bindings = bound)
            .compile(QueryModel.DATASET, logical, DatasetQueryModelProfile(dataset))
            .describe(QueryBudget(label = "cheap", allowExpensiveOperators = false), null)
        EffectiveDataset.of(
            dataset,
            DatasetPolicyDecision(
                columnActions = mapOf(
                    "ratio" to ColumnAction.MASK,
                    "secret_ratio" to ColumnAction.DENY,
                ),
            ),
            logical,
        ).applyDescriptor(cheapDescriptor).analysis.rounding.assert().isNull()
    }

    private fun floatDataset() = QueryDataset.of(DatasetName.of("demo", "metrics")) {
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
        "tenant_id" to DatasetColumnSpec("tenant_id", "text", "STRING", QueryValueType.STRING, false, true, false, false, stringCaps),
        "id" to DatasetColumnSpec("id", "text", "STRING", QueryValueType.STRING, false, true, false, false, stringCaps),
        "ratio" to DatasetColumnSpec("ratio", "float8", "FLOAT", QueryValueType.DECIMAL, false, true, false, true, plainCaps),
        "secret_ratio" to DatasetColumnSpec("secret_ratio", "float8", "FLOAT", QueryValueType.DECIMAL, false, true, false, true, plainCaps),
        "note" to DatasetColumnSpec("note", "text", "STRING", QueryValueType.STRING, false, true, false, true, stringCaps),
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
