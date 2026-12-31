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

package me.ahoo.wow.query.spec

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyStringFilter
import me.ahoo.wow.api.query.IsNotEmptyStringFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.SearchMode
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.query.resolve.isNullValue
import me.ahoo.wow.query.schema.QueryCapability

/** What a filter operator applies to. */
@InternalWowApi
enum class OperatorTarget {
    /** Matches everything or nothing; names no field. */
    NONE,

    /** Combines operand filters. */
    LOGICAL,

    /** A system field the query model defines, named by [FilterOperatorSpec.systemField]. */
    SYSTEM_FIELD,

    /** A field the request names. */
    FIELD,

    /** The model's full-text search when no field is named, otherwise the named fields. */
    MODEL_OR_FIELDS,

    /**
     * A computed aggregation expression over the fields it reads; each needs the aggregation capability its
     * expression node reads it with (`AGGREGATE_NUMERIC` for a field, `AGGREGATE_TEMPORAL` for a date difference).
     */
    EXPRESSION,
}

/** System fields a filter operator can target without naming them. */
@InternalWowApi
enum class SystemField {
    IDENTITY,
    AGGREGATE_ID,
    TENANT_ID,
    OWNER_ID,
    SPACE_ID,
    DELETED,
}

/** How a filter's values are checked against the field's declared value domain. */
@InternalWowApi
enum class ValueRule {
    /** The operator carries no values to check. */
    NONE,

    /** Every value falls within the field's declared domain. */
    DOMAIN,

    /** The field is a known collection and every value falls within its element domain. */
    COLLECTION_DOMAIN,

    /** The field is a known collection. */
    COLLECTION,

    /** The field is a single-valued string. */
    SINGLE_STRING,

    /** The field has temporal semantics the relative time window can be computed against. */
    TEMPORAL,

    /** The nested predicate is checked inside the field's element scope. */
    ELEMENT_SCOPE,
}

@InternalWowApi
enum class OperatorCost {
    NORMAL,

    /** Typically cannot use an index; entry gates may refuse it. */
    EXPENSIVE,
}

/** How normalization lowers an operator to the operators backends implement. */
@InternalWowApi
sealed interface Lowering {
    /**
     * Rewrites a node on its own field into operators every backend implements, independently of the schema or the
     * clock; a node that needs no rewrite is returned as it is.
     */
    @InternalWowApi
    fun interface Rewrite : Lowering {
        fun lower(node: FilterExpression): FilterExpression
    }

    /** A relative time window, lowered to a range at admission's moment, encoded as the field stores time. */
    @InternalWowApi
    data object RelativeTime : Lowering
}

/**
 * The single source of what a filter operator needs: its target, the storage capability it requires, how its values
 * are checked, what it costs and how normalization lowers it. Validation, entry gates, normalization and backends read
 * this table instead of restating it.
 */
@InternalWowApi
class FilterOperatorSpec private constructor(
    val operator: FilterOperator,
    val target: OperatorTarget,
    val valueRule: ValueRule,
    val systemField: SystemField? = null,
    /** The capability the operator requires in general; [requiredCapability] refines it for one node. */
    val baseCapability: QueryCapability? = null,
    private val nodeCapability: ((FilterExpression) -> QueryCapability)? = null,
    /** The cost of the operator in general; [cost] refines it for one node when the value matters. */
    val baseCost: OperatorCost = OperatorCost.NORMAL,
    private val nodeCost: ((FilterExpression) -> OperatorCost)? = null,
    /** How normalization lowers the operator, or `null` when backends implement it as it is. */
    val lowering: Lowering? = null,
    private val listSize: ((FilterExpression) -> Int)? = null,
    private val nodeMatchesAll: ((FilterExpression) -> Boolean)? = null,
    /** What the nodes the operator is lowered to ask of the field besides [baseCapability]. */
    private val loweredCapabilities: Set<QueryCapability> = emptySet(),
) {
    /**
     * Every capability the operator asks of its field in general: [baseCapability] and what the nodes it is lowered to
     * ask besides, so a field is offered the operator only where admission takes it (#7635).
     */
    val baseCapabilities: Set<QueryCapability> = setOfNotNull(baseCapability) + loweredCapabilities

    /** The capability the field must grant for [node]; `null` when the operator names no field capability. */
    fun requiredCapability(node: FilterExpression): QueryCapability? {
        val checked = node.requireOperator()
        return nodeCapability?.invoke(checked) ?: baseCapability
    }

    fun cost(node: FilterExpression): OperatorCost = nodeCost?.invoke(node.requireOperator()) ?: baseCost

    /** The length of the value list [node] carries; `null` when the operator carries no list. */
    fun valueCount(node: FilterExpression): Int? {
        val checked = node.requireOperator()
        return listSize?.invoke(checked)
    }

    /**
     * Whether [node] provably matches every record: `MATCH_ALL`, `DELETION` of every state, an `AND` whose operands all
     * do, or an `OR` with an operand that does. Any other node is treated as restrictive.
     */
    fun matchesAll(node: FilterExpression): Boolean = nodeMatchesAll?.invoke(node.requireOperator()) ?: false

    /** [node] lowered by its [Rewrite][Lowering.Rewrite]; any other node is returned as it is. */
    fun lower(node: FilterExpression): FilterExpression {
        val checked = node.requireOperator()
        return (lowering as? Lowering.Rewrite)?.lower(checked) ?: checked
    }

    private fun FilterExpression.requireOperator(): FilterExpression = also {
        val expected = this@FilterOperatorSpec.operator
        require(it.operator == expected) { "Filter [${it.operator}] does not match spec [$expected]." }
    }

    override fun toString(): String = "FilterOperatorSpec($operator)"

    @InternalWowApi
    companion object {
        fun of(operator: FilterOperator): FilterOperatorSpec = SPECS[operator.ordinal]

        @Suppress("CyclomaticComplexMethod", "LongMethod")
        private fun specOf(operator: FilterOperator): FilterOperatorSpec = when (operator) {
            FilterOperator.MATCH_ALL -> FilterOperatorSpec(
                operator,
                OperatorTarget.NONE,
                ValueRule.NONE,
                nodeMatchesAll = { true },
            )
            FilterOperator.MATCH_NONE -> FilterOperatorSpec(operator, OperatorTarget.NONE, ValueRule.NONE)

            FilterOperator.ID -> system(operator, SystemField.IDENTITY)
            FilterOperator.IDS -> system(operator, SystemField.IDENTITY) { (it as IdsFilter).values.size }
            FilterOperator.AGGREGATE_ID -> system(operator, SystemField.AGGREGATE_ID)
            FilterOperator.AGGREGATE_IDS -> system(operator, SystemField.AGGREGATE_ID) {
                (it as AggregateIdsFilter).values.size
            }
            FilterOperator.TENANT_ID -> system(operator, SystemField.TENANT_ID)
            FilterOperator.OWNER_ID -> system(operator, SystemField.OWNER_ID)
            FilterOperator.SPACE_ID -> system(operator, SystemField.SPACE_ID)
            FilterOperator.DELETION -> FilterOperatorSpec(
                operator,
                OperatorTarget.SYSTEM_FIELD,
                ValueRule.NONE,
                systemField = SystemField.DELETED,
                baseCapability = QueryCapability.EXACT_MATCH,
                nodeMatchesAll = { (it as DeletionFilter).deletionState == DeletionState.ALL },
            )

            FilterOperator.AND -> FilterOperatorSpec(
                operator,
                OperatorTarget.LOGICAL,
                ValueRule.NONE,
                nodeMatchesAll = { node -> (node as AndFilter).operands.all { it.spec.matchesAll(it) } },
            )
            FilterOperator.OR -> FilterOperatorSpec(
                operator,
                OperatorTarget.LOGICAL,
                ValueRule.NONE,
                nodeMatchesAll = { node -> (node as OrFilter).operands.any { it.spec.matchesAll(it) } },
            )
            FilterOperator.NOR -> FilterOperatorSpec(
                operator,
                OperatorTarget.LOGICAL,
                ValueRule.NONE,
                baseCost = OperatorCost.EXPENSIVE
            )

            FilterOperator.EQ -> field(
                operator,
                ValueRule.DOMAIN,
                QueryCapability.EXACT_MATCH,
                nodeCapability = ::equalityCapability,
                nodeCost = ::equalityCost,
                lowering = Lowering.Rewrite(::lowerNullEquality),
            )
            FilterOperator.NE -> field(
                operator,
                ValueRule.DOMAIN,
                QueryCapability.EXACT_MATCH,
                baseCost = OperatorCost.EXPENSIVE,
                nodeCapability = ::equalityCapability,
                lowering = Lowering.Rewrite(::lowerNullEquality),
            )
            FilterOperator.IN -> field(
                operator,
                ValueRule.DOMAIN,
                QueryCapability.EXACT_MATCH,
                listSize = { (it as InFilter).values.size },
            )
            FilterOperator.NOT_IN -> field(
                operator,
                ValueRule.DOMAIN,
                QueryCapability.EXACT_MATCH,
                baseCost = OperatorCost.EXPENSIVE,
                listSize = { (it as NotInFilter).values.size },
            )
            FilterOperator.CONTAINS_ALL -> field(
                operator,
                ValueRule.COLLECTION_DOMAIN,
                QueryCapability.EXACT_MATCH,
                listSize = { (it as ContainsAllFilter).values.size },
            )

            FilterOperator.CONTAINS,
            FilterOperator.ENDS_WITH,
            -> field(
                operator,
                ValueRule.NONE,
                QueryCapability.LITERAL_MATCH,
                baseCost = OperatorCost.EXPENSIVE,
            )

            FilterOperator.STARTS_WITH -> field(
                operator,
                ValueRule.NONE,
                QueryCapability.LITERAL_MATCH,
                nodeCost = ::startsWithCost,
            )

            FilterOperator.GT,
            FilterOperator.GTE,
            FilterOperator.LT,
            FilterOperator.LTE,
            FilterOperator.BETWEEN,
            -> field(operator, ValueRule.DOMAIN, QueryCapability.RANGE)

            FilterOperator.IS_EMPTY -> field(
                operator,
                ValueRule.COLLECTION,
                QueryCapability.PRESENCE,
                baseCost = OperatorCost.EXPENSIVE
            )
            FilterOperator.IS_EMPTY_STRING -> field(
                operator,
                ValueRule.SINGLE_STRING,
                QueryCapability.EXACT_MATCH,
                lowering = Lowering.Rewrite { node ->
                    EqualFilter((node as IsEmptyStringFilter).field, EMPTY_STRING)
                },
            )
            FilterOperator.IS_NOT_EMPTY_STRING -> field(
                operator,
                ValueRule.SINGLE_STRING,
                QueryCapability.EXACT_MATCH,
                baseCost = OperatorCost.EXPENSIVE,
                // Lowered to IS_NOT_NULL, which asks PRESENCE.
                loweredCapabilities = setOf(QueryCapability.PRESENCE),
                lowering = Lowering.Rewrite { node ->
                    val field = (node as IsNotEmptyStringFilter).field
                    AndFilter(listOf(IsNotNullFilter(field), NotEqualFilter(field, EMPTY_STRING)))
                },
            )

            FilterOperator.EXISTS -> field(operator, ValueRule.NONE, QueryCapability.PRESENCE)

            FilterOperator.IS_NULL,
            FilterOperator.IS_NOT_NULL,
            FilterOperator.NOT_EXISTS,
            -> field(
                operator,
                ValueRule.NONE,
                QueryCapability.PRESENCE,
                baseCost = OperatorCost.EXPENSIVE,
            )

            FilterOperator.TODAY,
            FilterOperator.BEFORE_TODAY,
            FilterOperator.TOMORROW,
            FilterOperator.THIS_WEEK,
            FilterOperator.NEXT_WEEK,
            FilterOperator.LAST_WEEK,
            FilterOperator.THIS_MONTH,
            FilterOperator.LAST_MONTH,
            FilterOperator.RECENT_DAYS,
            FilterOperator.EARLIER_DAYS,
            FilterOperator.YESTERDAY,
            FilterOperator.NEXT_MONTH,
            FilterOperator.LAST_YEAR,
            FilterOperator.THIS_YEAR,
            FilterOperator.NEXT_YEAR,
            FilterOperator.BEFORE_NOW,
            FilterOperator.AFTER_NOW,
            -> field(
                operator,
                ValueRule.TEMPORAL,
                QueryCapability.RANGE,
                lowering = Lowering.RelativeTime,
            )

            FilterOperator.SEARCH -> FilterOperatorSpec(
                operator,
                OperatorTarget.MODEL_OR_FIELDS,
                ValueRule.NONE,
                baseCapability = QueryCapability.FULL_TEXT_TERMS,
                nodeCapability = ::searchCapability,
            )

            FilterOperator.ELEMENT_MATCH -> field(
                operator,
                ValueRule.ELEMENT_SCOPE,
                QueryCapability.ELEMENT_SCOPE,
            )

            FilterOperator.EXPRESSION -> FilterOperatorSpec(
                operator,
                OperatorTarget.EXPRESSION,
                ValueRule.NONE,
                baseCost = OperatorCost.EXPENSIVE,
            )
        }

        private fun system(
            operator: FilterOperator,
            field: SystemField,
            listSize: ((FilterExpression) -> Int)? = null,
        ) = FilterOperatorSpec(
            operator,
            OperatorTarget.SYSTEM_FIELD,
            ValueRule.NONE,
            systemField = field,
            baseCapability = QueryCapability.EXACT_MATCH,
            listSize = listSize,
        )

        private fun field(
            operator: FilterOperator,
            valueRule: ValueRule,
            capability: QueryCapability,
            baseCost: OperatorCost = OperatorCost.NORMAL,
            nodeCost: ((FilterExpression) -> OperatorCost)? = null,
            nodeCapability: ((FilterExpression) -> QueryCapability)? = null,
            lowering: Lowering? = null,
            listSize: ((FilterExpression) -> Int)? = null,
            loweredCapabilities: Set<QueryCapability> = emptySet(),
        ) = FilterOperatorSpec(
            operator,
            OperatorTarget.FIELD,
            valueRule,
            baseCapability = capability,
            nodeCapability = nodeCapability,
            baseCost = baseCost,
            nodeCost = nodeCost,
            lowering = lowering,
            listSize = listSize,
            loweredCapabilities = loweredCapabilities,
        )

        /**
         * `EQ` / `NE` of `null` ask whether the field is absent or present: `IS_NULL` / `IS_NOT_NULL`. A JSON null in a
         * tree is the same `null` ([isNullValue]), in what it lowers to as in its capability and its cost.
         */
        private fun lowerNullEquality(node: FilterExpression): FilterExpression = when (node) {
            is EqualFilter -> if (node.value.isNullValue) IsNullFilter(node.field) else node
            is NotEqualFilter -> if (node.value.isNullValue) IsNotNullFilter(node.field) else node
            else -> error("Unexpected equality filter [${node.operator}].")
        }

        /** Equality with `null` asks whether the field is present, not for an exact match. */
        private fun equalityCapability(node: FilterExpression): QueryCapability {
            val value = when (node) {
                is EqualFilter -> node.value
                is NotEqualFilter -> node.value
                else -> error("Unexpected equality filter [${node.operator}].")
            }
            return if (value.isNullValue) QueryCapability.PRESENCE else QueryCapability.EXACT_MATCH
        }

        /**
         * `EQ` of `null` is lowered to `IS_NULL` and costs what `IS_NULL` costs: an entry gate that refuses `IS_NULL`
         * refuses it too, judged on the query as submitted.
         */
        private fun equalityCost(node: FilterExpression): OperatorCost =
            if ((node as EqualFilter).value.isNullValue) OperatorCost.EXPENSIVE else OperatorCost.NORMAL

        private fun startsWithCost(node: FilterExpression): OperatorCost {
            node as StartsWithFilter
            return if (node.value.isEmpty() || node.stringComparison == StringComparison.CASE_INSENSITIVE) {
                OperatorCost.EXPENSIVE
            } else {
                OperatorCost.NORMAL
            }
        }

        private fun searchCapability(node: FilterExpression): QueryCapability {
            node as SearchFilter
            return if (node.mode == SearchMode.TERMS) QueryCapability.FULL_TEXT_TERMS else QueryCapability.FULL_TEXT_PHRASE
        }

        private const val EMPTY_STRING = ""

        // Declared last: building the table reads the helpers and constants above.
        private val SPECS: List<FilterOperatorSpec> = FilterOperator.entries.map(::specOf)
    }
}

@InternalWowApi
val FilterOperator.spec: FilterOperatorSpec
    get() = FilterOperatorSpec.of(this)

@InternalWowApi
val FilterExpression.spec: FilterOperatorSpec
    get() = operator.spec
