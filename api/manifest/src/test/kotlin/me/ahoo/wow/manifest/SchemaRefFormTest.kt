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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The form the format holds a state's, a command's and an event's `schema` to: `#/$defs/<key>`. */
class SchemaRefFormTest {
    private fun read(tree: Map<*, *>): Manifest = ManifestTree.read(tree, ManifestTree.ReadMode.Strict)

    @Test
    fun `reading should refuse a state's, a command's or an event's schema that is no reference into $defs, naming it`() {
        // The format says each is #/$defs/<key>: a name, another document's pointer or a URL is no Manifest.
        val aggregate = AggregateManifest(
            "cart",
            state = StateManifest(Manifest.schemaRef("sample.Cart")),
            commands = listOf(CommandManifest("AddItem", schema = Manifest.schemaRef("sample.AddItem"))),
            events = listOf(EventManifest("ItemAdded", schema = Manifest.schemaRef("sample.ItemAdded"))),
        )
        val shop = ContextManifest("shop", aggregates = listOf(aggregate))
        mapOf(
            "aggregates[0].state.schema is not a schema reference (#/\$defs/<key>): sample.Cart" to
                shop.copyWith(aggregates = listOf(aggregate.copyWith(state = StateManifest("sample.Cart")))),
            "aggregates[0].commands[0].schema is not a schema reference (#/\$defs/<key>): #/definitions/AddItem" to
                shop.copyWith(
                    aggregates = listOf(
                        aggregate.copyWith(commands = listOf(CommandManifest("AddItem", schema = "#/definitions/AddItem"))),
                    ),
                ),
            "aggregates[0].events[0].schema is not a schema reference (#/\$defs/<key>): https://example.com/added.json" to
                shop.copyWith(
                    aggregates = listOf(
                        aggregate.copyWith(
                            events = listOf(EventManifest("ItemAdded", schema = "https://example.com/added.json")),
                        ),
                    ),
                ),
            "commands[0].schema is not a schema reference (#/\$defs/<key>): Nightly" to
                shop.copyWith(commands = listOf(CommandManifest("Nightly", schema = "Nightly", system = true))),
        ).forEach { (problem, context) ->
            val tree = ManifestTree.write(Manifest(contexts = listOf(context)))
            assertThrows<IllegalArgumentException> { read(tree) }
                .message.assert().isEqualTo("manifest.contexts[0].$problem")
        }
        read(ManifestTree.write(Manifest(contexts = listOf(shop)))).contexts.single().assert().isEqualTo(shop)
    }
}
