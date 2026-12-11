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

package me.ahoo.wow.query.mask

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * The masks fail closed on what the schema does not describe (#7827), so a value described right must lose nothing:
 * every sample the repository keeps of a schema `manifest-tools` generated, written as Wow's JSON writes it (the
 * snapshots of `QueryShapesTest` and `ValueClassSensitivesTest`, [ManifestFixtures.SHAPE_SAMPLES] and
 * [ManifestFixtures.VALUE_CLASS_SAMPLES]), keeps every value through a read and a writer's mask, as a state and as an
 * event's body, each masked value still a value of its kind.
 */
class GeneratedSamplesSweepTest {
    private val type = ManifestFixtures.ORDER

    /** Each sampled state's `$defs` key, the `$defs` it is among and its sample. */
    private val samples: List<Triple<String, Map<String, Any?>, Any?>> =
        ManifestFixtures.SHAPE_DEFS.map { (state, defs) -> Triple(state, defs, ManifestFixtures.SHAPE_SAMPLES[state]) } +
            Triple(
                ManifestFixtures.VALUE_CLASS_STATE,
                ManifestFixtures.VALUE_CLASS_DEFS,
                ManifestFixtures.VALUE_CLASS_SAMPLES[ManifestFixtures.VALUE_CLASS_STATE],
            )

    private fun manifestOf(state: String, defs: Map<String, Any?>) = Manifest(
        contexts = listOf(
            ContextManifest(
                type.context,
                aggregates = listOf(
                    AggregateManifest(
                        type.name,
                        state = StateManifest(Manifest.schemaRef(state)),
                        events = listOf(EventManifest("Changed", schema = Manifest.schemaRef(state))),
                    ),
                ),
            ),
        ),
        defs = defs,
    )

    @Test
    fun `every generated sample keeps every value through a read and a writer, as a state and an event's body`() {
        samples.size.assert().isEqualTo(6)
        samples.forEach { (state, defs, sample) ->
            val masks = PayloadMasks(manifestOf(state, defs))
            val stored = WowJson.mapper.valueToTree<JsonNode>(checkNotNull(sample) { state })
            listOf(false, true).forEach { reveals ->
                val answers = mapOf(
                    "state read" to masks.state(type, stored.deepCopy(), reveals),
                    "state writer" to checkNotNull(masks.stateMaskOf(type, reveals)).written(stored.deepCopy()),
                    "event read" to masks.event(type, "Changed", 1, stored.deepCopy(), reveals),
                    "event writer" to checkNotNull(masks.eventMaskOf(type, "Changed", reveals)).written(stored.deepCopy()),
                )
                answers.forEach { (answer, masked) ->
                    leftOut(stored, masked, "").assert().describedAs("$state, $answer, revealing $reveals").isEmpty()
                }
            }
        }
    }

    /** The paths of [stored] that [masked] lacks, or holds a value of another JSON kind at. */
    private fun leftOut(stored: JsonNode, masked: JsonNode?, path: String): List<String> = when {
        masked == null || masked.isMissingNode -> listOf(path)
        stored.nodeType != masked.nodeType -> listOf("$path (${stored.nodeType} answered ${masked.nodeType})")
        path in FOLDED_CONFIDENTIAL_CONTAINERS -> if (masked.isEmpty) emptyList() else listOf("$path (expected empty)")
        stored is ObjectNode -> stored.properties().flatMap { (name, value) ->
            leftOut(value, masked.get(name), "$path.$name")
        }
        stored is ArrayNode -> (0 until stored.size()).flatMap { leftOut(stored[it], masked.get(it), "$path[$it]") }
        else -> emptyList()
    }

    private companion object {
        /** Purely CONFIDENTIAL arrays/maps of `shop.plan` that intentionally fold to `[]`/`{}` (#8800). */
        val FOLDED_CONFIDENTIAL_CONTAINERS = setOf(
            ".boxes.box.items",
            ".boxes.other.items",
            ".boxes.nullable.items",
            ".boxes.sequence",
            ".containers.codes",
            ".containers.byName",
            ".containers.nested",
            ".containers.book.entries",
            ".containers.java.list",
            ".containers.java.array",
            ".containers.java.byName",
        )
    }
}
