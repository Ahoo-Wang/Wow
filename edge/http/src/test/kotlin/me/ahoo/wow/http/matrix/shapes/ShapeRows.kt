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

import me.ahoo.wow.test.matrix.KnownDifference

/** Every row of the shape matrix, by the fixes that pinned its shape (#7613). */
object ShapeRows {
    val ALL: List<ShapeCase> =
        UnreadKeyRows.ALL + DottedNameRows.ALL + FragmentRows.ALL + QueryConstantRows.ALL + WrittenValueRows.ALL +
            UnionRows.ALL + AnyGetterRows.ALL + UndescribedValueRows.ALL
}

/** The cells of the shape matrix that answer otherwise on `main`, by the issue that holds each. */
object ShapeKnownDifferences {
    val ALL: List<KnownDifference<ShapeAnswer>> =
        // A `$defs` value that is no object: the build's merge holds a fragment to its references alone, which count
        // the key as held; the start refuses it by the read side's compile (#7725), which the merge cannot ask (#7764).
        listOf(
            KnownDifference(
                FragmentRows.NON_OBJECT_DEFINITION.key,
                ShapeColumn.BUILD.key,
                NON_OBJECT_MERGED,
                ShapeAnswer.Accepted,
            ),
        ) + allowGetters()

    private const val NON_OBJECT_MERGED = 7764

    /**
     * #7717: the state schema leaves out a property `@JsonIgnoreProperties(allowGetters = true)` names, which Wow's
     * JSON writes: the state and event reads drop it as undeclared, and a query naming it is refused. The published
     * stream drops it too, since a writer's mask answers only what the schema declares (#7827).
     */
    private fun allowGetters(): List<KnownDifference<ShapeAnswer>> {
        val row = QueryConstantRows.ALLOW_GETTERS.key
        return listOf(
            KnownDifference(
                row,
                ShapeColumn.STATE_READ.key,
                7717,
                ShapeAnswer.Read(mapOf("state#/draft" to Leaf.ABSENT)),
            ),
            KnownDifference(
                row,
                ShapeColumn.EVENT_READ.key,
                7717,
                ShapeAnswer.Read(mapOf("event#/draft" to Leaf.ABSENT)),
            ),
            KnownDifference(row, ShapeColumn.QUERY.key, 7717, ShapeAnswer.Refused(ShapePhrases.UNKNOWN_FIELD)),
            KnownDifference(
                row,
                ShapeColumn.PUBLISHED_STREAM.key,
                7717,
                ShapeAnswer.Read(mapOf("state#/draft" to Leaf.ABSENT, "event#/draft" to Leaf.ABSENT)),
            ),
        )
    }
}
