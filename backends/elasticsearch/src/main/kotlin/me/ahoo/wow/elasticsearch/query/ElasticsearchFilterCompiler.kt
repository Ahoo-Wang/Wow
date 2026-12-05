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

@file:Suppress("NoWildcardImports", "WildcardImport")

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.elasticsearch._types.FieldValue
import co.elastic.clients.elasticsearch._types.query_dsl.Query
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.bool
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.exists
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.ids
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.matchAll
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.matchNone
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.multiMatch
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.nested
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.prefix
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.range
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.regexp
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.script
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.term
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.terms
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.termsSet
import co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.wildcard
import co.elastic.clients.elasticsearch._types.query_dsl.TextQueryType
import co.elastic.clients.json.JsonData
import me.ahoo.wow.api.query.*
import me.ahoo.wow.elasticsearch.ElasticsearchAccessPresence
import me.ahoo.wow.elasticsearch.query.aggregation.RuntimeExpressionCompiler
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.backend.parseInstant
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.policy.AccessFilters
import me.ahoo.wow.query.resolve.ignoreCase
import me.ahoo.wow.query.resolve.requiredOperandValue
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal

/**
 * Compiles admitted filters to Elasticsearch queries. Every field, system fields included, compiles at the physical
 * path its admission resolved; a root exact match on `_id` becomes an `ids` query.
 */
internal object ElasticsearchFilterCompiler {
    /**
     * Compiles [filter], a filter of [admitted] at any scope: each field's resolution carries its absolute physical
     * path, which nested queries and nested aggregations both address.
     */
    fun compile(filter: FilterExpression, admitted: AdmittedQuery<*>): Query =
        compileNormalized(filter, admitted, nested = false)

    /**
     * A `multi_match` over the fields [filter] names, or, when it names none, over the record's fields marked as
     * prose, as the descriptor lists them. A `multi_match` without fields reads the index's default fields, every
     * field indexed, so a search whose list comes out empty (a grant the list does not back) matches nothing.
     */
    private fun search(filter: SearchFilter, admitted: AdmittedQuery<*>): Query {
        val fields = if (filter.fields.isEmpty()) {
            admitted.recordSearchPaths(
                if (filter.mode == SearchMode.PHRASE) QueryCapability.FULL_TEXT_PHRASE else QueryCapability.FULL_TEXT_TERMS,
            )
        } else {
            filter.fields.map(admitted::physicalPath)
        }
        if (fields.isEmpty()) return matchNone { it }
        return multiMatch {
            it.query(filter.query).fields(fields)
            if (filter.mode == SearchMode.PHRASE) it.type(TextQueryType.Phrase)
            it
        }
    }

    /** [nested]: inside a nested query, where the document id is not addressable by `_id`. */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun compileNormalized(
        filter: FilterExpression,
        admitted: AdmittedQuery<*>,
        nested: Boolean,
    ): Query = when (filter) {
        MatchAllFilter -> matchAll { it }
        MatchNoneFilter -> matchNone { it }
        is IdFilter -> exactEqual(admitted.systemPath(filter), filter.value, nested)
        is IdsFilter -> exactIn(admitted.systemPath(filter), filter.values, nested)
        is AggregateIdFilter -> exactEqual(admitted.systemPath(filter), filter.value, nested)
        is AggregateIdsFilter -> exactIn(admitted.systemPath(filter), filter.values, nested)
        is TenantIdFilter -> term {
            it.field(admitted.systemPath(filter)).value(filter.value)
        }
        is OwnerIdFilter -> term {
            it.field(admitted.systemPath(filter)).value(filter.value)
        }
        is SpaceIdFilter -> term {
            it.field(admitted.systemPath(filter)).value(filter.value)
        }
        is AndFilter -> {
            // #7425: a pair EXISTS f, IS_NULL f of a root declared access attribute compiles to one term on accessNull.
            val (nulls, rest) = if (nested) {
                emptyList<QueryField<*>>() to filter.operands
            } else {
                AccessFilters.declaredNulls(filter.operands) { admitted.field(it).logicalField }
            }
            bool {
                it.filter(
                    nulls.map { field ->
                        declaredNull(checkNotNull(AccessFilters.declaredOf(admitted.field(field).logicalField)))
                    } + rest.map { operand -> compileNormalized(operand, admitted, nested) },
                )
            }
        }
        is OrFilter -> bool {
            it.should(filter.operands.map { operand -> compileNormalized(operand, admitted, nested) })
                .minimumShouldMatch("1")
        }
        is NorFilter -> bool {
            it.mustNot(filter.operands.map { operand -> compileNormalized(operand, admitted, nested) })
        }
        is EqualFilter -> {
            val field = admitted.physicalPath(filter.field)
            if (field.addressesDocumentId(nested)) {
                ids { it.values(filter.value.requiredOperandValue().toString()) }
            } else {
                term { it.field(field).value(admitted.operand(filter.field, filter.value).fieldValue()) }
            }
        }
        is NotEqualFilter -> bool {
            it.mustNot(compileNormalized(EqualFilter(filter.field, filter.value), admitted, nested))
        }
        is GreaterThanFilter -> range {
            it.untyped { range ->
                range.field(admitted.physicalPath(filter.field))
                    .gt(JsonData.of(admitted.operand(filter.field, filter.value)))
            }
        }
        is GreaterThanOrEqualFilter -> range {
            it.untyped { range ->
                range.field(admitted.physicalPath(filter.field))
                    .gte(JsonData.of(admitted.operand(filter.field, filter.value)))
            }
        }
        is LessThanFilter -> range {
            it.untyped { range ->
                range.field(admitted.physicalPath(filter.field))
                    .lt(JsonData.of(admitted.operand(filter.field, filter.value)))
            }
        }
        is LessThanOrEqualFilter -> range {
            it.untyped { range ->
                range.field(admitted.physicalPath(filter.field))
                    .lte(JsonData.of(admitted.operand(filter.field, filter.value)))
            }
        }
        is ContainsFilter -> admitted.literal(filter.field, filter.value, filter.stringComparison, true, true)
        is StartsWithFilter -> admitted.literal(filter.field, filter.value, filter.stringComparison, false, true)
        is EndsWithFilter -> admitted.literal(filter.field, filter.value, filter.stringComparison, true, false)
        is InFilter -> {
            val field = admitted.physicalPath(filter.field)
            if (field.addressesDocumentId(nested)) {
                ids { it.values(filter.values.map { value -> value.requiredOperandValue().toString() }) }
            } else {
                requireTermsCount(filter.values.size, filter.field)
                terms {
                    it.field(field).terms { terms ->
                        terms.value(
                            filter.values.map { value -> admitted.operand(filter.field, value).fieldValue() },
                        )
                    }
                }
            }
        }
        is NotInFilter -> bool {
            it.mustNot(compileNormalized(InFilter(filter.field, filter.values), admitted, nested))
        }
        is BetweenFilter -> range {
            it.untyped { range ->
                range.field(admitted.physicalPath(filter.field))
                    .gte(JsonData.of(admitted.operand(filter.field, filter.lowerBound)))
                    .lte(JsonData.of(admitted.operand(filter.field, filter.upperBound)))
            }
        }
        is ContainsAllFilter -> {
            requireClauseCount(filter.values.size, filter.field)
            val values = filter.values.map { admitted.operand(filter.field, it).fieldValue() }
            termsSet {
                it.field(admitted.physicalPath(filter.field))
                    .terms(values).minimumShouldMatch(values.size.toString())
            }
        }
        is IsNullFilter -> bool { it.mustNot(present(admitted.physicalPath(filter.field), nested)) }
        is IsNotNullFilter -> present(admitted.physicalPath(filter.field), nested)
        is ExistsFilter -> declaredPresent(admitted.physicalPath(filter.field), nested)
        is NotExistsFilter -> bool { it.mustNot(declaredPresent(admitted.physicalPath(filter.field), nested)) }
        is ElementMatchFilter -> nested {
            val nestedPath = admitted.physicalPath(filter.field)
            it.path(nestedPath).query(compileNormalized(filter.predicate, admitted, nested = true))
        }
        is ExpressionFilter -> script { query ->
            query.script(RuntimeExpressionCompiler(admitted).compileCondition(filter))
        }
        is SearchFilter -> search(filter, admitted)
        is DeletionFilter -> when (filter.deletionState) {
            DeletionState.ACTIVE -> term {
                it.field(admitted.systemPath(filter)).value(false)
            }
            DeletionState.DELETED -> term {
                it.field(admitted.systemPath(filter)).value(true)
            }
            DeletionState.ALL -> matchAll { it }
        }
        is IsEmptyFilter -> empty(admitted.physicalPath(filter.field), nested)

        is IsEmptyStringFilter, is IsNotEmptyStringFilter, is RelativeTimeFilter ->
            throw QueryExecutionException("Filter [${filter.operator}] must be normalized before compilation.")
    }

    /**
     * Whether the document holds a value at [path]. A value longer than a keyword's `ignore_above` (or one
     * `ignore_malformed` drops) is not indexed, so `exists` misses it; Elasticsearch names such fields in the root
     * document's `_ignored`, which counts them as present. Without it a resource whose access attribute is over-long
     * would read as one without it. Inside a nested query `_ignored`, a root document field, cannot be read.
     */
    private fun present(path: String, nested: Boolean): Query {
        val exists = exists { it.field(path) }
        if (nested) return exists
        return bool {
            it.should(exists, term { ignored -> ignored.field(IGNORED_FIELD).value(path) }).minimumShouldMatch("1")
        }
    }

    /**
     * Whether the collection at [path] holds no value. An access attribute's presence is its marker
     * ([ElasticsearchAccessPresence]): such an attribute is empty when the document holds it and no value is indexed
     * under it, and a document that lacks it is not empty.
     */
    private fun empty(path: String, nested: Boolean): Query {
        val values = ElasticsearchAccessPresence.valuesOf(path) ?: return bool { it.mustNot(present(path, nested)) }
        return bool { it.must(exists { marker -> marker.field(path) }).mustNot(present(values, nested)) }
    }

    /**
     * Whether a document holds [path]'s attribute, a null one included, for the presence marker of a declared access
     * attribute: a value marked in `accessPresent`, or its name in `accessNull`
     * ([ElasticsearchAccessPresence.NULL_FIELD], #7425); for any other field, its presence. Elsewhere a key is there
     * or not, null or not, as on the other stores.
     */
    private fun declaredPresent(path: String, nested: Boolean): Query {
        if (nested) return present(path, nested = true)
        val name = ElasticsearchAccessPresence.declaredNameOf(path) ?: return present(path, nested = false)
        return bool { it.should(present(path, nested = false), declaredNull(name)).minimumShouldMatch("1") }
    }

    /** Whether a document's stamp holds the declared access attribute [name] as an explicit null: one term. */
    private fun declaredNull(name: String): Query =
        term { it.field(ElasticsearchAccessPresence.NULL_FIELD).value(name) }

    private const val IGNORED_FIELD = "_ignored"

    /** Inside a nested query the document id is not addressable by `_id`. */
    private fun String.addressesDocumentId(nested: Boolean): Boolean = !nested && this == DOCUMENT_ID_FIELD

    private fun exactEqual(path: String, value: String, nested: Boolean): Query =
        if (path.addressesDocumentId(nested)) {
            ids { it.values(value) }
        } else {
            term { it.field(path).value(value) }
        }

    private fun exactIn(path: String, values: List<String>, nested: Boolean): Query =
        if (path.addressesDocumentId(nested)) {
            ids { it.values(values) }
        } else {
            requireTermsCount(values.size, null)
            terms { it.field(path).terms { terms -> terms.value(values.map(FieldValue::of)) } }
        }

    /**
     * Refuses a `terms` query of more than [MAX_TERMS_COUNT] values here, before any request, as the storage's limit
     * ([QueryViolation.StorageUnsupported]), where Elasticsearch would fail the search (`query_shard_exception`, #7915).
     * An `ids` query has no such limit.
     */
    private fun requireTermsCount(count: Int, field: QueryField<*>?) {
        if (count > MAX_TERMS_COUNT) {
            throw QueryViolation.StorageUnsupported(
                "a list of $count values, past the $MAX_TERMS_COUNT an Elasticsearch terms query holds",
                field,
            ).rejection()
        }
    }

    /**
     * Refuses a `terms_set` of more than [MAX_CLAUSE_COUNT] values here, before any request, as the storage's limit
     * ([QueryViolation.StorageUnsupported]): each of its terms is a clause, and a node fails a query of more clauses
     * than its `maxClauseCount` (`query_shard_exception`). Several `contains-all` of one query add up on the node and
     * are not bounded together.
     */
    private fun requireClauseCount(count: Int, field: QueryField<*>) {
        if (count > MAX_CLAUSE_COUNT) {
            throw QueryViolation.StorageUnsupported(
                "a contains-all of $count values, past the $MAX_CLAUSE_COUNT clauses every Elasticsearch node takes",
                field,
            ).rejection()
        }
    }

    /**
     * The most values a `terms_set` takes: the least `maxClauseCount` an Elasticsearch node sets, which it derives from
     * its heap and its search threads and never sets below 1,024, less 24 for the query's other clauses (the tenant,
     * the deletion mark, the caller's access). Fixed, as [MAX_TERMS_COUNT] is.
     */
    const val MAX_CLAUSE_COUNT: Int = 1_000

    /**
     * The most values a `terms` query takes: Elasticsearch's default `index.max_terms_count`. The bound is fixed: an
     * index whose setting is raised does not raise it, since a query is compiled without reading its index's settings.
     */
    const val MAX_TERMS_COUNT: Int = 65_536

    private const val DOCUMENT_ID_FIELD = "_id"
    private const val DATE_BEYOND_MILLIS = "date operands beyond the epoch milliseconds a long holds"

    /**
     * [value], an operand of [reference], as Elasticsearch compares it: a date string ([Temporal.Date]) as its epoch
     * milliseconds, the form the normalizer gives a relative date. A `date` field parses an inclusive upper bound,
     * and a term, which is the range `[value, value]`, rounding up the fields a text lacks, so `…T00:00:00Z` would
     * hold the whole second (#6347). Any other operand, a text that names no instant among them, is sent as it is.
     * An instant beyond the milliseconds a long holds, which a `date` field cannot store either, is refused.
     */
    private fun AdmittedQuery<*>.operand(reference: QueryField<*>, value: Any?): Any {
        val operand = value.requiredOperandValue()
        if (operand !is String || field(reference).temporal != Temporal.Date) return operand
        val instant = parseInstant(operand) ?: return operand
        return try {
            instant.toEpochMilli()
        } catch (_: ArithmeticException) {
            throw QueryViolation.StorageUnsupported(DATE_BEYOND_MILLIS, reference).rejection()
        }
    }

    /**
     * A match of a text of [field] that holds [value]: after anything when [leading], before anything when
     * [trailing]. Ignoring case, a `regexp` of [ElasticsearchCaseFolding], since `case_insensitive` folds ASCII
     * letters only.
     */
    private fun AdmittedQuery<*>.literal(
        field: QueryField<*>,
        value: String,
        comparison: StringComparison,
        leading: Boolean,
        trailing: Boolean,
    ): Query {
        val path = physicalPath(field)
        return when {
            comparison.ignoreCase -> regexp {
                it.field(path).value(ElasticsearchCaseFolding.pattern(field, value, leading, trailing))
                    .flags(ElasticsearchCaseFolding.FLAGS)
            }
            leading -> wildcard { it.field(path).value("*${value.escapeWildcard()}${if (trailing) "*" else ""}") }
            else -> prefix { it.field(path).value(value) }
        }
    }

    private fun Any?.fieldValue(): FieldValue {
        val value = requiredOperandValue()
        return when (value) {
            is String -> FieldValue.of(value)
            is Boolean -> FieldValue.of(value)
            else -> FieldValue.of(value)
        }
    }
}

private fun String.escapeWildcard(): String =
    replace("\\", "\\\\")
        .replace("*", "\\*")
        .replace("?", "\\?")
