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
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.QuerySchemaConflictException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode

/**
 * A recursive type whose values hold a `@Sensitive` value fails every masked path rather than answer that value raw
 * below the recursion, where no mask path reaches (#7400). The build refuses such a type, so the node meets it only in
 * a Manifest another build wrote: its own fails the read, the schema and the writer of that type; a schedule of a
 * command of such a type (a peer's contract, which the node reads only for a scheduled command's schema, or its own)
 * answers that command null, read and published, as one the node holds no schema of (#7711): no read fails, nor the
 * node. A recursive type of nothing sensitive reads as before. The defs are the
 * generator's own (`RecursiveSensitivesTest`'s snapshot, [ManifestFixtures.RECURSIVE_DEFS]), its `label` marked as
 * an older build would have left it.
 */
class RecursiveMasksTest {
    private fun tree(json: String): JsonNode = WowJson.mapper.readTree(json)

    /** The generator's recursive tree, its `label` marked sensitive. */
    @Suppress("UNCHECKED_CAST")
    private val sensitiveDefs: Map<String, Any?> = ManifestFixtures.RECURSIVE_DEFS.mapValues { (_, def) ->
        val schema = def as Map<String, Any?>
        val properties = schema.getValue("properties") as Map<String, Any?>
        val label = properties.getValue("label") as Map<String, Any?> +
            ("x-wow-sensitive" to mapOf("level" to "confidential"))
        schema + ("properties" to properties + ("label" to label))
    }

    /** The order of [defs]'s tree, with an event whose body is a tree. */
    private fun own(defs: Map<String, Any?>): Manifest {
        val manifest = ManifestFixtures.manifest(defs = defs, state = ManifestFixtures.RECURSIVE_STATE)
        return manifest.copyWith(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map {
                        it.copyWith(
                            events = listOf(
                                EventManifest("Grown", schema = Manifest.schemaRef(ManifestFixtures.RECURSIVE_STATE))
                            ),
                        )
                    },
                )
            },
        )
    }

    private val value = """{"label":"top","children":[{"label":"child","children":[]}],"next":{"label":"next","children":[]}}"""
    private val refused = "below the recursive reference [${ManifestFixtures.RECURSIVE_STATE}]"

    @Test
    fun `a recursive type of nothing sensitive is read as before, below the recursion as stored`() {
        val masks = PayloadMasks(own(ManifestFixtures.RECURSIVE_DEFS))
        masks.state(ManifestFixtures.ORDER, tree(value)).assert().isEqualTo(tree(value))
        // A writer's mask is a read's (#7827): there is one, for what the schema describes above the recursion.
        checkNotNull(masks.stateMaskOf(ManifestFixtures.ORDER, revealsDisplay = false)).written(tree(value))
            .assert().isEqualTo(tree(value))
    }

    @Test
    fun `one that holds a sensitive value fails every masked path of the node's own Manifest`() {
        val manifest = own(sensitiveDefs)
        val masks = PayloadMasks(manifest)
        listOf(
            { masks.state(ManifestFixtures.ORDER, tree(value)) },
            { masks.stateMaskOf(ManifestFixtures.ORDER, revealsDisplay = false) },
            { masks.event(ManifestFixtures.ORDER, "Grown", 1, tree(value)) },
            { masks.eventMaskOf(ManifestFixtures.ORDER, "Grown", revealsDisplay = false) },
            { ManifestQuerySchemaSource(manifest).declare(ManifestFixtures.ORDER) },
            { EventsQuerySchemas(manifest).declare(ManifestFixtures.ORDER) },
        ).forEach { path ->
            assertThrows<QuerySchemaConflictException> { path() }.message.assert().contains(refused)
        }
    }

    @Test
    fun `a peer's scheduled command of one is answered null in the schedules that hold it, never failing the node`() {
        val peer = Manifest(
            contexts = listOf(
                ContextManifest(
                    "peer",
                    aggregates = listOf(
                        AggregateManifest(
                            "tree",
                            state = StateManifest(Manifest.schemaRef(ManifestFixtures.RECURSIVE_STATE)),
                            commands = listOf(
                                CommandManifest("Grow", schema = Manifest.schemaRef(ManifestFixtures.RECURSIVE_STATE))
                            ),
                        ),
                    ),
                ),
            ),
            defs = sensitiveDefs,
        )
        // The node's own types build their masks, as its sinks and reads do when it starts.
        val masks = PayloadMasks(own(ManifestFixtures.RECURSIVE_DEFS), peers = listOf(peer))
        masks.state(ManifestFixtures.ORDER, tree(value)).assert().isEqualTo(tree(value))
        // A writer's mask is a read's (#7827): there is one, for what the schema describes above the recursion.
        checkNotNull(masks.stateMaskOf(ManifestFixtures.ORDER, revealsDisplay = false)).written(tree(value))
            .assert().isEqualTo(tree(value))
        val publish = checkNotNull(
            masks.eventMaskOf(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, revealsDisplay = false)
        )
        val schedule = """{"key":"k","commandType":"peer.tree.Grow","command":$value}"""
        // A command schema the read side cannot compile masks the command whole, as one it holds no schema of (#7711).
        val read = masks.event(ManifestFixtures.ORDER, Schedules.SCHEDULE_SET, 1, tree(schedule))
        read["command"].isNull.assert().isTrue()
        publish.written(tree(schedule))["command"].isNull.assert().isTrue()
    }
}
