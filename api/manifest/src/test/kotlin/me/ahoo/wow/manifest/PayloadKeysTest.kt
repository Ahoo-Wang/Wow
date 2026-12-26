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

/** Verifies [PayloadKeys.aligned] aligns equivalent route-only definitions and parameterized keys onto payload keys. */
class PayloadKeysTest {
    private val cartSchema = mapOf(
        "type" to "object",
        CLASS_KEYWORD to "com.example.shop.CartState",
        "properties" to mapOf("id" to mapOf("type" to "string")),
    )

    private val domainFragment = ManifestFragment(
        "domain",
        Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "cart",
                            state = StateManifest(schema = Manifest.schemaRef("shop.cart")),
                        ),
                    ),
                ),
            ),
            defs = mapOf("shop.cart" to cartSchema),
        ),
    )

    @Test
    fun `aligns equivalent state definition and parameterized wrapper keys in route-only fragment`() {
        val routeFragment = ManifestFragment(
            "routes",
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        name = "shop",
                        routes = listOf(
                            ServiceRouteManifest(
                                name = "listCarts",
                                route = RouteManifest(method = "GET", path = "/carts"),
                                response = mapOf("\$ref" to Manifest.schemaRef("shop.Page(shop.CartState)")),
                            ),
                        ),
                    ),
                ),
                defs = mapOf(
                    "shop.CartState" to cartSchema,
                    "shop.Page(shop.CartState)" to mapOf(
                        "type" to "object",
                        "properties" to mapOf(
                            "items" to mapOf(
                                "type" to "array",
                                "items" to mapOf("\$ref" to Manifest.schemaRef("shop.CartState")),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val aligned = PayloadKeys.aligned(listOf(domainFragment, routeFragment))[1].manifest
        aligned.defs.keys.assert().containsExactlyInAnyOrder("shop.cart", "shop.Page(shop.cart)")
        aligned.contexts.single().routes.single().response.assert()
            .isEqualTo(mapOf("\$ref" to Manifest.schemaRef("shop.Page(shop.cart)")))
    }

    @Test
    fun `leaves definitions untouched when schema differs or lacks class`() {
        val originalDefs = mapOf(
            "shop.CartState" to mapOf(
                "type" to "object",
                CLASS_KEYWORD to "com.example.shop.CartState",
                "properties" to mapOf("other" to mapOf("type" to "integer")),
            ),
            "shop.NoClass" to mapOf("type" to "object"),
        )
        val routeFragment = ManifestFragment(
            "routes",
            Manifest(
                contexts = listOf(ContextManifest(name = "shop")),
                defs = originalDefs,
            ),
        )
        val aligned = PayloadKeys.aligned(listOf(domainFragment, routeFragment))[1].manifest
        aligned.defs.assert().isEqualTo(originalDefs)
    }

    @Test
    fun `does not overwrite when target key already exists in fragment`() {
        val existingCart = mapOf(
            "type" to "object",
            CLASS_KEYWORD to "com.example.shop.OtherCart",
            "properties" to mapOf("sku" to mapOf("type" to "string")),
        )
        val originalDefs = linkedMapOf<String, Any?>(
            "shop.cart" to existingCart,
            "shop.CartState" to cartSchema,
        )
        val routeFragment = ManifestFragment(
            "routes",
            Manifest(
                contexts = listOf(ContextManifest(name = "shop")),
                defs = originalDefs,
            ),
        )
        val aligned = PayloadKeys.aligned(listOf(domainFragment, routeFragment))[1].manifest
        aligned.defs.assert().isEqualTo(originalDefs)
    }
}
