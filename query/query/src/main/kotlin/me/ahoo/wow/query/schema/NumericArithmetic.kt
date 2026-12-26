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

package me.ahoo.wow.query.schema

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.AggregationFunction

/**
 * The finite-precision numeric arithmetic in which a storage computes a plain-field numeric aggregation when the
 * answer can differ from exact arithmetic over the stored values.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
@WowSpi
enum class NumericArithmetic {
    /** IEEE-754 binary64 floating point (~15 significant decimal digits; exact for integers up to 2^53). */
    DOUBLE,

    /** IEEE-754 decimal128 floating point (34 significant decimal digits). */
    DECIMAL128,
}

/**
 * The declared width of an integer schema value, carried from the Manifest's `format` (`int32`, `int64`, or
 * unbounded when `bigint` or unformatted) so storages know both whether values fit 64 bits and whether they fit
 * 32-bit exact binary64 representation.
 */
@InternalWowApi
enum class IntegerWidth {
    INT32,
    INT64,
    UNBOUNDED,
}

/** The plain-field aggregation functions whose storage arithmetic can be declared on [QueryValueBindings.rounding]. */
internal val ROUNDABLE_AGGREGATION_FUNCTIONS: Set<AggregationFunction> = setOf(
    AggregationFunction.SUM,
    AggregationFunction.AVG,
    AggregationFunction.MIN,
    AggregationFunction.MAX,
)

/** The coarser of two [NumericArithmetic] values when union branches disagree (`DOUBLE` is coarser than `DECIMAL128`). */
internal fun coarserArithmetic(first: NumericArithmetic, second: NumericArithmetic): NumericArithmetic =
    if (first == NumericArithmetic.DOUBLE || second == NumericArithmetic.DOUBLE) {
        NumericArithmetic.DOUBLE
    } else {
        first
    }

/** Resolves a JSON Schema `format` into its bounded [IntegerWidth], or `null` when unbounded or absent. */
internal fun integerWidthOf(format: String?): IntegerWidth? = when (format) {
    "int32" -> IntegerWidth.INT32
    "int64" -> IntegerWidth.INT64
    else -> null
}
