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
import me.ahoo.wow.spi.json.query.SnapshotFields
import me.ahoo.wow.test.matrix.KnownDifference

/**
 * The rows of the snapshot matrix ([SnapshotMatrixCases]), the answer each expects, and the table of known
 * differences: a cell that answers otherwise on `main`, keyed by its row and column, with the issue that holds it and
 * the answer it gives, which its cell asserts until the issue's fix removes the entry.
 *
 * The expected answer is the one the row's issue decided; where its issue decided none, the in-memory reference's,
 * as #7612's pull request named it.
 */
internal object SnapshotMatrixKnown {
    /** T-F1 (#7585): `count` and `terms(sku)` over the elements of lines holding a `null` and a scalar. */
    val ELEMENT_EXPANSION = QueryMatrixRow("element-expansion-null-scalar")

    /** U-F1 (#7547): the null group of a native top-N by count, and of element groups under a root group. */
    val NULL_GROUP = QueryMatrixRow("null-group-top-n-and-inner")

    /** #7547: the null group of a top-N and of element groups beside a derived metric, and descending. */
    val NULL_GROUP_DERIVED = QueryMatrixRow("null-group-derived-descending")

    /**
     * T-F2 (#7586, decided exact): a histogram's keys over a decimal and an integer field at fractional intervals,
     * and over an expression, which stays in doubles.
     */
    val DECIMAL_HISTOGRAM = QueryMatrixRow("decimal-histogram-fractional")

    /** #7899 and #7933: ANY, FIRST and LAST answer a tie by the record's key, the aggregate id first. */
    val TIES_BY_KEY = QueryMatrixRow("ties-by-key")

    /** #7899: ANY over elements, the first element of the first record by its key. */
    val ANY_IN_ELEMENTS = QueryMatrixRow("any-in-elements")

    /** #7933: FIRST and LAST over elements tied on `orderBy`, by the record's key. */
    val EDGE_TIES_IN_ELEMENTS = QueryMatrixRow("edge-ties-in-elements")

    /** T-F6 (#7590, #8015, decided exact): HAVING a sum past 2^53, and exact averages of 1/3 and 4/3 against doubles. */
    val HAVING_EXACTNESS = QueryMatrixRow("having-exactness")

    /** #8015: HAVING on percentile, variance and stddev computed in doubles, never arbitrary-precision numeric. */
    val HAVING_SPREAD_PERCENTILE_DOUBLES = QueryMatrixRow("having-spread-percentile-doubles")

    /**
     * #8015: ANY, FIRST and LAST over a state string longer than Elasticsearch's `ignore_above` keyword limit (8,191
     * characters).
     */
    val OVERLONG_KEYWORD_ANY_EDGE = QueryMatrixRow("overlong-keyword-any-edge")

    /**
     * #7590: HAVING a sum equal to a decimal operand a double cannot hold exactly, on every store, Elasticsearch's
     * doubles through the core's residual HAVING included.
     */
    val HAVING_DECIMAL_OPERAND = QueryMatrixRow("having-decimal-operand")

    /**
     * T-F7 (#7591, decided plain terms): `-word`, quoted text, a hyphenated word, an escaped quote and a backslash in a
     * TERMS search, and one of only operators, which has no term.
     */
    val SEARCH_TERMS = QueryMatrixRow("search-terms-operators")

    /** T-F8 (#7592, decided: rows, or refused before any request where the store cannot plan it). */
    val SEARCH_UNDER_OR = QueryMatrixRow("search-under-or")

    /** T-F11 (#7594): a NUL and an unpaired surrogate in `contains`, `starts-with` and `ends-with`. */
    val LITERAL_CONTROLS = QueryMatrixRow("literal-nul-surrogate")

    /** #7915 and #7934: an `in`, an `ids` and a `contains-all` of more values than a store's request holds. */
    val LONG_LISTS = QueryMatrixRow("long-lists")

    /** A NUL in a group's `missingKey`, a key the store answers with. */
    val NUL_MISSING_KEY = QueryMatrixRow("nul-missing-key")

    /** #7594: a NUL in the operand of an equality, a membership and a range of a text field. */
    val NUL_OPERANDS = QueryMatrixRow("nul-operands")

    /** T-F5 (#7589): a keyset walk by a nullable key descending, every record once, nulls last. */
    val KEYSET_NULLS = QueryMatrixRow("keyset-nullable-desc")

    /** T-F4 (#7588): a sort no index leads, with `unindexed-sort-expensive` and no expensive operators. */
    val UNINDEXED_SORT = QueryMatrixRow("unindexed-sort-refused")

    /** S-F1 (#7571): `eq null` with no expensive operators, refused as `is-null` is. */
    val EQ_NULL = QueryMatrixRow("eq-null-refused")

    /** S-F3 (#7572): an `after-now` offset past the clock's range, a refusal, never a store failure. */
    val OFFSET_PAST_CLOCK = QueryMatrixRow("after-now-past-clock")

    /** #8033: every snapshot record holds owner, space, access and operators, null where it has none. */
    val SNAPSHOT_FIELDS = QueryMatrixRow("snapshot-fields-exists")

    val SNAPSHOT_EXISTENCE_FIELDS: List<String> = listOf(
        SnapshotFields.OWNER_ID,
        SnapshotFields.SPACE_ID,
        SnapshotFields.ACCESS,
        SnapshotFields.OPERATOR,
        SnapshotFields.FIRST_OPERATOR,
    )

    val ROWS: List<QueryMatrixRow> = listOf(
        ELEMENT_EXPANSION,
        NULL_GROUP,
        NULL_GROUP_DERIVED,
        DECIMAL_HISTOGRAM,
        TIES_BY_KEY,
        ANY_IN_ELEMENTS,
        EDGE_TIES_IN_ELEMENTS,
        HAVING_EXACTNESS,
        HAVING_SPREAD_PERCENTILE_DOUBLES,
        OVERLONG_KEYWORD_ANY_EDGE,
        HAVING_DECIMAL_OPERAND,
        SEARCH_TERMS,
        SEARCH_UNDER_OR,
        LITERAL_CONTROLS,
        NUL_OPERANDS,
        LONG_LISTS,
        NUL_MISSING_KEY,
        KEYSET_NULLS,
        UNINDEXED_SORT,
        EQ_NULL,
        OFFSET_PAST_CLOCK,
        SNAPSHOT_FIELDS,
    )

    /** A search where the schema grants no full-text terms: refused at admission. */
    val SEARCH_REFUSED = QueryAnswer.Refused(QueryErrors.INVALID, QueryErrorCodes.MODEL_SEARCH_UNSUPPORTED)

    /** A sort or a filter refused as an expensive operator the entry does not allow. */
    val EXPENSIVE = QueryAnswer.Refused(QueryErrors.INVALID, QueryErrorCodes.EXPENSIVE_OPERATOR_DISABLED)

    /** A query the store cannot run, refused before any request. */
    val STORAGE_REFUSED = QueryAnswer.Refused(QueryErrors.INVALID, QueryErrorCodes.STORAGE_UNSUPPORTED)

    /** The literal operands of [LITERAL_CONTROLS], each with its label. */
    val LITERALS: List<Pair<String, String>> = listOf("nul" to "a\u0000b", "surrogate" to "a\uD800b")

    /** The answer the cell of [row] expects, the same in every column. */
    fun expected(row: String): QueryAnswer = EXPECTED.getValue(row)

    private val EXPECTED: Map<String, QueryAnswer> = mapOf(
        ELEMENT_EXPANSION.key to rows("terms {n:1,sku:\"A\"}", "terms {n:1,sku:\"F\"}", "count {n:2}"),
        // A record or an element without the group's value forms the null group: first ascending by key.
        NULL_GROUP.key to rows(
            "top desc {n:3,status:null}",
            "top desc {n:2,status:\"NEW\"}",
            "top asc {n:1,status:\"PAID\"}",
            "top asc {n:2,status:\"NEW\"}",
            "inner terms {n:2,sku:null,status:null}",
            "inner terms {n:2,sku:\"A\",status:null}",
            "inner terms {n:1,sku:\"B\",status:null}",
            "inner terms {n:1,sku:\"B\",status:\"NEW\"}",
            "inner histogram {bucket:null,n:1,status:null}",
            "inner histogram {bucket:0,n:2,status:null}",
            "inner histogram {bucket:10,n:1,status:null}",
            "inner histogram {bucket:20,n:1,status:null}",
            "inner histogram {bucket:0,n:1,status:\"NEW\"}",
        ),
        // A derived metric beside the null group; descending, each level's null group comes last.
        NULL_GROUP_DERIVED.key to rows(
            "top derived {d:6,n:3,status:null}",
            "top derived {d:4,n:2,status:\"NEW\"}",
            "inner desc {bucket:0,d:2,n:1,sku:\"B\",status:\"NEW\"}",
            "inner desc {bucket:0,d:2,n:1,sku:\"B\",status:null}",
            "inner desc {bucket:10,d:2,n:1,sku:\"A\",status:null}",
            "inner desc {bucket:null,d:2,n:1,sku:\"A\",status:null}",
            "inner desc {bucket:20,d:2,n:1,sku:null,status:null}",
            "inner desc {bucket:0,d:2,n:1,sku:null,status:null}",
        ),
        // ANY: a/tenant's name ("0" holds a null one); FIRST: a/tenant (key a, then tenant before tenant2);
        // LAST: d/tenant2, the greatest key holding a status ("e" holds none).
        TIES_BY_KEY.key to rows("{any:\"M\",first:\"S0\",last:\"S5\"}"),
        // Record a before c by its key: its one element's sku.
        ANY_IN_ELEMENTS.key to rows("{any:\"Q\"}"),
        // Tied on price: FIRST the element of a, LAST the first of c's two elements, tied on the key too.
        EDGE_TIES_IN_ELEMENTS.key to rows("{first:\"Q\",last:\"P\"}"),
        DECIMAL_HISTOGRAM.key to rows(
            "0.07 {bucket:0.28,n:1}",
            "0.07 {bucket:10.5,n:1}",
            "0.07 {bucket:29.96,n:1}",
            "0.07 {bucket:null,n:2}",
            "0.1 {bucket:0.3,n:1}",
            "0.1 {bucket:10.5,n:1}",
            "0.1 {bucket:29.9,n:1}",
            "0.1 {bucket:null,n:2}",
            "3.0 {bucket:0,n:1}",
            "3.0 {bucket:27,n:1}",
            "3.0 {bucket:9,n:1}",
            "3.0 {bucket:null,n:2}",
            "quantity 0.07 {bucket:0.98,n:1}",
            "quantity 0.07 {bucket:7,n:1}",
            "quantity 0.07 {bucket:null,n:3}",
            "expression 0.07 {bucket:0.28,n:1}",
            "expression 0.07 {bucket:10.430000000000001,n:1}",
            "expression 0.07 {bucket:29.960000000000004,n:1}",
            "expression 0.07 {bucket:null,n:2}",
        ),
        // A HAVING compares a metric as its store computed it: an exact sum of 2^53 + 1 is past 2^53, an exact average
        // of 1/3 is not 0.3333333333333333, and an exact average of 4/3 is strictly past 1.3333333333333333 (#8015).
        // THIRD's mean, 1/3 to 34 digits, is a third in doubles to the derived metric: tripled, 1.0. FIFTH and TENTH,
        // 0.2 and 0.1, add in doubles in the windows: a total of 0.30000000000000004, a running average of
        // 0.15000000000000002.
        HAVING_EXACTNESS.key to rows(
            "past BIG",
            "four-thirds-gt FOUR_THIRDS",
            "derived BIG",
            "derived FOUR_THIRDS",
            "derived THIRD",
            "window FIFTH 0.30000000000000004 0.2",
            "window TENTH 0.30000000000000004 0.15000000000000002",
        ),
        // Percentile, variance and stddev compute in doubles (#8015): 2^53 + 1 rounds to 2^53, so percentile(50) is
        // 2^53 (not past it) and [2^53, 2^53 + 1] has zero spread; only [1, 3] has positive variance and stddev.
        HAVING_SPREAD_PERCENTILE_DOUBLES.key to rows(
            "percentile-eq BIG",
            "percentile-eq PAIR",
            "variance-gt SPREAD",
            "stddev-gt SPREAD",
        ),
        // A string past 8,191 characters is kept by ANY, FIRST and LAST on stores without a keyword doc-value cap,
        // while a normal string in the same query is answered identically on every store.
        OVERLONG_KEYWORD_ANY_EDGE.key to rows(
            "NORMAL any Normal first Normal last Normal",
            "OVERLONG any overlong(8200) first overlong(8200) last overlong(8200)",
        ),
        // A sum of 0.1 equals the operand 0.1, exact or in doubles, and a sum of 0.2 is past it.
        HAVING_DECIMAL_OPERAND.key to rows("eq 0.1 TENTH", "gt 0.1 FIFTH"),
        SEARCH_TERMS.key to rows(
            "beta -delta [beta, delta]",
            "\"delta\" beta [beta, delta]",
            "beta-delta [beta, delta]",
            "-\"delta\" [delta]",
            "\\\"delta\\\" \\beta [beta, delta]",
            "- \"\" []",
        ),
        // Rows where the store plans a search under OR; refused before any request where it cannot
        // (`SnapshotMatrixCases.SEARCH_UNDER_OR_REFUSED`, MongoDB's, #7592).
        SEARCH_UNDER_OR.key to rows("beta", "delta"),
        // The reference's: a NUL matches nothing; an unpaired surrogate, which is no text, is refused at admission.
        LITERAL_CONTROLS.key to literals("[]"),
        // Rows where the store takes the lists; refused before any request where it cannot: [longLists].
        LONG_LISTS.key to longLists(emptySet()),
        // The reference keys the record without a status by the missing key, NUL and all.
        NUL_MISSING_KEY.key to rows("""{n:1,status:"a\u0000b"}""", """{n:2,status:"NEW"}"""),
        // Text compares by code point, a NUL the least: "a" < "a\u0000b" < "ab". No stored name holds a NUL.
        NUL_OPERANDS.key to rows(
            "eq []",
            "ne [a, ab, b]",
            "in [b]",
            "not-in [a, ab]",
            "lt [a]",
            "lte [a]",
            "gt [ab, b]",
            "gte [ab, b]",
            "between [ab, b]",
        ),
        // Nulls last, their ties by id in the sort's direction.
        KEYSET_NULLS.key to rows("k1", "k3", "k5", "k4", "k2"),
        // The rows where the store says nothing of an index or says one leads the sort; refused where it says none
        // does (the field's SORT binding, `indexed == false`: PostgreSQL's and MongoDB's facts, #7588), which the
        // row's test asks the binding for.
        UNINDEXED_SORT.key to rows("alpha", "beta"),
        EQ_NULL.key to EXPENSIVE,
        OFFSET_PAST_CLOCK.key to QueryAnswer.Refused(QueryErrors.INVALID, QueryErrorCodes.VALUE_MISMATCH),
        SNAPSHOT_FIELDS.key to QueryAnswer.Rows(
            SNAPSHOT_EXISTENCE_FIELDS.flatMap {
                listOf(
                    "exists $it [all, none]",
                    "not-exists $it []",
                    "nor-exists $it []",
                    "or $it [all]",
                    "metric-exists $it [{c:2}]",
                    "metric-not-exists $it [{c:0}]",
                )
            } + listOf(
                "unknown refused ${QueryErrorCodes.UNKNOWN_FIELD}",
                "in-lines refused ${QueryErrorCodes.UNKNOWN_FIELD}",
            ),
        ),
    )

    /**
     * [LONG_LISTS] with the lists labelled in [refused] refused before any request (`SnapshotMatrixCases`'s
     * `LONG_LIST_REFUSED`: Elasticsearch's terms query, its snapshot id a keyword; `MANY_LONG_LIST_REFUSED`:
     * PostgreSQL's bound values).
     */
    fun longLists(refused: Set<String>): QueryAnswer {
        val answers = listOf("in" to "[beta]", "ids" to "[beta]", "tags-in" to "[tagged]", "contains-all" to "[]")
        return QueryAnswer.Rows(
            answers.map { (label, answer) ->
                if (label in refused) "$label refused ${QueryErrorCodes.STORAGE_UNSUPPORTED}" else "$label $answer"
            },
        )
    }

    /** The answers of [LITERAL_CONTROLS]: [nul] for each NUL operand, a refusal at admission for each surrogate. */
    private fun literals(nul: String) = QueryAnswer.Rows(
        LITERALS.flatMap { (label, _) ->
            val outcome = if (label == "surrogate") "refused ${QueryErrorCodes.VALUE_MISMATCH}" else nul
            StringComparison.entries.flatMap { comparison ->
                listOf("contains", "starts-with", "ends-with").map { "$it $label $comparison $outcome" }
            }
        },
    )

    private fun rows(vararg rows: String) = QueryAnswer.Rows(rows.toList())

    /** The cells that answer otherwise on `main`, each with its issue and the answer it gives there. */
    val ENTRIES: List<KnownDifference<QueryAnswer>> = listOf(
        // Elasticsearch's ANY inside elements is the value most elements hold, the same on every run: a nested document
        // holds only its element's fields, so no sort reaches the record's key.
        KnownDifference(ANY_IN_ELEMENTS.key, WowColumns.ELASTICSEARCH, 8007, rows("{any:\"P\"}")),
        // Elasticsearch caps state keyword fields at ignore_above = 8,191 characters, so longer strings have no doc
        // value and are skipped by doc-value-backed ANY, FIRST and LAST aggregations.
        KnownDifference(
            OVERLONG_KEYWORD_ANY_EDGE.key,
            WowColumns.ELASTICSEARCH,
            8015,
            rows(
                "NORMAL any Normal first Normal last Normal",
                "OVERLONG any Short first Short last Short",
            ),
        ),
    )
}
