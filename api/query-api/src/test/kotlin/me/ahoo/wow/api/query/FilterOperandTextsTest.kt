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

package me.ahoo.wow.api.query

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** Every filter, expression and query text names fields and operators, never caller operands (#8131). */
class FilterOperandTextsTest {
    private val email = QueryField("state.email")
    private val amount = QueryField("state.amount")
    private val tags = QueryField("state.tags")

    @Test
    fun `comparison, collection, string and search filters omit operands from toString`() {
        val secret = "alice@secret.example"
        val secret2 = "bob@secret.example"
        listOf(
            EqualFilter(email, secret) to "EqualFilter(field=state.email)",
            NotEqualFilter(email, secret) to "NotEqualFilter(field=state.email)",
            GreaterThanFilter(amount, 98765L) to "GreaterThanFilter(field=state.amount)",
            GreaterThanOrEqualFilter(amount, 98765L) to "GreaterThanOrEqualFilter(field=state.amount)",
            LessThanFilter(amount, 98765L) to "LessThanFilter(field=state.amount)",
            LessThanOrEqualFilter(amount, 98765L) to "LessThanOrEqualFilter(field=state.amount)",
            BetweenFilter(amount, 11111L, 98765L) to "BetweenFilter(field=state.amount)",
            InFilter(email, listOf(secret, secret2)) to "InFilter(field=state.email, size=2)",
            NotInFilter(email, listOf(secret)) to "NotInFilter(field=state.email, size=1)",
            ContainsAllFilter(tags, listOf(secret, secret2)) to "ContainsAllFilter(field=state.tags, size=2)",
            ContainsFilter(email, secret) to
                "ContainsFilter(field=state.email, stringComparison=CASE_SENSITIVE)",
            StartsWithFilter(email, secret, StringComparison.CASE_INSENSITIVE) to
                "StartsWithFilter(field=state.email, stringComparison=CASE_INSENSITIVE)",
            EndsWithFilter(email, secret) to
                "EndsWithFilter(field=state.email, stringComparison=CASE_SENSITIVE)",
            SearchFilter(secret, setOf(email)) to "SearchFilter(fields=[state.email], mode=TERMS)",
        ).forEach { (filter, expected) ->
            filter.toString().assert().isEqualTo(expected)
                .doesNotContain(secret, secret2, "11111", "98765")
        }
    }

    @Test
    fun `metadata filters omit ids and scopes from toString`() {
        val id1 = "order-secret-1"
        val id2 = "order-secret-2"
        listOf(
            IdFilter(id1) to "IdFilter()",
            IdsFilter(listOf(id1, id2)) to "IdsFilter(size=2)",
            AggregateIdFilter(id1) to "AggregateIdFilter()",
            AggregateIdsFilter(listOf(id1, id2)) to "AggregateIdsFilter(size=2)",
            TenantIdFilter(id1) to "TenantIdFilter()",
            OwnerIdFilter(id1) to "OwnerIdFilter()",
            SpaceIdFilter(id1) to "SpaceIdFilter()",
        ).forEach { (filter, expected) ->
            filter.toString().assert().isEqualTo(expected).doesNotContain(id1, id2)
        }
    }

    @Test
    fun `expressions, having predicates and queries omit operands from toString`() {
        val aggConst = AggregationExpression.Constant(98765.5)
        aggConst.toString().assert().isEqualTo("Constant()").doesNotContain("98765")

        val derivedConst = DerivedExpression.Constant(54321.5)
        derivedConst.toString().assert().isEqualTo("Constant()").doesNotContain("54321")

        val exprFilter = ExpressionFilter(
            AggregationExpression.Binary(
                AggregationExpressionOperator.ADD,
                AggregationExpression.Field(amount),
                aggConst,
            ),
            ComparisonOperator.GT,
            77777.5,
        )
        val expectedExpr = "ExpressionFilter(" +
            "expression=Binary(operator=ADD, left=Field(field=state.amount), right=Constant()), " +
            "comparison=GT)"
        exprFilter.toString().assert().isEqualTo(expectedExpr).doesNotContain("98765", "77777")

        val havingCond = HavingExpression.Condition.of("total", ComparisonOperator.GTE, 33333.5)
        havingCond.toString().assert().isEqualTo("Condition(metric=total, operator=GTE)").doesNotContain("33333")

        val havingBetween = HavingExpression.Between.of("total", 11111.0, 22222.0)
        havingBetween.toString().assert().isEqualTo("Between(metric=total)").doesNotContain("11111", "22222")

        val havingIn = HavingExpression.In.of("total", listOf(44444.0, 66666.0))
        havingIn.toString().assert().isEqualTo("In(metric=total, size=2)").doesNotContain("44444", "66666")

        val query = AggregationQuery(
            filter = AndFilter(listOf(EqualFilter(email, "alice@secret.example"), exprFilter)),
            elements = listOf(AggregationElement(QueryField("lines"), EqualFilter(tags, "vip-secret"))),
            groupBy = listOf(AggregationGroup.Terms(email, alias = "e")),
            metrics = listOf(
                AggregationMetric.Count("total", EqualFilter(email, "bob@secret.example")),
                AggregationMetric.Derived("d", derivedConst),
            ),
            having = HavingExpression.And(listOf(havingCond, havingBetween, havingIn)),
        )
        query.toString().assert()
            .contains("state.email", "state.amount", "Condition(metric=total, operator=GTE)")
            .doesNotContain(
                "alice@secret.example",
                "bob@secret.example",
                "vip-secret",
                "98765",
                "54321",
                "77777",
                "33333",
                "11111",
                "22222",
                "44444",
                "66666",
            )
    }
}
