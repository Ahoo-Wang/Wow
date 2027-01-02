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

package me.ahoo.wow.clickhouse.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.DateDiffUnit
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.HavingExpression
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.PeriodFilter
import me.ahoo.wow.api.query.PeriodUnit
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.clickhouse.ClickHouseColumn
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.SCHEMA
import me.ahoo.wow.clickhouse.query.ClickHouseQueryFixtures.TABLE
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.GroupWindow
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryViolation
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.time.Duration
import kotlin.math.pow

/**
 * The SQL each filter operator, group, metric and HAVING form translates to, compiled against a table fixture
 * without a server. The container tests prove the SQL right on ClickHouse; these pin every branch of the translation.
 */
class ClickHouseSqlCompilerTest {
    @Test
    fun `system-field filters should read the dataset's own columns`() {
        where(IdFilter("o1")).assert().isEqualTo("`id` = {p0:String}")
        where(IdsFilter(listOf("o1", "o2"))).assert().isEqualTo("`id` IN ({p0:String}, {p1:String})")
        where(TenantIdFilter("t1")).assert().isEqualTo("`tenant_id` = {p0:String}")
        where(OwnerIdFilter("u1")).assert().isEqualTo("`owner_id` = {p0:String}")
        where(SpaceIdFilter("s1")).assert().isEqualTo("`space_id` = {p0:String}")
        where(MatchNoneFilter).assert().isEqualTo("0")
    }

    @Test
    fun `comparisons should bind typed parameters and NE and NOT_IN should match NULL on a Nullable column`() {
        where(EqualFilter(CITY, "Hangzhou")).assert().isEqualTo("`city` = {p0:String}")
        where(EqualFilter(NOTE, null)).assert().isEqualTo("isNull(`note`)")
        where(NotEqualFilter(NOTE, null)).assert().isEqualTo("isNotNull(`note`)")
        where(EqualFilter(PAID, true)).assert().isEqualTo("`paid` = {p0:Bool}")
        where(NotEqualFilter(CITY, "x")).assert().isEqualTo("`city` != {p0:String}")
        where(NotEqualFilter(NOTE, "x")).assert().isEqualTo("(`note` != {p0:String} OR isNull(`note`))")
        // A number compares as it was given (#6321): what is at least 1.255 is at least 1.26 of the column's cents.
        statement(GreaterThanOrEqualFilter(AMOUNT, BigDecimal("1.255"))).let {
            it.sql.assert().isEqualTo("`amount` >= {p0:Decimal(18, 2)}")
            it.parameters["p0"].assert().isEqualTo("1.26")
        }
        statement(GreaterThanFilter(AMOUNT, 2)).parameters["p0"].assert().isEqualTo("2")
        val between = BigDecimal("1.255")
        where(InFilter(AMOUNT, listOf(between, 2))).assert().isEqualTo("`amount` IN ({p0:Decimal(18, 2)})")
        where(InFilter(AMOUNT, listOf(between))).assert().isEqualTo("0")
        where(NotInFilter(AMOUNT, listOf(between))).assert().isEqualTo("isNotNull(`amount`)")
        // The column widens for an operand of more whole digits, which ClickHouse fails to turn into its type.
        where(InFilter(AMOUNT, listOf(2, BigDecimal("1e16")))).assert()
            .isEqualTo("toDecimal256(`amount`, 2) IN ({p0:Decimal(18, 2)}, {p1:Decimal(76, 2)})")
        // In the column's own type, so a key's index is kept.
        where(GreaterThanFilter(AMOUNT, 2)).assert().isEqualTo("`amount` > {p0:Decimal(18, 2)}")
        where(GreaterThanOrEqualFilter(QUANTITY, 1)).assert().isEqualTo("`quantity` >= {p0:Int256}")
        where(LessThanOrEqualFilter(QUANTITY, 1)).assert().isEqualTo("`quantity` <= {p0:Int256}")
        where(BetweenFilter(QUANTITY, 1, 2)).assert()
            .isEqualTo("(`quantity` >= {p0:Int256} AND `quantity` <= {p1:Int256})")
        where(InFilter(CITY, listOf("a", "b"))).assert().isEqualTo("`city` IN ({p0:String}, {p1:String})")
        where(NotInFilter(CITY, listOf("a"))).assert().isEqualTo("`city` NOT IN ({p0:String})")
        where(NotInFilter(NOTE, listOf("a"))).assert().isEqualTo("(`note` NOT IN ({p0:String}) OR isNull(`note`))")
    }

    @Test
    fun `literal matches should fold case only when asked`() {
        where(ContainsFilter(CITY, "a")).assert().isEqualTo("position(`city`, {p0:String}) > 0")
        where(StartsWithFilter(CITY, "a")).assert().isEqualTo("startsWith(`city`, {p0:String})")
        where(EndsWithFilter(CITY, "a")).assert().isEqualTo("endsWith(`city`, {p0:String})")
        // Ignoring case: RE2 over UTF-8 of the core's simple case folding, not ClickHouse's own lowerUTF8.
        statement(ContainsFilter(CITY, "a", StringComparison.CASE_INSENSITIVE)).let {
            it.sql.assert().isEqualTo("match(`city`, {p0:String})")
            it.parameters["p0"].assert().isEqualTo("[Aa]")
        }
        statement(StartsWithFilter(CITY, "a", StringComparison.CASE_INSENSITIVE)).parameters["p0"].assert()
            .isEqualTo("^[Aa]")
        statement(EndsWithFilter(CITY, "a", StringComparison.CASE_INSENSITIVE)).parameters["p0"].assert()
            .isEqualTo("[Aa]$")
    }

    @Test
    fun `presence should read a NULL as missing and logic should compose`() {
        where(IsNullFilter(NOTE)).assert().isEqualTo("isNull(`note`)")
        where(NotExistsFilter(NOTE)).assert().isEqualTo("isNull(`note`)")
        where(IsNotNullFilter(NOTE)).assert().isEqualTo("isNotNull(`note`)")
        where(ExistsFilter(NOTE)).assert().isEqualTo("isNotNull(`note`)")
        where(OrFilter(listOf(EqualFilter(CITY, "a"), EqualFilter(CITY, "b"))))
            .assert().isEqualTo("(`city` = {p0:String} OR `city` = {p1:String})")
        where(NorFilter(listOf(EqualFilter(CITY, "a"), EqualFilter(CITY, "b"))))
            .assert().isEqualTo("NOT ifNull((`city` = {p0:String} OR `city` = {p1:String}), 0)")
        where(AndFilter(listOf(TenantIdFilter("t"), EqualFilter(CITY, "a"))))
            .assert().isEqualTo("(`tenant_id` = {p0:String} AND `city` = {p1:String})")
    }

    @Test
    fun `an array column should match by element and read an empty array as missing`() {
        val two = listOf("a", "b")
        where(EqualFilter(TAGS, "a")).assert().isEqualTo("has(`tags`, {p0:String})")
        where(NotEqualFilter(TAGS, "a")).assert().isEqualTo("NOT has(`tags`, {p0:String})")
        where(InFilter(TAGS, two)).assert().isEqualTo("hasAny(`tags`, [{p0:String}, {p1:String}])")
        where(NotInFilter(TAGS, two)).assert().isEqualTo("NOT hasAny(`tags`, [{p0:String}, {p1:String}])")
        where(ContainsAllFilter(TAGS, two)).assert().isEqualTo("hasAll(`tags`, [{p0:String}, {p1:String}])")
        where(IsEmptyFilter(TAGS)).assert().isEqualTo("empty(`tags`)")
        where(IsNullFilter(TAGS)).assert().isEqualTo("empty(`tags`)")
        where(NotExistsFilter(TAGS)).assert().isEqualTo("empty(`tags`)")
        where(IsNotNullFilter(TAGS)).assert().isEqualTo("notEmpty(`tags`)")
        where(ExistsFilter(TAGS)).assert().isEqualTo("notEmpty(`tags`)")
        SCHEMA.field(TAGS)!!.capabilities.assert()
            .containsExactlyInAnyOrder(QueryCapability.EXACT_MATCH, QueryCapability.PRESENCE)
    }

    @Test
    fun `date operands should bind as an instant in UTC at every digit they have whatever their form`() {
        // A date's comparison holds at its operand's millisecond: `gt` is `gte` the next millisecond's first instant.
        mapOf(
            "2025-01-01T00:00:00Z" to "2025-01-01 00:00:00.001000000",
            "2025-01-01T08:00:00+08:00" to "2025-01-01 00:00:00.001000000",
            "2025-01-01" to "2025-01-01 00:00:00.001000000",
            "2025-01-01T00:00:00.0000002Z" to "2025-01-01 00:00:00.001000000",
        ).forEach { (operand, text) ->
            val statement = statement(GreaterThanFilter(CREATED_AT, operand))
            statement.sql.assert().isEqualTo("`created_at` >= toDateTime64({p0:String}, 3, 'UTC')")
            statement.parameters["p0"].assert().isEqualTo(text)
        }
        // Below the millisecond, a bound's own digits decide the scale (#6304): an equality's last instant has nine.
        statement(EqualFilter(CREATED_AT, "2025-01-01T00:00:00.0000002Z")).let {
            it.sql.assert().contains("toDateTime64({p0:String}, 3, 'UTC')", "toDateTime64({p1:String}, 9, 'UTC')")
            it.parameters["p0"].assert().isEqualTo("2025-01-01 00:00:00.000000000")
            it.parameters["p1"].assert().isEqualTo("2025-01-01 00:00:00.000999999")
        }
        statement(PeriodFilter(CREATED_AT, PeriodUnit.DAY)).sql.assert().isEqualTo(
            "(`created_at` >= fromUnixTimestamp64Milli({p0:Int64}, 'UTC') AND " +
                "`created_at` < fromUnixTimestamp64Milli({p1:Int64}, 'UTC'))",
        )
        // A time with no offset, and text that is no date, are refused at admission.
        assertThrows<RuntimeException> { statement(GreaterThanFilter(CREATED_AT, "2025-01-01T00:00:00")) }
        assertThrows<RuntimeException> { statement(GreaterThanFilter(CREATED_AT, "yesterday")) }
        // Bound without admission, the compiler still refuses text that is no date.
        assertThrows<RuntimeException> { where(GreaterThanFilter(CREATED_AT, "yesterday")) }
    }

    @Test
    fun `expression filters should compute in Float64 and never match a missing value`() {
        val amountPlusOne = AggregationExpression.Binary(
            AggregationExpressionOperator.ADD,
            AggregationExpression.Field(AMOUNT),
            AggregationExpression.Constant(1.0),
        )
        COMPARISONS.forEach { (comparison, operator) ->
            where(ExpressionFilter(amountPlusOne, comparison, 2.0)).assert().isEqualTo(
                "(isNotNull(ifNotFinite((toFloat64(`amount`) + toFloat64(1.0)), NULL)) AND " +
                    "ifNotFinite((toFloat64(`amount`) + toFloat64(1.0)), NULL) $operator toFloat64(2.0))",
            )
        }
        val elapsed = AggregationExpression.DateDiff(CREATED_AT, PAID_AT, DateDiffUnit.HOUR)
        where(ExpressionFilter(elapsed, ComparisonOperator.GT, 1.0)).assert().contains(
            "(toFloat64(toUnixTimestamp64Milli(toDateTime64(`paid_at`, 3, 'UTC')) - " +
                "toUnixTimestamp64Milli(toDateTime64(`created_at`, 3, 'UTC'))) / 3600000)",
        )
        val ratio = AggregationExpression.Binary(
            AggregationExpressionOperator.DIVIDE,
            AggregationExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                AggregationExpression.Field(QUANTITY),
                AggregationExpression.Binary(
                    AggregationExpressionOperator.SUBTRACT,
                    AggregationExpression.Field(AMOUNT),
                    AggregationExpression.Constant(1.0),
                ),
            ),
            AggregationExpression.Field(QUANTITY),
        )
        where(ExpressionFilter(ratio, ComparisonOperator.GT, 1.0)).assert()
            .contains("if(toFloat64(`quantity`) = 0, NULL,")
            .contains("(toFloat64(`amount`) - toFloat64(1.0))")
    }

    @Test
    fun `a zone shifts by whole units unless an offset change since 1970 moves it by part of one`() {
        val hour = Duration.ofHours(1)
        val minute = Duration.ofMinutes(1)
        listOf("UTC", "America/New_York", "Asia/Shanghai", "Asia/Kolkata").forEach { zone ->
            zone.shiftsByWhole(hour).assert().describedAs(zone).isTrue()
        }
        // Half an hour at each change since 1981; Pyongyang's 2015 change and back.
        "Australia/Lord_Howe".shiftsByWhole(hour).assert().isFalse()
        "Australia/Lord_Howe".shiftsByWhole(minute).assert().isTrue()
        "Asia/Pyongyang".shiftsByWhole(hour).assert().isFalse()
        // Monrovia moved from -00:44:30 to UTC in 1972.
        "Africa/Monrovia".shiftsByWhole(minute).assert().isFalse()
    }

    @Test
    fun `a zone whose offset moves by part of the unit starts it on the wall clock itself`() {
        // #5675: Lord Howe's hours, and Monrovia's minutes since its 1972 change, are not native truncations.
        grouped(
            AggregationGroup.DateHistogram(CREATED_AT, "g", AggregationDateUnit.HOUR, "Australia/Lord_Howe")
        ).assert()
            .doesNotContain("toStartOfHour")
            .contains(
                "positiveModulo(intDiv(toUnixTimestamp64Milli(toStartOfSecond(toDateTime64(`created_at`, 3, 'UTC'))), 1000)"
            ).contains(", 3600)")
            .contains("timeZoneOffset(toTimeZone(subtractSeconds(")
        grouped(
            AggregationGroup.DateHistogram(CREATED_AT, "g", AggregationDateUnit.MINUTE, "Australia/Lord_Howe")
        ).assert()
            .contains("toStartOfMinute(")
        grouped(AggregationGroup.DateHistogram(CREATED_AT, "g", AggregationDateUnit.MINUTE, "Africa/Monrovia")).assert()
            .doesNotContain(
                "toStartOfMinute"
            ).contains(", 60)").contains("subtractSeconds(")
    }

    @Test
    fun `groups should translate to native keys and a date group should read its instant in the time zone`() {
        mapOf(
            AggregationDateUnit.YEAR to "toStartOfYear",
            AggregationDateUnit.QUARTER to "toStartOfQuarter",
            AggregationDateUnit.MONTH to "toStartOfMonth",
            AggregationDateUnit.WEEK to "toMonday",
            AggregationDateUnit.DAY to "toStartOfDay",
            AggregationDateUnit.HOUR to "toStartOfHour",
            AggregationDateUnit.MINUTE to "toStartOfMinute",
        ).forEach { (unit, function) ->
            grouped(AggregationGroup.DateHistogram(CREATED_AT, "g", unit, "Asia/Shanghai")).assert().contains(
                "toUnixTimestamp64Milli(toDateTime64($function(toStartOfSecond(toDateTime64(`created_at`, 3, 'UTC')), " +
                    "'Asia/Shanghai'), 3, 'Asia/Shanghai')) AS __g0",
            )
        }
        grouped(AggregationGroup.DateHistogram(CREATED_AT, "g", AggregationDateUnit.SECOND, "Asia/Shanghai")).assert()
            .contains(
                "toUnixTimestamp64Milli(toDateTime64(toStartOfSecond(toDateTime64(`created_at`, 3, 'UTC')), 3, " +
                    "'Asia/Shanghai')) AS __g0",
            )
        mapOf(
            AggregationDatePart.DAY_OF_WEEK to "toDayOfWeek",
            AggregationDatePart.DAY_OF_MONTH to "toDayOfMonth",
            AggregationDatePart.HOUR_OF_DAY to "toHour",
            AggregationDatePart.MONTH_OF_YEAR to "toMonth",
        ).forEach { (part, function) ->
            grouped(AggregationGroup.DatePart(DAY, "g", part)).assert()
                .contains("$function(toTimeZone(toDateTime64(`day`, 0, 'UTC'), 'UTC')) AS __g0")
        }
        grouped(AggregationGroup.DateHistogram(EPOCH_MS, "g", AggregationDateUnit.DAY)).assert()
            .contains("fromUnixTimestamp64Milli(toInt64(`epoch_ms`), 'UTC')")
        grouped(AggregationGroup.DateHistogram(EPOCH_S, "g", AggregationDateUnit.DAY)).assert()
            .contains("fromUnixTimestamp64Milli(toInt64(`epoch_s`) * 1000, 'UTC')")
        grouped(AggregationGroup.DateHistogram(EPOCH_US, "g", AggregationDateUnit.DAY)).assert()
            .contains(
                "fromUnixTimestamp64Milli(" +
                    "intDiv(toInt64(`epoch_us`), 1000) - toInt64(toInt64(`epoch_us`) < 0 " +
                    "AND modulo(toInt64(`epoch_us`), 1000) != 0), 'UTC')",
            )
        grouped(AggregationGroup.DateHistogram(DAY, "g", AggregationDateUnit.DAY, "+05:30")).assert()
            .contains("addSeconds(toStartOfSecond(toDateTime64(`day`, 0, 'UTC')), 19800)")
            .contains("- (19800000)")
        grouped(AggregationGroup.DateHistogram(DAY, "g", AggregationDateUnit.SECOND, "+05:30")).assert()
            .contains("toUnixTimestamp64Milli(toDateTime64(toStartOfSecond(toDateTime64(`day`, 0, 'UTC')), 3, 'UTC'))")
        grouped(AggregationGroup.DatePart(DAY, "g", AggregationDatePart.HOUR_OF_DAY, "+05:30")).assert()
            .contains("toHour(addSeconds(toTimeZone(toDateTime64(`day`, 0, 'UTC'), 'UTC'), 19800))")
        grouped(AggregationGroup.Terms(CITY, "g")).assert().contains("SELECT `city` AS __g0")
            .doesNotContain("isNotNull(__g0)")
        grouped(AggregationGroup.Terms(NOTE, "g", missingKey = "none")).assert()
            .contains("ifNull(`note`, {p0:String}) AS __g0")
        grouped(AggregationGroup.Terms(alias = "g", expression = AggregationExpression.Field(QUANTITY))).assert()
            .contains("(toFloat64(`quantity`) + toFloat64(0)) AS __g0").doesNotContain("isNotNull(__g0)")
    }

    @Test
    fun `a histogram keeps its NULL group, and buckets a decimal or an integer column exactly`() {
        // A decimal or an integer column is bucketed in decimals (#7586); every histogram keeps its NULL group (#7547).
        grouped(AggregationGroup.Histogram(AMOUNT, "g", 10.0)).assert()
            .contains(
                "toDecimal64(`amount`, 2) - positiveModulo(toDecimal64(`amount`, 2), toDecimal64('10.00', 2)) AS __g0",
            )
            .doesNotContain("isNotNull(__g0)")
        grouped(AggregationGroup.Histogram(QUANTITY, "g", 0.25)).assert()
            .contains(
                "toDecimal128(`quantity`, 2) - positiveModulo(toDecimal128(`quantity`, 2), toDecimal128('0.25', 2))"
            )
        // A float column holds doubles, and is bucketed in them, guarding non-finite overflow into NULL (#9423) and
        // normalizing -0.0 to +0.0 (#11281).
        grouped(AggregationGroup.Histogram(RATE, "g", 0.5)).assert()
            .contains(
                "(ifNotFinite(floor(toFloat64(`rate`) / toFloat64(0.5)) * toFloat64(0.5), NULL) + toFloat64(0)) AS __g0",
            )
        // A bucket no Decimal256 holds is refused before the store is asked.
        assertThrows<QuerySchemaValidationException> { grouped(AggregationGroup.Histogram(AMOUNT, "g", 1e75)) }
            .violation.assert().isInstanceOf(QueryViolation.StorageUnsupported::class.java)
        grouped(
            AggregationGroup.Histogram(alias = "g", interval = 2.0, expression = AggregationExpression.Field(QUANTITY))
        )
            .assert()
            .contains("ifNotFinite(floor(toFloat64(`quantity`) / toFloat64(2.0)) * toFloat64(2.0), NULL)")
            .doesNotContain("isNotNull(__g0)")
    }

    // One table of every metric's translation reads best as a single list.
    @Suppress("LongMethod")
    @Test
    fun `metrics should aggregate natively, with an If combinator under a metric filter`() {
        val paid = IsNotNullFilter(PAID_AT)
        val sql = aggregate(
            metrics = listOf(
                AggregationMetric.Count("all"),
                AggregationMetric.Count("paid", paid),
                AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(AMOUNT), "sum"),
                AggregationMetric.Numeric(AggregationFunction.AVG, AggregationExpression.Field(QUANTITY), "avg", paid),
                AggregationMetric.Numeric(AggregationFunction.MIN, AggregationExpression.Field(QUANTITY), "min"),
                AggregationMetric.Numeric(AggregationFunction.MAX, AggregationExpression.Field(AMOUNT), "max"),
                AggregationMetric.Numeric(AggregationFunction.STDDEV, AggregationExpression.Field(AMOUNT), "stddev"),
                AggregationMetric.Numeric(
                    AggregationFunction.VARIANCE,
                    AggregationExpression.Field(AMOUNT),
                    "variance"
                ),
                AggregationMetric.DistinctCount(AggregationExpression.Field(CITY), "cities"),
                AggregationMetric.DistinctCount(AggregationExpression.Field(CITY), "paidCities", paid),
                AggregationMetric.DistinctCount(
                    AggregationExpression.Binary(
                        AggregationExpressionOperator.ADD,
                        AggregationExpression.Field(QUANTITY),
                        AggregationExpression.Constant(0.0),
                    ),
                    "quantities",
                ),
                AggregationMetric.Percentile(AggregationExpression.Field(AMOUNT), 95.0, "p95"),
                AggregationMetric.Percentile(AggregationExpression.Field(AMOUNT), 50.0, "paidMedian", paid),
                AggregationMetric.AnyValue(CITY, "anyCity"),
                AggregationMetric.AnyValue(CITY, "anyPaidCity", paid),
                AggregationMetric.First(CITY, "first", CREATED_AT),
                AggregationMetric.Last(CITY, "last", CREATED_AT, paid),
                AggregationMetric.Derived(
                    "derived",
                    DerivedExpression.Binary(
                        AggregationExpressionOperator.DIVIDE,
                        DerivedExpression.Binary(
                            AggregationExpressionOperator.ADD,
                            DerivedExpression.MetricRef("sum"),
                            DerivedExpression.Binary(
                                AggregationExpressionOperator.SUBTRACT,
                                DerivedExpression.Binary(
                                    AggregationExpressionOperator.MULTIPLY,
                                    DerivedExpression.MetricRef("max"),
                                    DerivedExpression.Constant(2.0),
                                ),
                                DerivedExpression.MetricRef("all"),
                            ),
                        ),
                        DerivedExpression.MetricRef("paid"),
                    ),
                ),
                AggregationMetric.Derived(
                    "twice",
                    DerivedExpression.Binary(
                        AggregationExpressionOperator.MULTIPLY,
                        DerivedExpression.MetricRef("derived"),
                        DerivedExpression.Constant(2.0),
                    ),
                ),
            ),
        )
        listOf(
            "count() AS __m0",
            "countIf(isNotNull(`paid_at`)) AS __m1",
            "sumOrNull(`amount`) AS __m2",
            "avgIfOrNull(toInt128(`quantity`), isNotNull(`paid_at`)) AS __m3",
            "minOrNull(`quantity`) AS __m4",
            "maxOrNull(`amount`) AS __m5",
            "stddevPopStableOrNull(toFloat64(`amount`)) AS __m6",
            "varPopStableOrNull(toFloat64(`amount`)) AS __m7",
            "uniqExact(`city`) AS __m8",
            "uniqExactIf(`city`, isNotNull(`paid_at`)) AS __m9",
            "uniqExact((ifNotFinite((toFloat64(`quantity`) + toFloat64(0.0)), NULL) + toFloat64(0))) AS __m10",
            "quantileTDigestOrNull(toFloat64(0.95))(toFloat64(`amount`)) AS __m11",
            "quantileTDigestIfOrNull(toFloat64(0.5))(toFloat64(`amount`), isNotNull(`paid_at`)) AS __m12",
            // ANY is a FIRST by the unique key; FIRST and LAST order a tie by it (#7899, #7933).
            "argMinIfOrNull(`city`, tuple(`id`, `tenant_id`), isNotNull(`city`)) AS __m13",
            "argMinIfOrNull(`city`, tuple(`id`, `tenant_id`), isNotNull(`city`) AND isNotNull(`paid_at`)) AS __m14",
            "argMinIfOrNull(`city`, tuple(`created_at`, `id`, `tenant_id`), isNotNull(`city`) AND isNotNull(`created_at`)) AS __m15",
            "argMaxIfOrNull(`city`, tuple(`created_at`, `id`, `tenant_id`), isNotNull(`city`) AND isNotNull(`created_at`) AND " +
                "isNotNull(`paid_at`)) AS __m16",
            "ifNotFinite(if(toFloat64(__m1) = 0, NULL, ifNotFinite((toFloat64(__m2) + ifNotFinite((" +
                "ifNotFinite((toFloat64(__m5) * toFloat64(2.0)), NULL) - toFloat64(__m0)), NULL)), NULL) / " +
                "toFloat64(__m1)), NULL) AS `derived`",
            "ifNotFinite((ifNotFinite(if(toFloat64(__m1) = 0, NULL, ",
        ).forEach { sql.assert().contains(it) }
    }

    @Test
    fun `an integer sum should accumulate wide and a floating metric should fail outside the double range`() {
        val sql = aggregate(
            metrics = listOf(
                AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(QUANTITY), "sum"),
                AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(RATE), "rate"),
                AggregationMetric.Numeric(AggregationFunction.MAX, AggregationExpression.Field(QUANTITY), "max"),
                AggregationMetric.Numeric(
                    AggregationFunction.SUM,
                    AggregationExpression.Binary(
                        AggregationExpressionOperator.MULTIPLY,
                        AggregationExpression.Field(QUANTITY),
                        AggregationExpression.Constant(2.0),
                    ),
                    "doubled",
                ),
                AggregationMetric.Count("orders"),
            ),
        )
        sql.assert().contains(
            "sumOrNull(toInt128(`quantity`)) AS __m0",
            "sumOrNull(`rate`) AS __m1",
            "maxOrNull(`quantity`) AS __m2",
            "sumOrNull(ifNotFinite((toFloat64(`quantity`) * toFloat64(2.0)), NULL)) AS __m3",
            "HAVING throwIf(countIf(NOT isFinite(ifNull(`rate`, toFloat64(0)))) > 0, " +
                "'<<WOW_NON_FINITE:Aggregation metric [rate] must be finite.:WOW_NON_FINITE>>') = 0",
            "throwIf(NOT isFinite(ifNull(__m1, toFloat64(0))), " +
                "'<<WOW_NON_FINITE:Aggregation metric [rate] must be finite.:WOW_NON_FINITE>>') = 0",
            "throwIf(NOT isFinite(ifNull(__m3, toFloat64(0))), " +
                "'<<WOW_NON_FINITE:Aggregation metric [doubled] must be finite.:WOW_NON_FINITE>>') = 0)",
        )
    }

    @Test
    fun `HAVING should compare an exact metric at its own scale and a NULL metric should satisfy no comparison`() {
        COMPARISONS.forEach { (comparison, operator) ->
            aggregate(having = HavingExpression.Condition.of("orders", comparison, 1.0)).assert()
                .contains("WHERE ifNull(`orders` $operator toInt256('1'), 0)")
        }
        // A count holds whole numbers: 1.5 rounds toward the operator's side, and no count equals it (#7590).
        mapOf(
            ComparisonOperator.GT to "`orders` > toInt256('1')",
            ComparisonOperator.GTE to "`orders` >= toInt256('2')",
            ComparisonOperator.LT to "`orders` < toInt256('2')",
            ComparisonOperator.LTE to "`orders` <= toInt256('1')",
            ComparisonOperator.EQ to "ifNull(0, 0)",
            ComparisonOperator.NE to "ifNull(isNotNull(`orders`), 0)",
        ).forEach { (comparison, sql) ->
            aggregate(having = HavingExpression.Condition.of("orders", comparison, 1.5)).assert().contains(sql)
        }
        // 2^53 exactly; a tiny operand never scales the count up past 76 digits; past an Int256, the double.
        aggregate(having = HavingExpression.Condition.of("orders", ComparisonOperator.GT, 9007199254740992.0)).assert()
            .contains("`orders` > toInt256('9007199254740992')")
        aggregate(having = HavingExpression.Condition.of("orders", ComparisonOperator.GT, 1e-75)).assert()
            .contains("`orders` > toInt256('0')")
        aggregate(having = HavingExpression.Condition.of("orders", ComparisonOperator.LT, 1e100)).assert()
            .contains("`orders` < toFloat64(1.0E100)")
        val composed = HavingExpression.Or(
            listOf(
                HavingExpression.And(
                    listOf(
                        HavingExpression.Between.of("orders", 1.0, 2.5),
                        HavingExpression.In.of("orders", listOf(1.0, 2.5)),
                    ),
                ),
                HavingExpression.IsNull("orders"),
                HavingExpression.IsNull("orders", negated = true),
            ),
        )
        aggregate(having = composed).assert().contains(
            "WHERE ((ifNull(`orders` >= toInt256('1') AND `orders` <= toInt256('2'), 0) AND " +
                "ifNull(`orders` = toInt256('1') OR 0, 0)) OR isNull(`orders`) OR isNotNull(`orders`))",
        )
    }

    @Test
    fun `HAVING should compare a Decimal sum at the column's scale and a floating metric in doubles`() {
        val total = AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(AMOUNT), "total")
        val mean = AggregationMetric.Numeric(AggregationFunction.AVG, AggregationExpression.Field(QUANTITY), "mean")
        val metrics = listOf(total, mean)
        // Decimal(18, 2): 1/3 rounds to two digits on the operator's side; 1e75 has more digits than a Decimal256 holds.
        aggregate(metrics, HavingExpression.Condition.of("total", ComparisonOperator.GT, 1.0 / 3)).assert()
            .contains("`total` > toDecimal256('0.33', 2)")
        aggregate(metrics, HavingExpression.Condition.of("total", ComparisonOperator.GTE, 1.0 / 3)).assert()
            .contains("`total` >= toDecimal256('0.34', 2)")
        aggregate(metrics, HavingExpression.Condition.of("total", ComparisonOperator.EQ, 0.25)).assert()
            .contains("`total` = toDecimal256('0.25', 2)")
        aggregate(metrics, HavingExpression.Condition.of("total", ComparisonOperator.LT, 1e75)).assert()
            .contains("`total` < toFloat64(1.0E75)")
        aggregate(metrics, HavingExpression.Condition.of("total", ComparisonOperator.LT, 1e73)).assert()
            .contains("`total` < toDecimal256('1${"0".repeat(73)}.00', 2)")
        // An average is a Float64 to ClickHouse: the operand is the double, never a Decimal it would round again.
        aggregate(metrics, HavingExpression.Condition.of("mean", ComparisonOperator.EQ, 90.33333333333333)).assert()
            .contains("`mean` = toFloat64(90.33333333333333)")
        // A Float column's sum and an expression's are doubles too.
        val rated = AggregationMetric.Numeric(AggregationFunction.SUM, AggregationExpression.Field(RATE), "rated")
        aggregate(listOf(rated), HavingExpression.Condition.of("rated", ComparisonOperator.GT, 0.1)).assert()
            .contains("`rated` > toFloat64(0.1)")
        val doubled = AggregationMetric.Numeric(
            AggregationFunction.SUM,
            AggregationExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                AggregationExpression.Field(QUANTITY),
                AggregationExpression.Constant(2.0),
            ),
            "doubled",
        )
        aggregate(listOf(doubled), HavingExpression.Condition.of("doubled", ComparisonOperator.GT, 0.1)).assert()
            .contains("`doubled` > toFloat64(0.1)")
        // An integer column's MIN is exact; past what an Int256 holds, the double.
        val least = AggregationMetric.Numeric(AggregationFunction.MIN, AggregationExpression.Field(QUANTITY), "least")
        aggregate(listOf(least), HavingExpression.Condition.of("least", ComparisonOperator.GT, 2.0.pow(255))).assert()
            .contains("`least` > toFloat64(")
        aggregate(listOf(least), HavingExpression.Condition.of("least", ComparisonOperator.GT, 2.0.pow(254))).assert()
            .contains("`least` > toInt256('${BigDecimal.valueOf(2.0.pow(254)).toBigInteger()}')")
    }

    @Test
    fun `Float32 metrics widen to Float64 and UInt256 HAVING compares in UInt256 (#8015)`() {
        val columns = TABLE.columns.values.map { it.column } + listOf(
            ClickHouseColumn("score", "Float32"),
            ClickHouseColumn("big_unsigned", "UInt256"),
        )
        val table = ClickHouseTable(TABLE.database, TABLE.name, TABLE.engine, columns)
        val dataset = me.ahoo.wow.query.dataset.QueryDataset.of(
            me.ahoo.wow.api.read.DatasetName.of("bi", "orders"),
        ) {
            tenant("tenant_id")
            identity("id")
            storage(me.ahoo.wow.spi.json.WowJson.mapper.createObjectNode().put("table", "bi.orders"))
            listOf("id", "tenant_id", "city").forEach { name ->
                field(name) {
                    types(me.ahoo.wow.query.schema.QueryValueType.STRING)
                    nullable(false)
                }
            }
            field("score") {
                types(me.ahoo.wow.query.schema.QueryValueType.DECIMAL)
                nullable(false)
            }
            field("big_unsigned") {
                types(me.ahoo.wow.query.schema.QueryValueType.INTEGER)
                nullable(false)
            }
        }
        val schema = ClickHouseQueryFixtures.schema(
            ClickHouseQueryFixtures.adapter(dataset, table = { table }),
            dataset,
        )
        fun compileHaving(metric: AggregationMetric, op: ComparisonOperator, value: Double): String {
            val query = AggregationQuery(
                groupBy = listOf(AggregationGroup.Terms(CITY, "city")),
                metrics = listOf(metric),
                having = HavingExpression.Condition.of(metric.alias, op, value),
            )
            return ClickHouseAggregationCompiler(
                QueryAdmission.Trusted.aggregate(query, schema),
                table,
                table.qualifiedName,
            ).compile(GroupWindow.All).sql
        }

        val maxScore = AggregationMetric.Numeric(
            AggregationFunction.MAX,
            AggregationExpression.Field(QueryField("score")),
            "maxScore",
        )
        compileHaving(maxScore, ComparisonOperator.EQ, 0.1).assert()
            .contains("maxOrNull(toFloat64(`score`)) AS __m0")
            .contains("`maxScore` = toFloat64(0.1)")

        val maxUnsigned = AggregationMetric.Numeric(
            AggregationFunction.MAX,
            AggregationExpression.Field(QueryField("big_unsigned")),
            "maxUnsigned",
        )
        val pow255 = BigDecimal.valueOf(2.0.pow(255)).toBigInteger().toString()
        compileHaving(maxUnsigned, ComparisonOperator.GT, 2.0.pow(255)).assert()
            .contains("`maxUnsigned` > toUInt256('$pow255')")
        compileHaving(maxUnsigned, ComparisonOperator.GT, 10.0).assert().contains("`maxUnsigned` > toUInt256('10')")
        compileHaving(maxUnsigned, ComparisonOperator.GT, -0.5).assert().contains("ifNull(isNotNull(`maxUnsigned`), 0)")
        compileHaving(maxUnsigned, ComparisonOperator.LTE, -0.5).assert().contains("ifNull(0, 0)")
        compileHaving(maxUnsigned, ComparisonOperator.LT, 2.0.pow(256)).assert()
            .contains("ifNull(isNotNull(`maxUnsigned`), 0)")
        compileHaving(maxUnsigned, ComparisonOperator.GTE, 2.0.pow(256)).assert().contains("ifNull(0, 0)")
        compileHaving(maxUnsigned, ComparisonOperator.EQ, 1.5).assert().contains("ifNull(0, 0)")
    }

    @Test
    fun `the outer query should sort by aliases, NULLs as the core orders them, and limit only a first window`() {
        val query = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms(CITY, "city")),
            metrics = listOf(AggregationMetric.Count("orders")),
            sort = listOf(Sort(QueryField("orders"), Sort.Direction.DESC)),
        )
        compile(query, GroupWindow.First(5)).assert()
            .endsWith("ORDER BY `orders` DESC NULLS LAST, `city` ASC NULLS FIRST LIMIT 5")
        compile(query, GroupWindow.All).assert().endsWith("ORDER BY `orders` DESC NULLS LAST, `city` ASC NULLS FIRST")
        compile(AggregationQuery(metrics = listOf(AggregationMetric.Count("orders"))), GroupWindow.First(1)).assert()
            .isEqualTo("SELECT __m0 AS `orders` FROM (SELECT count() AS __m0 FROM `bi`.`orders` WHERE 1) LIMIT 1")
    }

    @Test
    fun `the inner query's own names should avoid the table's columns and the query's aliases`() {
        val columns = TABLE.columns.values.map { it.column } + ClickHouseColumn("__g0", "Int64")
        val table = ClickHouseTable(TABLE.database, TABLE.name, TABLE.engine, columns)
        val query = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms(CITY, "__m0")),
            metrics = listOf(AggregationMetric.Count("orders")),
        )
        ClickHouseAggregationCompiler(admit(query), table, TABLE.qualifiedName).compile(GroupWindow.All).sql.assert()
            .isEqualTo(
                "SELECT ___g0 AS `__m0`, ___m0 AS `orders` FROM (SELECT `city` AS ___g0, count() AS ___m0 " +
                    "FROM `bi`.`orders` WHERE 1 GROUP BY ___g0) ORDER BY `__m0` ASC NULLS FIRST",
            )
    }

    @Test
    fun `windows, PREVIOUS and element scopes should never reach the compiler`() {
        val windowed = AggregationQuery(
            groupBy = listOf(AggregationGroup.Terms(CITY, "city")),
            metrics = listOf(
                AggregationMetric.Count("orders"),
                AggregationMetric.Derived("rank", DerivedExpression.Rank("orders")),
            ),
        )
        // The schema keeps windows residual, so admission sends them; the core strips them before the backend.
        assertThrows<QueryExecutionException> {
            ClickHouseAggregationCompiler(admit(windowed), TABLE, TABLE.qualifiedName).compile(GroupWindow.All)
        }
        ClickHouseQuerySchemaAdapter.STORAGE_SUPPORT.aggregation.windows.values.toSet().assert()
            .containsExactly(me.ahoo.wow.query.schema.SupportMode.RESIDUAL)
        val elements = AggregationQuery(
            elements = listOf(AggregationElement(TAGS)),
            metrics = listOf(AggregationMetric.Count("orders")),
        )
        assertThrows<RuntimeException> { compile(elements) }
    }

    private fun admit(query: AggregationQuery): AdmittedQuery<AggregationQuery> = QueryAdmission.Trusted.aggregate(
        query,
        SCHEMA
    )

    private fun where(filter: FilterExpression): String = statement(filter).sql

    private fun statement(filter: FilterExpression): ClickHouseStatement {
        val admitted = QueryAdmission.Trusted.count(CountQuery(filter), SCHEMA)
        val parameters = SqlParameters()
        return parameters.statement(
            ClickHouseFilterCompiler(admitted, TABLE, parameters).compile(admitted.query.filter)
        )
    }

    private fun grouped(group: AggregationGroup): String =
        compile(AggregationQuery(groupBy = listOf(group), metrics = listOf(AggregationMetric.Count("orders"))))

    private fun aggregate(
        metrics: List<AggregationMetric> = listOf(AggregationMetric.Count("orders")),
        having: HavingExpression? = null,
    ): String = compile(
        AggregationQuery(groupBy = listOf(AggregationGroup.Terms(CITY, "city")), metrics = metrics, having = having),
    )

    private fun compile(query: AggregationQuery, window: GroupWindow = GroupWindow.First(10)): String =
        ClickHouseAggregationCompiler(admit(query), TABLE, TABLE.qualifiedName).compile(window).sql

    private companion object {
        val CITY = QueryField("city")
        val NOTE = QueryField("note")
        val AMOUNT = QueryField("amount")
        val QUANTITY = QueryField("quantity")
        val RATE = QueryField("rate")
        val CREATED_AT = QueryField("created_at")
        val PAID_AT = QueryField("paid_at")
        val PAID = QueryField("paid")
        val DAY = QueryField("day")
        val TAGS = QueryField("tags")
        val EPOCH_MS = QueryField("epoch_ms")
        val EPOCH_S = QueryField("epoch_s")
        val EPOCH_US = QueryField("epoch_us")

        val COMPARISONS = mapOf(
            ComparisonOperator.EQ to "=",
            ComparisonOperator.NE to "!=",
            ComparisonOperator.GT to ">",
            ComparisonOperator.GTE to ">=",
            ComparisonOperator.LT to "<",
            ComparisonOperator.LTE to "<=",
        )
    }
}
