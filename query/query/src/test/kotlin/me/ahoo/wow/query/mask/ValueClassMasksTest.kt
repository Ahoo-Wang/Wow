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
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.query.schema.ManifestFixtures
import me.ahoo.wow.query.schema.ManifestQuerySchemaSource
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * The shapes in which a value class or a type parameter hid a `@Sensitive` value from the generator (#7503), and the
 * containers and declarations a value type reaches beyond a property of its own type (a container member, a map's
 * values, nested lists, a Java state's containers, an inherited or generic member's getter, a bean implementing
 * `Iterable`), as
 * `manifest-tools` now describes them (`ValueClassSensitivesTest`, whose snapshots [ManifestFixtures.VALUE_CLASS_DEFS]
 * and [ManifestFixtures.VALUE_CLASS_SAMPLES] copy), are masked on every path, as a plain property is: a state read (and
 * so a snapshot query, the history, a trace), the writer's masks of the published stream and of the state view cache,
 * an event's body, and the snapshot query's schema, whose masked fields the descriptor, the audit and the comparison
 * rules read. Before, none of them was marked: every one of these paths answered them raw.
 */
class ValueClassMasksTest {
    private val manifest: Manifest = ManifestFixtures.manifest(
        defs = ManifestFixtures.VALUE_CLASS_DEFS,
        state = ManifestFixtures.VALUE_CLASS_STATE,
    ).let { manifest ->
        manifest.copyWith(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = context.aggregates.map {
                        it.copyWith(
                            events = listOf(EventManifest("Changed", schema = Manifest.schemaRef(STATE))),
                        )
                    },
                )
            },
        )
    }
    private val type = ManifestFixtures.ORDER

    /** A state of every shape, as Wow's state JSON writes it: a tree of its own for each mask to change. */
    private fun sample(): JsonNode =
        WowJson.mapper.valueToTree(ManifestFixtures.VALUE_CLASS_SAMPLES[ManifestFixtures.VALUE_CLASS_STATE])

    private fun stars(text: String): String = "*".repeat(text.codePointCount(0, text.length))

    /**
     * [masked] with each CONFIDENTIAL scalar fully masked, each purely CONFIDENTIAL array/map folded to `[]`/`{}`,
     * each DISPLAY value masked unless [revealsDisplay], and the rest raw.
     */
    private fun assertMasked(masked: JsonNode, revealsDisplay: Boolean) {
        val raw = sample()
        CONFIDENTIAL.forEach { pointer ->
            masked.at(pointer).asString().assert().describedAs(pointer).isEqualTo(stars(raw.at(pointer).asString()))
        }
        FOLDED_ARRAYS.forEach { pointer ->
            val node = masked.at(pointer)
            node.isArray.assert().describedAs(pointer).isTrue()
            node.isEmpty.assert().describedAs(pointer).isTrue()
        }
        FOLDED_MAPS.forEach { pointer ->
            val node = masked.at(pointer)
            node.isObject.assert().describedAs(pointer).isTrue()
            node.isEmpty.assert().describedAs(pointer).isTrue()
        }
        DISPLAY.forEach { (pointer, mask) ->
            val expected = if (revealsDisplay) raw.at(pointer).asString() else mask ?: stars(raw.at(pointer).asString())
            masked.at(pointer).asString().assert().describedAs(pointer).isEqualTo(expected)
        }
        PLAIN.forEach { pointer -> masked.at(pointer).assert().describedAs(pointer).isEqualTo(raw.at(pointer)) }
    }

    @Test
    fun `each shape should be masked by a state read, the writers' masks and an event's body, as a plain property is`() {
        val masks = PayloadMasks(manifest)
        assertMasked(masks.state(type, sample()), revealsDisplay = false)
        assertMasked(masks.state(type, sample(), revealsDisplay = true), revealsDisplay = true)
        assertMasked(
            checkNotNull(masks.stateMaskOf(type, revealsDisplay = false)).written(sample()),
            revealsDisplay = false
        )
        assertMasked(
            checkNotNull(masks.stateMaskOf(type, revealsDisplay = true)).written(sample()),
            revealsDisplay = true
        )
        assertMasked(masks.event(type, "Changed", 1, sample()), revealsDisplay = false)
        assertMasked(masks.event(type, "Changed", 1, sample(), revealsDisplay = true), revealsDisplay = true)
        assertMasked(
            checkNotNull(masks.eventMaskOf(type, "Changed", revealsDisplay = false)).written(sample()),
            revealsDisplay = false,
        )
        assertMasked(
            checkNotNull(masks.eventMaskOf(type, "Changed", revealsDisplay = true)).written(sample()),
            revealsDisplay = true,
        )
    }

    @Test
    fun `each shape should be a masked field of the snapshot query, at its level`() = runTest {
        val schema = ManifestFixtures.schemaOf(ManifestQuerySchemaSource(manifest))
        schema.maskedFields.assert().containsExactlyInAnyOrder(
            "state.getters.getter",
            "state.getters.field",
            "state.model.phone",
            "state.base.phone",
            "state.cards.card",
            "state.cards.fieldCard",
            "state.cards.wrapped",
            "state.cards.iban",
            "state.boxes.box.items",
            "state.boxes.box.one",
            "state.boxes.other.items",
            "state.boxes.other.one",
            "state.boxes.nullable.items",
            "state.boxes.nullable.one",
            "state.boxes.sequence",
            "state.boxes.maybe",
            "state.containers.codes",
            "state.containers.byName.{key}",
            "state.containers.nested",
            "state.containers.numberCard",
            "state.containers.generic.phone",
            "state.containers.book.entries",
            "state.containers.java.list",
            "state.containers.java.array",
            "state.containers.java.byName.{key}",
            "state.containers.java.maybe",
            "state.containers.token",
        )
        schema.displayFields.assert().containsExactlyInAnyOrder(
            "state.getters.field",
            "state.base.phone",
            "state.cards.fieldCard",
            "state.containers.generic.phone",
        )
    }

    private companion object {
        const val STATE = ManifestFixtures.VALUE_CLASS_STATE

        /** Each CONFIDENTIAL scalar value of the sample, fully masked. */
        val CONFIDENTIAL = listOf(
            "/getters/getter",
            "/model/phone",
            "/cards/card",
            "/cards/wrapped",
            "/cards/iban",
            "/boxes/box/one",
            "/boxes/other/one",
            "/boxes/maybe",
            "/containers/numberCard",
            "/containers/java/maybe",
            "/containers/token",
        )

        /** Each purely CONFIDENTIAL array container of the sample, folded to `[]`. */
        val FOLDED_ARRAYS = listOf(
            "/boxes/box/items",
            "/boxes/other/items",
            "/boxes/nullable/items",
            "/boxes/sequence",
            "/containers/codes",
            "/containers/nested",
            "/containers/book/entries",
            "/containers/java/list",
            "/containers/java/array",
        )

        /** Each purely CONFIDENTIAL map container of the sample, folded to `{}`. */
        val FOLDED_MAPS = listOf(
            "/containers/byName",
            "/containers/java/byName",
        )

        /** Each DISPLAY value of the sample and its mask; null for a full one. */
        val DISPLAY = mapOf(
            "/getters/field" to "d-1******5678",
            "/base/phone" to null,
            "/cards/fieldCard" to null,
            "/containers/generic/phone" to null,
        )

        /** The values nothing marks, and the nulls of marked ones, answered as stored. */
        val PLAIN = listOf("/getters/described", "/model/name", "/boxes/nullable/one")
    }
}
