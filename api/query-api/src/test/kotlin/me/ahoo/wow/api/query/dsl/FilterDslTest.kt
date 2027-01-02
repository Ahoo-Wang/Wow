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

@file:Suppress("NoWildcardImports", "WildcardImport")

package me.ahoo.wow.api.query.dsl

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.LocalTime
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

class FilterDslTest {
    private val status = QueryField("state.status")
    private val created = QueryField("state.createdAt")
    private val utc = ZoneOffset.UTC.id

    @Test
    fun `a block of one node is that node, of several their AND`() {
        filter { "state.status" eq "PAID" }.assert().isEqualTo(EqualFilter(status, "PAID"))
        filter {
            status eq "PAID"
            "state.amount" gt 10
        }.assert().isEqualTo(
            AndFilter(listOf(EqualFilter(status, "PAID"), GreaterThanFilter(QueryField("state.amount"), 10))),
        )
    }

    @Test
    fun `a filter block without expressions is rejected`() {
        assertThrows<IllegalArgumentException> { filter { } }
        assertThrows<IllegalArgumentException> { filter { and { } } }
        assertThrows<IllegalArgumentException> { filter { not { } } }
        assertThrows<IllegalArgumentException> { filter { "state".path { } } }
        assertThrows<IllegalArgumentException> { filter { "state.items".elementMatch { } } }
    }

    @Test
    fun `combinators take their blocks as operands, and not is a NOR of one`() {
        val paid = EqualFilter(status, "PAID")
        val new = EqualFilter(status, "NEW")
        filter {
            and {
                status eq "PAID"
                status eq "NEW"
            }
        }.assert().isEqualTo(AndFilter(listOf(paid, new)))
        filter {
            or {
                status eq "PAID"
                status eq "NEW"
            }
        }.assert().isEqualTo(OrFilter(listOf(paid, new)))
        filter {
            nor {
                status eq "PAID"
                status eq "NEW"
            }
        }.assert().isEqualTo(NorFilter(listOf(paid, new)))
        filter { not { status eq "PAID" } }.assert().isEqualTo(NorFilter(listOf(paid)))
        filter {
            not {
                status eq "PAID"
                status eq "NEW"
            }
        }.assert()
            .isEqualTo(NorFilter(listOf(AndFilter(listOf(paid, new)))))
    }

    @Test
    fun `eq and ne of null are the null checks`() {
        filter { status eq null }.assert().isEqualTo(IsNullFilter(status))
        filter { "state.status" ne null }.assert().isEqualTo(IsNotNullFilter(status))
        filter { status ne "PAID" }.assert().isEqualTo(NotEqualFilter(status, "PAID"))
    }

    @Test
    fun `values pass as they are, runtime values included`() {
        filter { status eq Sort.Direction.ASC }.assert().isEqualTo(EqualFilter(status, Sort.Direction.ASC))
        filter { status isIn listOf("PAID", "NEW") }.assert().isEqualTo(InFilter(status, listOf("PAID", "NEW")))
    }

    @Test
    fun `between takes two bounds or a closed range`() {
        val price = QueryField("state.price")
        filter { "state.price".between(1, 5) }.assert().isEqualTo(BetweenFilter(price, 1, 5))
        filter { price.between(1, 5) }.assert().isEqualTo(BetweenFilter(price, 1, 5))
        filter { "state.price" between 1..5 }.assert().isEqualTo(BetweenFilter(price, 1, 5))
        filter { price between 1.5..2.5 }.assert().isEqualTo(BetweenFilter(price, 1.5, 2.5))
    }

    @Test
    fun `system field filters`() {
        val expression = filter {
            id("id-1")
            ids("id-1", "id-2")
            ids(listOf("id-3"))
            aggregateId("aggregate-1")
            aggregateIds("aggregate-1", "aggregate-2")
            aggregateIds(listOf("aggregate-3"))
            tenantId("tenant-1")
            ownerId("owner-1")
            spaceId("space-1")
            deletion(DeletionState.ALL)
            matchAll()
            matchNone()
        } as AndFilter
        expression.operands.assert().containsExactly(
            IdFilter("id-1"),
            IdsFilter(listOf("id-1", "id-2")),
            IdsFilter(listOf("id-3")),
            AggregateIdFilter("aggregate-1"),
            AggregateIdsFilter(listOf("aggregate-1", "aggregate-2")),
            AggregateIdsFilter(listOf("aggregate-3")),
            TenantIdFilter("tenant-1"),
            OwnerIdFilter("owner-1"),
            SpaceIdFilter("space-1"),
            DeletionFilter(DeletionState.ALL),
            MatchAllFilter,
            MatchNoneFilter,
        )
    }

    @Test
    fun `an element match reads fields under the element relative to it`() {
        val items = QueryField("state.items")
        val productId = QueryField("state.items.productId")
        val expected = ElementMatchFilter(items, EqualFilter(QueryField("productId"), "p1"))
        filter { "state.items".elementMatch { "productId" eq "p1" } }.assert().isEqualTo(expected)
        filter { items.elementMatch { productId eq "p1" } }.assert().isEqualTo(expected)
        filter { items.elementMatch { "state.items.productId" eq "p1" } }.assert().isEqualTo(expected)
    }

    @Test
    fun `a nested element match is relative to the outer element`() {
        val expression = filter {
            QueryField("state.lines").elementMatch {
                QueryField("state.lines.parts").elementMatch {
                    QueryField("state.lines.parts.sku") eq "A"
                    or { "quantity" gt 1 }
                    not { "state.lines.parts.sku" eq "B" }
                }
            }
        }
        expression.assert().isEqualTo(
            ElementMatchFilter(
                QueryField("state.lines"),
                ElementMatchFilter(
                    QueryField("parts"),
                    AndFilter(
                        listOf(
                            EqualFilter(QueryField("sku"), "A"),
                            OrFilter(listOf(GreaterThanFilter(QueryField("quantity"), 1))),
                            NorFilter(listOf(EqualFilter(QueryField("sku"), "B"))),
                        ),
                    ),
                ),
            ),
        )
    }

    @Test
    fun `a path scope prefixes relative fields once`() {
        val expression = filter {
            "state".path {
                "status" eq "PAID"
                status eq "NEW"
                "items".path { "productId" eq "p1" }
            }
            QueryField("state.address").path { "city" eq "Shanghai" }
        } as AndFilter
        expression.operands.assert().containsExactly(
            AndFilter(
                listOf(
                    EqualFilter(status, "PAID"),
                    EqualFilter(status, "NEW"),
                    EqualFilter(QueryField("state.items.productId"), "p1"),
                ),
            ),
            EqualFilter(QueryField("state.address.city"), "Shanghai"),
        )
    }

    @Test
    fun `a prebuilt expression cannot enter a path scope, and a system filter is one`() {
        val prebuilt = filter { status eq "PAID" }
        assertThrows<IllegalArgumentException> { filter { "state".path { expression(prebuilt) } } }
        assertThrows<IllegalArgumentException> { filter { "state".path { deletion(DeletionState.DELETED) } } }
        filter { or { expression(prebuilt) } }.assert().isEqualTo(OrFilter(listOf(prebuilt)))
    }

    @Test
    fun `an expression filter compares a computed value`() {
        val hours = AggregationExpression.DateDiff(
            QueryField("state.paidAt"),
            QueryField("state.shippedAt"),
            DateDiffUnit.HOUR,
        )
        filter { expression(hours, ComparisonOperator.GT, 24.0) }.assert()
            .isEqualTo(ExpressionFilter(hours, ComparisonOperator.GT, 24.0))
    }

    @Test
    fun `an expression filter block reuses the shared expression DSL and resolves scopes`() {
        val hours = AggregationExpression.DateDiff(
            QueryField("state.paidAt"),
            QueryField("state.shippedAt"),
            DateDiffUnit.HOUR,
        )
        val total = AggregationExpression.Binary(
            AggregationExpressionOperator.SUBTRACT,
            AggregationExpression.Binary(
                AggregationExpressionOperator.MULTIPLY,
                AggregationExpression.Field(QueryField("state.price")),
                AggregationExpression.Field(QueryField("state.quantity")),
            ),
            AggregationExpression.Constant(10.0),
        )
        val comparisons = filter {
            expression { dateDiff("state.paidAt", "state.shippedAt", DateDiffUnit.HOUR) eq 1 }
            expression { dateDiff(QueryField("state.paidAt"), QueryField("state.shippedAt"), DateDiffUnit.HOUR) ne 2L }
            expression { dateDiff("state.paidAt", "state.shippedAt", DateDiffUnit.HOUR) gt 24 }
            expression { field("state.price") * field("state.quantity") - constant(10.0) gte 100.5 }
            expression { field(QueryField("state.price")) + field(QueryField("state.tax")) lt 50 }
            expression { field("state.price") / constant(2.0) lte 25.0 }
            expression(ComparisonOperator.GT, 24.0) {
                dateDiff("state.paidAt", "state.shippedAt", DateDiffUnit.HOUR)
            }
        } as AndFilter
        comparisons.operands.assert().containsExactly(
            ExpressionFilter(hours, ComparisonOperator.EQ, 1.0),
            ExpressionFilter(hours, ComparisonOperator.NE, 2.0),
            ExpressionFilter(hours, ComparisonOperator.GT, 24.0),
            ExpressionFilter(total, ComparisonOperator.GTE, 100.5),
            ExpressionFilter(
                AggregationExpression.Binary(
                    AggregationExpressionOperator.ADD,
                    AggregationExpression.Field(QueryField("state.price")),
                    AggregationExpression.Field(QueryField("state.tax")),
                ),
                ComparisonOperator.LT,
                50.0,
            ),
            ExpressionFilter(
                AggregationExpression.Binary(
                    AggregationExpressionOperator.DIVIDE,
                    AggregationExpression.Field(QueryField("state.price")),
                    AggregationExpression.Constant(2.0),
                ),
                ComparisonOperator.LTE,
                25.0,
            ),
            ExpressionFilter(hours, ComparisonOperator.GT, 24.0),
        )
    }

    @Test
    fun `an expression filter block resolves path and element scopes`() {
        val hours = AggregationExpression.DateDiff(
            QueryField("state.paidAt"),
            QueryField("state.shippedAt"),
            DateDiffUnit.HOUR,
        )
        // Path scope prefixes relative fields inside expression blocks.
        filter {
            "state".path {
                expression { dateDiff("paidAt", "shippedAt", DateDiffUnit.HOUR) gt 24 }
            }
        }.assert().isEqualTo(ExpressionFilter(hours, ComparisonOperator.GT, 24.0))

        // Element scope in expand(...) makes fields under the element path relative to the element.
        val expanded = aggregationQuery {
            expand("state.items") {
                expression { field(QueryField("state.items.price")) * field("quantity") gte 50 }
            }
            count("bigLines")
        }
        expanded.elements.single().assert().isEqualTo(
            AggregationElement(
                QueryField("state.items"),
                ExpressionFilter(
                    AggregationExpression.Binary(
                        AggregationExpressionOperator.MULTIPLY,
                        AggregationExpression.Field(QueryField("price")),
                        AggregationExpression.Field(QueryField("quantity")),
                    ),
                    ComparisonOperator.GTE,
                    50.0,
                ),
            ),
        )
    }

    @Test
    fun `search names its fields or none`() {
        val title = QueryField("state.title")
        filter { search("wow") }.assert().isEqualTo(SearchFilter("wow"))
        filter { search("event sourcing", SearchMode.PHRASE, "state.title") }.assert()
            .isEqualTo(SearchFilter("event sourcing", setOf(title), SearchMode.PHRASE))
        filter { search("wow", SearchMode.TERMS, title) }.assert().isEqualTo(SearchFilter("wow", setOf(title)))
        filter { "state.title" search "wow" }.assert().isEqualTo(SearchFilter("wow", setOf(title)))
        filter { title search "wow" }.assert().isEqualTo(SearchFilter("wow", setOf(title)))
    }

    @Test
    fun `every field operator takes a string or a query field alike`() {
        val byString = filter { fieldOperators { it } }
        val byField = filter { fieldOperators { QueryField(it) } }
        byField.assert().isEqualTo(byString)
        (byString as AndFilter).operands.assert().hasSize(FIELD_OPERATORS)
        byString.operands.map { it.operator }.toSet().assert().hasSize(FIELD_OPERATORS)
    }

    @Test
    fun `relative time filters carry their zone`() {
        filter { created.today(ZoneOffset.UTC) }.assert().isEqualTo(TodayFilter(created, utc))
        filter { "state.createdAt".beforeToday(LocalTime.NOON) }.assert()
            .isEqualTo(BeforeTodayFilter(created, "12:00"))
        filter { created.recentDays(7, ZoneOffset.UTC) }.assert().isEqualTo(RecentDaysFilter(created, 7, utc))
        filter { created.beforeNow((-30).minutes) }.assert()
            .isEqualTo(BeforeNowFilter(created, "-PT30M"))
        filter { created.afterNow(2.hours) }.assert().isEqualTo(AfterNowFilter(created, "PT2H"))
        filter { "state.createdAt".afterNow() }.assert().isEqualTo(AfterNowFilter(created))
    }

    @Suppress("LongMethod")
    @Test
    fun `each optional argument may be given alone or with the others`() {
        val at = QueryField("state.at")
        val zone = ZoneOffset.UTC
        val offset = 1.hours
        val expression = filter {
            "state.at".today(timeZone = zone)
            "state.at".yesterday(timeZone = zone)
            "state.at".tomorrow(timeZone = zone)
            "state.at".thisWeek(timeZone = zone)
            "state.at".nextWeek(timeZone = zone)
            "state.at".lastWeek(timeZone = zone)
            "state.at".thisMonth(timeZone = zone)
            "state.at".lastMonth(timeZone = zone)
            "state.at".nextMonth(timeZone = zone)
            "state.at".lastYear(timeZone = zone)
            "state.at".thisYear(timeZone = zone)
            "state.at".nextYear(timeZone = zone)
            "state.at".beforeToday(LocalTime.NOON, timeZone = zone)
            "state.at".recentDays(2, timeZone = zone)
            "state.at".earlierDays(2, timeZone = zone)
            "state.at".beforeNow(offset = offset)
            "state.at".beforeNow(timeZone = zone)
            "state.at".beforeNow(offset, zone)
            "state.at".afterNow(offset = offset)
            "state.at".afterNow(timeZone = zone)
            "state.at".afterNow(offset, zone)
            "state.at".containsText("a")
            "state.at".containsText("a", StringComparison.CASE_INSENSITIVE)
            "state.at".startsWithText("a")
            "state.at".startsWithText("a", StringComparison.CASE_INSENSITIVE)
            "state.at".endsWithText("a")
            "state.at".endsWithText("a", StringComparison.CASE_INSENSITIVE)
            at.today(timeZone = zone)
            at.yesterday(timeZone = zone)
            at.tomorrow(timeZone = zone)
            at.thisWeek(timeZone = zone)
            at.nextWeek(timeZone = zone)
            at.lastWeek(timeZone = zone)
            at.thisMonth(timeZone = zone)
            at.lastMonth(timeZone = zone)
            at.nextMonth(timeZone = zone)
            at.lastYear(timeZone = zone)
            at.thisYear(timeZone = zone)
            at.nextYear(timeZone = zone)
            at.beforeToday(LocalTime.NOON, timeZone = zone)
            at.recentDays(2, timeZone = zone)
            at.earlierDays(2, timeZone = zone)
            at.beforeNow(offset = offset)
            at.beforeNow(timeZone = zone)
            at.beforeNow(offset, zone)
            at.afterNow(offset = offset)
            at.afterNow(timeZone = zone)
            at.afterNow(offset, zone)
            at.containsText("a")
            at.containsText("a", StringComparison.CASE_INSENSITIVE)
            at.startsWithText("a")
            at.startsWithText("a", StringComparison.CASE_INSENSITIVE)
            at.endsWithText("a")
            at.endsWithText("a", StringComparison.CASE_INSENSITIVE)
        } as AndFilter
        expression.operands.assert().hasSize(54)
        expression.operands.filterIsInstance<RelativeTimeFilter>().filter { it.timeZone == utc }.assert().isNotEmpty()
    }

    /** Every field operator of [FilterDsl], on the field [at] makes of a path: string receivers or query fields. */
    @Suppress("LongMethod")
    private fun FilterDsl.fieldOperators(at: (String) -> Any) {
        fun f(path: String) = at(path)
        when (val field = f("state.name")) {
            is String -> {
                field eq "a"
                field ne "a"
                field gt 1
                field gte 1
                field lt 1
                field lte 1
                field.containsText("a", StringComparison.CASE_INSENSITIVE)
                field.startsWithText("a")
                field.endsWithText("a")
                field isIn listOf(1)
                field notIn listOf(1)
                field.between(1, 2)
                field containsAll listOf(1)
                field.isEmptyCollection()
                field.isEmptyString()
                field.isNotEmptyString()
                field.isNull()
                field.isNotNull()
                field.exists()
                field.notExists()
                field.elementMatch { "x" eq 1 }
                field search "a"
                field.today()
                field.beforeToday(LocalTime.NOON)
                field.tomorrow()
                field.thisWeek()
                field.nextWeek()
                field.lastWeek()
                field.thisMonth()
                field.lastMonth()
                field.recentDays(1)
                field.earlierDays(1)
                field.yesterday()
                field.nextMonth()
                field.lastYear()
                field.thisYear()
                field.nextYear()
                field.beforeNow()
                field.afterNow()
            }

            is QueryField<*> -> {
                // A dynamic key: untyped, it takes any value.
                @Suppress("NAME_SHADOWING")
                val field: QueryField<Any?> = QueryField(field.path)
                field eq "a"
                field ne "a"
                field gt 1
                field gte 1
                field lt 1
                field lte 1
                field.containsText("a", StringComparison.CASE_INSENSITIVE)
                field.startsWithText("a")
                field.endsWithText("a")
                field isIn listOf(1)
                field notIn listOf(1)
                field.between(1, 2)
                field containsAll listOf(1)
                field.isEmptyCollection()
                field.isEmptyString()
                field.isNotEmptyString()
                field.isNull()
                field.isNotNull()
                field.exists()
                field.notExists()
                field.elementMatch { "x" eq 1 }
                field search "a"
                field.today()
                field.beforeToday(LocalTime.NOON)
                field.tomorrow()
                field.thisWeek()
                field.nextWeek()
                field.lastWeek()
                field.thisMonth()
                field.lastMonth()
                field.recentDays(1)
                field.earlierDays(1)
                field.yesterday()
                field.nextMonth()
                field.lastYear()
                field.thisYear()
                field.nextYear()
                field.beforeNow()
                field.afterNow()
            }
        }
    }

    @Test
    fun `elementMatch refuses indexed descendants under its element path instead of redirecting them`() {
        assertThrows<IllegalArgumentException> {
            filter { "items".elementMatch { "items.0.sku" eq "B" } }
        }.message.assert().contains("indexed segment")
        assertThrows<IllegalArgumentException> {
            filter { "state.items".elementMatch { "state.items.0" eq "B" } }
        }
        filter { "items".elementMatch { "items.sku" eq "B" } }.assert()
            .isEqualTo(ElementMatchFilter(QueryField("items"), EqualFilter(QueryField("sku"), "B")))
    }

    private companion object {
        const val FIELD_OPERATORS = 39
    }
}
