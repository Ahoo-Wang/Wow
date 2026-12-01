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

/** The references of a document whose schema it does not hold, anywhere in it (#7294, #7675). */
class DanglingSchemaRefsTest {
    @Test
    fun `a reference without its schema is dangling wherever it is, a schema's own ref included, each once`() {
        val item = mapOf("\$ref" to "#/\$defs/Item")
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "cart",
                            state = StateManifest(Manifest.schemaRef("Cart")),
                            commands = listOf(CommandManifest("Add", schema = Manifest.schemaRef("Add"))),
                        ),
                    ),
                ),
            ),
            // The state's schema is held; two of its properties refer to a definition the document lacks.
            defs = mapOf("Cart" to mapOf("type" to "object", "properties" to mapOf("item" to item, "other" to item))),
        )
        manifest.danglingSchemaRefs.assert().containsExactly("#/\$defs/Add", "#/\$defs/Item")
        // The contexts' part of it: what the service Manifest's merge refuses.
        manifest.unresolvedSchemaRefs.assert().containsExactly("#/\$defs/Add")
        manifest.copyWith(defs = manifest.defs + mapOf("Add" to mapOf("type" to "object"), "Item" to item))
            .danglingSchemaRefs.assert().isEmpty()
    }
}
