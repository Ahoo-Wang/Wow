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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.query.schema.QuerySchemaConflictException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.JsonNode

/**
 * A sealed type of `include = WRAPPER_ARRAY` (`[type id, value]`, its schema `prefixItems`) and one of
 * `include = WRAPPER_OBJECT` (`{type id: value}`) are masked on every path, as `manifest-tools` describes them
 * (`WrapperIncludesTest`, whose snapshots [ManifestFixtures.WRAPPER_ARRAY_DEFS] and
 * [ManifestFixtures.WRAPPER_OBJECT_DEFS] copy): a state read, the writer's mask of a published stream and of the state
 * view cache, an event's body, and the snapshot query's schema, whose masked fields the descriptor, the audit and the
 * comparison rules read (#7401). The reader read only a map-valued `items`, so a `WRAPPER_ARRAY` value's items were
 * unknown, answered and published raw.
 */
class WrapperIncludeMasksTest {
    private fun tree(json: String): JsonNode = WowJson.mapper.readTree(json)

    /** A Manifest of [state] among [defs], with an event whose body is that state. */
    private fun manifest(defs: Map<String, Any?>, state: String): Manifest {
        val manifest = ManifestFixtures.manifest(defs = defs, state = state)
        return manifest.copyWith(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map {
                        it.copyWith(events = listOf(EventManifest("Drawn", schema = Manifest.schemaRef(state))))
                    },
                )
            },
        )
    }

    private val arrays = manifest(ManifestFixtures.WRAPPER_ARRAY_DEFS, ManifestFixtures.WRAPPER_ARRAY_STATE)
    private val objects = manifest(ManifestFixtures.WRAPPER_OBJECT_DEFS, ManifestFixtures.WRAPPER_OBJECT_STATE)

    private val pin = """["ArrayShape${'$'}Pin",{"code":"1234"}]"""
    private val note = """["ArrayShape${'$'}Note",{"text":"t"}]"""
    private val arrayState = """{"main":$pin,"shapes":[$note,$pin]}"""
    private val objectState = """{"main":{"pin":{"code":"1234"}},"shapes":[{"note":{"text":"t"}},{"pin":{"code":"5678"}}]}"""

    /** [masked], a WRAPPER_ARRAY state, with each code masked and the rest as stored. */
    private fun assertArraysMasked(masked: JsonNode) {
        for (value in listOf(masked["main"], masked["shapes"][1])) {
            value[0].asString().assert().isEqualTo("ArrayShape\$Pin")
            value[1]["code"].asString().assert().isNotEqualTo("1234")
        }
        masked["shapes"][0].assert().isEqualTo(tree(note))
    }

    @Test
    fun `a WRAPPER_ARRAY value's sensitive leaf is masked on a state read, the writer's mask and an event's body`() {
        val masks = PayloadMasks(arrays)
        assertArraysMasked(masks.state(ManifestFixtures.ORDER, tree(arrayState)))
        val writer = checkNotNull(masks.stateMaskOf(ManifestFixtures.ORDER, revealsDisplay = false))
        assertArraysMasked(writer.written(tree(arrayState)))
        assertArraysMasked(masks.event(ManifestFixtures.ORDER, "Drawn", 1, tree(arrayState)))
        assertArraysMasked(
            checkNotNull(
                masks.eventMaskOf(ManifestFixtures.ORDER, "Drawn", revealsDisplay = false)
            ).written(tree(arrayState)),
        )
    }

    @Test
    fun `a WRAPPER_ARRAY value's sensitive leaf is a masked field of the snapshot query, protected and incomparable`() =
        runTest {
            val schema = ManifestFixtures.schemaOf(ManifestQuerySchemaSource(arrays))
            schema.maskedFields.assert().containsExactlyInAnyOrder("state.main.code", "state.shapes.code")
            schema.hasIncomparableFields.assert().isTrue()
            for (path in listOf("state.main.code", "state.shapes.code", "state.main", "state.shapes")) {
                checkNotNull(schema.field(QueryField(path))).protection.assert().describedAs(path)
                    .isEqualTo(SensitivityLevel.CONFIDENTIAL)
            }
        }

    @Test
    fun `a WRAPPER_OBJECT value's sensitive leaf under a type id a query path takes is masked on every path`() = runTest {
        val masks = PayloadMasks(objects)
        for (masked in listOf(
            masks.state(ManifestFixtures.ORDER, tree(objectState)),
            checkNotNull(masks.stateMaskOf(ManifestFixtures.ORDER, revealsDisplay = false)).written(tree(objectState)),
            masks.event(ManifestFixtures.ORDER, "Drawn", 1, tree(objectState)),
        )) {
            masked["main"]["pin"]["code"].asString().assert().isNotEqualTo("1234")
            masked["shapes"][1]["pin"]["code"].asString().assert().isNotEqualTo("5678")
            masked["shapes"][0].assert().isEqualTo(tree("""{"note":{"text":"t"}}"""))
        }
        val schema = ManifestFixtures.schemaOf(ManifestQuerySchemaSource(objects))
        schema.maskedFields.assert().containsExactlyInAnyOrder("state.main.pin.code", "state.shapes.pin.code")
    }

    @Test
    fun `a tuple whose schema names no type is read as an array, its sensitive position masked`() {
        val sensitive = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
        val pair = mapOf("prefixItems" to listOf(mapOf("type" to "integer"), sensitive))
        val masks = PayloadMasks(ManifestFixtures.stateManifest(mapOf("pair" to pair)))
        val masked = masks.state(ManifestFixtures.ORDER, tree("""{"pair":[7,"secret"]}"""))
        masked["pair"][0].asInt().assert().isEqualTo(7)
        masked["pair"][1].asString().assert().isNotEqualTo("secret")
    }

    /**
     * What a model the build now refuses did before (#7401): the generator's `WRAPPER_OBJECT` schema, its type ids those
     * of the nested classes Jackson names by default (`NamedObjectShape$Pin`, as `ObjectShape$Pin` in
     * `WrapperIncludesTest`), failed every masked path at its first use: a state read, the writer's mask (the transport
     * sink's and the state view cache's, built when the sink is), an event's body and the snapshot query's schema
     * (compiled at the node's start where a backend serves snapshot queries). No such model served a masked read.
     */
    @Test
    fun `a sensitive value under a type id no query path takes failed every masked path, which the build now refuses`() {
        val text = WowJson.mapper.writeValueAsString(ManifestFixtures.WRAPPER_OBJECT_DEFS)
            .replace("\"pin\"", "\"NamedObjectShape${'$'}Pin\"").replace("\"note\"", "\"NamedObjectShape${'$'}Note\"")

        @Suppress("UNCHECKED_CAST")
        val defs = WowJson.mapper.readValue(text, Map::class.java) as Map<String, Any?>
        val nested = manifest(defs, ManifestFixtures.WRAPPER_OBJECT_STATE)
        val state = tree("""{"main":{"NamedObjectShape${'$'}Pin":{"code":"1234"}},"shapes":[]}""")
        val masks = PayloadMasks(nested)
        val refused = "Masked query schema property is not a valid QueryField"
        listOf(
            { masks.state(ManifestFixtures.ORDER, state.deepCopy()) },
            { masks.stateMaskOf(ManifestFixtures.ORDER, revealsDisplay = false) },
            { masks.event(ManifestFixtures.ORDER, "Drawn", 1, state.deepCopy()) },
            { ManifestQuerySchemaSource(nested).declare(ManifestFixtures.ORDER) },
        ).forEach { path ->
            assertThrows<QuerySchemaConflictException> { path() }.message.assert().contains(refused, "NamedObjectShape")
        }
    }
}
