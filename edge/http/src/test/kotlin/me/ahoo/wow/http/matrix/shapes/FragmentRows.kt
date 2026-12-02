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

import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.NotStarted
import me.ahoo.wow.http.matrix.shapes.ShapeAnswer.Refused
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith

/**
 * The rows of a fragment the build did not write (#7675, #7695): a hand-written or edited one, or one an earlier
 * version of the plugin completed. The build's merge and the node's start hold each fragment of the class path to one
 * predicate, so each that names a schema it does not hold, or names one otherwise than `#/$defs/<key>`, is refused by
 * both and no read is served. A `$defs` value that is no object is refused by the start, which asks the read side's own
 * compile of each own payload, and the read side takes it as no schema (#7725).
 */
object FragmentRows {
    private const val STATE = "State"
    private const val EVENT = "Noted"
    private val plain = mapOf("type" to "object", "properties" to mapOf("note" to mapOf("type" to "string")))

    private val stored = Stored(
        state = """{"note":"${Shapes.PLAIN}"}""",
        event = """{"note":"${Shapes.PLAIN}"}""",
        leaves = emptyMap(),
    )

    /** A row of [fragment] alone, which the build and the start refuse saying [says]: no read is served. */
    private fun refused(key: String, fragment: Manifest, says: String) = ShapeCase(
        key,
        declaration = null,
        fragment = fragment,
        stored = stored,
        expected = mapOf(ShapeColumn.BUILD to Refused(says), ShapeColumn.START to Refused(says)) +
            ShapeColumn.READS.associateWith { NotStarted },
    )

    /** F1: the state's schema its `$defs` lacks. */
    val MISSING_SCHEMA = refused(
        "fragment-missing-schema",
        fragmentOf(STATE, EVENT, mapOf(EVENT to plain)),
        ShapePhrases.DANGLING_SCHEMA,
    )

    /** F2: a schema whose own `$ref` names a definition the fragment lacks. */
    val DANGLING_OWN_REFERENCE = refused(
        "fragment-dangling-own-reference",
        fragmentOf(
            STATE,
            EVENT,
            mapOf(
                STATE to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "note" to mapOf("type" to "string"),
                        "card" to mapOf("\$ref" to Manifest.schemaRef("Card")),
                    ),
                ),
                EVENT to plain,
            ),
        ),
        ShapePhrases.DANGLING_SCHEMA,
    )

    /** F3: the state's schema named otherwise than `#/$defs/<key>`. */
    val NOT_A_REFERENCE: ShapeCase = fragmentOf(STATE, EVENT, mapOf(STATE to plain, EVENT to plain)).let { fragment ->
        refused(
            "fragment-schema-not-a-reference",
            fragment.copyWith(
                contexts = fragment.contexts.map { context ->
                    context.copyWith(aggregates = context.aggregates.map { it.copyWith(state = StateManifest(STATE)) })
                },
            ),
            ShapePhrases.NO_SCHEMA_REFERENCE,
        )
    }

    /** F4: a fragment an earlier plugin completed: a command its aggregate schedules, without its schema. */
    val OLDER_PLUGIN: ShapeCase = fragmentOf(STATE, EVENT, mapOf(STATE to plain, EVENT to plain)).let { fragment ->
        refused(
            "fragment-of-an-older-plugin",
            fragment.copyWith(
                contexts = fragment.contexts.map { context ->
                    context.copyWith(
                        aggregates = context.aggregates.map {
                            it.copyWith(schedules = listOf(Manifest.schemaRef("peer.card.Pay")))
                        },
                    )
                },
            ),
            ShapePhrases.DANGLING_SCHEMA,
        )
    }

    /**
     * F5: a `$defs` value that is no object, the state's and the event's own schema: the start refuses it by the read
     * side's own compile, which takes it as no schema (#7725); the build's merge should refuse it too.
     */
    val NON_OBJECT_DEFINITION = ShapeCase(
        "fragment-non-object-definition",
        declaration = null,
        fragment = fragmentOf(STATE, EVENT, mapOf(STATE to "oops", EVENT to "oops")),
        stored = stored,
        expected = mapOf(
            ShapeColumn.BUILD to Refused(ShapePhrases.ANY),
            ShapeColumn.START to Refused(ShapePhrases.UNFOLLOWED_REFERENCE),
        ) + ShapeColumn.READS.associateWith { NotStarted },
    )

    val ALL: List<ShapeCase> =
        listOf(MISSING_SCHEMA, DANGLING_OWN_REFERENCE, NOT_A_REFERENCE, OLDER_PLUGIN, NON_OBJECT_DEFINITION)
}
