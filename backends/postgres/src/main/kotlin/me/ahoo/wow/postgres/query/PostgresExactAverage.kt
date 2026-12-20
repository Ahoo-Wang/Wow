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

package me.ahoo.wow.postgres.query

/**
 * The exact `AVG` of the `numeric` [value], each of [sumFilter] and [countFilter] being its aggregate's `FILTER`
 * clause (or empty), as the snapshot and dataset compilers both emit it.
 *
 * The quotient is divided with at least 34 fractional digits (`Decimal128`'s width, matching the reference) so
 * PostgreSQL's `select_div_scale` does not truncate repeating decimals at 16 digits (#8015), and the trailing zeros of
 * its fraction are then dropped by [trimScale].
 */
internal fun exactAverage(value: String, sumFilter: String, countFilter: String): String =
    trimScale("sum($value)$sumFilter / NULLIF(count($value)$countFilter * $DECIMAL128_UNIT, 0)")

/**
 * The `numeric` [expression] with the trailing zeros of its fraction dropped, as `trim_scale` does: `2.500` reads
 * `2.5`, `3.000` reads `3`, and a value with no fraction (`100`), `NULL`, `NaN` and the infinities are unchanged.
 *
 * `trim_scale` exists from PostgreSQL 13, and the module's minimum is 12 ([me.ahoo.wow.postgres.PostgresServerVersion]),
 * so this drops them in the value's text, which PostgreSQL writes without an exponent, and reads the text back:
 * both are exact. The `E''` replacement reads the same whatever `standard_conforming_strings` is. The expression is
 * written once, so the parameters bound in it stay in order.
 */
internal fun trimScale(expression: String): String =
    "regexp_replace(($expression)::text, '([.][0-9]*[1-9])0+$|[.]0+$', E'\\\\1')::numeric"

/** One with 34 fractional digits: the divisor's scale that keeps the quotient's [exactAverage]. */
private const val DECIMAL128_UNIT = "1.0000000000000000000000000000000000"
