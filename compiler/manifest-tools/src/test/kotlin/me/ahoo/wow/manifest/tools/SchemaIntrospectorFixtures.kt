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

package me.ahoo.wow.manifest.tools

import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest

/** What the schema tests share: the declared schema of [SchemaIntrospectorTest.Money], and the reads of a completed Manifest. */
internal object SchemaIntrospectorFixtures {
    /** Money is written as its text (`@JsonValue`), which introspection cannot see: its schema is declared. */
    const val moneySchema = """{"type":"string","pattern":"^[0-9]+$"}"""

    @Suppress("UNCHECKED_CAST")
    fun defOf(
        manifest: Manifest,
        type: Class<*>,
    ): Map<String, Any?> = defOf(manifest, type.name)

    @Suppress("UNCHECKED_CAST")
    fun defOf(
        manifest: Manifest,
        className: String,
    ): Map<String, Any?> = manifest.defs.values.filterIsInstance<Map<String, Any?>>()
        .firstOrNull { it[CLASS_KEYWORD] == className }
        ?: manifest.defs[className] as Map<String, Any?>

    fun keyOf(
        manifest: Manifest,
        type: Class<*>,
    ): String = manifest.defs.entries.first { (_, v) -> (v as? Map<*, *>)?.get(CLASS_KEYWORD) == type.name }.key

    /** The state of [commandFragment]'s aggregate: a plain one. */
    data class PlanState(val id: String = "")

    /**
     * A fragment of the one aggregate `plan`, of a plain state, whose command `Note` is [command]: where a row's
     * write-only value is held, since a command's body carries it and a state's snapshot does not (#9143).
     */
    fun commandFragment(command: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "plan",
                        state = StateManifest(schemaRef(PlanState::class.java.name)),
                        commands = listOf(CommandManifest("Note", schema = schemaRef(command.name))),
                    ),
                ),
            ),
        ),
    )

    /** A fragment of the one aggregate `plan` of [state]. */
    /**
     * A fragment of the one aggregate `plan`, of a plain state, whose event `Noted` is [event]: where a row's member a
     * snapshot would not hold is held, since an event is not loaded from a snapshot and a state's is refused (#9181).
     */
    fun eventFragment(event: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "plan",
                        state = StateManifest(schemaRef(PlanState::class.java.name)),
                        events = listOf(EventManifest("Noted", schema = schemaRef(event.name))),
                    ),
                ),
            ),
        ),
    )

    fun stateFragment(state: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(AggregateManifest("plan", state = StateManifest(schemaRef(state.name)))),
            ),
        ),
    )
}
