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
 * A query for the page of results after a [cursor], in the order of [sort], with filtering and projection
 * ([Queryable]).
 *
 * @property filter The filter expression the results match; [MatchAllFilter], every record, by default.
 * @property projection The fields the results include or exclude.
 * @param sort The order of the results; the query keeps a copy.
 * @property size The most items on the page, at least 1; `null`, the default, takes the server's cursor page size.
 * @property cursor Where the page starts: the previous page's next cursor, or `null` for the first page.
 */
class CursorQuery @InternalWowApi constructor(
    override val filter: FilterExpression = MatchAllFilter,
    override val projection: Projection = Projection.ALL,
    sort: List<Sort> = emptyList(),
    val size: Int? = null,
    val cursor: String? = null,
) : Queryable<CursorQuery> {
    /**
     * The order of the results, which the cursor follows; a copy, so a list its caller changes later changes neither
     * this query nor its hash.
     */
    override val sort: List<Sort> = sort.copied()

    init {
        require(size == null || size in 1 until Int.MAX_VALUE) {
            "size must be between 1 and ${Int.MAX_VALUE - 1}."
        }
        require(sort.size <= Sort.MAX_FIELDS) {
            "sort must contain at most ${Sort.MAX_FIELDS} fields."
        }
    }

    override fun withFilter(newFilter: FilterExpression): CursorQuery = CursorQuery(
        newFilter,
        projection,
        sort,
        size,
        cursor
    )

    override fun withProjection(newProjection: Projection): CursorQuery = CursorQuery(
        filter,
        newProjection,
        sort,
        size,
        cursor
    )

    companion object {
        /** A [CursorQuery] of the given values. */
        @JvmStatic
        @JvmOverloads
        fun of(
            filter: FilterExpression = MatchAllFilter,
            projection: Projection = Projection.ALL,
            sort: List<Sort> = emptyList(),
            size: Int? = null,
            cursor: String? = null,
        ): CursorQuery = CursorQuery(filter, projection, sort, size, cursor)
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is CursorQuery && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    // The cursor noted by presence alone: its token carries the last row's sort values (#8124).
    override fun toString(): String =
        "CursorQuery(filter=$filter, projection=$projection, sort=$sort, size=$size, hasCursor=${cursor != null})"

    private fun valueFields(): List<Any?> = listOf(filter, projection, sort, size, cursor)
}
