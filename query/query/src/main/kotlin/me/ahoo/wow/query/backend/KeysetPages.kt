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

package me.ahoo.wow.query.backend

import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.query.admission.AdmittedQuery
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.checkExecution
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/**
 * One keyset page: its [rows] and, when it has any, the position of each in [positions], which may go on with that of
 * the look-ahead row. [more] says whether a row follows the last of [rows].
 */
internal class KeysetRows(val rows: List<ObjectNode>, val positions: List<CursorPosition>, val more: Boolean)

/**
 * The [size] rows of [query] after [after], read with one more, the look-ahead that says whether a page follows.
 *
 * A keyset goes on strictly after the last row's position, so of two rows that share one, the second is skipped when a
 * page ends between them. Every two neighbours of the page, the look-ahead row's among them, are therefore compared
 * before any of its rows is given out, and a page that holds two alike fails (#11665): what a model calls its unique
 * key may not be one, as a dataset's identity is only declared.
 */
internal suspend fun QueryBackend.keysetRows(
    query: AdmittedQuery<CursorQuery>,
    after: CursorPosition?,
    size: Int,
): KeysetRows {
    // The largest size has no room for the row after it.
    val limit = minOf(size, Int.MAX_VALUE - 1) + 1
    val page = executing(query.timeout) { page(query, PageWindow.Keyset(after, limit)) }
    if (page.rows.isEmpty()) return KeysetRows(emptyList(), emptyList(), more = false)
    val checkedCount = minOf(page.rows.size, limit)
    val positions = page.positions?.takeIf { it.size >= checkedCount }
        ?: throw QueryExecutionException("Backend keyset page must carry each row's position.")
    val shared = positions.take(checkedCount).zipWithNext().any { (left, right) -> left.ties(right) }
    checkExecution(!shared) {
        "Two records of [$ref] share one cursor position: the model's identity is not unique to each record, and " +
            "going on after one would skip the other. Declare an identity unique to each record, or none."
    }
    return KeysetRows(page.rows.take(size), positions, more = page.rows.size > size)
}

/**
 * Whether a storage orders this position and [other] alike: as [CursorPosition.equals], but for a number's scale
 * (`1.0` and `1.00`), the sign of a zero and a `NaN`, which a storage sorts beside its like.
 */
private fun CursorPosition.ties(other: CursorPosition): Boolean =
    values.size == other.values.size && values.indices.all { index -> tie(values[index], other.values[index]) }

private fun tie(left: Any?, right: Any?): Boolean = when {
    left is BigDecimal && right is BigDecimal -> left.compareTo(right) == 0
    left is Double && right is Double -> left == right || left.isNaN() && right.isNaN()
    left is Float && right is Float -> left == right || left.isNaN() && right.isNaN()
    else -> left == right
}
