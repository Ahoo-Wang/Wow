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

package me.ahoo.wow.openapi

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.openapi.OpenApiFixtures.MANIFEST
import me.ahoo.wow.openapi.OpenApiFixtures.command
import me.ahoo.wow.openapi.OpenApiFixtures.schema
import org.junit.jupiter.api.Test

/** The commands the document shows ([PublicCommands]): an internal one is left out. */
class PublicCommandsTest {
    private val document = ManifestOpenApi.write(MANIFEST)

    @Test
    fun `an internal command should be left out, with the schemas only it reaches`() {
        val cart = MANIFEST.contexts.single().aggregates.first()
        val settle = command("Settle", Creation.NONE).copyWith(internal = true)
        val manifest = MANIFEST.copyWith(
            contexts = MANIFEST.contexts.map { context ->
                context.copyWith(
                    aggregates = listOf(cart.copyWith(commands = cart.commands + settle)) + context.aggregates.drop(1),
                    // A saga that derives the internal command refers to its schema too.
                    subscriptions = listOf(
                        SubscriptionManifest(
                            name = "Settling.onCartCreated",
                            kind = SubscriptionKind.SAGA,
                            source = SubscriptionSource("shop", listOf("cart")),
                            function = FunctionManifest(FunctionKind.SAGA, "shop", "Settling", "onCartCreated"),
                            derives = listOf(settle.schema),
                        ),
                    ),
                )
            },
            defs = MANIFEST.defs + mapOf(
                // The internal command's body, a type only it reaches, and one a public command reaches too.
                "sample.Settle" to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "receipt" to mapOf("\$ref" to Manifest.schemaRef("sample.Receipt")),
                        "item" to mapOf("\$ref" to Manifest.schemaRef("sample.Item")),
                    ),
                ),
                "sample.Receipt" to mapOf("type" to "object"),
            ),
        )
        val written = ManifestOpenApi.write(manifest)
        OpenApiChecks.check(written)
        @Suppress("UNCHECKED_CAST")
        val paths = written["paths"] as Map<String, Any?>
        paths.keys.assert().doesNotContain("/shop/cart/{id}/settle")
        @Suppress("UNCHECKED_CAST")
        val schemas = (written["components"] as Map<String, Any?>)["schemas"] as Map<String, Any?>
        schemas.keys.assert().doesNotContain("sample.Settle", "sample.Receipt").contains("sample.Item")
        // Without it, the document is the one of the Manifest without the command.
        written.assert().isEqualTo(document)
    }

    @Test
    fun `an internal command two aggregates take should be left out under its class's key too, which a saga names`() {
        val cart = MANIFEST.contexts.single().aggregates.first()
        fun settle(owner: String) = command("Settle", Creation.NONE)
            .copyWith(internal = true, schema = Manifest.schemaRef("$owner.Settle"))
        val body = mapOf("type" to "object", CLASS_KEYWORD to "sample.api.Settle")
        fun served(vararg routes: ServiceRouteManifest) = MANIFEST.copyWith(
            contexts = MANIFEST.contexts.map { context ->
                context.copyWith(
                    aggregates = listOf(
                        cart.copyWith(commands = cart.commands + settle("shop.cart")),
                        cart.copyWith(name = "basket", commands = listOf(settle("shop.basket"))),
                    ),
                    subscriptions = listOf(
                        SubscriptionManifest(
                            name = "Settling.onCartCreated",
                            kind = SubscriptionKind.SAGA,
                            source = SubscriptionSource("shop", listOf("cart")),
                            function = FunctionManifest(FunctionKind.SAGA, "shop", "Settling", "onCartCreated"),
                            derives = listOf(Manifest.schemaRef("shop.Settle")),
                        ),
                    ),
                    routes = routes.toList(),
                )
            },
            defs = MANIFEST.defs + listOf("shop.cart.Settle", "shop.basket.Settle", "shop.Settle").associateWith { body },
        )

        fun schemas(manifest: Manifest): Set<String> {
            val written = ManifestOpenApi.write(manifest)
            OpenApiChecks.check(written)
            @Suppress("UNCHECKED_CAST")
            return ((written["components"] as Map<String, Any?>)["schemas"] as Map<String, Any?>).keys
        }
        schemas(served()).assert().doesNotContain("shop.cart.Settle", "shop.basket.Settle", "shop.Settle")

        // A public route that answers the class refers to it, as any value does.
        val route = ServiceRouteManifest(
            name = "last-settled",
            route = RouteManifest("GET", "/shop/last-settled"),
            response = Manifest.refSchema("shop.Settle"),
        )
        schemas(served(route)).assert().doesNotContain("shop.cart.Settle", "shop.basket.Settle").contains("shop.Settle")
    }

    @Test
    fun `a public mounted command's transformsTo hides an internal target and keeps a cross-module target's schema`() {
        val cart = MANIFEST.contexts.single().aggregates.first()
        val settle = command("Settle", Creation.NONE).copyWith(internal = true)
        val externalRef = Manifest.schemaRef("other.External")
        val bridge = command("Bridge", Creation.NONE).copyWith(
            mounted = true,
            transformsTo = listOf("shop.cart.Settle", externalRef),
        )
        val manifest = MANIFEST.copyWith(
            contexts = MANIFEST.contexts.map { context ->
                context.copyWith(
                    aggregates = listOf(cart.copyWith(commands = cart.commands + settle + bridge)) +
                        context.aggregates.drop(1),
                )
            },
            defs = MANIFEST.defs + mapOf(
                // The internal command reaches the external schema too; the public mounted command must still hold it.
                "sample.Settle" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("external" to mapOf("\$ref" to externalRef)),
                ),
                "sample.Bridge" to mapOf("type" to "object"),
                "other.External" to mapOf("type" to "object"),
            ),
        )
        val public = PublicCommands.of(manifest)
        public.defs.keys.assert().doesNotContain("sample.Settle").contains("sample.Bridge", "other.External")
        public.danglingSchemaRefs.assert().isEqualTo(manifest.danglingSchemaRefs)
        val written = ManifestOpenApi.write(manifest)
        OpenApiChecks.check(written)
        @Suppress("UNCHECKED_CAST")
        val schemas = (written["components"] as Map<String, Any?>)["schemas"] as Map<String, Any?>
        schemas.keys.assert().doesNotContain("sample.Settle").contains("sample.Bridge", "other.External")

        // An unresolved internal command schema ref in transformsTo still keeps the internal schema hidden.
        val bySchema = manifest.copyWith(
            contexts = manifest.contexts.map { context ->
                context.copyWith(
                    aggregates = listOf(
                        cart.copyWith(
                            commands = cart.commands + settle + bridge.copyWith(
                                transformsTo = listOf(settle.schema, externalRef),
                            ),
                        ),
                    ) + context.aggregates.drop(1),
                )
            },
        )
        val writtenBySchema = ManifestOpenApi.write(bySchema)
        OpenApiChecks.check(writtenBySchema)
        @Suppress("UNCHECKED_CAST")
        val schemasBySchema = (writtenBySchema["components"] as Map<String, Any?>)["schemas"] as Map<String, Any?>
        schemasBySchema.keys.assert().doesNotContain("sample.Settle").contains("sample.Bridge", "other.External")
    }

    @Test
    fun `a value or bare string naming an internal schema neither leaks it nor hides an unrelated schema (#7798)`() {
        val cart = MANIFEST.contexts.single().aggregates.first()
        val settle = command("Settle", Creation.NONE).copyWith(internal = true)
        val manifest = MANIFEST.copyWith(
            contexts = MANIFEST.contexts.map { context ->
                context.copyWith(
                    aggregates = listOf(cart.copyWith(commands = cart.commands + settle)) + context.aggregates.drop(1),
                )
            },
            defs = MANIFEST.defs + mapOf(
                "sample.CreateCart" to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "kind" to mapOf("type" to "string", "const" to Manifest.schemaRef("sample.Receipt")),
                        "note" to mapOf("type" to "string", "examples" to listOf(Manifest.schemaRef("sample.Receipt"))),
                        "fallback" to mapOf("type" to "object", "default" to Manifest.refSchema("sample.Receipt")),
                    ),
                ),
                "sample.Settle" to mapOf(
                    "type" to "object",
                    "properties" to mapOf(
                        "receipt" to Manifest.refSchema("sample.Receipt"),
                        "mention" to mapOf("type" to "string", "const" to Manifest.schemaRef("sample.Keep")),
                    ),
                ),
                "sample.Receipt" to mapOf("type" to "object"),
                "sample.Keep" to mapOf("type" to "object"),
            ),
        )
        val public = PublicCommands.of(manifest)
        public.defs.keys.assert().doesNotContain("sample.Settle", "sample.Receipt").contains("sample.Keep")
    }
}
