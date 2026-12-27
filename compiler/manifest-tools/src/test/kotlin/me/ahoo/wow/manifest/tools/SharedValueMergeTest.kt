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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ManifestMerger
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test

/**
 * End-to-end regression test for #8433: two fragments completed independently by [SchemaIntrospector] share a value
 * type (`Address`) whose nested value types (`Money`, `Money?`, `Status`, `Status?`) are inlined in one fragment
 * (single use) and `$ref`'d in the other (multiple uses). Merging them must succeed in either order with no dangling
 * references.
 */
class SharedValueMergeTest {
    @Description("Monetary value")
    data class Money(val amount: Long, val currency: String)

    @Description("Insurance coverage")
    data class Insurance(val provider: String, val limit: Long)

    @Description("Verification status")
    enum class Status { VERIFIED, PENDING }

    @Description("Service tier")
    enum class Tier { STANDARD, EXPRESS }

    data class Address(
        val city: String,
        @Description("Shipping fee") val fee: Money,
        @Description("Optional insurance") val insurance: Insurance?,
        @Description("Address status") val status: Status,
        @Description("Optional service tier") val tier: Tier?,
    )

    class CartState {
        var id: String = ""
        var shipping: Address? = null
    }

    data class SetShipping(val address: Address)

    class OrderState {
        var id: String = ""
        var billing: Address? = null
    }

    data class QuoteResponse(
        val address: Address,
        val total: Money,
        val coverage: Insurance?,
        val status: Status,
        val tier: Tier?,
    )

    private fun domainFragment(): Manifest = SchemaIntrospector(javaClass.classLoader).complete(
        Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "cart",
                            state = StateManifest(Manifest.schemaRef(CartState::class.java.name)),
                            commands = listOf(
                                CommandManifest(
                                    "SetShipping",
                                    schema = Manifest.schemaRef(SetShipping::class.java.name),
                                ),
                            ),
                        ),
                        AggregateManifest(
                            name = "order",
                            state = StateManifest(Manifest.schemaRef(OrderState::class.java.name)),
                        ),
                    ),
                ),
            ),
        ),
    )

    private fun serverFragment(): Manifest = SchemaIntrospector(javaClass.classLoader).complete(
        Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    routes = listOf(
                        ServiceRouteManifest(
                            name = "quote",
                            route = RouteManifest("POST", "/shop/quotes/estimate"),
                            request = Manifest.refSchema(Address::class.java.name),
                            response = Manifest.refSchema(QuoteResponse::class.java.name),
                        ),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `completing two fragments with shared value types defines nested types identically and merges cleanly`() {
        val domain = domainFragment()
        val server = serverFragment()
        val nestedKeys = listOf("$KEY.Money", "$KEY.Insurance", "$KEY.Status", "$KEY.Tier")

        // Under canonical definitions (#10484), both fragments factor nested types into $defs identically.
        domain.defs.keys.assert().contains("$KEY.Address", *nestedKeys.toTypedArray())
        server.defs.keys.assert().contains("$KEY.Address", *nestedKeys.toTypedArray())
        domain.defs["$KEY.Address"].assert().isEqualTo(server.defs["$KEY.Address"])

        val mergedAB = ManifestMerger.merge(
            listOf(
                ManifestFragment(":shop-domain", domain),
                ManifestFragment(":shop-server", server),
            ),
        )
        val mergedBA = ManifestMerger.merge(
            listOf(
                ManifestFragment(":shop-server", server),
                ManifestFragment(":shop-domain", domain),
            ),
        )

        mergedAB.assert().isEqualTo(mergedBA)
        mergedAB.defs["$KEY.Address"].assert().isEqualTo(server.defs["$KEY.Address"])
        mergedAB.defs.keys.assert().contains("$KEY.Address", *nestedKeys.toTypedArray())
        mergedAB.danglingSchemaRefs.assert().isEmpty()
    }

    /** A class of containers of itself, one with words of its own and one it computes. */
    data class Category(
        val name: String,
        @Description("The categories within") val children: List<Category>,
    ) {
        val leaves: List<Category> get() = children
    }

    class ShelfState {
        var id: String = ""
        var roots: List<Category> = emptyList()
        var byName: Map<String, Category> = emptyMap()
    }

    @Test
    fun `two fragments that first meet a recursive class in a list and alone define it alike and merge`() {
        val domain = SchemaIntrospector(javaClass.classLoader).complete(
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        name = "shop",
                        aggregates = listOf(
                            AggregateManifest(
                                name = "shelf",
                                state = StateManifest(Manifest.schemaRef(ShelfState::class.java.name)),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val server = SchemaIntrospector(javaClass.classLoader).complete(
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        name = "shop",
                        routes = listOf(
                            ServiceRouteManifest(
                                name = "root",
                                route = RouteManifest("GET", "/shop/categories/root"),
                                response = Manifest.refSchema(Category::class.java.name),
                            ),
                        ),
                    ),
                ),
            ),
        )
        domain.defs.getValue("$KEY.Category").assert().isEqualTo(server.defs["$KEY.Category"])
        val fragments = listOf(ManifestFragment(":shop-domain", domain), ManifestFragment(":shop-server", server))
        val merged = ManifestMerger.merge(fragments)
        merged.assert().isEqualTo(ManifestMerger.merge(fragments.reversed()))
        merged.defs["$KEY.Category"].assert().isEqualTo(server.defs["$KEY.Category"])
        merged.danglingSchemaRefs.assert().isEmpty()
    }

    private companion object {
        /** What precedes a class of this file in its key. */
        const val KEY = "shop.SharedValueMergeTest"
    }
}
