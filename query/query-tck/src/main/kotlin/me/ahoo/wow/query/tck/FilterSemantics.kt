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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsEmptyStringFilter
import me.ahoo.wow.api.query.IsNotEmptyStringFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.RecentDaysFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.query.spec.FilterOperatorSpec
import me.ahoo.wow.query.spec.ValueRule

/**
 * The shape of the field a [SemanticCase] runs against. Each shape comes with a fixed set of [SemanticProbe]s: stored
 * values that cover a missing field, an explicit `null`, and the ordinary and edge values of that shape.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@WowSpi
enum class SemanticShape {
    /** A single-valued string field. */
    STRING,

    /** A single-valued numeric field. */
    NUMBER,

    /** An array of strings. */
    STRING_ARRAY,

    /** An array of times, epoch milliseconds. */
    @InternalWowApi
    EPOCH_ARRAY,
}

/**
 * One stored value of a [SemanticShape], as the JSON text of the state property: [json] is `null` when the field is
 * absent from the stored record, and `"null"` when the record stores an explicit `null`.
 */
@WowSpi
class SemanticProbe private constructor(
    val shape: SemanticShape,
    val name: String,
    val json: String?,
) {
    override fun toString(): String = "$shape.$name"

    companion object {
        const val MISSING = "missing"
        const val NULL = "null"
        const val EMPTY = "empty"
        const val VALUE = "value"
        const val CASE_VARIANT = "caseVariant"
        const val OTHER = "other"
        const val ONE = "one"
        const val TWO = "two"
        const val THREE = "three"
        const val VALUE_AND_OTHER = "valueAndOther"

        /** An array that holds a `null` element beside a value: present and not null, whatever its elements. */
        const val NULL_ELEMENT = "nullElement"

        /** An array of one time within the range the cases of [SemanticShape.EPOCH_ARRAY] ask for. */
        internal const val WITHIN = "within"

        /** An array of a time before that range and one after it: no element of it lies within. */
        internal const val AROUND = "around"

        /** [AROUND] with a time within the range between the two. */
        internal const val WITHIN_AND_AROUND = "withinAndAround"

        /** [WITHIN]'s time stored where the array is declared: a value that is no array is its own one element. */
        internal const val SCALAR = "scalar"

        /** The value followed by a newline: an end anchor must not match before it. */
        const val TRAILING_NEWLINE = "trailingNewline"

        /** A value whose letters are not all ASCII: letter case is compared outside ASCII too. */
        const val NON_ASCII = "nonAscii"

        /** A value that opens with `İ` (U+0130), which folds with no other character: not `i`, not `I`. */
        const val DOTTED_CAPITAL_I = "dottedCapitalI"

        /** A value that ends with a capital sigma: `Σ`, `σ` and `ς` fold together. */
        const val FINAL_SIGMA = "finalSigma"

        /** A value with a long s, `ſ` (U+017F), which folds with `s` and `S`. */
        const val LONG_S = "longS"

        /** A value with a sigma in each position: a capital first, `σ` within, `ς` last. */
        const val SIGMA_POSITIONS = "sigmaPositions"

        /** A value with the micro sign, `µ` (U+00B5), which folds with the Greek `μ` and `Μ`. */
        const val MICRO_SIGN = "microSign"

        /**
         * A value that opens with `ǅ` (U+01C5), a letter of three cases: `Ǆ`, `ǅ` and `ǆ` fold together. Its `i` meets
         * neither Turkic I.
         */
        const val TITLECASE = "titlecase"

        /** A value of the ASCII punctuation regular expressions read as operators, each a literal here. */
        const val METACHARACTERS = "metacharacters"

        /** The text of [METACHARACTERS]. */
        const val METACHARACTERS_TEXT = "(.*)[+?]{|}^\$\\-/#@&~<>%\""

        private fun missing(shape: SemanticShape) = SemanticProbe(shape, MISSING, null)

        /** [text] as a JSON string: its backslashes and quotes escaped, the only characters of it JSON escapes. */
        private fun jsonString(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

        private fun nullValue(shape: SemanticShape) = SemanticProbe(shape, NULL, "null")

        /** The probes of each shape; names are unique within a shape. */
        val ALL: Map<SemanticShape, List<SemanticProbe>> = mapOf(
            SemanticShape.STRING to listOf(
                missing(SemanticShape.STRING),
                nullValue(SemanticShape.STRING),
                SemanticProbe(SemanticShape.STRING, EMPTY, "\"\""),
                SemanticProbe(SemanticShape.STRING, VALUE, "\"Wow\""),
                SemanticProbe(SemanticShape.STRING, CASE_VARIANT, "\"wow\""),
                SemanticProbe(SemanticShape.STRING, OTHER, "\"Other\""),
                SemanticProbe(SemanticShape.STRING, TRAILING_NEWLINE, "\"Wow\\n\""),
                SemanticProbe(SemanticShape.STRING, NON_ASCII, "\"Ärger\""),
                SemanticProbe(SemanticShape.STRING, DOTTED_CAPITAL_I, "\"İstanbul\""),
                SemanticProbe(SemanticShape.STRING, FINAL_SIGMA, "\"ΟΔΟΣ\""),
                SemanticProbe(SemanticShape.STRING, LONG_S, "\"Maſſe\""),
                SemanticProbe(SemanticShape.STRING, SIGMA_POSITIONS, "\"Σίσυφος\""),
                SemanticProbe(SemanticShape.STRING, MICRO_SIGN, "\"5µm\""),
                SemanticProbe(SemanticShape.STRING, TITLECASE, "\"ǅemil\""),
                SemanticProbe(SemanticShape.STRING, METACHARACTERS, jsonString(METACHARACTERS_TEXT)),
            ),
            SemanticShape.NUMBER to listOf(
                missing(SemanticShape.NUMBER),
                nullValue(SemanticShape.NUMBER),
                SemanticProbe(SemanticShape.NUMBER, ONE, "1"),
                SemanticProbe(SemanticShape.NUMBER, TWO, "2"),
                SemanticProbe(SemanticShape.NUMBER, THREE, "3"),
            ),
            SemanticShape.STRING_ARRAY to listOf(
                missing(SemanticShape.STRING_ARRAY),
                nullValue(SemanticShape.STRING_ARRAY),
                SemanticProbe(SemanticShape.STRING_ARRAY, EMPTY, "[]"),
                SemanticProbe(SemanticShape.STRING_ARRAY, VALUE, "[\"Wow\"]"),
                SemanticProbe(SemanticShape.STRING_ARRAY, VALUE_AND_OTHER, "[\"Wow\",\"Other\"]"),
                SemanticProbe(SemanticShape.STRING_ARRAY, OTHER, "[\"Other\"]"),
                SemanticProbe(SemanticShape.STRING_ARRAY, NULL_ELEMENT, "[null,\"Wow\"]"),
            ),
            // The first days of 1900, 2026 and 2100.
            SemanticShape.EPOCH_ARRAY to listOf(
                missing(SemanticShape.EPOCH_ARRAY),
                nullValue(SemanticShape.EPOCH_ARRAY),
                SemanticProbe(SemanticShape.EPOCH_ARRAY, EMPTY, "[]"),
                SemanticProbe(SemanticShape.EPOCH_ARRAY, WITHIN, "[1767225600000]"),
                SemanticProbe(SemanticShape.EPOCH_ARRAY, AROUND, "[-2208988800000,4102444800000]"),
                SemanticProbe(
                    SemanticShape.EPOCH_ARRAY,
                    WITHIN_AND_AROUND,
                    "[4102444800000,1767225600000,-2208988800000]",
                ),
                SemanticProbe(SemanticShape.EPOCH_ARRAY, NULL_ELEMENT, "[null,1767225600000]"),
                SemanticProbe(SemanticShape.EPOCH_ARRAY, SCALAR, "1767225600000"),
            ),
        )
    }
}

/**
 * One cell of the semantic matrix: [filter], applied to a field of [shape], matches exactly the probes named in
 * [matches]. [id] is stable and unique, so a backend's test can name the cells it is known to diverge on.
 */
@WowSpi
class SemanticCase(
    val id: String,
    val shape: SemanticShape,
    val matches: Set<String>,
    private val filter: (QueryField<*>) -> FilterExpression,
) {
    init {
        val names = checkNotNull(SemanticProbe.ALL[shape]).map { it.name }.toSet()
        require(names.containsAll(matches)) { "Case [$id] names probes outside $shape: ${matches - names}." }
    }

    fun filter(field: QueryField<*>): FilterExpression = filter.invoke(field)

    /** The operator this case covers, as the request names it before normalization. */
    val operator: FilterOperator = filter(QueryField("probe")).operator

    override fun toString(): String = id
}

/**
 * The semantic specification of the field filter operators (ported from 9.x wow-tck): how each operator
 * treats a missing field, an explicit `null`, array elements and letter case. The expected matches are the MongoDB
 * behavior, which is canonical, but for an array that holds a `null` element: `IS_NULL` and `IS_NOT_NULL` ask about
 * the field's value, not its elements, so such an array is present and not null, as every store answers it (#7321);
 * and but for a `BETWEEN` or a relative date's window on an array: one element lies within both bounds, where MongoDB's
 * two comparisons may each hold on another element (#10437).
 * Every backend must reproduce them, and [QueryBackendSpec] runs every case.
 *
 * Operators with no case here are listed in [UNCOVERED] with the reason; a test keeps the two lists exhaustive.
 */
@WowSpi
object FilterSemantics {
    private const val MISSING = SemanticProbe.MISSING
    private const val NULL = SemanticProbe.NULL
    private const val EMPTY = SemanticProbe.EMPTY
    private const val VALUE = SemanticProbe.VALUE
    private const val CASE_VARIANT = SemanticProbe.CASE_VARIANT
    private const val OTHER = SemanticProbe.OTHER
    private const val ONE = SemanticProbe.ONE
    private const val TWO = SemanticProbe.TWO
    private const val THREE = SemanticProbe.THREE
    private const val VALUE_AND_OTHER = SemanticProbe.VALUE_AND_OTHER
    private const val NULL_ELEMENT = SemanticProbe.NULL_ELEMENT
    private const val WITHIN = SemanticProbe.WITHIN
    private const val AROUND = SemanticProbe.AROUND
    private const val WITHIN_AND_AROUND = SemanticProbe.WITHIN_AND_AROUND
    private const val SCALAR = SemanticProbe.SCALAR
    private const val TRAILING_NEWLINE = SemanticProbe.TRAILING_NEWLINE
    private const val NON_ASCII = SemanticProbe.NON_ASCII
    private const val DOTTED_CAPITAL_I = SemanticProbe.DOTTED_CAPITAL_I
    private const val FINAL_SIGMA = SemanticProbe.FINAL_SIGMA
    private const val LONG_S = SemanticProbe.LONG_S
    private const val SIGMA_POSITIONS = SemanticProbe.SIGMA_POSITIONS
    private const val MICRO_SIGN = SemanticProbe.MICRO_SIGN
    private const val TITLECASE = SemanticProbe.TITLECASE
    private const val METACHARACTERS = SemanticProbe.METACHARACTERS

    /** The probes of letter case and of regular expressions' operators, which every negation and presence case matches. */
    private val UNICODE = arrayOf(
        NON_ASCII,
        DOTTED_CAPITAL_I,
        FINAL_SIGMA,
        LONG_S,
        SIGMA_POSITIONS,
        MICRO_SIGN,
        TITLECASE,
        METACHARACTERS,
    )

    private fun string(id: String, vararg matches: String, filter: (QueryField<*>) -> FilterExpression) =
        SemanticCase("string.$id", SemanticShape.STRING, matches.toSet(), filter)

    private fun number(id: String, vararg matches: String, filter: (QueryField<*>) -> FilterExpression) =
        SemanticCase("number.$id", SemanticShape.NUMBER, matches.toSet(), filter)

    private fun array(id: String, vararg matches: String, filter: (QueryField<*>) -> FilterExpression) =
        SemanticCase("array.$id", SemanticShape.STRING_ARRAY, matches.toSet(), filter)

    private fun epochs(id: String, vararg matches: String, filter: (QueryField<*>) -> FilterExpression) =
        SemanticCase("epochs.$id", SemanticShape.EPOCH_ARRAY, matches.toSet(), filter)

    /** The first days of 2000 and 2050: [WITHIN]'s time lies between them, [AROUND]'s two do not. */
    private const val YEAR_2000 = 946_684_800_000L
    private const val YEAR_2050 = 2_524_608_000_000L

    /** The days of a window that began after 1900 and ends before 2100, whenever before then a case runs. */
    private const val HUNDRED_YEARS = 36_500

    val CASES: List<SemanticCase> = listOf(
        // Equality is exact and case-sensitive; negations match records without the field.
        string("eq", VALUE) { EqualFilter(it, "Wow") },
        string("eq-null", MISSING, NULL) { EqualFilter(it, null) },
        string("ne", MISSING, NULL, EMPTY, CASE_VARIANT, OTHER, TRAILING_NEWLINE, *UNICODE) {
            NotEqualFilter(it, "Wow")
        },
        string("ne-null", EMPTY, VALUE, CASE_VARIANT, OTHER, TRAILING_NEWLINE, *UNICODE) { NotEqualFilter(it, null) },
        string("in", VALUE, OTHER) { InFilter(it, listOf("Wow", "Other")) },
        string("not-in", MISSING, NULL, EMPTY, CASE_VARIANT, TRAILING_NEWLINE, *UNICODE) {
            NotInFilter(it, listOf("Wow", "Other"))
        },
        // Literal matches: case-sensitive unless asked otherwise; never match a missing or null field.
        string("contains", VALUE, CASE_VARIANT, TRAILING_NEWLINE) { ContainsFilter(it, "o") },
        string("contains-ignore-case", VALUE, CASE_VARIANT, OTHER, TRAILING_NEWLINE) {
            ContainsFilter(it, "o", StringComparison.CASE_INSENSITIVE)
        },
        string("starts-with", VALUE, TRAILING_NEWLINE) { StartsWithFilter(it, "W") },
        string("starts-with-ignore-case", VALUE, CASE_VARIANT, TRAILING_NEWLINE) {
            StartsWithFilter(it, "W", StringComparison.CASE_INSENSITIVE)
        },
        // An end anchors at the very end: a trailing newline is not stepped over.
        string("ends-with") { EndsWithFilter(it, "OW") },
        string("ends-with-exact-case", VALUE, CASE_VARIANT) { EndsWithFilter(it, "ow") },
        string("ends-with-ignore-case", VALUE, CASE_VARIANT) {
            EndsWithFilter(it, "OW", StringComparison.CASE_INSENSITIVE)
        },
        // Letter case outside ASCII: ignored by Unicode's simple case folding, letter by letter.
        string("starts-with-non-ascii", NON_ASCII) { StartsWithFilter(it, "Är") },
        string("starts-with-non-ascii-exact-case") { StartsWithFilter(it, "är") },
        string("contains-ignore-case-non-ascii", NON_ASCII) {
            ContainsFilter(it, "äR", StringComparison.CASE_INSENSITIVE)
        },
        string("starts-with-ignore-case-non-ascii", NON_ASCII) {
            StartsWithFilter(it, "äR", StringComparison.CASE_INSENSITIVE)
        },
        string("ends-with-ignore-case-non-ascii", NON_ASCII) {
            EndsWithFilter(it, "äRGER", StringComparison.CASE_INSENSITIVE)
        },
        // `İ` folds with no other character: `İstanbul` does not start with `is`, but it does with `İS`.
        string("starts-with-ignore-case-dotted-i") { StartsWithFilter(it, "is", StringComparison.CASE_INSENSITIVE) },
        string("starts-with-ignore-case-dotted-capital-i", DOTTED_CAPITAL_I) {
            StartsWithFilter(it, "İS", StringComparison.CASE_INSENSITIVE)
        },
        // The dotless `ı` folds with no other letter either, and `İ` meets only itself.
        string("contains-ignore-case-dotless-i") { ContainsFilter(it, "ı", StringComparison.CASE_INSENSITIVE) },
        string("contains-ignore-case-dotted-capital-i", DOTTED_CAPITAL_I) {
            ContainsFilter(it, "İ", StringComparison.CASE_INSENSITIVE)
        },
        // `Σ`, `σ` and `ς` fold together wherever they stand in the word.
        string("ends-with-ignore-case-final-sigma", FINAL_SIGMA, SIGMA_POSITIONS) {
            EndsWithFilter(it, "ος", StringComparison.CASE_INSENSITIVE)
        },
        string("starts-with-ignore-case-final-sigma-form", SIGMA_POSITIONS) {
            StartsWithFilter(it, "ς", StringComparison.CASE_INSENSITIVE)
        },
        string("contains-ignore-case-capital-sigma", FINAL_SIGMA, SIGMA_POSITIONS) {
            ContainsFilter(it, "Σ", StringComparison.CASE_INSENSITIVE)
        },
        string("contains-ignore-case-medial-sigma", SIGMA_POSITIONS) {
            ContainsFilter(it, "ΣΥ", StringComparison.CASE_INSENSITIVE)
        },
        // The letters a lowercase mapping leaves apart and the folding joins: `ſ` and `s`, `µ` and `μ`.
        string("contains-ignore-case-long-s", LONG_S) { ContainsFilter(it, "SS", StringComparison.CASE_INSENSITIVE) },
        string("contains-ignore-case-micro-sign", MICRO_SIGN) {
            ContainsFilter(it, "μ", StringComparison.CASE_INSENSITIVE)
        },
        // A letter of three cases meets each of the others.
        string("starts-with-ignore-case-titlecase-upper", TITLECASE) {
            StartsWithFilter(it, "Ǆ", StringComparison.CASE_INSENSITIVE)
        },
        string("starts-with-ignore-case-titlecase-lower", TITLECASE) {
            StartsWithFilter(it, "ǆ", StringComparison.CASE_INSENSITIVE)
        },
        // An operand's punctuation is literal, never an operator of the store's regular expressions.
        string("contains-ignore-case-metacharacters", METACHARACTERS) {
            ContainsFilter(it, SemanticProbe.METACHARACTERS_TEXT, StringComparison.CASE_INSENSITIVE)
        },
        string("contains-ignore-case-dot") { ContainsFilter(it, "W.W", StringComparison.CASE_INSENSITIVE) },
        string("starts-with-ignore-case-star") { StartsWithFilter(it, "Q*", StringComparison.CASE_INSENSITIVE) },
        string("ends-with-ignore-case-dollar", METACHARACTERS) {
            EndsWithFilter(it, "$\\-/#@&~<>%\"", StringComparison.CASE_INSENSITIVE)
        },
        // Presence: null and missing are both "null"; only a missing field does not exist.
        string("is-null", MISSING, NULL) { IsNullFilter(it) },
        string("is-not-null", EMPTY, VALUE, CASE_VARIANT, OTHER, TRAILING_NEWLINE, *UNICODE) { IsNotNullFilter(it) },
        string("exists", NULL, EMPTY, VALUE, CASE_VARIANT, OTHER, TRAILING_NEWLINE, *UNICODE) { ExistsFilter(it) },
        string("not-exists", MISSING) { NotExistsFilter(it) },
        string("is-empty-string", EMPTY) { IsEmptyStringFilter(it) },
        string("is-not-empty-string", VALUE, CASE_VARIANT, OTHER, TRAILING_NEWLINE, *UNICODE) {
            IsNotEmptyStringFilter(it)
        },
        // Ranges never match a missing or null field.
        number("eq", TWO) { EqualFilter(it, 2) },
        number("ne", MISSING, NULL, ONE, THREE) { NotEqualFilter(it, 2) },
        number("in", ONE, THREE) { InFilter(it, listOf(1, 3)) },
        number("gt", TWO, THREE) { GreaterThanFilter(it, 1) },
        number("gte", TWO, THREE) { GreaterThanOrEqualFilter(it, 2) },
        number("lt", ONE) { LessThanFilter(it, 2) },
        number("lte", ONE, TWO) { LessThanOrEqualFilter(it, 2) },
        number("between", TWO, THREE) { BetweenFilter(it, 2, 3) },
        // Arrays: a scalar operand matches any element; an array operand of EQ matches the whole array exactly.
        array("eq", VALUE, VALUE_AND_OTHER, NULL_ELEMENT) { EqualFilter(it, "Wow") },
        array("eq-array", VALUE_AND_OTHER) { EqualFilter(it, listOf("Wow", "Other")) },
        array("ne", MISSING, NULL, EMPTY, OTHER) { NotEqualFilter(it, "Wow") },
        array("in", VALUE_AND_OTHER, OTHER) { InFilter(it, listOf("Other")) },
        array("not-in", MISSING, NULL, EMPTY, VALUE, NULL_ELEMENT) { NotInFilter(it, listOf("Other")) },
        array("contains-all", VALUE_AND_OTHER) { ContainsAllFilter(it, listOf("Wow", "Other")) },
        array("contains-all-single", VALUE, VALUE_AND_OTHER, NULL_ELEMENT) { ContainsAllFilter(it, listOf("Wow")) },
        // An empty array is present, not null, and the only empty collection. An array holding a null element is
        // present and not null too: presence asks about the field's value, not its elements.
        array("is-empty", EMPTY) { IsEmptyFilter(it) },
        array("is-null", MISSING, NULL) { IsNullFilter(it) },
        array("is-not-null", EMPTY, VALUE, VALUE_AND_OTHER, OTHER, NULL_ELEMENT) { IsNotNullFilter(it) },
        array("exists", NULL, EMPTY, VALUE, VALUE_AND_OTHER, OTHER, NULL_ELEMENT) { ExistsFilter(it) },
        array("not-exists", MISSING) { NotExistsFilter(it) },
        // A range asks one element for both its bounds: one element below it and one above are none within it.
        array("between", VALUE, VALUE_AND_OTHER, NULL_ELEMENT) { BetweenFilter(it, "V", "X") },
        array("between-elements") { BetweenFilter(it, "P", "V") },
        array("not-between-elements", MISSING, NULL, EMPTY, VALUE, VALUE_AND_OTHER, OTHER, NULL_ELEMENT) {
            NorFilter(listOf(BetweenFilter(it, "P", "V")))
        },
        epochs("between", WITHIN, WITHIN_AND_AROUND, NULL_ELEMENT, SCALAR) {
            BetweenFilter(it, YEAR_2000, YEAR_2050)
        },
        epochs("not-between", MISSING, NULL, EMPTY, AROUND) {
            NorFilter(listOf(BetweenFilter(it, YEAR_2000, YEAR_2050)))
        },
        // A relative date is the range of its window.
        epochs("recent-days", WITHIN, WITHIN_AND_AROUND, NULL_ELEMENT, SCALAR) { RecentDaysFilter(it, HUNDRED_YEARS) },
        epochs("not-recent-days", MISSING, NULL, EMPTY, AROUND) {
            NorFilter(listOf(RecentDaysFilter(it, HUNDRED_YEARS)))
        },
        // Two comparisons are two conditions, and an element for each meets both.
        epochs("gte-and-lt", WITHIN, AROUND, WITHIN_AND_AROUND, NULL_ELEMENT, SCALAR) {
            AndFilter(listOf(GreaterThanOrEqualFilter(it, YEAR_2000), LessThanFilter(it, YEAR_2050)))
        },
    )

    /** Field operators the matrix does not cover, with the reason. */
    val UNCOVERED: Map<FilterOperator, String> = buildMap {
        put(
            FilterOperator.SEARCH,
            "Full-text relevance is storage-defined; SnapshotFilterCases holds which fields a search that names none " +
                "reads, where the storage offers one.",
        )
        put(FilterOperator.ELEMENT_MATCH, "A scope, not a comparison; its predicates follow this matrix per element.")
        FilterOperator.entries.filter { FilterOperatorSpec.of(it).valueRule == ValueRule.TEMPORAL }.forEach {
            put(it, "Resolved to a range at admission; the range cases apply, and RECENT_DAYS stands for a window.")
        }
    }

    init {
        require(CASES.map { it.id }.toSet().size == CASES.size) { "Semantic case ids must be unique." }
    }
}
