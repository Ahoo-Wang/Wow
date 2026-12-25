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
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal

class QueryJsonTest {
    @Test
    fun `the module should give a WowJson builder the query wire`() {
        val mapper: JsonMapper = WowJson.builder().addModule(QueryProtocolJson.module).build()

        QueryJsonGoldenCases.all().forEach { (name, value) ->
            mapper.writeValueAsString(
                value
            ).assert().`as`(name).isEqualTo(QueryProtocolJson.mapper.writeValueAsString(value))
        }
        mapper.readValue("""{"field":"amount"}""", AggregationExpression::class.java)
            .assert().isEqualTo(AggregationExpression.Field(QueryField("amount")))
    }

    /**
     * No store keeps an operand, so it stays the decimal its text writes (#10418): `1e2` is no integer, and an exponent
     * costs its characters, not the digits it stands for.
     */
    @Test
    fun `an operand should keep its exponent, read and written`() {
        val field = QueryField("amount")
        for (mapper in listOf(
            QueryProtocolJson.mapper,
            WowJson.builder().addModule(QueryProtocolJson.module).build(),
            QueryProtocolJson.mapper.rebuild().build(),
        )) {
            for (text in listOf("1E+2", "1.5E+2", "1E+131071", "1E+200000", "1E+2147483647", "1E-500000000", "7.0")) {
                val decimal = BigDecimal(text)
                val equal = """{"op":"eq","field":"amount","value":$text}"""
                mapper.readValue(equal, FilterExpression::class.java).assert().isEqualTo(EqualFilter(field, decimal))
                val among = """{"op":"in","field":"amount","values":[$text]}"""
                mapper.readValue(among, FilterExpression::class.java).assert()
                    .isEqualTo(InFilter(field, listOf(decimal)))
                mapper.readValue(mapper.writeValueAsString(EqualFilter(field, decimal)), FilterExpression::class.java)
                    .assert().isEqualTo(EqualFilter(field, decimal))
                mapper.valueToTree<JsonNode>(listOf(decimal)).single().decimalValue().assert().isEqualTo(decimal)
                mapper.readValue(text, BigDecimal::class.java).assert().isEqualTo(decimal)
            }
            mapper.writeValueAsString(EqualFilter(field, BigDecimal("1E+131071"))).assert().contains("1E+131071")
            mapper.readValue("""{"op":"eq","field":"amount","value":1.5e1}""", FilterExpression::class.java).assert()
                .isEqualTo(EqualFilter(field, BigDecimal("15")))
            // An integer is one all the same.
            mapper.readValue("""{"op":"eq","field":"amount","value":7}""", FilterExpression::class.java).assert()
                .isEqualTo(EqualFilter(field, 7))
        }
    }

    @Test
    fun `the mapper should keep the WowJson modules and add the query module`() {
        QueryProtocolJson.mapper.registeredModules().map { it.registrationId.toString() }
            .assert().contains(QueryProtocolJson.module.registrationId.toString())
    }

    @Test
    fun `the metric filter exclusion should match only MATCH_ALL`() {
        val exclusion = MatchAllFilterExclusion()

        (exclusion == MatchAllFilterExclusion()).assert().isFalse()
        exclusion.equals(MatchAllFilter).assert().isTrue()
        exclusion.equals(MatchNoneFilter).assert().isFalse()
        exclusion.hashCode().assert().isEqualTo(MatchAllFilter.hashCode())
    }
}
