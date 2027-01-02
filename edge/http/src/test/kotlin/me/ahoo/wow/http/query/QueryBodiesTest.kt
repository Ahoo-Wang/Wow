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

package me.ahoo.wow.http.query

import com.sun.management.ThreadMXBean
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryRequestException
import org.junit.jupiter.api.Test
import java.lang.management.ManagementFactory
import java.math.BigDecimal
import java.math.BigInteger

/** How a query route reads its body: the kind, the query, and the binding error of a body it cannot read. */
class QueryBodiesTest {
    private fun refused(body: String?): QueryRequestException =
        runCatching { QueryBodies.read(body?.toByteArray()) }.exceptionOrNull() as QueryRequestException

    private fun assertRefused(body: String?, code: String, name: String = QueryRequestException.BODY) {
        val error = refused(body)
        error.errorCode.assert().isEqualTo(QueryErrors.MALFORMED)
        error.violations.single().let {
            it.code.assert().isEqualTo(code)
            it.path.assert().isEqualTo(name)
        }
    }

    @Test
    fun `a body should read as the query its kind names`() {
        QueryBodies.read("""{"kind":"list","filter":{"op":"match-all"},"limit":3}""".toByteArray()).let {
            it.kind.assert().isEqualTo(QueryKind.LIST)
            (it.query as ListQuery).limit.assert().isEqualTo(3)
        }
        QueryBodies.read("""{"kind":"count","filter":{"op":"match-all"},"limit":5}""".toByteArray())
            .query.assert().isEqualTo(CountQuery(me.ahoo.wow.api.query.MatchAllFilter, 5))
        QueryKind.of("nope").assert().isNull()
    }

    @Test
    fun `a body that cannot be read should name where and why`() {
        assertRefused("  \n ", QueryErrorCodes.EMPTY_BODY)
        assertRefused(
            """{"kind":"list","filter":{"op":"match-all"},"limit":"many"}""",
            QueryErrorCodes.INVALID_VALUE,
            "limit"
        )
        assertRefused(
            """{"kind":"list","filter":{"op":"and","operands":[{"op":"match-all"},{"op":"NOPE"}]}}""",
            QueryErrorCodes.UNKNOWN_TYPE,
            "filter.operands[1]",
        )
        assertRefused(
            """{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"version","direction":"UP"}]}""",
            QueryErrorCodes.UNKNOWN_VALUE,
            "sort[0].direction",
        )
        // An enumeration's values are named as the body writes them, never by their class's constants.
        refused("""{"kind":"list","filter":{"op":"match-all"},"sort":[{"field":"version","direction":"ASC"}]}""")
            .message.assert().isEqualTo("Unknown value [ASC] at [sort[0].direction]; expected one of asc, desc.")
        assertRefused("""{"kind":"cursor","filter":{"op":"match-all"},"size":0}""", QueryErrorCodes.INVALID_REQUEST)
        assertRefused("""{"kind":"list","filter":"MATCH_ALL"}""", QueryErrorCodes.INVALID_VALUE, "filter")
        refused("{\"kind\":").message.assert().contains("line 1")
        // A number the limit cannot hold, and a filter that names no operator.
        assertRefused(
            """{"kind":"list","filter":{"op":"match-all"},"limit":99999999999}""",
            QueryErrorCodes.INVALID_REQUEST,
            "limit",
        )
        refused("""{"kind":"list","filter":{"field":"version","value":1}}""").errorCode.assert()
            .isEqualTo(QueryErrors.MALFORMED)
    }

    /** [body] refused for the property at [path], which its message names alike, and never the key that is data. */
    private fun assertDuplicate(body: String, path: String, name: String = path) {
        assertRefused(body, QueryErrorCodes.DUPLICATE_PROPERTY, path)
        val error = refused(body)
        error.message.assert().isEqualTo("Duplicate property [$name] at [$path].")
        error.violations.toString().assert().doesNotContain(SECRET)
    }

    @Test
    fun `a property given twice should be named where a query declares it, whatever kind the body names`() {
        assertDuplicate("""{"kind":"list","filter":{"op":"match-all"},"limit":1,"limit":2}""", "limit")
        assertDuplicate("""{"limit":1,"limit":2}""", "limit")
        assertDuplicate("""{"kind":"count","filter":{},"filter":{}}""", "filter")
        assertDuplicate("""{"kind":"list","filter":{"op":"eq","value":1,"value":2}}""", "filter.value", "value")
        assertDuplicate("""{"filter":{"op":"and","operands":[{"op":1,"op":2}]}}""", "filter.operands[0].op", "op")
        assertDuplicate("""{"kind":"list","kind":"count"}""", "kind")
        assertDuplicate("""{"kind":"$SECRET","kind":"$SECRET"}""", "kind")
    }

    @Test
    fun `a name given twice that no query declares should never be named, in an operand or beside the query's own`() {
        val twice = """{"$SECRET":1,"$SECRET":2}"""
        fun list(value: String) = """{"kind":"list","filter":{"op":"eq","field":"state.a","value":$value}}"""
        assertDuplicate(list(twice), "filter.value.{key}", "{key}")
        assertDuplicate(list("""[{"a":$twice}]"""), "filter.value[0].{key}.{key}", "{key}")
        assertDuplicate(twice, "{key}")
        assertDuplicate("[$twice]", "[0].{key}", "{key}")
        assertDuplicate("""{"filter":$twice}""", "filter.{key}", "{key}")
        assertDuplicate("""{"others":1,"others":2}""", "{key}")
        assertDuplicate("""{"others":$twice}""", "{key}.{key}", "{key}")
    }

    private fun operand(number: String): Any? {
        val body = """{"kind":"list","filter":{"op":"eq","field":"state.amount","value":$number}}"""
        return ((QueryBodies.read(body.toByteArray()).query as ListQuery).filter as EqualFilter).value
    }

    /** An operand is compared, never stored (#10418): it stays the decimal its text writes, so no integer field takes it. */
    @Test
    fun `an operand should keep the exponent it is written with`() {
        operand("1e2").assert().isEqualTo(BigDecimal("1E+2"))
        operand("1.5e1").assert().isEqualTo(BigDecimal("15"))
        operand("7.0").assert().isEqualTo(BigDecimal("7.0"))
        operand("7").assert().isEqualTo(7)
        // Past every store's digits, it still reads: admission refuses it by its field (`storage-unsupported`).
        operand("1e200000").assert().isEqualTo(BigDecimal("1E+200000"))
        operand("1e2147483647").assert().isEqualTo(BigDecimal("1E+2147483647"))
        // Exponent past Int.MAX_VALUE must be refused as INVALID_JSON (400), never leak NumberFormatException (#11117).
        listOf("1e2147483648", "-1e2147483648", "1e-2147483648").forEach { overflow ->
            val body = """{"kind":"list","filter":{"op":"eq","field":"state.amount","value":$overflow}}"""
            assertRefused(body, QueryErrorCodes.INVALID_JSON)
            refused(body).message.assert().contains("line 1")
        }
    }

    /**
     * Eight characters of a body stand for 131,072 digits, and nothing has counted a query's values yet: written out,
     * those of this 20 KB body are 262 million digits, 100 MB of heap and more.
     */
    @Test
    fun `the digits an operand's exponent stands for should never be made`() {
        val count = 2_000
        val body = """{"kind":"count","filter":{"op":"in","field":"state.amount","values":[""" +
            List(count) { "1e131071" }.joinToString(",") + "]}}"
        QueryBodies.read(body.toByteArray()) // What the first read of a class sets up is not counted.
        val allocated = ManagementFactory.getThreadMXBean() as ThreadMXBean
        val before = allocated.currentThreadAllocatedBytes
        val query = QueryBodies.read(body.toByteArray()).query as CountQuery
        val made = allocated.currentThreadAllocatedBytes - before
        // The digits of one value alone are more than 50,000 bytes.
        made.assert().isLessThan(count * 5_000L)
        val values = (query.filter as InFilter).values
        values.size.assert().isEqualTo(count)
        values.forEach { (it as BigDecimal).unscaledValue().assert().isEqualTo(BigInteger.ONE) }
    }

    @Test
    fun `legacy calendar operator wire strings should be rejected without a compatibility shim`() {
        listOf(
            "today",
            "yesterday",
            "tomorrow",
            "this-week",
            "last-week",
            "next-week",
            "this-month",
            "last-month",
            "next-month",
            "this-year",
            "last-year",
            "next-year",
        ).forEach { legacyOp ->
            assertRefused(
                """{"kind":"list","filter":{"op":"$legacyOp","field":"lastEventTime"}}""",
                QueryErrorCodes.UNKNOWN_TYPE,
                "filter",
            )
        }
    }

    @Test
    fun `period filter with out of bounds offset should be rejected as invalid request`() {
        listOf(-1001, 1001, Int.MIN_VALUE, Int.MAX_VALUE).forEach { badOffset ->
            assertRefused(
                """{"kind":"list","filter":{"op":"period","field":"lastEventTime","unit":"day","offset":$badOffset}}""",
                QueryErrorCodes.INVALID_REQUEST,
                "filter",
            )
        }
    }

    private companion object {
        /** A key of a request's data, which no refusal may hold. */
        const val SECRET = "secret-key-9f8e"
    }
}
