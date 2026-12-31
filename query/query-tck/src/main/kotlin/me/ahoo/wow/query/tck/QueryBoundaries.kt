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

package me.ahoo.wow.query.tck

import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.query.schema.QueryModel
import java.math.BigDecimal

/** The kind of the field a [QueryBoundary]'s values are stored in. */
internal enum class BoundaryField {
    DECIMAL,
    INTEGER,
    STRING,

    /** A string read as an instant. */
    DATE,
}

/**
 * One boundary of the query contract, a row of [QueryBoundaries]: the [values] some records hold of one field, and the
 * [rule] of what every backend answers over them.
 */
@WowSpi
class QueryBoundary internal constructor(
    /** Stable and unique, so a backend's test can name the boundaries it is known to diverge on. */
    val id: String,
    /** The models whose spec pins it. */
    val models: Set<QueryModel>,
    internal val field: BoundaryField,
    /**
     * The value of the field under test in each record, one record a value, as JSON text: `null` where the record leaves
     * the field out, and `"null"` where it stores an explicit `null`, as [SemanticProbe.json] says them.
     */
    val values: List<String?>,
    /** What every backend answers, in a sentence. */
    val rule: String,
) {
    /** The id of the record that holds the value at [index]. */
    fun recordId(index: Int): String = "${id.replace('.', '-')}-$index"

    /** The numbers among [values], for a boundary of a numeric field. */
    internal val numbers: List<BigDecimal>
        get() = held.map { BigDecimal(it) }

    /** How many of the records hold no value of the field: left out or `null`. */
    internal val withoutValue: Int
        get() = values.size - held.size

    /** The values that are one: neither left out nor `null`. */
    private val held: List<String>
        get() = values.filterNotNull().filterNot { it == "null" }

    override fun toString(): String = id
}

/**
 * The boundaries a query backend is held to: an aggregation over no value, numbers a double cannot hold, the nearest
 * rank of a percentile, the forms of `null` and the texts of one instant. [FilterSemantics] states what each operator
 * matches; this table states where a backend's arithmetic, its counts and its positions reach their limits.
 *
 * [SnapshotBoundarySpec], [DatasetBoundarySpec] and [EventBoundarySpec] run the rows of their model. They stand beside
 * the backend contracts ([QueryBackendSpec], [DatasetQueryBackendSpec], [EventQueryBackendSpec]) and not in them, so a
 * backend takes them up by a test class of its own, and names there the boundaries it still diverges on. The memory
 * backend, the reference, meets every one; of a backend without such a class this table proves nothing.
 */
@WowSpi
object QueryBoundaries {
    const val EMPTY_SUMMARY: String = "numeric.empty-summary"
    const val ALL_NULL_GROUP: String = "numeric.all-null-group"
    const val FILTERED_EMPTY: String = "numeric.filtered-empty"
    const val WIDE_INTEGER: String = "numeric.wide-integer"
    const val WIDE_DECIMAL: String = "numeric.wide-decimal"
    const val SUM_BEYOND_DOUBLE: String = "numeric.sum-beyond-double"
    const val DERIVED_BEYOND_DOUBLE: String = "numeric.derived-beyond-double"
    const val WINDOW_SHARE_OVERFLOW: String = "numeric.window-share-overflow"
    const val PERCENTILE_RANK: String = "numeric.percentile-rank"
    const val NULL_COUNT: String = "null.count"
    const val NULL_PRESENCE_ONLY_FIELD: String = "null.presence-only-field"
    const val NULL_EVENT_BODY: String = "null.event-body"
    const val DATE_EQUAL_INSTANTS: String = "date.equal-instants-one-position"

    private val RECORDS = setOf(QueryModel.SNAPSHOT, QueryModel.DATASET)

    val CASES: List<QueryBoundary> = listOf(
        QueryBoundary(
            EMPTY_SUMMARY,
            RECORDS + QueryModel.EVENTS,
            BoundaryField.DECIMAL,
            listOf("1"),
            "Without a group and a match, one row: every count is 0 and every other metric null.",
        ),
        QueryBoundary(
            ALL_NULL_GROUP,
            RECORDS,
            BoundaryField.DECIMAL,
            listOf(null, "null"),
            "A group whose records hold no value of a field counts its records, and answers null for every other " +
                "metric of the field but the counts of its values, which are 0.",
        ),
        QueryBoundary(
            FILTERED_EMPTY,
            RECORDS,
            BoundaryField.DECIMAL,
            listOf("1", "2"),
            "A metric whose own filter lets none of its group's records through is 0 for a count and null otherwise.",
        ),
        QueryBoundary(
            WIDE_INTEGER,
            RECORDS,
            BoundaryField.INTEGER,
            listOf("9007199254740993", "9007199254740997"),
            "The sum, average, least and greatest of integers past 2^53 are exact, unless the schema declares the " +
                "arithmetic they are rounded in.",
        ),
        QueryBoundary(
            WIDE_DECIMAL,
            RECORDS,
            BoundaryField.DECIMAL,
            listOf("9999999999999999.97", "9999999999999999.99"),
            "The sum, average, least and greatest of decimals no double holds are exact, unless the schema declares " +
                "the arithmetic they are rounded in.",
        ),
        QueryBoundary(
            SUM_BEYOND_DOUBLE,
            RECORDS,
            BoundaryField.DECIMAL,
            listOf("1e400", "10.5"),
            "A plain field is summed in its stored decimals past a double's range too.",
        ),
        QueryBoundary(
            DERIVED_BEYOND_DOUBLE,
            RECORDS,
            BoundaryField.DECIMAL,
            listOf("1e400", "10.5"),
            "A derived metric reads each metric as a double: over one beyond a double's range it is null, never 0, " +
                "or the query is refused as out of range where the storage omits no computed overflow.",
        ),
        QueryBoundary(
            WINDOW_SHARE_OVERFLOW,
            RECORDS,
            BoundaryField.DECIMAL,
            listOf("1e308", "1e308"),
            "A share of a total that leaves a double's range is null, never 0, and the total itself fails the query.",
        ),
        QueryBoundary(
            PERCENTILE_RANK,
            RECORDS,
            BoundaryField.DECIMAL,
            (1..PERCENT).map(Int::toString),
            "The p-th percentile of the numbers 1 to 100 is p: its rank is computed exactly, not in doubles.",
        ),
        QueryBoundary(
            NULL_COUNT,
            RECORDS,
            BoundaryField.STRING,
            listOf(null, "null", "\"Wow\"", "\"\""),
            "Equality with null, a JSON null among its forms, counts what IS_NULL counts, and inequality with it what " +
                "IS_NOT_NULL counts.",
        ),
        QueryBoundary(
            NULL_PRESENCE_ONLY_FIELD,
            setOf(QueryModel.SNAPSHOT),
            BoundaryField.DATE,
            listOf(null, "null", "\"2026-01-01T00:00:00Z\""),
            "Equality with null, in every form, asks a field for its presence alone, so it is admitted where a " +
                "comparison with a value is not.",
        ),
        QueryBoundary(
            NULL_EVENT_BODY,
            setOf(QueryModel.EVENTS),
            BoundaryField.STRING,
            listOf(null, "null", "\"A\""),
            "Equality with null, in every form, of a path of an event's body matches the events that do not declare " +
                "the path as well as those that hold no value of it; inequality with null matches neither.",
        ),
        QueryBoundary(
            DATE_EQUAL_INSTANTS,
            setOf(QueryModel.DATASET),
            BoundaryField.DATE,
            listOf("\"2026-01-01T00:00:00Z\"", "\"2026-01-01T01:00:00+01:00\""),
            "Two records of one identity and one instant share a cursor position however their dates are written, so " +
                "the page fails instead of skipping one of them.",
        ),
    )

    /** The boundaries the spec of [model] pins. */
    fun of(model: QueryModel): List<QueryBoundary> = CASES.filter { model in it.models }

    init {
        require(CASES.map { it.id }.toSet().size == CASES.size) { "Query boundary ids must be unique." }
    }

    private const val PERCENT = 100
}

/** The rule of a boundary, as a known divergence from it is reported ([standard]). */
internal const val BOUNDARY_RULE = "query boundaries"
