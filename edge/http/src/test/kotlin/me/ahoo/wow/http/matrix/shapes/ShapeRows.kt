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

package me.ahoo.wow.http.matrix.shapes

import me.ahoo.wow.runtime.matrix.KnownDifference

/** Every row of the shape matrix, by the fixes that pinned its shape (#7613). */
object ShapeRows {
    val ALL: List<ShapeCase> = UnreadKeyRows.ALL + DottedNameRows.ALL
}

/** The cells of the shape matrix that answer otherwise on `main`, by the issue that holds each. */
object ShapeKnownDifferences {
    /**
     * #7725: the start checks a fragment of its own by its references alone, so it starts on one the build refuses for
     * what the reader refuses too; each read of the payload then fails closed (the published state when the node
     * assembles its sinks), saying [says].
     */
    private fun startsThenFailsClosed(row: ShapeCase, says: String): List<KnownDifference<ShapeAnswer>> =
        listOf(KnownDifference(row.key, ShapeColumn.START.key, START_PASSES, ShapeAnswer.Accepted)) +
            ShapeColumn.READS.map { KnownDifference(row.key, it.key, START_PASSES, ShapeAnswer.Refused(says)) }

    private const val START_PASSES = 7725

    val ALL: List<KnownDifference<ShapeAnswer>> =
        (UnreadKeyRows.FAILING_CLOSED + DottedNameRows.FAILING_CLOSED).flatMap { (row, says) ->
            startsThenFailsClosed(row, says)
        }
}
