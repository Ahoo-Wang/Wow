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

package me.ahoo.wow.mongo.query

import com.mongodb.client.model.Filters
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregateIdsFilter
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
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.SearchMode
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoAccess
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.query.pipeline.toMongoExpression
import me.ahoo.wow.mongo.snapshot.MongoSnapshotWrites
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.policy.AccessFilters
import me.ahoo.wow.query.resolve.ignoreCase
import me.ahoo.wow.query.resolve.operandValue
import me.ahoo.wow.query.resolve.requiredOperandValue
import me.ahoo.wow.query.schema.QueryCardinality
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryViolation
import org.bson.BsonType
import org.bson.Document
import org.bson.conversions.Bson
import java.math.BigDecimal
import java.math.BigInteger

/** An always-false match: unlike `$expr: false`, an empty `$in` on `_id` uses the key and works inside `$elemMatch`. */
internal val MATCH_NONE_FILTER: Bson = Filters.`in`(MongoSnapshotDocuments.ID, emptyList<Any>())

/** The MongoDB comparison operator of this comparison, for a match document or an aggregation expression. */
internal val ComparisonOperator.mongoOperator: String
    get() = when (this) {
        ComparisonOperator.EQ -> "\$eq"
        ComparisonOperator.NE -> "\$ne"
        ComparisonOperator.GT -> "\$gt"
        ComparisonOperator.GTE -> "\$gte"
        ComparisonOperator.LT -> "\$lt"
        ComparisonOperator.LTE -> "\$lte"
    }

/**
 * Compiles an admitted filter to a MongoDB match document: the 9.x `MongoFilterCompiler`, named apart
 * so that its source path differs from the 9.x module's, which coverage reports match files by. Admission has resolved
 * every field to its physical path in the snapshot document ([MongoSnapshotDocuments]), so nothing here depends on
 * the record's names; each path is [checked][MongoSnapshotDocuments.checked] before it enters a document.
 *
 * Operands are values only: a field never comes from an operand, and no operand becomes an operator. Nothing compiles
 * to `$where`, `$function` or `$accumulator`, so no query runs JavaScript. A number that is not an integer is sent as
 * a `Decimal128` of its decimal digits, so it compares with the stored decimals exactly: a `double`
 * `0.1` would never equal the stored `Decimal128` 0.1.
 */
internal object MongoMatchCompiler {
    private val ESCAPE_CHARS = setOf('\\', '^', '$', '.', '|', '?', '*', '+', '(', ')', '[', ']', '{', '}')

    /**
     * Compiles [filter], a filter of [admitted], reading each field's resolution: absolute physical paths, so the
     * filter also applies inside unwound element scopes. When [useNullMarker] is `true`, a snapshot query's
     * `EXISTS f AND IS_NULL f` pair on a declared access attribute compiles to `{access_null: "<name>"}` (#7425).
     */
    fun compile(filter: FilterExpression, admitted: AdmittedQuery<*>, useNullMarker: Boolean = true): Bson =
        compile(filter.also(::validateNativeText), admitted, ROOT, useNullMarker = useNullMarker)

    /** Compiles an element-scope or metric filter of an aggregation, whose paths stay absolute after `$unwind`. */
    fun compileScoped(filter: FilterExpression, admitted: AdmittedQuery<*>): Bson =
        compile(filter, admitted, ROOT, useNullMarker = false)

    /**
     * MongoDB runs at most one `$text` per query, and none beneath `$or` or `$nor`: the server cannot plan a `$text`
     * inside an `$or` unless every branch is indexed in a way it accepts (`NoQueryExecutionPlans`, #7592), and a query
     * is compiled without reading the collection's other indexes.
     */
    private fun validateNativeText(filter: FilterExpression) {
        var count = 0
        fun visit(expression: FilterExpression, underDisjunction: Boolean = false) {
            when (expression) {
                is SearchFilter -> if (underDisjunction || ++count > 1) {
                    throw QueryViolation.StorageUnsupported(
                        "more than one search filter, or a search filter beneath OR or NOR"
                    ).rejection()
                }
                is AndFilter -> expression.operands.forEach { visit(it, underDisjunction) }
                is OrFilter -> expression.operands.forEach { visit(it, true) }
                is NorFilter -> expression.operands.forEach { visit(it, true) }
                else -> Unit
            }
        }
        visit(filter)
    }

    /**
     * [scope] says where an element field's path starts: [ROOT] reads absolute paths; inside `$elemMatch` paths are
     * relative to the matched element ([ELEMENT]); inside an element scope that holds one object rather than an
     * array, they continue the object's path, [scope] itself.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun compile(
        filter: FilterExpression,
        admitted: AdmittedQuery<*>,
        scope: String?,
        useNullMarker: Boolean = true,
    ): Bson = when (filter) {
        MatchAllFilter -> Filters.empty()
        MatchNoneFilter -> MATCH_NONE_FILTER
        is IdFilter -> Filters.eq(system(admitted, filter), filter.value)
        is IdsFilter -> Filters.`in`(system(admitted, filter), filter.values)
        is AggregateIdFilter -> Filters.eq(system(admitted, filter), filter.value)
        is AggregateIdsFilter -> Filters.`in`(system(admitted, filter), filter.values)
        is TenantIdFilter -> Filters.eq(system(admitted, filter), filter.value)
        is OwnerIdFilter -> Filters.eq(system(admitted, filter), filter.value)
        is SpaceIdFilter -> Filters.eq(system(admitted, filter), filter.value)
        is AndFilter -> and(filter, admitted, scope, useNullMarker)
        is OrFilter -> Filters.or(filter.operands.map { compile(it, admitted, scope, useNullMarker) })
        is NorFilter -> Filters.nor(
            filter.operands.map { compile(it, admitted, scope, useNullMarker) },
        )
        is EqualFilter -> tenantKeyed(filter.field, listOf(filter.value), admitted, scope)
            ?: Filters.eq(filter.field.resolve(admitted, scope), filter.value.operand())
        is NotEqualFilter -> Filters.ne(filter.field.resolve(admitted, scope), filter.value.operand())
        is GreaterThanFilter -> Filters.gt(filter.field.resolve(admitted, scope), filter.value.requiredOperand())
        is GreaterThanOrEqualFilter ->
            Filters.gte(filter.field.resolve(admitted, scope), filter.value.requiredOperand())
        is LessThanFilter -> Filters.lt(filter.field.resolve(admitted, scope), filter.value.requiredOperand())
        is LessThanOrEqualFilter ->
            Filters.lte(filter.field.resolve(admitted, scope), filter.value.requiredOperand())
        is ContainsFilter -> regex(
            filter.field.resolve(admitted, scope),
            filter.field,
            filter.value,
            filter.stringComparison,
        )
        is StartsWithFilter -> tenantKeyedStartsWith(filter, admitted, scope) ?: regex(
            filter.field.resolve(admitted, scope),
            filter.field,
            filter.value,
            filter.stringComparison,
            before = "^",
        )
        // `\z`, not `$`: PCRE's `$` also matches before a trailing newline, so `abc\n` would end with `abc` here and
        // nowhere else.
        is EndsWithFilter -> regex(
            filter.field.resolve(admitted, scope),
            filter.field,
            filter.value,
            filter.stringComparison,
            after = "\\z",
        )
        is InFilter -> tenantKeyed(filter.field, filter.values, admitted, scope)
            ?: Filters.`in`(filter.field.resolve(admitted, scope), filter.values.map { it.operand() })
        is NotInFilter -> Filters.nin(filter.field.resolve(admitted, scope), filter.values.map { it.operand() })
        is BetweenFilter -> between(filter, admitted, scope)
        is ContainsAllFilter -> tenantKeyedAll(filter.field, filter.values, admitted, scope)
            ?: Filters.all(filter.field.resolve(admitted, scope), filter.values.map { it.operand() })
        is IsEmptyFilter -> Filters.size(filter.field.resolve(admitted, scope), 0)
        is IsNullFilter -> isNull(filter.field, admitted, scope)
        is IsNotNullFilter -> isNotNull(filter.field, admitted, scope)
        is ExistsFilter -> Filters.exists(filter.field.resolve(admitted, scope))
        is NotExistsFilter -> Filters.exists(filter.field.resolve(admitted, scope), false)
        is DeletionFilter -> when (filter.deletionState) {
            DeletionState.ACTIVE -> Filters.eq(system(admitted, filter), false)
            DeletionState.DELETED -> Filters.eq(system(admitted, filter), true)
            DeletionState.ALL -> Filters.empty()
        }
        is ElementMatchFilter -> elementMatch(filter, admitted, scope)
        is SearchFilter -> Filters.text(
            if (filter.mode == SearchMode.PHRASE) {
                if ('"' in filter.query) {
                    throw QueryViolation.StorageUnsupported("double quotes in a PHRASE search query").rejection()
                }
                "\"${filter.query}\""
            } else {
                plainTerms(filter.query)
            },
        )
        is ExpressionFilter -> Filters.expr(expressionComparison(filter, admitted))
        else -> throw QueryExecutionException("Filter [${filter.operator}] must be normalized before compilation.")
    }

    /**
     * The records with one value within both bounds. Two comparisons on an array each hold on any element of it, one
     * below the range and one above it too, so a field that may hold an array is also required to hold one element that
     * meets both (`$elemMatch`), or a value that is no array, which is its own one element. The comparisons stay beside
     * it, since an index of the field serves them.
     */
    private fun between(filter: BetweenFilter, admitted: AdmittedQuery<*>, scope: String?): Bson {
        val path = filter.field.resolve(admitted, scope)
        val lower = filter.lowerBound.requiredOperand()
        val upper = filter.upperBound.requiredOperand()
        val bounds = listOf(Filters.gte(path, lower), Filters.lte(path, upper))
        if (admitted.field(filter.field).cardinality == QueryCardinality.SINGLE) return Filters.and(bounds)
        val element = Document("\$gte", lower).append("\$lte", upper)
        return Filters.and(
            bounds + Filters.or(Filters.elemMatch(path, element), Filters.not(Filters.type(path, BsonType.ARRAY))),
        )
    }

    /**
     * A TERMS search's [query] as plain terms: `$text` reads a `-` after a space as "without this term" and a quoted
     * run as a phrase, and the query language defines neither (#7591). Both are delimiters to `$text`, as to
     * Elasticsearch's analyzer, so a space in their place leaves the same terms and no operator, as on Elasticsearch.
     */
    private fun plainTerms(query: String): String = query.replace('-', ' ').replace('"', ' ')

    private fun system(admitted: AdmittedQuery<*>, filter: FilterExpression): String =
        MongoSnapshotDocuments.checked(admitted.systemPath(filter))

    /** The comparison of a computed value that exists; `null` would order before every number. */
    private fun expressionComparison(filter: ExpressionFilter, admitted: AdmittedQuery<*>): Document = Document(
        "\$let",
        Document("vars", Document("value", filter.expression.toMongoExpression(admitted))).append(
            "in",
            Document(
                "\$and",
                listOf(
                    Document("\$ne", listOf("\$\$value", null)),
                    Document(filter.comparison.mongoOperator, listOf("\$\$value", filter.value)),
                ),
            ),
        ),
    )

    /**
     * The records with one element matching every predicate: an element of the array, or, as the reference semantics
     * read a single object where an array of objects is declared, that object itself. `$elemMatch` reads arrays only,
     * and `$type: "object"` also matches an array holding an object, so the object branch also requires a value that
     * is not an array.
     */
    private fun elementMatch(filter: ElementMatchFilter, admitted: AdmittedQuery<*>, scope: String?): Bson {
        val container = filter.field.resolve(admitted, scope)
        return Filters.or(
            Filters.elemMatch(container, compile(filter.predicate, admitted, ELEMENT)),
            Filters.and(
                Filters.type(container, BsonType.DOCUMENT),
                Filters.not(Filters.type(container, BsonType.ARRAY)),
                compile(filter.predicate, admitted, container),
            ),
        )
    }

    /**
     * An equality or an `$in` of a stream's access attribute (built-in or declared, #8919) on the `events` model, as
     * the match of its tenant-scoped key (`access_key.<attribute>`), whose sparse index the log keeps: one key for
     * each tenant the query requires and each scalar value (`String`, integral, `Boolean`). Null, the attribute's own
     * path, for a query that requires no tenant (`tenant=*`), which then reads the attribute by no index, a scan; and
     * for any other field, model, operand (`null`, list, decimal) or element scope.
     */
    private fun tenantKeyed(
        field: QueryField<*>,
        values: List<Any?>,
        admitted: AdmittedQuery<*>,
        scope: String?,
    ): Bson? {
        val attribute = accessAttribute(field, admitted, scope) ?: return null
        val tenants = admitted.requiredTenants ?: return null
        val perTenant = encodeAll(tenants, values.map { it.operandValue() }) ?: return null
        val keys = perTenant.flatten().distinct()
        val path = "${MongoEventLog.ACCESS_KEY}.$attribute"
        return keys.singleOrNull()?.let { Filters.eq(path, it) } ?: Filters.`in`(path, keys)
    }

    /**
     * A `ContainsAllFilter` (`CONTAINS` / `CONTAINS_ANY`) of a stream's access attribute on the `events` model, as the
     * match of `access_key.<attribute>` (#8919): one value delegates to [tenantKeyed] (`eq` / `$in`), several values
     * use `$all` per required tenant (OR'd across multiple tenants). Empty values or non-keyable operands fall back to
     * `access.<attribute>`.
     */
    private fun tenantKeyedAll(
        field: QueryField<*>,
        values: List<Any?>,
        admitted: AdmittedQuery<*>,
        scope: String?,
    ): Bson? {
        if (values.size == 1) return tenantKeyed(field, values, admitted, scope)
        val attribute = accessAttribute(field, admitted, scope) ?: return null
        val tenants = admitted.requiredTenants ?: return null
        val perTenant = encodeAll(tenants, values.map { it.operandValue() }) ?: return null
        if (perTenant.isEmpty()) return MATCH_NONE_FILTER
        val path = "${MongoEventLog.ACCESS_KEY}.$attribute"
        val branches = perTenant.map { Filters.all(path, it) }
        return branches.singleOrNull() ?: Filters.or(branches)
    }

    private fun encodeAll(tenants: Set<String>, operands: List<Any?>): List<List<String>>? {
        if (tenants.isEmpty()) {
            return if (operands.all { MongoAccess.keyOrNull("", it) != null }) emptyList() else null
        }
        return tenants.map { tenant ->
            operands.map { MongoAccess.keyOrNull(tenant, it) ?: return null }
        }
    }

    /**
     * A `StartsWithFilter` of a stream's string access attribute on the `events` model, as a rooted prefix regex on
     * `access_key.<attribute>` (`^<tenantPrefix><escapedPrefix>`, #8919), which bounds the sparse index scan to the
     * required tenant(s) and matches strings only (never `L`- or `B`-prefixed non-string keys).
     */
    private fun tenantKeyedStartsWith(
        filter: StartsWithFilter,
        admitted: AdmittedQuery<*>,
        scope: String?,
    ): Bson? {
        val attribute = accessAttribute(filter.field, admitted, scope) ?: return null
        val tenants = admitted.requiredTenants ?: return null
        if (tenants.isEmpty()) return MATCH_NONE_FILTER
        val path = "${MongoEventLog.ACCESS_KEY}.$attribute"
        val branches = tenants.map { tenant ->
            regex(
                path,
                filter.field,
                filter.value,
                filter.stringComparison,
                before = "^" + MongoAccess.prefix(tenant).escapeRegex(),
            )
        }
        return branches.singleOrNull() ?: Filters.or(branches)
    }

    /** Top-level `access.<name>` attribute name on the `events` model at root scope, or null otherwise. */
    private fun accessAttribute(field: QueryField<*>, admitted: AdmittedQuery<*>, scope: String?): String? {
        if (scope != ROOT || admitted.model != QueryModel.EVENTS) return null
        val path = field.resolve(admitted, scope)
        val name = path.removePrefix(MongoEventLog.ACCESS + ".")
        return name.takeIf { it != path && it.isNotEmpty() && '.' !in it }
    }

    /**
     * An AND of [filter]'s operands: on snapshots when [useNullMarker] holds, each root-level pair `EXISTS f` and
     * `IS_NULL f` of a declared access attribute ([AccessFilters.declaredNulls]) compiles to equality on the snapshot's
     * declared-nulls marker ([MongoSnapshotWrites.ACCESS_NULL]), which `access_null_marker` answers index-only; the
     * log, which writes no marker, keeps the two predicates (#7425).
     */
    private fun and(
        filter: AndFilter,
        admitted: AdmittedQuery<*>,
        scope: String?,
        useNullMarker: Boolean,
    ): Bson {
        val flattened = mutableListOf<FilterExpression>()
        flattenAnd(filter, flattened)
        // Evaluate non-expression conjuncts before ExpressionFilter so excluded rows never touch computed operands,
        // matching InMemoryFilters.checkedConjuncts regardless of written operand order.
        val (computed, immediate) = flattened.partition(::hasExpressionFilter)
        if (!useNullMarker || scope != ROOT || admitted.model != QueryModel.SNAPSHOT) {
            return Filters.and((immediate + computed).map { compile(it, admitted, scope, useNullMarker) })
        }
        val (nulls, rest) = AccessFilters.declaredNulls(immediate) { admitted.field(it).logicalField }
        val markers = nulls.map {
            Filters.eq(MongoSnapshotWrites.ACCESS_NULL, AccessFilters.declaredOf(admitted.field(it).logicalField))
        }
        return Filters.and(markers + (rest + computed).map { compile(it, admitted, scope, useNullMarker) })
    }

    private fun flattenAnd(filter: FilterExpression, out: MutableList<FilterExpression>) {
        if (filter is AndFilter) filter.operands.forEach { flattenAnd(it, out) } else out += filter
    }

    private fun hasExpressionFilter(filter: FilterExpression): Boolean = when (filter) {
        is ExpressionFilter -> true
        is AndFilter -> filter.operands.any(::hasExpressionFilter)
        is OrFilter -> filter.operands.any(::hasExpressionFilter)
        is NorFilter -> filter.operands.any(::hasExpressionFilter)
        is ElementMatchFilter -> hasExpressionFilter(filter.predicate)
        else -> false
    }

    /**
     * `IS_NULL` of [field]: its value is `null` or missing. MongoDB's `null` equality also matches an array through a
     * `null` element, which is present and not null to the query protocol, so a field that may hold such an array
     * ([me.ahoo.wow.query.resolve.ResolvedField.mayHoldNullElement]) is also required to be no array; any other
     * keeps the one comparison. A path through an array of objects (`lines.sku`) to a field that is no array matches,
     * as before, when one of the objects has no value there.
     */
    private fun isNull(field: QueryField<*>, admitted: AdmittedQuery<*>, scope: String?): Bson {
        val path = field.resolve(admitted, scope)
        val isNull = Filters.eq(path, null)
        if (!admitted.field(field).mayHoldNullElement) return isNull
        return Filters.and(isNull, Filters.not(Filters.type(path, BsonType.ARRAY)))
    }

    /** `IS_NOT_NULL` of [field], the negation of [isNull]: an array is not null, whatever its elements. */
    private fun isNotNull(field: QueryField<*>, admitted: AdmittedQuery<*>, scope: String?): Bson {
        val path = field.resolve(admitted, scope)
        val notNull = Filters.ne(path, null)
        if (!admitted.field(field).mayHoldNullElement) return notNull
        return Filters.or(notNull, Filters.type(path, BsonType.ARRAY))
    }

    private fun QueryField<*>.resolve(admitted: AdmittedQuery<*>, scope: String?): String {
        val field = admitted.field(this)
        val path = when (scope) {
            null -> admitted.physicalPath(this)
            ELEMENT -> field.relativePhysicalField.path
            else -> scope + "." + field.relativePhysicalField.path
        }
        return MongoSnapshotDocuments.checked(path)
    }

    /** Absolute paths. */
    private val ROOT: String? = null

    /** Paths relative to the element `$elemMatch` matches. */
    private const val ELEMENT = ""

    /** An operand as the BSON value it is stored as: a runtime value as the JSON it writes, a decimal exactly. */
    private fun Any?.operand(): Any? = stored(operandValue())

    /** A non-null scalar operand (a range bound or a term), as the BSON value it is stored as. */
    private fun Any?.requiredOperand(): Any = checkNotNull(stored(requiredOperandValue()))

    internal fun stored(value: Any?): Any? = when (value) {
        is List<*> -> value.map(::stored)
        is Number -> storedNumber(value)
        else -> value
    }

    /** An integer stays one; any other number becomes the `Decimal128` of its decimal digits. */
    private fun storedNumber(value: Number): Any = when (value) {
        is Int, is Long, is Short, is Byte -> value
        is BigInteger -> if (value.bitLength() < Long.SIZE_BITS) value.toLong() else decimal(BigDecimal(value))
        is BigDecimal -> decimal(value)
        else -> decimal(BigDecimal(value.toString()))
    }

    private fun decimal(value: BigDecimal) = try {
        ExactBson.decimal128(value)
    } catch (_: IllegalArgumentException) {
        throw QueryViolation.StorageUnsupported("numeric operands beyond 34 significant digits").rejection()
    }

    private fun String.escapeRegex(): String {
        val escaped = StringBuilder(length + ESCAPE_SLACK)
        for (char in this) {
            if (char in ESCAPE_CHARS) escaped.append('\\')
            escaped.append(char)
        }
        return escaped.toString()
    }

    private const val ESCAPE_SLACK = 16

    /**
     * The `$regex` on [path] of a literal match of [operand], between [before] and [after]: the operand escaped, or,
     * ignoring case, the pattern of the texts that fold equal to it ([CaseFolding.pattern]), matched without the `i`
     * option. PCRE2's caseless matching follows the Unicode of the server's PCRE2, which leaves apart letters the
     * core's table joins (`ﬅ` and `ﬆ`, U+FB05 and U+FB06, since Unicode 15.1).
     *
     * A pattern of more than [MAX_PATTERN_BYTES] bytes is refused here, before any request, as the storage's limit
     * ([QueryViolation.StorageUnsupported]), where the server would answer with its own error.
     *
     * A NUL is written `\x00`: the pattern travels as a BSON C string, which cannot hold the character itself, while a
     * stored string can (#7594).
     */
    private fun regex(
        path: String,
        field: QueryField<*>,
        operand: String,
        comparison: StringComparison,
        before: String = "",
        after: String = "",
    ): Bson {
        val literal = if (comparison.ignoreCase) CaseFolding.pattern(operand) else operand.escapeRegex()
        val pattern = (before + literal + after).replace("\u0000", "\\x00")
        val bytes = pattern.toByteArray(Charsets.UTF_8).size
        if (bytes > MAX_PATTERN_BYTES) {
            throw QueryViolation.StorageUnsupported(
                "a match of a ${operand.length}-character operand, whose regular expression of $bytes bytes " +
                    "passes the $MAX_PATTERN_BYTES MongoDB holds",
                field,
            ).rejection()
        }
        return Filters.regex(path, pattern)
    }

    /** The longest `$regex` pattern MongoDB takes, in UTF-8 bytes. */
    const val MAX_PATTERN_BYTES = 32_764
}
