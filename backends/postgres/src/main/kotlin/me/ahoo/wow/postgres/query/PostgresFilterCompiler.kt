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

package me.ahoo.wow.postgres.query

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
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.policy.AccessFilters
import me.ahoo.wow.query.resolve.ResolvedField
import me.ahoo.wow.query.schema.QueryCardinality
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.math.BigDecimal
import java.util.concurrent.TimeUnit

/**
 * Compiles the admitted filters and expressions of one statement to SQL over a query table, with the canonical
 * semantics of the filter matrix (`FilterSemantics`, MongoDB's): a missing field and a JSON `null` are both null, a
 * negation matches the records without the field, a range or a literal match never does, and on a multi-valued
 * field a scalar operand matches any element while an array operand of `EQ` / `NE` is the whole array.
 *
 * A single-valued field compares its typed value ([PostgresSnapshotQueryExpressions.value]), the expression its
 * index is created on; a multi-valued one compares its `jsonb` node: containment (`@>`) for equality, `EXISTS` over its
 * elements for a range or a literal match. Every operand is bound ([SqlParameters]); an operand whose JSON type is not
 * the field's binds as a typed `NULL`, so it matches nothing, as a value of another type never equals it.
 *
 * Fields inside an `ELEMENT_MATCH` or an expanded aggregation element read the element: [enter] maps the element's
 * physical container to the SQL alias of the element row.
 */
@Suppress("LargeClass")
internal class PostgresFilterCompiler(
    private val query: AdmittedQuery<*>,
    private val parameters: SqlParameters,
    /** The expressions of the table the statement reads: the snapshot table's by default. */
    private val expressions: PostgresQueryExpressions = PostgresSnapshotQueryExpressions,
) {
    private val scopes = HashMap<QueryField<*>, String>()
    private var aliases = 0

    /** The resolution of [reference], a field node of the admitted query. */
    fun field(reference: QueryField<*>): ResolvedField = query.field(reference)

    /** A fresh alias for an element row. */
    fun nextAlias(): String = "e${++aliases}"

    /**
     * Reads the fields inside [container] from [element], a `jsonb` element expression, while [block] runs. Element
     * scopes nest by path, so a container is never its own descendant and no outer scope of it is hidden.
     */
    fun <T> within(container: QueryField<*>, element: String, block: () -> T): T {
        scopes[container] = element
        return try {
            block()
        } finally {
            scopes.remove(container)
        }
    }

    /** Reads the fields inside [container] from [element] from now on: an aggregation's expanded element. */
    fun enter(container: QueryField<*>, element: String) {
        scopes[container] = element
    }

    /** The SQL predicate of [filter]; it is never NULL where a negation reads it ([NorFilter]). */
    @Suppress("CyclomaticComplexMethod")
    fun filter(filter: FilterExpression): String = when (filter) {
        MatchAllFilter -> TRUE
        MatchNoneFilter -> FALSE
        is AndFilter -> and(filter)
        is OrFilter -> filter.operands.joinToString(" OR ", "(", ")") { filter(it) }
        is NorFilter -> "NOT coalesce(" + filter.operands.joinToString(" OR ", "(", ")") { filter(it) } + ", false)"
        is IdFilter -> system(filter, filter.value)
        is IdsFilter -> systemIn(filter, filter.values)
        is AggregateIdFilter -> system(filter, filter.value)
        is AggregateIdsFilter -> systemIn(filter, filter.values)
        is TenantIdFilter -> system(filter, filter.value)
        is OwnerIdFilter -> system(filter, filter.value)
        is SpaceIdFilter -> system(filter, filter.value)
        is DeletionFilter -> deletion(filter)
        is ElementMatchFilter -> elementMatch(filter)
        is ExpressionFilter -> "(${computed(filter.expression)} ${comparison(filter.comparison)} " +
            parameters.bind(SqlParameter.Float8(filter.value)) + "::float8)"
        is FieldPredicate -> predicate(filter)
        else -> throw QueryExecutionException("Filter [${filter.operator}] does not reach a PostgreSQL backend.")
    }

    private fun systemColumn(filter: FilterExpression): String =
        expressions.value(query.systemField(filter).physicalField, PostgresQueryType.TEXT)

    private fun system(filter: FilterExpression, value: String): String =
        if (value.holdsNul()) FALSE else "${systemColumn(filter)} = ${parameters.bind(SqlParameter.Text(value))}"

    private fun systemIn(filter: FilterExpression, values: List<String>): String {
        val held = values.filterNot { it.holdsNul() }
        if (held.isEmpty()) return FALSE
        return "${systemColumn(filter)} = ANY(${parameters.bind(SqlParameter.Array(TEXT_ARRAY, held))})"
    }

    private fun deletion(filter: DeletionFilter): String {
        val column = expressions.value(
            query.systemField(filter).physicalField,
            PostgresQueryType.BOOLEAN
        )
        return when (filter.deletionState) {
            DeletionState.ACTIVE -> "NOT $column"
            DeletionState.DELETED -> column
            DeletionState.ALL -> TRUE
        }
    }

    /**
     * An AND of [filter]'s operands: each pair `EXISTS f` and `IS_NULL f` of a declared access attribute
     * ([AccessFilters.declaredNulls]) compiles to one null-safe comparison (`IS NOT DISTINCT FROM 'null'::jsonb`).
     * The attribute's JSONB node is SQL `NULL` for a missing key and JSON `null` for an explicit one, so the single
     * predicate says "there and null" without ever yielding SQL `NULL`, keeping negations (`NOR`) exact (#7425).
     */
    private fun and(filter: AndFilter): String {
        val (nulls, rest) = AccessFilters.declaredNulls(filter.operands) { query.field(it).logicalField }
        val pairs = nulls.map { "(${node(query.field(it))} IS NOT DISTINCT FROM 'null'::jsonb)" }
        return (pairs + rest.map { filter(it) }).joinToString(" AND ", "(", ")")
    }

    private fun elementMatch(filter: ElementMatchFilter): String {
        val container = query.field(filter.field)
        val alias = nextAlias()
        val elements = objectElements(node(container), alias)
        val predicate = within(container.physicalField, "$alias.v") { filter(filter.predicate) }
        return "EXISTS (SELECT 1 FROM $elements WHERE jsonb_typeof($alias.v) = 'object' AND $predicate)"
    }

    @Suppress("CyclomaticComplexMethod")
    private fun predicate(filter: FieldPredicate): String {
        val field = query.field(filter.field)
        nulPredicate(field, filter)?.let { return it }
        return when (filter) {
            is EqualFilter -> equal(field, filter.value.json())
            is NotEqualFilter -> notEqual(field, filter.value.json())
            is InFilter -> member(field, filter.values.map { it.json() })
            is NotInFilter -> "(${member(field, filter.values.map { it.json() })}) IS NOT TRUE"
            is ContainsAllFilter -> containsAll(field, filter.values.map { it.json() })
            is GreaterThanFilter -> range(field, ">", filter.value.json())
            is GreaterThanOrEqualFilter -> range(field, ">=", filter.value.json())
            is LessThanFilter -> range(field, "<", filter.value.json())
            is LessThanOrEqualFilter -> range(field, "<=", filter.value.json())
            is BetweenFilter -> "(" + range(field, ">=", filter.lowerBound.json()) + " AND " +
                range(field, "<=", filter.upperBound.json()) + ")"
            is ContainsFilter -> literal(field, filter.value, filter.stringComparison, leading = true, trailing = true)
            is StartsWithFilter ->
                literal(field, filter.value, filter.stringComparison, leading = false, trailing = true)
            is EndsWithFilter -> literal(field, filter.value, filter.stringComparison, leading = true, trailing = false)
            is IsNullFilter -> isNull(field)
            is IsNotNullFilter -> "coalesce(jsonb_typeof(${node(field)}), 'null') <> 'null'"
            is ExistsFilter -> "(${node(field)} IS NOT NULL)"
            is NotExistsFilter -> "(${node(field)} IS NULL)"
            is IsEmptyFilter -> "(${node(field)} = '[]'::jsonb)"
            // Admission lowers IS_EMPTY_STRING, IS_NOT_EMPTY_STRING and relative time; SEARCH is never granted.
            else -> throw QueryExecutionException("Filter [${filter.operator}] does not reach a PostgreSQL backend.")
        }
    }

    private fun isNull(field: ResolvedField): String = "coalesce(jsonb_typeof(${node(field)}), 'null') = 'null'"

    /**
     * [filter] where an operand holds a NUL, which PostgreSQL's `text` and `jsonb` refuse (`22P05`), so none is bound
     * (#7594). No stored text holds one either, and text compares by code point (`COLLATE "C"`), where a NUL is the
     * least: an equality, a containment or a literal match of such an operand matches nothing, its negation matches
     * as no equality would, a membership drops it, and a range compares with what precedes the first NUL (`< "a\u0000b"`
     * is `<= "a"`, `> "a\u0000b"` is `> "a"`). `null` where no operand holds a NUL.
     */
    @Suppress("CyclomaticComplexMethod")
    private fun nulPredicate(field: ResolvedField, filter: FieldPredicate): String? = when (filter) {
        is EqualFilter -> FALSE.takeIf { filter.value.json().holdsNul() }
        is NotEqualFilter -> TRUE.takeIf { filter.value.json().holdsNul() }
        is InFilter -> heldMembers(filter.values)?.let { held ->
            if (held.isEmpty()) FALSE else member(field, held)
        }
        is NotInFilter -> heldMembers(filter.values)?.let { held ->
            if (held.isEmpty()) TRUE else "(${member(field, held)}) IS NOT TRUE"
        }
        is ContainsAllFilter -> FALSE.takeIf { filter.values.any { it.json().holdsNul() } }
        is GreaterThanFilter -> nulRange(field, ">", filter.value)
        is GreaterThanOrEqualFilter -> nulRange(field, ">", filter.value)
        is LessThanFilter -> nulRange(field, "<=", filter.value)
        is LessThanOrEqualFilter -> nulRange(field, "<=", filter.value)
        is BetweenFilter -> if (filter.lowerBound.json().holdsNul() || filter.upperBound.json().holdsNul()) {
            "(" + (nulRange(field, ">", filter.lowerBound) ?: range(field, ">=", filter.lowerBound.json())) +
                " AND " + (nulRange(field, "<=", filter.upperBound) ?: range(field, "<=", filter.upperBound.json())) +
                ")"
        } else {
            null
        }
        is ContainsFilter -> FALSE.takeIf { filter.value.holdsNul() }
        is StartsWithFilter -> FALSE.takeIf { filter.value.holdsNul() }
        is EndsWithFilter -> FALSE.takeIf { filter.value.holdsNul() }
        else -> null
    }

    /** The operands of a membership without those holding a NUL, or `null` where none holds one. */
    private fun heldMembers(values: List<Any?>): List<JsonNode>? {
        val operands = values.map { it.json() }
        return operands.filterNot { it.holdsNul() }.takeIf { it.size != operands.size }
    }

    /** A range on a text [operand] holding a NUL, as [operator] on what precedes the NUL; `null` for any other. */
    private fun nulRange(field: ResolvedField, operator: String, operand: Any?): String? {
        val node = operand.json()
        if (!node.isString || !node.holdsNul()) return null
        return range(field, operator, nodes.stringNode(node.stringValue().substringBefore(NUL)))
    }

    /** Admission lowers an `EQ` or `NE` of `null` to `IS_NULL` / `IS_NOT_NULL`, so [operand] is never null here. */
    private fun equal(field: ResolvedField, operand: JsonNode): String = when {
        operand.isArray -> "(${node(field)} = ${json(operand)})"
        field.multiValued -> "(${node(field)} @> ${json(operand)})"
        else -> {
            val (value, type) = typed(field)
            "($value = ${scalar(type, operand)})"
        }
    }

    private fun notEqual(field: ResolvedField, operand: JsonNode): String = when {
        operand.isArray -> "(${node(field)} IS DISTINCT FROM ${json(operand)})"
        else -> "(${equal(field, operand)}) IS NOT TRUE"
    }

    /**
     * A membership of many values is one containment `@>` of each operand, ORed: the form a GIN index of the key serves
     * (`@> ANY` is not), and the same answer whether the stored value is an array or a scalar.
     */
    private fun member(field: ResolvedField, operands: List<JsonNode>): String {
        if (field.multiValued) {
            return operands.joinToString(" OR ", "(", ")") { "${node(field)} @> ${json(it)}" }
        }
        val (value, type) = typed(field)
        return "($value = ANY(${array(type, operands)}))"
    }

    /**
     * A containment of every operand, of a collection (the resolver refuses it on any other field; a filter has at
     * least one operand): one containment `@>` of each, ANDed, the form a GIN index of the key serves, which answers
     * as the array form does whether the stored value is an array or a scalar.
     */
    private fun containsAll(field: ResolvedField, operands: List<JsonNode>): String =
        operands.joinToString(" AND ", "(", ")") { "${node(field)} @> ${json(it)}" }

    private fun range(field: ResolvedField, operator: String, operand: JsonNode): String =
        anyValue(field) { value, type -> "$value $operator ${scalar(type, operand)}" }

    /**
     * A literal match of [operand], after anything when [leading], before anything when [trailing]. Case-sensitive, a
     * `LIKE`. Ignoring case, the regular expression of the texts that fold equal to it ([CaseFolding.pattern]),
     * matched case-sensitively (`~`): no `lower()`, whose answer is the database's collation's, so a database of the
     * `C` locale lowers ASCII only and a Turkish one lowers `I` to `ı`. Neither form uses an index.
     */
    private fun literal(
        field: ResolvedField,
        operand: String,
        comparison: StringComparison,
        leading: Boolean,
        trailing: Boolean,
    ): String = anyValue(field) { value, _ ->
        if (comparison == StringComparison.CASE_INSENSITIVE) {
            val pattern = (if (leading) "" else "^") + CaseFolding.pattern(operand) + (if (trailing) "" else "$")
            val bytes = pattern.toByteArray(Charsets.UTF_8).size
            if (bytes > MAX_PATTERN_BYTES) {
                throw QueryViolation.StorageUnsupported(
                    "an ignore-case match of a ${operand.length}-character operand, whose regular expression of " +
                        "$bytes bytes passes the $MAX_PATTERN_BYTES PostgreSQL is sent",
                    field.logicalField,
                ).rejection()
            }
            "$value ~ ${parameters.bind(SqlParameter.Text(pattern))}"
        } else {
            val pattern = (if (leading) "%" else "") + operand.escapeLike() + (if (trailing) "%" else "")
            "$value LIKE ${parameters.bind(SqlParameter.Text(pattern))} ESCAPE '\\'"
        }
    }

    /**
     * [predicate] over the typed value of a single-valued field, or `EXISTS` of an element of a multi-valued one
     * satisfying it: a scalar stored in a multi-valued field counts as its one element.
     */
    private fun anyValue(field: ResolvedField, predicate: (String, PostgresQueryType) -> String): String {
        val type = type(field)
        if (!field.multiValued) return "(${predicate(typed(field).first, type)})"
        val alias = nextAlias()
        val element = expressions.value("$alias.v", emptyList(), type)
        return "EXISTS (SELECT 1 FROM ${arrayElements(node(field), alias)} WHERE ${predicate(element, type)})"
    }

    /** The typed value of [field] and its type, read where [field] lies: the record, or its element. */
    fun typed(field: ResolvedField): Pair<String, PostgresQueryType> {
        val type = type(field)
        val value = locate(field) { base, segments ->
            if (base == null) {
                expressions.value(field.physicalField, type)
            } else {
                expressions.value(base, segments, type)
            }
        }
        return value to type
    }

    /** The `jsonb` node of [field], read where [field] lies. */
    fun node(field: ResolvedField): String = locate(field) { base, segments ->
        if (base == null) {
            expressions.node(field.physicalField)
        } else {
            expressions.node(base, segments)
        }
    }

    private fun <T> locate(field: ResolvedField, read: (String?, List<String>) -> T): T {
        val parent = field.physicalParent ?: return read(null, emptyList())
        // Admission resolves a field inside an element scope only within that scope, which the caller entered.
        return read(scopes.getValue(parent), field.relativePhysicalField.path.split('.'))
    }

    fun type(field: ResolvedField): PostgresQueryType = PostgresQueryType.require(
        field.storageTypes,
        field.logicalField
    )

    /**
     * The numeric SQL value an aggregation metric reads: a plain field's own value, in `numeric` (an `integer` or
     * `bigint` column enters as `numeric`), so its SUM, AVG, MIN and MAX are exact as the stored decimals; any other
     * expression is a computed value ([computed]).
     */
    fun numeric(expression: AggregationExpression): String = when (expression) {
        is AggregationExpression.Field -> {
            val field = query.field(expression.field)
            val (value, type) = typed(field)
            requireExecution(type.numeric) { "Field [${field.logicalField}] is not numeric." }
            if (type == PostgresQueryType.NUMERIC) value else "($value)::numeric"
        }
        else -> computed(expression)
    }

    /**
     * The SQL value of a computed [expression] (an `expression` filter, a group, a metric over an expression): a
     * double (`float8`), as `AggregationExpression` computes on every backend, a field read as one and a constant bound
     * as one; `NULL` where a field holds no number or a divisor is 0.
     */
    fun computed(expression: AggregationExpression): String = when (expression) {
        is AggregationExpression.Field -> "(${numeric(expression)})::float8"
        is AggregationExpression.Constant -> "${parameters.bind(SqlParameter.Float8(expression.value))}::float8"
        is AggregationExpression.Binary -> {
            val left = computed(expression.left)
            val right = computed(expression.right)
            when (expression.operator) {
                AggregationExpressionOperator.ADD -> "($left + $right)"
                AggregationExpressionOperator.SUBTRACT -> "($left - $right)"
                AggregationExpressionOperator.MULTIPLY -> "($left * $right)"
                AggregationExpressionOperator.DIVIDE -> "($left / NULLIF($right, 0))"
            }
        }
        is AggregationExpression.DateDiff -> {
            val from = epochMillis(expression.from)
            val to = epochMillis(expression.to)
            "((($to - $from))::float8 / ${expression.unit.millis})"
        }
    }

    /** The instant [reference] holds, in epoch milliseconds; admission granted it a temporal capability, an epoch. */
    fun epochMillis(reference: QueryField<*>): String {
        val field = query.field(reference)
        val value = typed(field).first
        // Admission grants temporal operations only to an epoch: this storage does not support date strings.
        val unit = (field.temporal as Temporal.Epoch).timeUnit
        val perUnit = unit.toNanos(1)
        return when {
            unit == TimeUnit.MILLISECONDS -> value
            perUnit > NANOS_PER_MILLI -> "($value * ${perUnit / NANOS_PER_MILLI})"
            else -> "floor($value / ${NANOS_PER_MILLI / perUnit}.0)"
        }
    }

    private fun scalar(type: PostgresQueryType, operand: JsonNode): String = parameters.bind(
        scalarParameter(type, operand)
    )

    private fun array(type: PostgresQueryType, operands: List<JsonNode>): String {
        val values = operands.map { scalarParameter(type, it) }
        val parameter = when (type) {
            PostgresQueryType.TEXT -> SqlParameter.Array(
                TEXT_ARRAY,
                values.mapNotNull { (it as SqlParameter.Text).value }
            )
            PostgresQueryType.BOOLEAN -> SqlParameter.Array(
                "bool",
                values.mapNotNull { (it as SqlParameter.Bool).value }
            )
            PostgresQueryType.INTEGER, PostgresQueryType.BIGINT -> integralArray(values, operands)
            else -> SqlParameter.Array("numeric", operands.mapNotNull { it.decimal() })
        }
        return parameters.bind(parameter)
    }

    private fun json(node: JsonNode): String =
        parameters.bind(SqlParameter.Json(WowJson.mapper.writeValueAsString(node))) + "::jsonb"

    private val ResolvedField.multiValued: Boolean
        get() = cardinality != QueryCardinality.SINGLE

    companion object {
        /**
         * The longest ignore-case pattern sent, in UTF-8 bytes, as MongoDB's (`MongoMatchCompiler.MAX_PATTERN_BYTES`):
         * PostgreSQL refuses a regular expression it finds too complex (SQLSTATE 2201B) by the states its automaton
         * takes, which a folding pattern of some 128 KB reaches; this bound stays well below that for every class
         * the core's folding writes. An operand of about 8,000 letters reaches it.
         */
        const val MAX_PATTERN_BYTES: Int = 32_764

        const val TRUE = "TRUE"
        const val FALSE = "FALSE"
        private const val TEXT_ARRAY = "text"
        private const val NANOS_PER_MILLI = 1_000_000L
        val nodes: JsonNodeFactory = JsonNodeFactory.instance

        fun comparison(operator: ComparisonOperator): String = when (operator) {
            ComparisonOperator.EQ -> "="
            ComparisonOperator.NE -> "<>"
            ComparisonOperator.GT -> ">"
            ComparisonOperator.GTE -> ">="
            ComparisonOperator.LT -> "<"
            ComparisonOperator.LTE -> "<="
        }

        /** The character PostgreSQL's `text` and `jsonb` refuse (#7594). */
        private const val NUL = '\u0000'

        /** Whether this text holds a NUL. */
        fun String.holdsNul(): Boolean = indexOf(NUL) >= 0

        /** Whether this operand holds a NUL, in a text or in an element of an array. */
        fun JsonNode.holdsNul(): Boolean = when {
            isString -> stringValue().holdsNul()
            isArray -> values().any { it.holdsNul() }
            else -> false
        }

        /** A filter operand as the JSON a record stores it as. */
        fun Any?.json(): JsonNode = when (this) {
            null -> nodes.nullNode()
            is JsonNode -> this
            else -> WowJson.mapper.valueToTree(this)
        }

        /** [operand] bound as [type]: an operand of another JSON type is a typed `NULL`, which matches nothing. */
        fun scalarParameter(type: PostgresQueryType, operand: JsonNode): SqlParameter = when (type) {
            PostgresQueryType.TEXT -> SqlParameter.Text(operand.takeIf { it.isString }?.stringValue())
            PostgresQueryType.BOOLEAN -> SqlParameter.Bool(operand.takeIf { it.isBoolean }?.booleanValue())
            PostgresQueryType.INTEGER, PostgresQueryType.BIGINT -> integral(operand)
            PostgresQueryType.NUMERIC -> SqlParameter.Numeric(operand.decimal())
            PostgresQueryType.JSONB -> throw QueryExecutionException("A jsonb value has no scalar operand.")
        }

        /** An integral operand of an integer column as `int8`, which keeps the column's index; any other as numeric. */
        private fun integral(operand: JsonNode): SqlParameter =
            if (operand.isIntegralNumber && operand.canConvertToLong()) {
                SqlParameter.Int8(operand.longValue())
            } else {
                SqlParameter.Numeric(operand.decimal())
            }

        /**
         * The [operands] of a membership of an integer column, [values] as equality binds each ([integral]): `int8[]`
         * when every one is an `int8`, so the column is compared as it is and its index serves the membership (#7593).
         * Otherwise (an integer past a long or a JSON `null`, which match no row; admission refuses a decimal or a
         * string of an integer field) `numeric[]`, as before, the column cast to it.
         */
        private fun integralArray(values: List<SqlParameter>, operands: List<JsonNode>): SqlParameter {
            val longs = values.mapNotNull { (it as? SqlParameter.Int8)?.value }
            return if (longs.size == values.size) {
                SqlParameter.Array("int8", longs)
            } else {
                SqlParameter.Array("numeric", operands.mapNotNull { it.decimal() })
            }
        }

        fun JsonNode.decimal(): BigDecimal? = when {
            isIntegralNumber -> BigDecimal(bigIntegerValue())
            isNumber -> decimalValue()
            else -> null
        }

        /**
         * The elements of the `jsonb` [node] as a FROM item whose rows are `[alias].v`: an array's elements, else [node]
         * itself as the one element (a scalar, `null`, or SQL `NULL`).
         */
        fun arrayElements(node: String, alias: String): String = elements(node, alias) {
            "(CASE WHEN jsonb_typeof($it) = 'array' THEN $it ELSE jsonb_build_array($it) END)"
        }

        /**
         * The objects the `jsonb` [node] holds as a FROM item whose rows are `[alias].v`: an array's elements, an object
         * itself, or none. An array's elements need not be objects: the reader keeps the objects.
         */
        fun objectElements(node: String, alias: String): String = elements(node, alias) {
            "(CASE WHEN jsonb_typeof($it) = 'array' THEN $it " +
                "WHEN jsonb_typeof($it) = 'object' THEN jsonb_build_array($it) ELSE '[]'::jsonb END)"
        }

        /**
         * [node] read once, as the column `n` of a subquery named `[alias]n`, then expanded by [expand] over that value.
         * [expand] names the value up to three times; were [node] written in each place, each would read its column
         * again, and a column stored out of line (TOAST) is fetched once a mention. `OFFSET 0` keeps the planner from
         * flattening the subquery, which would write [node] back into each mention: `PostgresElementsDifferentialTest`
         * holds that, by the buffers a query reads from out-of-line states. The subquery's name is no other element's
         * alias: one compiler gives each element of a statement its own `e<k>` ([nextAlias]), so nested and side-by-side
         * elements read their nodes as `e1n`, `e2n`, ….
         */
        private fun elements(node: String, alias: String, expand: (String) -> String): String =
            "(SELECT $node AS n OFFSET 0) AS ${alias}n " +
                "CROSS JOIN LATERAL jsonb_array_elements(${expand("${alias}n.n")}) AS $alias(v)"

        /** [this] with the LIKE wildcards and the escape character escaped, so it matches literally. */
        fun String.escapeLike(): String = replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    }
}
