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
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.WildcardType

/**
 * The query protocol's types are plain values (finding R5.A-1): each is rebuilt equal, with the same hash and text,
 * by its public factory and by Wow's own copy, from its own properties.
 */
class QueryValuesTest {
    /** Whether a parameter of [type] takes [value], a collection's items included. */
    private fun accepts(type: Type, value: Any?): Boolean = when {
        value == null -> !(type is Class<*> && type.isPrimitive)
        type is Class<*> -> type.kotlin.javaObjectType.isInstance(value)
        type is WildcardType -> accepts(type.upperBounds.single(), value)
        type is ParameterizedType -> accepts(type.rawType, value) &&
            (value !is Collection<*> || value.all { accepts(type.actualTypeArguments.single(), it) })
        else -> true
    }

    @TestFactory
    fun `every query value should be rebuilt equal by its factory and its copy`(): List<DynamicTest> =
        SAMPLES.mapIndexed { index, build ->
            DynamicTest.dynamicTest("sample $index") {
                val sample = build()
                // The widest factory that takes the value's own properties: a HAVING operand's also has a double form,
                // and HAVING IN's decimal one is `ofDecimals` to Java, beside the doubles' `of`.
                val factory = sample.javaClass.methods
                    .filter { Modifier.isStatic(it.modifiers) && (it.name == "of" || it.name == "ofDecimals") }
                    .filter { of ->
                        of.parameters.zip(of.genericParameterTypes).all { (parameter, type) ->
                            val value = property(sample, parameter.name)
                            // Split factories (e.g. Terms.of(field, ...) vs Terms.of(expression, ...)) require their
                            // leading input to be non-null; Java reflection does not expose Kotlin's non-nullability.
                            (value != null || parameter.name !in setOf("field", "expression")) && accepts(type, value)
                        }
                    }
                    .maxBy { it.parameterCount }
                val values = factory.parameters.map { property(sample, it.name) }.toTypedArray()
                val rebuilt = factory.invoke(null, *values)
                rebuilt.assert().isEqualTo(sample)
                (sample == sample).assert().isTrue()
                sample.equals(Any()).assert().isFalse()
                rebuilt.hashCode().assert().isEqualTo(sample.hashCode())
                rebuilt.toString().assert().isEqualTo(sample.toString())
                other(factory, values, sample)?.assert()?.isNotEqualTo(sample)
                // Every overload of the factory, the rest of the arguments their defaults.
                sample.javaClass.methods.filter { Modifier.isStatic(it.modifiers) && it.name == "of" }.forEach { of ->
                    runCatching { of.invoke(null, *of.parameters.map { property(sample, it.name) }.toTypedArray()) }
                }
                sample.javaClass.methods.singleOrNull { it.name == "copy" && !Modifier.isStatic(it.modifiers) }
                    ?.let { copy ->
                        val copyValues = copy.parameters.map { property(sample, it.name) }.toTypedArray()
                        copy.invoke(sample, *copyValues).assert().isEqualTo(sample)
                        // The synthetic default-argument forms, with every argument given and with none: Wow's copy of
                        // nothing is the value itself.
                        sample.javaClass.declaredMethods.singleOrNull { it.name == "copy\$default" }?.let { copyDef ->
                            copyDef.invoke(null, sample, *copyValues, 0, null).assert().isEqualTo(sample)
                            val zeros = copyDef.parameterTypes.drop(1).dropLast(2).map(::zero)
                            copyDef.invoke(null, sample, *zeros.toTypedArray(), (1 shl zeros.size) - 1, null)
                                .assert().isEqualTo(sample)
                        }
                    }
                val companion = sample.javaClass.getField("Companion").get(null)
                companion.javaClass.declaredMethods.filter { it.name == "of\$default" }.forEach { of ->
                    if (of.parameterTypes.drop(1).dropLast(2) == factory.parameterTypes.toList()) {
                        of.invoke(null, companion, *values, 0, null).assert().isEqualTo(sample)
                    }
                    val zeros = of.parameterTypes.drop(1).dropLast(2).map(::zero)
                    runCatching { of.invoke(null, companion, *zeros.toTypedArray(), (1 shl zeros.size) - 1, null) }
                }
            }
        }

    /** A value of the same type that differs from the one [values] build: one property changed, the first that can be. */
    private fun other(
        factory: Method,
        values: Array<Any?>,
        sample: Any
    ): Any? = values.indices.firstNotNullOfOrNull { index ->
        val changed = when (val value = values[index]) {
            is String -> "$value-other"
            is Int -> value + 1
            is Long -> value + 1
            is Double -> value + 1
            is Boolean -> !value
            is QueryField<*> -> QueryField("${value.path}x")
            is Enum<*> -> value.javaClass.enumConstants.firstOrNull { it != value } ?: return@firstNotNullOfOrNull null
            is List<*> -> value + value
            null -> return@firstNotNullOfOrNull null
            else -> return@firstNotNullOfOrNull null
        }
        runCatching { factory.invoke(null, *values.copyOf().also { it[index] = changed }) }.getOrNull()
            ?.takeIf { it != sample }
    }

    private fun zero(type: Class<*>): Any? = when (type) {
        Int::class.javaPrimitiveType -> 0
        Long::class.javaPrimitiveType -> 0L
        Double::class.javaPrimitiveType -> 0.0
        Boolean::class.javaPrimitiveType -> false
        else -> null
    }

    private fun property(target: Any, name: String): Any? {
        val capitalized = name.replaceFirstChar { it.uppercase() }
        val getter: Method = target.javaClass.methods.first {
            it.parameterCount == 0 && it.name in setOf("get$capitalized", name, "is$capitalized")
        }
        return getter.invoke(target)
    }

    private companion object {
        val SAMPLES: List<() -> Any> = listOf(
            { CrossTenant(tenantIds = setOf("t1")) },
            { AggregationQuery(metrics = listOf(AggregationMetric.Count("c"))) },
            { AggregationElement(path = QueryField("a")) },
            { AggregationGroup.Terms(field = QueryField("a"), alias = "a") },
            { AggregationGroup.Terms(alias = "a", expression = AggregationExpression.Field(QueryField("a"))) },
            { AggregationGroup.Histogram(field = QueryField("a"), alias = "a", interval = 1.0) },
            {
                AggregationGroup.Histogram(
                    alias = "a",
                    interval = 1.0,
                    expression = AggregationExpression.Field(QueryField("a")),
                )
            },
            {
                AggregationGroup.DateHistogram(
                    field = QueryField("a"),
                    alias = "a",
                    unit = AggregationDateUnit.entries.first()
                )
            },
            {
                AggregationGroup.DatePart(
                    field = QueryField("a"),
                    alias = "a",
                    part = AggregationDatePart.entries.first()
                )
            },
            { AggregationExpression.Field(field = QueryField("a")) },
            { AggregationExpression.Constant(value = 1.0) },
            {
                AggregationExpression.Binary(
                    operator = AggregationExpressionOperator.entries.first(),
                    left = AggregationExpression.Field(QueryField("a")),
                    right = AggregationExpression.Field(QueryField("a"))
                )
            },
            {
                AggregationExpression.DateDiff(
                    from = QueryField("a"),
                    to = QueryField("a"),
                    unit = DateDiffUnit.entries.first()
                )
            },
            { AggregationMetric.Count(alias = "a") },
            {
                AggregationMetric.Numeric(
                    function = AggregationFunction.entries.first(),
                    expression = AggregationExpression.Field(QueryField("a")),
                    alias = "a"
                )
            },
            { AggregationMetric.AnyValue(field = QueryField("a"), alias = "a") },
            { AggregationMetric.DistinctCount(expression = AggregationExpression.Field(QueryField("a")), alias = "a") },
            {
                AggregationMetric.Percentile(
                    expression = AggregationExpression.Field(QueryField("a")),
                    percentile = 1.0,
                    alias = "a"
                )
            },
            { AggregationMetric.Derived(alias = "a", expression = DerivedExpression.MetricRef("m")) },
            { AggregationMetric.First(field = QueryField("a"), alias = "a") },
            { AggregationMetric.Last(field = QueryField("a"), alias = "a") },
            { DerivedExpression.MetricRef(metric = "a") },
            { DerivedExpression.Constant(value = 1.0) },
            {
                DerivedExpression.Binary(
                    operator = AggregationExpressionOperator.entries.first(),
                    left = DerivedExpression.MetricRef("m"),
                    right = DerivedExpression.MetricRef("m")
                )
            },
            { DerivedExpression.Total(metric = "a") },
            { DerivedExpression.Running(metric = "a", order = Sort(QueryField("a"), Sort.Direction.ASC)) },
            { DerivedExpression.Previous(metric = "a", along = "a") },
            { DerivedExpression.Rank(metric = "a") },
            { HavingExpression.Condition.of(metric = "a", operator = ComparisonOperator.entries.first(), value = 1.0) },
            { HavingExpression.Between.of(metric = "a", lower = 1.0, upper = 1.0) },
            { HavingExpression.In.of(metric = "a", values = listOf(50.0)) },
            { HavingExpression.IsNull(metric = "a") },
            { HavingExpression.And(operands = listOf(HavingExpression.IsNull("m"), HavingExpression.IsNull("n"))) },
            { HavingExpression.Or(operands = listOf(HavingExpression.IsNull("m"), HavingExpression.IsNull("n"))) },
            { CountQuery(filter = MatchAllFilter) },
            { CountResult(count = 1L, exact = false) },
            { CursorPage(list = listOf("t"), nextCursor = "a") },
            { CursorQuery(filter = MatchAllFilter) },
            {
                ExpressionFilter(
                    expression = AggregationExpression.Field(QueryField("a")),
                    comparison = ComparisonOperator.entries.first(),
                    value = 1.0
                )
            },
            { AndFilter(operands = listOf(MatchAllFilter, MatchNoneFilter)) },
            { OrFilter(operands = listOf(MatchAllFilter, MatchNoneFilter)) },
            { NorFilter(operands = listOf(MatchAllFilter, MatchNoneFilter)) },
            { DeletionFilter(deletionState = DeletionState.entries.first()) },
            { ElementMatchFilter(field = QueryField("a"), predicate = MatchAllFilter) },
            { SearchFilter(query = "a") },
            { ListQuery(filter = MatchAllFilter) },
            { IdFilter(value = "a") },
            { IdsFilter(values = listOf("a")) },
            { AggregateIdFilter(value = "a") },
            { AggregateIdsFilter(values = listOf("a")) },
            { TenantIdFilter(value = "a") },
            { OwnerIdFilter(value = "a") },
            { SpaceIdFilter(value = "a") },
            { PagedList(total = 1L, list = listOf("t")) },
            { PagedQuery(filter = MatchAllFilter) },
            { EqualFilter(field = QueryField("a"), value = "v") },
            { NotEqualFilter(field = QueryField("a"), value = "v") },
            { GreaterThanFilter(field = QueryField("a"), value = "v") },
            { GreaterThanOrEqualFilter(field = QueryField("a"), value = "v") },
            { LessThanFilter(field = QueryField("a"), value = "v") },
            { LessThanOrEqualFilter(field = QueryField("a"), value = "v") },
            { ContainsFilter(field = QueryField("a"), value = "a") },
            { StartsWithFilter(field = QueryField("a"), value = "a") },
            { EndsWithFilter(field = QueryField("a"), value = "a") },
            { InFilter(field = QueryField("a"), values = listOf("v")) },
            { NotInFilter(field = QueryField("a"), values = listOf("v")) },
            { BetweenFilter(field = QueryField("a"), lowerBound = "v", upperBound = "v") },
            { ContainsAllFilter(field = QueryField("a"), values = listOf("v")) },
            { IsEmptyFilter(field = QueryField("a")) },
            { IsEmptyStringFilter(field = QueryField("a")) },
            { IsNotEmptyStringFilter(field = QueryField("a")) },
            { IsNullFilter(field = QueryField("a")) },
            { IsNotNullFilter(field = QueryField("a")) },
            { ExistsFilter(field = QueryField("a")) },
            { NotExistsFilter(field = QueryField("a")) },
            { Sort(field = QueryField("a"), direction = Sort.Direction.ASC) },
            { Pagination() },
            { Projection() },
            { TodayFilter(field = QueryField("a")) },
            { BeforeTodayFilter(field = QueryField("a"), time = "18:00") },
            { TomorrowFilter(field = QueryField("a")) },
            { ThisWeekFilter(field = QueryField("a")) },
            { NextWeekFilter(field = QueryField("a")) },
            { LastWeekFilter(field = QueryField("a")) },
            { ThisMonthFilter(field = QueryField("a")) },
            { LastMonthFilter(field = QueryField("a")) },
            { RecentDaysFilter(field = QueryField("a"), days = 1) },
            { EarlierDaysFilter(field = QueryField("a"), days = 1) },
            { YesterdayFilter(field = QueryField("a")) },
            { NextMonthFilter(field = QueryField("a")) },
            { LastYearFilter(field = QueryField("a")) },
            { ThisYearFilter(field = QueryField("a")) },
            { NextYearFilter(field = QueryField("a")) },
            { BeforeNowFilter(field = QueryField("a")) },
            { AfterNowFilter(field = QueryField("a")) },
            { SingleQuery(filter = MatchAllFilter) },
        )
    }
}
