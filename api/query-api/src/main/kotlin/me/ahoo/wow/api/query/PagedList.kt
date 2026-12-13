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

/**
 * One page of a paged query's results, and the total across every page.
 *
 * @param T The type of items in the list.
 * @property total The number of items across all pages; `null` when not counted ([TotalMode.NONE]).
 * @property list The list of items for the current page.
 * @property exact Whether [total] is every match; it defaults to whether [total] is present, so a bounded total that
 * reached its limit passes `false`.
 *
 * ```
 * val exact = PagedList.of(total = 150, list = listOf(item1, item2, item3))
 * val bounded = PagedList.of(total = 10000, list = page, exact = false) // at least 10000
 * val uncounted = PagedList.of(total = null, list = page)
 * ```
 */
class PagedList<out T> @InternalWowApi constructor(
    val total: Long?,
    val list: List<T>,
    val exact: Boolean = total != null,
) {
    init {
        require(total == null || total >= 0) {
            "total must not be negative."
        }
        require(total != null || !exact) {
            "An uncounted total cannot be exact."
        }
    }

    companion object {
        private val EMPTY: PagedList<Nothing> = PagedList(0, emptyList())

        /**
         * Creates an empty paginated list.
         *
         * @param T The type of items the empty list would contain.
         * @return An empty PagedList with an exact total of 0 and an empty list.
         */
        fun <T> empty(): PagedList<T> = EMPTY

        /** A [PagedList] of the given values. */
        @JvmStatic
        @JvmOverloads
        fun <T> of(
            total: Long?,
            list: List<T>,
            exact: Boolean = total != null,
        ): PagedList<T> = PagedList(total, list, exact)
    }

    /** This PagedList with the given values replaced; for Wow's own query rewriting. */
    @InternalWowApi
    fun copy(
        total: Long? = this.total,
        list: List<@UnsafeVariance T> = this.list,
        exact: Boolean = this.exact,
    ): PagedList<T> = PagedList(total, list, exact)

    override fun equals(other: Any?): Boolean =
        this === other || other is PagedList<*> && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    // The rows counted, never shown: they hold the domain's data.
    override fun toString(): String = "PagedList(total=$total, size=${list.size}, exact=$exact)"

    private fun valueFields(): List<Any?> = listOf(total, list, exact)
}
