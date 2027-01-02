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

package me.ahoo.wow.spi.json.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AfterNowFilter
import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BeforeNowFilter
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.FilterOperator
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.PagedQuery
import me.ahoo.wow.api.query.PeriodFilter
import me.ahoo.wow.api.query.PeriodUnit
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.SearchMode
import me.ahoo.wow.api.query.SingleQuery
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.wire.WireNames
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration

/** The JSON half of 9.x `FilterExpressionTest`, with the legacy `Condition` cases turned into rejections. */
class FilterExpressionJsonTest {
    private val mapper = QueryProtocolJson.mapper

    private fun read(json: String): FilterExpression = mapper.readValue(json, FilterExpression::class.java)

    @Test
    fun `period filters should round trip and reject legacy calendar operators and out-of-bounds offsets`() {
        val field = QueryField("state.createTime")
        val filters = listOf(
            PeriodFilter(field, PeriodUnit.DAY, -1, "UTC"),
            PeriodFilter(field, PeriodUnit.WEEK, 0),
            PeriodFilter(field, PeriodUnit.MONTH, 1, "Asia/Shanghai"),
            PeriodFilter(field, PeriodUnit.YEAR, -1, "UTC"),
        )

        filters.forEach { filter ->
            read(mapper.writeValueAsString(filter)).assert().isEqualTo(filter)
        }
        mapper.writeValueAsString(PeriodFilter(field, PeriodUnit.DAY, -1)).assert().isEqualTo(
            """{"field":"state.createTime","unit":"day","offset":-1,"timeZone":null,"op":"period"}""",
        )
        read("""{"op":"period","field":"state.createTime","unit":"day"}""").assert()
            .isEqualTo(PeriodFilter(field, PeriodUnit.DAY, 0))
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
            assertThrows<JacksonException> { read("""{"op":"$legacyOp","field":"state.createTime"}""") }
        }
        assertThrows<JacksonException> {
            read("""{"op":"period","field":"state.createTime","unit":"day","offset":${PeriodFilter.MAX_OFFSET + 1}}""")
        }
        assertThrows<JacksonException> {
            read("""{"op":"period","field":"state.createTime","unit":"day","offset":${-PeriodFilter.MAX_OFFSET - 1}}""")
        }
    }

    @Test
    fun `should round trip polymorphic filter expression with op`() {
        val expression: FilterExpression = AndFilter(
            listOf(
                DeletionFilter(DeletionState.ACTIVE),
                EqualFilter(QueryField("state.status"), "PAID"),
                SearchFilter("wow", setOf(QueryField("state.name"))),
            ),
        )

        val json = mapper.writeValueAsString(expression)

        json.assert().isEqualTo(
            """{"operands":[{"state":"active","op":"deletion"},""" +
                """{"field":"state.status","value":"PAID","op":"eq"},""" +
                """{"query":"wow","fields":["state.name"],"mode":"terms","op":"search"}],"op":"and"}""",
        )
        read(json).assert().isEqualTo(expression)
    }

    @Test
    fun `deletion state should be read as state`() {
        read("""{"op":"deletion","state":"all"}""").assert().isEqualTo(DeletionFilter(DeletionState.ALL))
    }

    @Test
    fun `empty string filters should round trip without a value`() {
        listOf("is-empty-string", "is-not-empty-string").forEach { operator ->
            val decoded = read("""{"op":"$operator","field":"state.name"}""")
            mapper.writeValueAsString(decoded).assert().isEqualTo("""{"field":"state.name","op":"$operator"}""")
        }
    }

    @Test
    fun `a legacy condition should be rejected`() {
        assertThrows<IllegalArgumentException> {
            read("""{"field":"state.status","operator":"eq","value":"PAID"}""")
        }.message.assert().isEqualTo("Filter expression must use op.")
        assertThrows<IllegalArgumentException> {
            read("""{"operator":"all","unexpected":true}""")
        }
    }

    @Test
    fun `should reject mixed filter expression discriminators`() {
        assertThrows<IllegalArgumentException> {
            read("""{"op":"match-all","operator":"all"}""")
        }.message.assert().isEqualTo("op and operator cannot be used together.")
    }

    @Test
    fun `canonical filter tree should reject nested legacy condition`() {
        listOf(
            """{"op":"and","operands":[{"field":"state.status","operator":"eq","value":"PAID"}]}""",
            """{"op":"or","operands":[{"op":"match-all"},{"op":"nor","operands":[{"operator":"all"}]}]}""",
            """{"op":"element-match","field":"state.items","predicate":{"field":"name","operator":"eq","value":"x"}}""",
        ).forEach { json ->
            assertThrows<IllegalArgumentException> { read(json) }
                .message.assert().isEqualTo("Nested filter expression must use op.")
        }
    }

    @Test
    fun `logical and element nodes without children should be rejected`() {
        listOf(
            """{"op":"and"}""",
            """{"op":"or","operands":[]}""",
            """{"op":"element-match","field":"state.items"}""",
        ).forEach { json ->
            assertThrows<JacksonException> { read(json) }
        }
    }

    @Test
    fun `canonical filter properties should reject legacy condition JSON`() {
        val legacy = """{"field":"state.tags","operator":"eq","value":["a"]}"""
        val count = """"metrics":[{"type":"count","alias":"count"}]"""
        listOf(
            """{"filter":$legacy}""" to ListQuery::class.java,
            """{"filter":$legacy}""" to PagedQuery::class.java,
            """{"filter":$legacy}""" to SingleQuery::class.java,
            """{"filter":$legacy,$count}""" to AggregationQuery::class.java,
            """{"elements":[{"path":"state.items","filter":$legacy}],$count}""" to AggregationQuery::class.java,
        ).forEach { (json, type) ->
            assertThrows<JacksonException> { mapper.readValue(json, type) }
                .message.assert().contains("Filter expression properties must use op.")
        }
    }

    @Test
    fun `search mode should default to terms`() {
        val decoded = read("""{"op":"search","query":"wow","fields":["state.name"]}""") as SearchFilter

        decoded.assert().isEqualTo(SearchFilter("wow", setOf(QueryField("state.name"))))
        decoded.mode.assert().isEqualTo(SearchMode.TERMS)
    }

    @Test
    fun `phrase search should round trip`() {
        val phrase = SearchFilter(
            query = "event \"sourcing\"",
            fields = setOf(QueryField("state.description")),
            mode = SearchMode.PHRASE,
        )

        val json = mapper.writeValueAsString(phrase)

        json.assert().isEqualTo(
            """{"query":"event \"sourcing\"","fields":["state.description"],"mode":"phrase","op":"search"}""",
        )
        read(json).assert().isEqualTo(phrase)
    }

    @Test
    fun `metadata filters should round trip with dedicated operators`() {
        listOf(
            IdFilter("id-1"),
            IdsFilter(listOf("id-1", "id-2")),
            AggregateIdFilter("aggregate-1"),
            AggregateIdsFilter(listOf("aggregate-1", "aggregate-2")),
            TenantIdFilter("tenant-1"),
            OwnerIdFilter("owner-1"),
            SpaceIdFilter("space-1"),
        ).forEach { filter ->
            read(mapper.writeValueAsString(filter)).assert().isEqualTo(filter)
        }
    }

    @Test
    fun `canonical equality JSON should reject array and object values`() {
        listOf(FilterOperator.EQ, FilterOperator.NE).forEach { operator ->
            val op = WireNames.of(operator)
            assertThrows<IllegalArgumentException> {
                read("""{"op":"$op","field":"state.tags","value":["a","b"]}""")
            }.message.assert().isEqualTo("$operator value must be a JSON scalar in filter payloads.")
            assertThrows<JacksonException> {
                read("""{"op":"$op","field":"state.tags","value":{"a":1}}""")
            }
        }
    }

    @Test
    fun `equality JSON should name its value, null for a null, at the top and nested`() {
        listOf("eq", "ne").forEach { op ->
            assertThrows<IllegalArgumentException> { read("""{"op":"$op","field":"state.status"}""") }
                .message.assert().isEqualTo("$op names its value, null for a null.")
            assertThrows<IllegalArgumentException> {
                read("""{"op":"and","operands":[{"op":"$op","field":"state.status"}]}""")
            }.message.assert().isEqualTo("$op names its value, null for a null.")
            assertThrows<IllegalArgumentException> {
                read("""{"op":"element-match","field":"state.lines","predicate":{"op":"$op","field":"sku"}}""")
            }.message.assert().isEqualTo("$op names its value, null for a null.")
        }
    }

    @Test
    fun `equality JSON should accept every scalar`() {
        listOf("\"PAID\"" to "PAID", "true" to true, "null" to null, "7" to 7).forEach { (json, value) ->
            read("""{"op":"eq","field":"state.status","value":$json}""")
                .assert().isEqualTo(EqualFilter(QueryField("state.status"), value))
            read("""{"op":"ne","field":"state.status","value":$json}""")
                .assert().isEqualTo(NotEqualFilter(QueryField("state.status"), value))
        }
    }

    @Test
    fun `in-process array equality and runtime values should be written as Jackson writes them`() {
        mapper.writeValueAsString(EqualFilter(QueryField("state.tags"), listOf("a", "b")))
            .assert().isEqualTo("""{"field":"state.tags","value":["a","b"],"op":"eq"}""")
        mapper.writeValueAsString(NotEqualFilter(QueryField("state.deleted"), DeletionState.DELETED))
            .assert().isEqualTo("""{"field":"state.deleted","value":"deleted","op":"ne"}""")
    }

    @Test
    fun `numbers should read as WowJson reads them and be written unchanged`() {
        val json = """{"op":"in","field":"state.amount","values":[2.50,7,9007199254740993,123456789012345678901234567890]}"""

        val decoded = read(json) as InFilter

        decoded.values.assert().containsExactly(
            BigDecimal("2.50"),
            7,
            9007199254740993L,
            BigInteger("123456789012345678901234567890"),
        )
        mapper.writeValueAsString(decoded).assert().isEqualTo(
            """{"field":"state.amount","values":[2.50,7,9007199254740993,123456789012345678901234567890],"op":"in"}""",
        )
    }

    @Test
    fun `non scalar values should read as plain trees the filters reject`() {
        listOf(
            """{"op":"gt","field":"state.version","value":{"a":1}}""",
            """{"op":"gt","field":"state.version","value":[1]}""",
            """{"op":"gt","field":"state.version","value":null}""",
            """{"op":"in","field":"state.status","values":[{"a":1}]}""",
            """{"op":"in","field":"state.status","values":[[1]]}""",
            """{"op":"between","field":"state.version","lowerBound":{},"upperBound":1}""",
        ).forEach { json ->
            assertThrows<JacksonException> { read(json) }
        }
        read("""{"op":"gt","field":"state.version","value":1}""")
            .assert().isEqualTo(GreaterThanFilter(QueryField("state.version"), 1))
    }

    @Test
    fun `an unknown op should fail`() {
        assertThrows<JacksonException> { read("""{"op":"LIKE","field":"state.name","value":"x"}""") }
    }

    @Test
    fun `should round trip a relative time filter's zone`() {
        val expression: FilterExpression =
            PeriodFilter(QueryField("state.createTime"), PeriodUnit.DAY, timeZone = "UTC")

        val decoded = read(mapper.writeValueAsString(expression)) as PeriodFilter

        decoded.assert().isEqualTo(expression)
        decoded.timeZone.assert().isEqualTo("UTC")
    }

    @Test
    fun `a relative time filter's zone is timeZone, and 9x's zoneId names none`() {
        (read("""{"op":"period","field":"state.createTime","unit":"day","timeZone":"Asia/Shanghai"}""") as PeriodFilter)
            .timeZone.assert().isEqualTo("Asia/Shanghai")
        // This mapper skips an unknown property; the HTTP edge refuses it (QueryBodies, FAIL_ON_UNKNOWN_PROPERTIES).
        (read("""{"op":"period","field":"state.createTime","unit":"day","zoneId":"Asia/Shanghai"}""") as PeriodFilter)
            .timeZone.assert().isNull()
    }

    @Test
    fun `relative-now filters round trip through JSON and default to a zero offset`() {
        val decoded = read("""{"op":"before-now","field":"state.timeoutAt"}""")
        decoded.assert().isEqualTo(BeforeNowFilter(QueryField("state.timeoutAt")))
        (decoded as BeforeNowFilter).offsetDuration.assert().isEqualTo(Duration.ZERO)
        val after = AfterNowFilter(QueryField("state.timeoutAt"), "-PT30M")
        val json = mapper.writeValueAsString(after)
        json.contains("offsetDuration").assert().isFalse()
        read(json).assert().isEqualTo(after)
    }

    @Test
    fun `query serialization should expose only filter`() {
        mapper.writeValueAsString(ListQuery(MatchAllFilter)).assert()
            .isEqualTo("""{"filter":{"op":"match-all"},"projection":{},"limit":null}""")
    }
}
