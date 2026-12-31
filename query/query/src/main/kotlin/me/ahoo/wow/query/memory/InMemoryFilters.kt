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

import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.CaseFolding
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FieldPredicate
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
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.RelativeTimeFilter
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.query.childFilters
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.compareScalars
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.resolve.ResolvedField
import me.ahoo.wow.query.resolve.ignoreCase
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.epochMilliOrNull
import me.ahoo.wow.query.schema.operationValues
import me.ahoo.wow.spi.json.query.EventStreamFields
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/**
 * Where a filter or an aggregation input is read: a record, and the elements an aggregation expanded or an
 * `ELEMENT_MATCH` entered, innermost last, each under the absolute physical path of its container.
 */
internal class RecordScope(
    val record: ObjectNode,
    private val elements: List<Pair<QueryField<*>, JsonNode>> = emptyList()
) {
    fun enter(container: QueryField<*>, element: JsonNode): RecordScope = RecordScope(
        record,
        elements + (container to element)
    )

    /** The values [field] reads here: from the element of its physical parent, or from the record at the root. */
    fun values(field: ResolvedField): List<JsonNode> {
        val parent = field.physicalParent ?: return record.valuesAt(field.physicalField)
        val element = elements.lastOrNull { it.first == parent }?.second
            ?: throw QueryExecutionException("Field [${field.logicalField}] is read outside its element scope.")
        return element.valuesAt(field.relativePhysicalField)
    }
}

/**
 * Evaluates admitted filters with the canonical semantics, every operator a schema can grant included. A dataset's
 * access restriction ([DatasetAccess]) reads the current access record [access] gives of each row's aggregate, and
 * matches nothing where it gives none.
 */
internal class InMemoryFilters(private val query: AdmittedQuery<*>, private val access: RowAccess? = null) {
    /**
     * Evaluates [filter] on [scope] using the same non-finite float rule as the SQL backends (#10747): top-level `AND`
     * conjuncts that neither read a float nor compute run first, so rows excluded by an identity, tenant, or access
     * filter never fail, and those that compute without a float next, so a row they exclude has no float checked; on
     * any surviving row, every float-capable field compared or computed by the remaining filter (including inside
     * `OR`, `NOR`, and sibling `AND` float predicates) is verified finite before evaluating those predicates. A float
     * of an element counts as read: it is verified in every element that the rest of its own predicate leaves in,
     * whichever element or operand would have decided the answer first ([checkFloats]).
     */
    fun matches(
        filter: FilterExpression,
        scope: RecordScope,
        nonFiniteMessage: (String) -> String = ::fieldNonFiniteMessage,
    ): Boolean {
        val deferred = checkedConjuncts(filter, scope, nonFiniteMessage) ?: return false
        return deferred.all { evaluate(it, scope, nonFiniteMessage) }
    }

    /**
     * The `AND` conjuncts of [filter] that read a float, every float they read verified finite ([checkFloats]), or
     * `null`, and none verified, where a conjunct that reads none leaves [scope] out.
     */
    private fun checkedConjuncts(
        filter: FilterExpression,
        scope: RecordScope,
        nonFiniteMessage: (String) -> String,
    ): List<FilterExpression>? {
        val conjuncts = ArrayList<FilterExpression>()
        flattenAnd(filter, conjuncts)
        val (deferred, finite) = conjuncts.partition { holds(it) { part -> floatFieldsIn(part).isNotEmpty() } }
        // Computing fails on a stored number of any type beyond a double's range: another tenant's rows are out by then.
        val (computed, immediate) = finite.partition { holds(it) { part -> part is ExpressionFilter } }
        if (immediate.any { !evaluate(it, scope, nonFiniteMessage) }) return null
        computed.forEach { checkComputed(it, scope, nonFiniteMessage) }
        if (computed.any { !evaluate(it, scope, nonFiniteMessage) }) return null
        deferred.forEach { checkFloats(it, scope, nonFiniteMessage) }
        return deferred
    }

    /** Fails with [nonFiniteMessage] where an expression inside [filter] reads a number beyond a double's range. */
    private fun checkComputed(filter: FilterExpression, scope: RecordScope, nonFiniteMessage: (String) -> String) {
        when (filter) {
            is AndFilter, is OrFilter, is NorFilter ->
                filter.childFilters().forEach { checkComputed(it, scope, nonFiniteMessage) }
            is ExpressionFilter -> checkExpressionFields(filter.expression, scope, nonFiniteMessage)
            else -> Unit
        }
    }

    private fun checkExpressionFields(
        expression: AggregationExpression,
        scope: RecordScope,
        nonFiniteMessage: (String) -> String,
    ) {
        when (expression) {
            is AggregationExpression.Field -> {
                val resolved = query.field(expression.field)
                val value = scope.values(resolved).singleOrNull()?.numberOrNull()
                if (value != null && !value.isFinite()) {
                    throw QueryExecutionException(nonFiniteMessage(resolved.logicalField.path))
                }
            }
            is AggregationExpression.Binary -> {
                checkExpressionFields(expression.left, scope, nonFiniteMessage)
                checkExpressionFields(expression.right, scope, nonFiniteMessage)
            }
            is AggregationExpression.Constant, is AggregationExpression.DateDiff -> Unit
        }
    }

    /**
     * Fails with [nonFiniteMessage] where a float [filter] reads here is not finite, or where an expression reads a
     * stored number beyond a double's range. It visits every operand and every element, so that no answer depends on
     * the order they are in; an element is left out as a row is, by a conjunct of its own predicate that reads no
     * float ([checkedConjuncts]).
     */
    private fun checkFloats(filter: FilterExpression, scope: RecordScope, nonFiniteMessage: (String) -> String) {
        when (filter) {
            is AndFilter, is OrFilter, is NorFilter ->
                filter.childFilters().forEach { checkFloats(it, scope, nonFiniteMessage) }
            is ElementMatchFilter -> if (!restrictsAccess(filter)) {
                elements(filter, scope).forEach { checkedConjuncts(filter.predicate, it, nonFiniteMessage) }
            }
            else -> {
                if (filter is ExpressionFilter) checkExpressionFields(filter.expression, scope, nonFiniteMessage)
                floatFieldsIn(filter).forEach { field ->
                    if (scope.values(field).flattened().any(JsonNode::isNonFiniteNumber)) {
                        throw QueryExecutionException(nonFiniteMessage(field.logicalField.path))
                    }
                }
            }
        }
    }

    /** The scope of each element [filter] matches its predicate against, entered from [scope]. */
    private fun elements(filter: ElementMatchFilter, scope: RecordScope): List<RecordScope> {
        val container = query.field(filter.field)
        return scope.values(container).flattened().filter { it.isObject }
            .map { scope.enter(container.physicalField, it) }
    }

    /**
     * Whether [test] says so of [filter] or of a filter within it, an element's predicate included; not that of an
     * access restriction, which names attributes of the access record and no field of the query.
     */
    private fun holds(filter: FilterExpression, test: (FilterExpression) -> Boolean): Boolean {
        if (test(filter)) return true
        if (filter is ElementMatchFilter && restrictsAccess(filter)) return false
        return filter.childFilters().any { holds(it, test) }
    }

    /** Whether [filter] is an access restriction, of a dataset or of one of its sources, and enters no element. */
    private fun restrictsAccess(filter: ElementMatchFilter): Boolean =
        filter.field == DatasetAccess.FIELD || DatasetAccess.aliasOf(filter.field) != null

    @Suppress("CyclomaticComplexMethod") // One exhaustive table: a branch per kind of filter.
    private fun evaluate(
        filter: FilterExpression,
        scope: RecordScope,
        nonFiniteMessage: (String) -> String,
    ): Boolean = when (filter) {
        MatchAllFilter -> true
        MatchNoneFilter -> false
        is AndFilter -> filter.operands.all { evaluate(it, scope, nonFiniteMessage) }
        is OrFilter -> filter.operands.any { evaluate(it, scope, nonFiniteMessage) }
        is NorFilter -> filter.operands.none { evaluate(it, scope, nonFiniteMessage) }
        is IdFilter -> system(filter, scope) == filter.value
        is IdsFilter -> system(filter, scope) in filter.values
        is AggregateIdFilter -> system(filter, scope) == filter.value
        is AggregateIdsFilter -> system(filter, scope) in filter.values
        is TenantIdFilter -> system(filter, scope) == filter.value
        is OwnerIdFilter -> system(filter, scope) == filter.value
        is SpaceIdFilter -> system(filter, scope) == filter.value
        is DeletionFilter -> deletion(filter, scope)
        is ElementMatchFilter -> if (filter.field == DatasetAccess.FIELD) {
            access?.of(scope.record)?.let { accessMatches(filter.predicate, it) } == true
        } else {
            elements(filter, scope).any { matches(filter.predicate, it, nonFiniteMessage) }
        }
        is ExpressionFilter -> evaluateExpression(filter.expression, scope, nonFiniteMessage)?.let {
            compare(it, filter.comparison, filter.value)
        } == true
        is SearchFilter -> throw QueryExecutionException("The in-memory backend grants no full-text search.")
        is RelativeTimeFilter -> throw QueryExecutionException("Relative time reaches a backend as a range.")
        else -> field(filter, scope, nonFiniteMessage)
    }

    private fun flattenAnd(filter: FilterExpression, target: MutableList<FilterExpression>) {
        when (filter) {
            MatchAllFilter -> Unit
            is AndFilter -> filter.operands.forEach { flattenAnd(it, target) }
            else -> target += filter
        }
    }

    private fun floatFieldsIn(filter: FilterExpression): List<ResolvedField> {
        val found = LinkedHashMap<String, ResolvedField>()
        collectFloatFields(filter, found)
        return found.values.toList()
    }

    private fun collectFloatFields(filter: FilterExpression, target: MutableMap<String, ResolvedField>) {
        when (filter) {
            is AndFilter -> filter.operands.forEach { collectFloatFields(it, target) }
            is OrFilter -> filter.operands.forEach { collectFloatFields(it, target) }
            is NorFilter -> filter.operands.forEach { collectFloatFields(it, target) }
            is ExpressionFilter -> collectFloatFields(filter.expression, target)
            is EqualFilter, is NotEqualFilter, is InFilter, is NotInFilter, is ContainsAllFilter,
            is GreaterThanFilter, is GreaterThanOrEqualFilter, is LessThanFilter, is LessThanOrEqualFilter,
            is BetweenFilter,
            -> {
                val resolved = query.field(filter.field)
                if (mayHoldFloat(resolved)) target.putIfAbsent(resolved.logicalField.path, resolved)
            }
            else -> Unit
        }
    }

    private fun collectFloatFields(expression: AggregationExpression, target: MutableMap<String, ResolvedField>) {
        when (expression) {
            is AggregationExpression.Field -> {
                val resolved = query.field(expression.field)
                if (mayHoldFloat(resolved)) target.putIfAbsent(resolved.logicalField.path, resolved)
            }
            is AggregationExpression.Binary -> {
                collectFloatFields(expression.left, target)
                collectFloatFields(expression.right, target)
            }
            is AggregationExpression.Constant, is AggregationExpression.DateDiff -> Unit
        }
    }

    private fun mayHoldFloat(field: ResolvedField): Boolean =
        field.definition.value.operationValues().any {
            it.kind == QueryValueKind.SCALAR && (it.valueTypes.isEmpty() || QueryValueType.DECIMAL in it.valueTypes)
        }

    private fun system(filter: FilterExpression, scope: RecordScope): String? =
        scope.record.valuesAt(query.systemField(filter).physicalField).firstOrNull()?.systemKeyText()

    private fun deletion(filter: DeletionFilter, scope: RecordScope): Boolean {
        val deleted = scope.record.valuesAt(query.systemField(filter).physicalField).firstOrNull()?.booleanValue() == true
        return when (filter.deletionState) {
            DeletionState.ACTIVE -> !deleted
            DeletionState.DELETED -> deleted
            DeletionState.ALL -> true
        }
    }

    /**
     * [predicate] of an access [record]: each field is an attribute of the record, its values compared as those of
     * any field.
     */
    internal fun accessMatches(predicate: FilterExpression, record: JsonNode): Boolean = when (predicate) {
        MatchAllFilter -> true
        MatchNoneFilter -> false
        is AndFilter -> predicate.operands.all { accessMatches(it, record) }
        is OrFilter -> predicate.operands.any { accessMatches(it, record) }
        is NorFilter -> predicate.operands.none { accessMatches(it, record) }
        is FieldPredicate -> compare(predicate, record.valuesAt(predicate.field), temporal = null)
        else -> throw QueryExecutionException("An access restriction compares no [${predicate.operator}].")
    }

    private fun field(
        filter: FilterExpression,
        scope: RecordScope,
        nonFiniteMessage: (String) -> String,
    ): Boolean {
        val predicate = checkNotNull(filter as? FieldPredicate)
        val field = query.field(predicate.field)
        val values = scope.values(field)
        if ((filter is ExistsFilter || filter is NotExistsFilter) && builtInAccess(predicate.field)) {
            return values.any { !it.isNull } == (filter is ExistsFilter)
        }
        if (readsNumericValue(filter) && values.flattened().any(JsonNode::isNonFiniteNumber)) {
            throw QueryExecutionException(nonFiniteMessage(field.logicalField.path))
        }
        return compare(filter, values, field.temporal)
    }

    private fun readsNumericValue(filter: FilterExpression): Boolean = when (filter) {
        is EqualFilter, is NotEqualFilter, is InFilter, is NotInFilter, is ContainsAllFilter,
        is GreaterThanFilter, is GreaterThanOrEqualFilter, is LessThanFilter, is LessThanOrEqualFilter,
        is BetweenFilter,
        -> true
        else -> false
    }

    /**
     * Whether [field] is a built-in access attribute of a stream, its owner or its space ([AccessAttribute.BUILT_IN]).
     * MongoDB and PostgreSQL leave one without a value out of what they store, so the existence of a built-in is its
     * value's on every backend: `EXISTS` and `NOT_EXISTS` of it read whether it has a value, while a record still
     * shows it as null.
     */
    private fun builtInAccess(field: QueryField<*>): Boolean {
        val name = field.path.removePrefix("${EventStreamFields.ACCESS}.")
        return name != field.path && name in AccessAttribute.BUILT_IN
    }

    /**
     * Whether [values], those a field holds, pass the field predicate [filter]; a date field compares instants.
     *
     * Admission lowers an equality with `null` to `IS_NULL` or `IS_NOT_NULL`, so none of a field reaches here. One of an
     * access attribute ([accessMatches]) is not lowered: it holds of a stored null, not of a record without the
     * attribute.
     */
    @Suppress("CyclomaticComplexMethod")
    private fun compare(filter: FilterExpression, values: List<JsonNode>, temporal: Temporal?): Boolean {
        return when (filter) {
            is EqualFilter -> values.any { it.matches(filter.value.operandNode(), temporal) }
            is NotEqualFilter -> values.none { it.matches(filter.value.operandNode(), temporal) }
            is InFilter -> filter.values.map { it.operandNode() }.let { operands ->
                values.any { value -> operands.any { value.matches(it, temporal) } }
            }
            is NotInFilter -> filter.values.map { it.operandNode() }.let { operands ->
                values.none { value -> operands.any { value.matches(it, temporal) } }
            }
            is ContainsAllFilter -> filter.values.map { it.operandNode() }.all { operand ->
                values.flattened().any { it.sameValue(operand, temporal) }
            }
            is GreaterThanFilter -> range(values, temporal, filter.value) { it > 0 }
            is GreaterThanOrEqualFilter -> range(values, temporal, filter.value) { it >= 0 }
            is LessThanFilter -> range(values, temporal, filter.value) { it < 0 }
            is LessThanOrEqualFilter -> range(values, temporal, filter.value) { it <= 0 }
            is BetweenFilter -> {
                val lower = ordering(temporal, filter.lowerBound) { it >= 0 }
                val upper = ordering(temporal, filter.upperBound) { it <= 0 }
                // One value meets both bounds: an element below the range and one above it are none within it.
                values.scalars().any { lower(it) && upper(it) }
            }
            is ContainsFilter -> text(
                values,
                filter.stringComparison
            ) { value, operand -> value.contains(operand) }(filter.value)
            is StartsWithFilter -> text(
                values,
                filter.stringComparison
            ) { value, operand -> value.startsWith(operand) }(filter.value)
            is EndsWithFilter -> text(
                values,
                filter.stringComparison
            ) { value, operand -> value.endsWith(operand) }(filter.value)
            is IsNullFilter -> values.isEmpty() || values.any { it.isNull }
            is IsNotNullFilter -> values.isNotEmpty() && values.none { it.isNull }
            is ExistsFilter -> values.isNotEmpty()
            is NotExistsFilter -> values.isEmpty()
            is IsEmptyFilter -> values.any { it.isArray && it.isEmpty }
            is IsEmptyStringFilter -> values.any { it.isString && it.stringValue().isEmpty() }
            is IsNotEmptyStringFilter -> values.isNotEmpty() && values.none {
                it.isNull || it.isString && it.stringValue().isEmpty()
            }
            else -> throw QueryExecutionException("Filter [${filter.operator}] is not a field predicate.")
        }
    }

    /** Whether some stored value orders against [operand] as [accepts] says. */
    private fun range(values: List<JsonNode>, temporal: Temporal?, operand: Any?, accepts: (Int) -> Boolean): Boolean =
        values.scalars().any(ordering(temporal, operand, accepts))

    /** The values a range compares: each element of an array, a null one left out. */
    private fun List<JsonNode>.scalars(): List<JsonNode> = flattened().filterNot { it.isNull }

    /** Whether a value orders against [operand] as [accepts] says; a date field compares instants. */
    private fun ordering(temporal: Temporal?, operand: Any?, accepts: (Int) -> Boolean): (JsonNode) -> Boolean {
        val bound = operand.operandNode()
        return { value ->
            val order = if (temporal == Temporal.Date) {
                val left = value.instant(temporal)
                val right = bound.instant(temporal)
                if (left == null || right == null) null else left.compareTo(right)
            } else {
                compareScalars(value, bound)
            }
            order != null && accepts(order)
        }
    }

    private fun text(
        values: List<JsonNode>,
        comparison: StringComparison,
        test: (String, String) -> Boolean,
    ): (String) -> Boolean = { operand ->
        val ignoreCase = comparison == StringComparison.CASE_INSENSITIVE
        values.flattened().filter { it.isString }.any { node ->
            val value = node.stringValue()
            if (ignoreCase) test(CaseFolding.fold(value), CaseFolding.fold(operand)) else test(value, operand)
        }
    }

    /**
     * The value of an aggregation [expression] here, or `null` when a field it reads holds no single number, a division
     * is by zero, or arithmetic over finite inputs overflows the double range. A stored non-finite float value, and a
     * stored decimal or integer beyond a double's range, fails immediately with [nonFiniteMessage] rather than
     * collapsing to `null`, which would leave its record out of the answer unsaid.
     */
    fun expression(
        expression: AggregationExpression,
        scope: RecordScope,
        nonFiniteMessage: (String) -> String = ::fieldNonFiniteMessage,
    ): Double? = evaluateExpression(expression, scope, nonFiniteMessage)

    private fun evaluateExpression(
        expression: AggregationExpression,
        scope: RecordScope,
        nonFiniteMessage: (String) -> String,
    ): Double? = when (expression) {
        is AggregationExpression.Field -> {
            val number = scope.values(query.field(expression.field)).singleOrNull()?.numberOrNull()
            if (number != null && !number.isFinite()) {
                throw QueryExecutionException(nonFiniteMessage(expression.field.path))
            }
            number
        }
        is AggregationExpression.Constant -> expression.value
        is AggregationExpression.Binary -> {
            val left = evaluateExpression(expression.left, scope, nonFiniteMessage)
            val right = evaluateExpression(expression.right, scope, nonFiniteMessage)
            if (left == null || right == null) null else binary(expression.operator, left, right)
        }
        is AggregationExpression.DateDiff -> {
            val from = instant(expression.from, scope)
            val to = instant(expression.to, scope)
            if (from == null || to == null) {
                null
            } else {
                // In decimals: two instants a long holds can be further apart than one does.
                BigDecimal.valueOf(to).subtract(BigDecimal.valueOf(from)).toDouble() / expression.unit.millis
            }
        }
    }

    private fun binary(operator: AggregationExpressionOperator, left: Double, right: Double): Double? = when (operator) {
        AggregationExpressionOperator.ADD -> left + right
        AggregationExpressionOperator.SUBTRACT -> left - right
        AggregationExpressionOperator.MULTIPLY -> left * right
        AggregationExpressionOperator.DIVIDE -> if (right == 0.0) null else left / right
    }?.takeIf { it.isFinite() }

    /** The instant [field] holds here, in epoch milliseconds. */
    fun instant(field: QueryField<*>, scope: RecordScope): Long? {
        val resolved = query.field(field)
        return scope.values(resolved).singleOrNull()?.instant(resolved.temporal)?.epochMilliOrNull()
    }

    companion object {
        fun fieldNonFiniteMessage(field: String): String = "Query result [$field] must be finite."

        fun compare(left: Double, operator: ComparisonOperator, right: Double): Boolean = when (operator) {
            ComparisonOperator.EQ -> left == right
            ComparisonOperator.NE -> left != right
            ComparisonOperator.GT -> left > right
            ComparisonOperator.GTE -> left >= right
            ComparisonOperator.LT -> left < right
            ComparisonOperator.LTE -> left <= right
        }
    }
}
