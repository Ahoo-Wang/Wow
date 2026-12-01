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
    val ALL: List<ShapeCase> =
        UnreadKeyRows.ALL + DottedNameRows.ALL + FragmentRows.ALL + QueryConstantRows.ALL + WrittenValueRows.ALL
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
        } +
            // A `$defs` value that is no object: the build's merge passes it too, since it holds the fragment to the
            // start's predicate, which counts the key as held; the reader takes it as no definition.
            KnownDifference(
                FragmentRows.NON_OBJECT_DEFINITION.key,
                ShapeColumn.BUILD.key,
                START_PASSES,
                ShapeAnswer.Accepted,
            ) + startsThenFailsClosed(FragmentRows.NON_OBJECT_DEFINITION, ShapePhrases.UNFOLLOWED_REFERENCE) +
            allowGetters() + writeOnly()

    /**
     * #7711: a property its schema marks write-only is answered and published as stored when a stored payload holds
     * it: a schedule's stored command (the event read and the published stream), and an older snapshot of a state that
     * made it write-only (the state read, the query and the published stream).
     */
    private fun writeOnly(): List<KnownDifference<ShapeAnswer>> {
        val scheduled = WrittenValueRows.SCHEDULED_WRITE_ONLY.key
        val stored = WrittenValueRows.STORED_WRITE_ONLY.key
        val state = "state#/pin"
        return listOf(
            KnownDifference(scheduled, ShapeColumn.EVENT_READ.key, WRITE_ONLY, read("event#/command/pin" to Leaf.RAW)),
            KnownDifference(
                scheduled,
                ShapeColumn.PUBLISHED_STREAM.key,
                WRITE_ONLY,
                read("state#/command/pin" to Leaf.ABSENT, "event#/command/pin" to Leaf.RAW),
            ),
            KnownDifference(stored, ShapeColumn.STATE_READ.key, WRITE_ONLY, read(state to Leaf.RAW)),
            KnownDifference(stored, ShapeColumn.QUERY.key, WRITE_ONLY, read(state to Leaf.RAW)),
            KnownDifference(
                stored,
                ShapeColumn.PUBLISHED_STREAM.key,
                WRITE_ONLY,
                read(state to Leaf.RAW, "event#/pin" to Leaf.ABSENT),
            ),
        )
    }

    private const val WRITE_ONLY = 7711

    private fun read(vararg leaves: Pair<String, Leaf>) = ShapeAnswer.Read(leaves.toMap())

    /**
     * #7717: the state schema leaves out a property `@JsonIgnoreProperties(allowGetters = true)` names, which Wow's
     * JSON writes: the state and event reads drop it as undeclared, and a query naming it is refused. The published
     * stream keeps it as written.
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
        )
    }
}
