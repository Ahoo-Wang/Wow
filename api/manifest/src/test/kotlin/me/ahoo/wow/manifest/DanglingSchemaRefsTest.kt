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
    private val missing = Manifest.schemaRef("Missing")
    private val ref = mapOf("\$ref" to missing)

    /** A fragment of one aggregate whose state's schema, held, is [state]. */
    private fun holding(state: Map<String, Any?>, context: ContextManifest = ContextManifest("shop")) = Manifest(
        contexts = listOf(
            context.copyWith(
                aggregates = listOf(AggregateManifest("cart", state = StateManifest(Manifest.schemaRef("Cart")))),
            ),
        ),
        defs = mapOf("Cart" to state),
    )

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

    @Test
    fun `a value that reads like a reference is none, whichever key of a schema holds it (#7697)`() {
        listOf(
            "const" to missing,
            "enum" to listOf("open", missing),
            "default" to missing,
            // A value shaped like a schema is a value still.
            "default" to ref,
            "examples" to listOf(missing, ref),
            "description" to missing,
            "title" to missing,
            "x-wow-note" to missing,
            "x-wow-alias" to listOf(ref),
            "dependentRequired" to mapOf("code" to listOf(missing)),
        ).filter { (key, value) ->
            val code = mapOf("type" to "string", key to value)
            holding(mapOf("type" to "object", "properties" to mapOf("code" to code))).danglingSchemaRefs.isNotEmpty()
        }.assert().isEmpty()
    }

    @Test
    fun `a reference keyword's reference without its schema dangles wherever a schema holds a schema`() {
        listOf(
            ref,
            mapOf("type" to "object", "properties" to mapOf("item" to ref)),
            mapOf("type" to "array", "items" to ref),
            mapOf("type" to "array", "prefixItems" to listOf(mapOf("type" to "string"), ref)),
            mapOf("anyOf" to listOf(mapOf("type" to "null"), ref)),
            mapOf("oneOf" to listOf(ref)),
            mapOf("allOf" to listOf(ref)),
            mapOf("not" to ref),
            mapOf("type" to "object", "additionalProperties" to ref),
            mapOf("type" to "object", "patternProperties" to mapOf("^a" to ref)),
            mapOf("if" to mapOf("type" to "object"), "then" to ref),
            mapOf("\$defs" to mapOf("Inner" to ref)),
            // A key no walk knows is read as a schema, as the mask walks read it.
            mapOf("x-vendor" to ref),
            mapOf("\$dynamicRef" to missing),
            mapOf("\$recursiveRef" to missing),
        ).filter { schema -> holding(schema).danglingSchemaRefs != listOf(missing) }.assert().isEmpty()
    }

    @Test
    fun `a property named like a keyword that holds values is a name, its schema's reference counted`() {
        listOf("default", "const", "enum", "examples", "description", "title", "x-wow-note", "\$ref").filter { name ->
            holding(mapOf("type" to "object", "properties" to mapOf(name to ref))).danglingSchemaRefs != listOf(missing)
        }.assert().isEmpty()
    }

    @Test
    fun `a service route's inline schemas and a mounted command's transformsTo by class are read for references`() {
        val kind = RouteParameterManifest(
            "kind",
            RouteParameterManifest.Location.QUERY,
            mapOf("\$ref" to Manifest.schemaRef("Kind")),
        )
        val status = RouteParameterManifest(
            "status",
            RouteParameterManifest.Location.QUERY,
            mapOf("type" to "string", "enum" to listOf(missing)),
        )
        val audit = ServiceRouteManifest(
            "audit",
            RouteManifest("POST", "/shop/audit"),
            parameters = listOf(kind, status),
            request = mapOf("type" to "object", "properties" to mapOf("by" to Manifest.refSchema("By"))),
            response = Manifest.arraySchema(Manifest.refSchema("Line")),
            description = missing,
        )
        val import = CommandManifest(
            "Import",
            schema = Manifest.schemaRef("Import"),
            mounted = true,
            transformsTo = listOf("shop.cart.Add", Manifest.schemaRef("Elsewhere")),
            description = missing,
        )
        val context = ContextManifest("shop", description = missing, routes = listOf(audit))
        val manifest = holding(mapOf("type" to "object"), context).let { manifest ->
            manifest.copyWith(
                contexts = manifest.contexts.map { shop ->
                    shop.copyWith(aggregates = shop.aggregates.map { it.copyWith(commands = listOf(import)) })
                },
                defs = manifest.defs + ("Import" to mapOf("type" to "object")),
            )
        }
        // A description of the Manifest is a value too, and so is a parameter's enum member.
        manifest.danglingSchemaRefs.assert().containsExactly(
            Manifest.schemaRef("By"),
            Manifest.schemaRef("Elsewhere"),
            Manifest.schemaRef("Kind"),
            Manifest.schemaRef("Line"),
        )
    }
}
