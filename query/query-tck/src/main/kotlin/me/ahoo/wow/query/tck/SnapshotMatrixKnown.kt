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

import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.test.matrix.KnownDifference

/**
 * The rows of the snapshot matrix ([SnapshotMatrixCases]), the answer each expects, and the table of known
 * differences: a cell that answers otherwise on `main`, keyed by its row and column, with the issue that holds it and
 * the answer it gives, which its cell asserts until the issue's fix removes the entry.
 *
 * The expected answer is the one the row's issue decided; where its issue decided none, the in-memory reference's,
 * named in #7612's pull request (#7590's two HAVING comparisons).
 */
internal object SnapshotMatrixKnown {
    /** T-F1 (#7585): `count` and `terms(sku)` over the elements of lines holding a `null` and a scalar. */
    val ELEMENT_EXPANSION = QueryMatrixRow("element-expansion-null-scalar")

    /** T-F2 (#7586, decided exact): a histogram's keys over a decimal field at 0.07 and 0.1. */
    val DECIMAL_HISTOGRAM = QueryMatrixRow("decimal-histogram-fractional")

    /** T-F6 (#7590, the reference's answer): HAVING a sum past 2^53, and an average of 1/3 equal to its double. */
    val HAVING_EXACTNESS = QueryMatrixRow("having-exactness")

    /** T-F7 (#7591, decided plain terms): `-word` and quoted text in a TERMS search. */
    val SEARCH_TERMS = QueryMatrixRow("search-terms-operators")

    /** T-F8 (#7592, decided: rows, or a refusal at admission where the store cannot plan it). */
    val SEARCH_UNDER_OR = QueryMatrixRow("search-under-or")

    /** T-F11 (#7594): a NUL and an unpaired surrogate in `contains`, `starts-with` and `ends-with`. */
    val LITERAL_CONTROLS = QueryMatrixRow("literal-nul-surrogate")

    /** T-F5 (#7589): a keyset walk by a nullable key descending, every record once, nulls last. */
    val KEYSET_NULLS = QueryMatrixRow("keyset-nullable-desc")

    /** T-F4 (#7588): a sort no index leads, with `unindexed-sort-expensive` and no expensive operators. */
    val UNINDEXED_SORT = QueryMatrixRow("unindexed-sort-refused")

    /** S-F1 (#7571): `eq null` with no expensive operators, refused as `is-null` is. */
    val EQ_NULL = QueryMatrixRow("eq-null-refused")

    /** S-F3 (#7572): an `after-now` offset past the clock's range, a refusal, never a store failure. */
    val OFFSET_PAST_CLOCK = QueryMatrixRow("after-now-past-clock")

    /** R-F2 (#7576, fixed by #7603): an array of epochs keeps no temporal aggregation. */
    val EPOCH_ARRAY = QueryMatrixRow("epoch-array-date-groups")

    /** R-F4 (#7578, fixed by #7617): a `dd/MM/yyyy` pattern string compares by equality only. */
    val PATTERN_TEXT = QueryMatrixRow("pattern-text-unordered")

    /** R-F4 (#7578, fixed by #7617): a duration, a period and an offset time compare by equality only. */
    val TIME_AMOUNTS = QueryMatrixRow("time-amounts-unordered")

    val ROWS: List<QueryMatrixRow> = listOf(
        EPOCH_ARRAY,
        PATTERN_TEXT,
        TIME_AMOUNTS,
        ELEMENT_EXPANSION,
        DECIMAL_HISTOGRAM,
        HAVING_EXACTNESS,
        SEARCH_TERMS,
        SEARCH_UNDER_OR,
        LITERAL_CONTROLS,
        KEYSET_NULLS,
        UNINDEXED_SORT,
        EQ_NULL,
        OFFSET_PAST_CLOCK,
    )

    /** A search where the schema grants no full-text terms: refused at admission. */
    val SEARCH_REFUSED = QueryAnswer.Refused(QueryErrors.INVALID, QueryErrorCodes.MODEL_SEARCH_UNSUPPORTED)

    private val EXPENSIVE = QueryAnswer.Refused(QueryErrors.INVALID, QueryErrorCodes.EXPENSIVE_OPERATOR_DISABLED)

    private val STORAGE_UNSUPPORTED = QueryAnswer.Refused(QueryErrors.INVALID, QueryErrorCodes.STORAGE_UNSUPPORTED)

    /** The columns whose stores say whether an index leads a sort (#7588): PostgreSQL and MongoDB. */
    private val INDEXED_FACTS = setOf("postgres", "mongo")

    /** The answer the cell of [row] expects in [column]. */
    fun expected(row: String, column: String): QueryAnswer = EXPECTED.getValue(row)(column)

    private val EXPECTED: Map<String, (String) -> QueryAnswer> = mapOf(
        ELEMENT_EXPANSION.key to { _ -> rows("terms {n:1,sku:\"A\"}", "terms {n:1,sku:\"F\"}", "count {n:2}") },
        DECIMAL_HISTOGRAM.key to { _ ->
            rows("0.07 {bucket:0.28,n:1}", "0.07 {bucket:10.5,n:1}", "0.1 {bucket:0.3,n:1}", "0.1 {bucket:10.5,n:1}")
        },
        // The reference compares a HAVING operand in doubles: a sum of 2^53 + 1 is not past 2^53, an average of 1/3
        // equals its double.
        HAVING_EXACTNESS.key to { _ -> rows("third THIRD") },
        SEARCH_TERMS.key to { _ -> rows("beta -delta [beta, delta]", "\"delta\" beta [beta, delta]") },
        // MongoDB cannot plan a search under OR: decided, a refusal at admission there.
        SEARCH_UNDER_OR.key to { column -> if (column == "mongo") STORAGE_UNSUPPORTED else rows("beta", "delta") },
        // The reference's: a NUL matches nothing; an unpaired surrogate, which is no text, is refused at admission.
        LITERAL_CONTROLS.key to { _ -> literals("[]") },
        // Nulls last, their ties by id in the sort's direction.
        KEYSET_NULLS.key to { _ -> rows("k1", "k3", "k5", "k4", "k2") },
        UNINDEXED_SORT.key to { column -> if (column in INDEXED_FACTS) EXPENSIVE else rows("alpha", "beta") },
        EQ_NULL.key to { _ -> EXPENSIVE },
        OFFSET_PAST_CLOCK.key to { _ -> QueryAnswer.Refused(QueryErrors.INVALID, QueryErrorCodes.VALUE_MISMATCH) },
        // Refused at admission: the schema grants these fields no temporal aggregation, no range and no sort.
        EPOCH_ARRAY.key to { _ -> rows("date-histogram $UNSUPPORTED", "date-part $UNSUPPORTED") },
        PATTERN_TEXT.key to { _ -> QueryAnswer.Rows(unordered("state.issuedOn", "[p1]") + "today $UNSUPPORTED") },
        TIME_AMOUNTS.key to { _ ->
            QueryAnswer.Rows(listOf("handlingTime", "warranty", "opensAt").flatMap { unordered("state.$it", "[t1]") })
        },
    )

    /** The answers of [LITERAL_CONTROLS]: [nul] for each NUL operand, a refusal at admission for each surrogate. */
    private fun literals(nul: String) = QueryAnswer.Rows(
        LITERALS.flatMap { (label, _) ->
            val outcome = if (label == "surrogate") "refused ${QueryErrorCodes.VALUE_MISMATCH}" else nul
            StringComparison.entries.flatMap { comparison ->
                listOf("contains", "starts-with", "ends-with").map { "$it $label $comparison $outcome" }
            }
        },
    )

    /** The literal operands of [LITERAL_CONTROLS], each with its label. */
    val LITERALS: List<Pair<String, String>> = listOf("nul" to "a\u0000b", "surrogate" to "a\uD800b")

    private const val UNSUPPORTED = "refused ${QueryErrorCodes.UNSUPPORTED_CAPABILITY}"

    /** A field compared by equality only: its range and its sort refused, its equality [equal]. */
    private fun unordered(path: String, equal: String) =
        listOf("gt $path $UNSUPPORTED", "sort $path $UNSUPPORTED", "eq $path $equal")

    private fun rows(vararg rows: String) = QueryAnswer.Rows(rows.toList())

    /** The cells that answer otherwise on `main`, each with its issue and the answer it gives there. */
    val ENTRIES: List<KnownDifference<QueryAnswer>> = listOf(
        // The reference buckets a plain decimal field in doubles.
        KnownDifference(
            DECIMAL_HISTOGRAM.key,
            "memory",
            7586,
            rows(
                "0.07 {bucket:0.28,n:1}",
                "0.07 {bucket:10.430000000000001,n:1}",
                "0.1 {bucket:0.2,n:1}",
                "0.1 {bucket:10.5,n:1}",
            ),
        ),
        // PostgreSQL compares HAVING exactly: 2^53 + 1 is past 2^53, an average of 1/3 is not its double.
        KnownDifference(HAVING_EXACTNESS.key, "postgres", 7590, rows("past BIG")),
        // A NUL in a literal match fails the store: a 500.
        KnownDifference(LITERAL_CONTROLS.key, "postgres", 7594, literals("failed wow.query.failed")),
        KnownDifference(LITERAL_CONTROLS.key, "mongo", 7594, literals("failed wow.query.failed")),
        // MongoDB's $text reads a leading minus as a negation and quoted text as a phrase.
        KnownDifference(SEARCH_TERMS.key, "mongo", 7591, rows("beta -delta [beta]", "\"delta\" beta [delta]")),
        // MongoDB admits a search under OR, which its server cannot plan: a 500.
        KnownDifference(SEARCH_UNDER_OR.key, "mongo", 7592, QueryAnswer.Failed("wow.query.failed")),
        // MongoDB's bare $unwind groups a null and a scalar element as a sku of null.
        KnownDifference(
            ELEMENT_EXPANSION.key,
            "mongo",
            7585,
            rows("terms {n:1,sku:\"A\"}", "terms {n:1,sku:\"F\"}", "terms {n:2,sku:null}", "count {n:4}"),
        ),
    )
}
