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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko

/**
 * The calendar unit of a [PeriodFilter]. Weeks start on Monday.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class PeriodUnit {
    DAY,
    WEEK,
    MONTH,
    YEAR,
}

/**
 * A calendar period relative to today in [timeZone]: the [unit] containing today shifted by [offset]
 * (`0` is the current period, `-1` the previous, `1` the next), bounded to `[-MAX_OFFSET, MAX_OFFSET]`.
 * Weeks start on Monday.
 */
@Poko
class PeriodFilter @InternalWowApi constructor(
    override val field: QueryField<*>,
    val unit: PeriodUnit,
    val offset: Int = 0,
    override val timeZone: String? = null,
) : RelativeTimeFilter {
    override val operator: FilterOperator = FilterOperator.PERIOD

    override fun withField(field: QueryField<*>): PeriodFilter = PeriodFilter(field, unit, offset, timeZone)

    init {
        require(offset in -MAX_OFFSET..MAX_OFFSET) {
            "PERIOD offset must be between -$MAX_OFFSET and $MAX_OFFSET."
        }
        validateConfiguration()
    }

    companion object {
        /** The largest calendar offset a [PeriodFilter] accepts in either direction. */
        const val MAX_OFFSET: Int = 1_000

        /** A [PeriodFilter] of the given values. */
        @JvmStatic
        @JvmOverloads
        fun of(
            field: QueryField<*>,
            unit: PeriodUnit,
            offset: Int = 0,
            timeZone: String? = null,
        ): PeriodFilter = PeriodFilter(field, unit, offset, timeZone)
    }
}
