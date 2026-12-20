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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetExpression.Between
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetExpression.Binary
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetExpression.Call
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetExpression.In
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetExpression.IsNull
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetExpression.Literal
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetExpression.Ref
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetExpression.Unary
import me.ahoo.wow.api.query.FilterOperator
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class DatasetExpressionTest {
    private fun number(text: String) = Literal(Literal.Kind.NUMBER, text)

    @Test
    fun `operators should bind as SQL does, or loosest, then and, not, comparisons, sums and products`() {
        DatasetExpression.parse("o.a + o.b * 2 > 10 and not o.c is null or o.d in ('x', 'it''s')").assert().isEqualTo(
            Binary(
                "OR",
                Binary(
                    "AND",
                    Binary(">", Binary("+", Ref("o", "a"), Binary("*", Ref("o", "b"), number("2"))), number("10")),
                    Unary("NOT", IsNull(Ref("o", "c"), negated = false)),
                ),
                In(
                    Ref("o", "d"),
                    listOf(Literal(Literal.Kind.STRING, "x"), Literal(Literal.Kind.STRING, "it's")),
                    false
                ),
            ),
        )
        DatasetExpression.parse("-(o.a - 1.5e3) / o.b % 4 <> 0").assert().isEqualTo(
            Binary(
                "!=",
                Binary(
                    "%",
                    Binary("/", Unary("-", Binary("-", Ref("o", "a"), number("1.5e3"))), Ref("o", "b")),
                    number("4")
                ),
                number("0"),
            ),
        )
        DatasetExpression.parse("o.a NOT IN (1, 2) AND o.b IS NOT NULL").assert().isEqualTo(
            Binary("AND", In(Ref("o", "a"), listOf(number("1"), number("2")), true), IsNull(Ref("o", "b"), true)),
        )
    }

    @Test
    fun `references, calls and literals should be read as written`() {
        val parsed = DatasetExpression.parse(
            "if(o.`unit price` >= 1, m.state.customer.phone, null) = true OR today() = false"
        )
        parsed.assert().isEqualTo(
            Binary(
                "OR",
                Binary(
                    "=",
                    Call(
                        "if",
                        listOf(
                            Binary(">=", Ref("o", "unit price"), number("1")),
                            Ref("m", "state", listOf("customer", "phone")),
                            Literal(Literal.Kind.NULL, "null"),
                        ),
                    ),
                    Literal(Literal.Kind.BOOLEAN, "true"),
                ),
                Binary("=", Call("today", emptyList()), Literal(Literal.Kind.BOOLEAN, "false")),
            ),
        )
        parsed.refs().map { it.toString() }.assert().containsExactly("o.`unit price`", "m.state.customer.phone")
        DatasetExpression.parse("o.a <= 1 or o.b < 2 or o.c != 3").refs().assert().hasSize(3)
        DatasetExpression.parse("not o.a in (o.b, 1) and -o.c is null").refs().map { it.column }.assert()
            .containsExactly("a", "b", "c")
        // The string literal 'null' is a string value, not a null literal.
        DatasetExpression.parse("o.a in ('EU', 'null')").assert().isEqualTo(
            In(
                Ref("o", "a"),
                listOf(Literal(Literal.Kind.STRING, "EU"), Literal(Literal.Kind.STRING, "null")),
                negated = false,
            ),
        )
    }

    /**
     * What a filter of the query protocol says, the definition says alike: each operator of [FilterOperator] a
     * dataset's filter can say, as the grammar writes it.
     */
    @Test
    fun `the grammar should say what the query protocol's filters say, by the same names`() {
        val a = Ref("o", "a")
        fun text(value: String) = Literal(Literal.Kind.STRING, value)
        val table = listOf(
            Triple(FilterOperator.EQ, "o.a = 1", Binary("=", a, number("1"))),
            Triple(FilterOperator.NE, "o.a != 1", Binary("!=", a, number("1"))),
            Triple(FilterOperator.NE, "o.a <> 1", Binary("!=", a, number("1"))),
            Triple(FilterOperator.GT, "o.a > 1", Binary(">", a, number("1"))),
            Triple(FilterOperator.GTE, "o.a >= 1", Binary(">=", a, number("1"))),
            Triple(FilterOperator.LT, "o.a < 1", Binary("<", a, number("1"))),
            Triple(FilterOperator.LTE, "o.a <= 1", Binary("<=", a, number("1"))),
            Triple(FilterOperator.IN, "o.a in (1, 2)", In(a, listOf(number("1"), number("2")), negated = false)),
            Triple(FilterOperator.NOT_IN, "o.a not in (1)", In(a, listOf(number("1")), negated = true)),
            Triple(FilterOperator.BETWEEN, "o.a between 1 and 2", Between(a, number("1"), number("2"))),
            Triple(FilterOperator.IS_NULL, "o.a is null", IsNull(a, negated = false)),
            Triple(FilterOperator.IS_NULL, "o.a = null", Binary("=", a, Literal(Literal.Kind.NULL, "null"))),
            Triple(FilterOperator.IS_NOT_NULL, "o.a is not null", IsNull(a, negated = true)),
            Triple(
                FilterOperator.AND,
                "o.a = 1 and o.a = 2",
                Binary("AND", Binary("=", a, number("1")), Binary("=", a, number("2")))
            ),
            Triple(
                FilterOperator.OR,
                "o.a = 1 or o.a = 2",
                Binary("OR", Binary("=", a, number("1")), Binary("=", a, number("2")))
            ),
            Triple(FilterOperator.NOR, "not o.a = 1", Unary("NOT", Binary("=", a, number("1")))),
            Triple(FilterOperator.CONTAINS, "contains(o.a, 'x')", Call("contains", listOf(a, text("x")))),
            Triple(
                FilterOperator.CONTAINS,
                "containsIgnoreCase(o.a, 'x')",
                Call("containsIgnoreCase", listOf(a, text("x")))
            ),
            Triple(FilterOperator.STARTS_WITH, "startsWith(o.a, 'x')", Call("startsWith", listOf(a, text("x")))),
            Triple(
                FilterOperator.STARTS_WITH,
                "startsWithIgnoreCase(o.a, 'x')",
                Call("startsWithIgnoreCase", listOf(a, text("x")))
            ),
            Triple(FilterOperator.ENDS_WITH, "endsWith(o.a, 'x')", Call("endsWith", listOf(a, text("x")))),
            Triple(
                FilterOperator.ENDS_WITH,
                "endsWithIgnoreCase(o.a, 'x')",
                Call("endsWithIgnoreCase", listOf(a, text("x")))
            ),
        )
        table.forEach { (operator, written, expected) ->
            DatasetExpression.parse(written).assert().describedAs("$operator as $written").isEqualTo(expected)
        }
        DatasetExpression.parse("o.a between o.b and o.c + 1").refs().map { it.column }.assert()
            .containsExactly("a", "b", "c")
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '"',
        value = [
            " |is empty",
            "sleep(1)|calls sleep",
            "amount|names amount",
            "`amount`|names amount",
            "o.a)|has ) where it should end",
            "'open|without its closing quote",
            "o.`a|without its closing backquote",
            "o.``|has an empty name",
            "o.a in ()|has an empty list",
            "o.a in (null)|has null in an in list: write is null with or instead",
            "o.a in ('EU', null)|has null in an in list: write is null with or instead",
            "o.a in ('EU', NULL)|has null in an in list: write is null with or instead",
            "o.a in ('EU', (null))|has null in an in list: write is null with or instead",
            "o.a not in (null)|has null in a not in list: write is not null with and instead",
            "o.a not in ('EU', null)|has null in a not in list: write is not null with and instead",
            "o.a NOT IN ('EU', NULL)|has null in a not in list: write is not null with and instead",
            "o.a is 1|without null",
            "o.a is not 1|is not without null",
            "o.|ends with a dot",
            "o.a; drop|has ;",
            "(o.a + 1|lacks )",
            "concat(o.a o.b)|where , or ) should be",
            "concat(o.a,|ends too early",
            "o.a +|ends too early",
            "o.a = ,|has , where a value should be",
            "lower(o.a|ends before )",
            "o.a between 1 or 2|between without and",
            "containsIgnoreCase(o.a, o.b)|calls containsIgnoreCase with a second operand that is not a literal text",
            "startsWithIgnoreCase(o.a, lower('x'))|calls startsWithIgnoreCase with a second operand that is not",
            "endsWithIgnoreCase(o.a, 1)|calls endsWithIgnoreCase with a second operand that is not a literal text",
            "containsIgnoreCase(o.a)|calls containsIgnoreCase with a second operand that is not a literal text",
        ],
    )
    fun `a malformed expression should say what is wrong with it`(text: String?, problem: String) {
        assertThrownBy<DatasetExpressionException> { DatasetExpression.parse(text.orEmpty()) }
            .hasMessageContaining(problem)
    }

    @Test
    fun `an expression should be bounded in length and depth`() {
        assertThrownBy<DatasetExpressionException> { DatasetExpression.parse("o.a + ".repeat(1000) + "1") }
            .hasMessageContaining("longer than")
        assertThrownBy<DatasetExpressionException> { DatasetExpression.parse("(".repeat(40) + "o.a" + ")".repeat(40)) }
            .hasMessageContaining("nests deeper")
        assertThrownBy<DatasetExpressionException> { DatasetExpression.parse("-".repeat(40) + "o.a") }
            .hasMessageContaining("nests deeper")
        assertThrownBy<DatasetExpressionException> { DatasetExpression.parse("not ".repeat(40) + "o.a") }
            .hasMessageContaining("nests deeper")
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = ["o.a > ٣|٣", "o.a > ３|３", "١ + 1|١"])
    fun `a decimal digit that is not ASCII should be refused as no number, naming it`(text: String, digit: String) {
        assertThrownBy<DatasetExpressionException> { DatasetExpression.parse(text) }
            .hasMessage("The expression [$text] has $digit.")
    }
}
