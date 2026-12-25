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

package me.ahoo.wow.query.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import org.junit.jupiter.api.Test

class DatasetAccessSqlTest {
    private val aggregate = AggregateType("shop", "order")

    private fun source(
        alias: String,
        role: DatasetAccessSourceRole = DatasetAccessSourceRole.PRIMARY,
        mode: DatasetJoinAccessMode = DatasetJoinAccessMode.RESTRICT,
        allowUnmatched: Boolean = false,
    ): QueryDatasetAccessSource = QueryDatasetAccessSource(
        alias = alias,
        aggregate = aggregate,
        role = role,
        mode = mode,
        allowUnmatched = allowUnmatched,
        accessColumnPrefix = "__access_${alias}_",
        rawAccessColumn = "__access_${alias}__raw",
    )

    @Test
    fun `isMaskSource identifies LEFT with MASK_COLUMNS only`() {
        val masked = source("c", role = DatasetAccessSourceRole.LEFT, mode = DatasetJoinAccessMode.MASK_COLUMNS)
        val leftRestrict = source("c", role = DatasetAccessSourceRole.LEFT, mode = DatasetJoinAccessMode.RESTRICT)
        val primary = source("o", role = DatasetAccessSourceRole.PRIMARY, mode = DatasetJoinAccessMode.RESTRICT)
        DatasetAccessSql.isMaskSource(masked).assert().isTrue()
        DatasetAccessSql.isMaskSource(leftRestrict).assert().isFalse()
        DatasetAccessSql.isMaskSource(primary).assert().isFalse()
    }

    @Test
    fun `extractSourceRestrictions separates alias predicates and preserves caller filters`() {
        val ownerEq = EqualFilter(QueryField("owner"), "u1")
        val regionEq = EqualFilter(QueryField("region"), "cn")
        val callerEq = EqualFilter(QueryField("status"), "PAID")
        val itemMatch = ElementMatchFilter(QueryField("items"), EqualFilter(QueryField("sku"), "A"))
        val combined = AndFilter(
            listOf(
                DatasetAccess.sourceRestriction("o", ownerEq),
                DatasetAccess.sourceRestriction("o", regionEq),
                callerEq,
                itemMatch,
            ),
        )

        val (byAlias, remaining) = DatasetAccessSql.extractSourceRestrictions(combined)
        byAlias.keys.assert().containsExactly("o")
        byAlias["o"].assert().isEqualTo(AndFilter(listOf(ownerEq, regionEq)))
        remaining.assert().isEqualTo(AndFilter(listOf(callerEq, itemMatch)))

        val (onlyAccess, emptyRemaining) = DatasetAccessSql.extractSourceRestrictions(
            AndFilter(listOf(DatasetAccess.sourceRestriction("o", ownerEq))),
        )
        onlyAccess["o"].assert().isEqualTo(ownerEq)
        emptyRemaining.assert().isSameAs(MatchAllFilter)

        val (singleLeft, oneRemaining) = DatasetAccessSql.extractSourceRestrictions(
            AndFilter(listOf(DatasetAccess.sourceRestriction("o", ownerEq), callerEq)),
        )
        singleLeft["o"].assert().isEqualTo(ownerEq)
        oneRemaining.assert().isEqualTo(callerEq)
    }

    @Test
    fun `combineAnd handles empty, single, multiple, true and false literals for both dialects`() {
        DatasetAccessSql.combineAnd(emptyList(), SqlAccessDialect.POSTGRES).assert().isEqualTo("TRUE")
        DatasetAccessSql.combineAnd(listOf("TRUE", "a = 1"), SqlAccessDialect.POSTGRES).assert().isEqualTo("a = 1")
        DatasetAccessSql.combineAnd(listOf("a = 1", "b = 2"), SqlAccessDialect.POSTGRES)
            .assert().isEqualTo("(a = 1 AND b = 2)")
        DatasetAccessSql.combineAnd(listOf("a = 1", "FALSE"), SqlAccessDialect.POSTGRES)
            .assert().isEqualTo("(a = 1 AND FALSE)")
        DatasetAccessSql.combineAnd(listOf("TRUE", "FALSE"), SqlAccessDialect.POSTGRES).assert().isEqualTo("FALSE")

        DatasetAccessSql.combineAnd(emptyList(), SqlAccessDialect.CLICKHOUSE).assert().isEqualTo("1")
        DatasetAccessSql.combineAnd(listOf("1", "a = 1"), SqlAccessDialect.CLICKHOUSE).assert().isEqualTo("a = 1")
        DatasetAccessSql.combineAnd(listOf("a = 1", "0"), SqlAccessDialect.CLICKHOUSE)
            .assert().isEqualTo("(a = 1 AND 0)")
        DatasetAccessSql.combineAnd(listOf("1", "0"), SqlAccessDialect.CLICKHOUSE).assert().isEqualTo("0")
    }

    @Test
    fun `presenceOf and maskGuardOf emit dialect-specific SQL`() {
        DatasetAccessSql.presenceOf(true, "\"raw\"", SqlAccessDialect.POSTGRES)
            .assert().isEqualTo("\"raw\" IS NOT NULL AND \"raw\" <> ''")
        DatasetAccessSql.presenceOf(false, "\"raw\"", SqlAccessDialect.POSTGRES)
            .assert().isEqualTo("\"raw\" <> ''")
        DatasetAccessSql.presenceOf(true, "`raw`", SqlAccessDialect.CLICKHOUSE)
            .assert().isEqualTo("isNotNull(`raw`) AND `raw` != ''")

        val pred = SourceGrant.Restricted(EqualFilter(QueryField("owner"), "u1"))
        DatasetAccessSql.maskGuardOf(SourceGrant.Trusted, true, "\"raw\"", null, SqlAccessDialect.POSTGRES)
            .assert().isNull()
        DatasetAccessSql.maskGuardOf(SourceGrant.Denied, true, "\"raw\"", null, SqlAccessDialect.POSTGRES)
            .assert().isEqualTo("FALSE")
        DatasetAccessSql.maskGuardOf(pred, false, "`raw`", "`a` = 'u1'", SqlAccessDialect.CLICKHOUSE)
            .assert().isEqualTo("(`raw` != '' AND (`a` = 'u1'))")
    }

    @Test
    fun `rowConditionOf covers LEFT allowUnmatched, LEFT restrict, PRIMARY and missingAccessColumn`() {
        val leftAllow = source("c", role = DatasetAccessSourceRole.LEFT, allowUnmatched = true)
        val leftStrict = source("c", role = DatasetAccessSourceRole.LEFT, allowUnmatched = false)
        val primary = source("o", role = DatasetAccessSourceRole.PRIMARY)
        val pred = SourceGrant.Restricted(EqualFilter(QueryField("owner"), "u1"))

        DatasetAccessSql.rowConditionOf(leftAllow, SourceGrant.Trusted, true, "\"r\"", null, SqlAccessDialect.POSTGRES)
            .assert().isEqualTo("TRUE")
        DatasetAccessSql.rowConditionOf(leftAllow, SourceGrant.Denied, true, "\"r\"", null, SqlAccessDialect.POSTGRES)
            .assert().isEqualTo("\"r\" IS NULL")
        DatasetAccessSql.rowConditionOf(leftAllow, pred, true, "`r`", "p", SqlAccessDialect.CLICKHOUSE)
            .assert().isEqualTo("(isNull(`r`) OR (`r` != '' AND (p)))")

        DatasetAccessSql.rowConditionOf(leftStrict, SourceGrant.Trusted, true, "\"r\"", null, SqlAccessDialect.POSTGRES)
            .assert().isEqualTo("\"r\" IS NOT NULL")
        DatasetAccessSql.rowConditionOf(primary, SourceGrant.Trusted, false, "`r`", null, SqlAccessDialect.CLICKHOUSE)
            .assert().isEqualTo("1")
        DatasetAccessSql.rowConditionOf(primary, SourceGrant.Denied, false, "`r`", null, SqlAccessDialect.CLICKHOUSE)
            .assert().isEqualTo("0")
        DatasetAccessSql.rowConditionOf(primary, pred, false, "\"r\"", "p", SqlAccessDialect.POSTGRES)
            .assert().isEqualTo("(\"r\" <> '' AND (p))")

        val ex = DatasetAccessSql.missingAccessColumn("public.orders", "o", "__access_o__raw")
        ex.assert().isInstanceOf(QuerySchemaValidationException::class.java)
        ex.message.assert().contains("__access_o__raw", "public.orders")
    }
}
