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
import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.refSchema
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.ManifestAssembly
import me.ahoo.wow.manifest.ManifestConflictException
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.RouteParameterManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.compat.SchemaReferences
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A service whose context is written by two modules, the domain's and the server's that holds the handlers of its
 * service routes: the server module sees neither that a class is an aggregate's state, a command or an event, nor the
 * words the domain's entry gives it, and the service's Manifest holds one definition of it all the same.
 */
class PayloadsAcrossModulesTest {
    data class Item(val sku: String, val gift: Boolean)

    /** A state that holds itself. */
    class CartState(val id: String) {
        var item: Item = Item("", false)
        var previous: CartState? = null
    }

    data class AddItem(val item: Item)

    data class ItemAdded(val item: Item)

    data class Close(val reason: String)

    /** What only the server's routes hold, a state's class and a command's within. */
    data class CartReply(val cart: CartState, val next: AddItem, val spare: Item, val gift: Item?)

    data class Page<T>(val items: List<T>)

    /** Pages of a state, which a parameterized key names by the state's own. */
    data class CartPages(
        val first: Page<CartState>,
        val last: Page<CartState>,
        val cart: CartState,
        val other: CartState?,
    )

    object Billing {
        @Name("Money")
        data class Amount(val units: Long, val scale: Int)

        data class Charge(val net: Amount, val tax: Amount)
    }

    @Name("Money")
    data class Price(val cents: Long)

    data class Receipt(val net: Price, val tax: Price)

    private fun command(name: String, type: Class<*>) =
        CommandManifest(name, schema = schemaRef(type.name), description = "$name, as the domain's entry says.")

    private fun aggregate(
        name: String,
        state: Class<*> = CartState::class.java,
        commands: List<CommandManifest> = listOf(command("AddItem", AddItem::class.java)),
    ) = AggregateManifest(
        name = name,
        state = StateManifest(schemaRef(state.name)),
        commands = commands,
        events = listOf(EventManifest("ItemAdded", schema = schemaRef(ItemAdded::class.java.name))),
    )

    private fun complete(context: ContextManifest): Manifest =
        SchemaIntrospector(javaClass.classLoader).complete(Manifest(contexts = listOf(context)))
            .also { SchemaReferences.check(it, "a fragment of ${context.name}") }

    private fun domain(vararg aggregates: AggregateManifest) =
        complete(ContextManifest("shop", aggregates = aggregates.toList()))

    private fun server(vararg routes: ServiceRouteManifest) =
        complete(ContextManifest("shop", routes = routes.toList()))

    private fun route(
        name: String,
        response: Class<*>,
        request: Class<*>? = null,
        parameters: List<RouteParameterManifest> = emptyList(),
    ) = ServiceRouteManifest(
        name = name,
        route = RouteManifest("POST", "/shop/$name"),
        request = request?.let { refSchema(it.name) },
        response = refSchema(response.name),
        parameters = parameters,
    )

    /** The service's Manifest, the same whichever fragment comes first. */
    private fun service(vararg fragments: Manifest, contracts: List<Manifest> = emptyList()): Manifest {
        val sources = fragments.mapIndexed { at, fragment -> ManifestFragment("module-$at", fragment) }
        fun assembled(ordered: List<ManifestFragment>) = ManifestAssembly.assemble(
            ordered,
            ServiceInfo("shop-service"),
            contracts,
            emptyMap(),
        ) { null }
        return assembled(sources).also {
            assembled(sources.reversed()).assert().isEqualTo(it)
            it.danglingSchemaRefs.assert().isEmpty()
        }
    }

    private fun Manifest.keysOf(type: Class<*>): List<String> =
        defs.filterValues { (it as? Map<*, *>)?.get(CLASS_KEYWORD) == type.name }.keys.toList()

    private fun Manifest.wordsOf(key: String): Any? = (defs.getValue(key) as Map<*, *>)["description"]

    private fun Manifest.route(name: String): ServiceRouteManifest =
        contexts.single { it.name == "shop" }.routes.single { it.name == name }

    @Test
    fun `a state, a command and an event a server module's routes hold are the domain's definitions`() {
        val merged = service(
            domain(aggregate("cart")),
            server(
                route("show", CartState::class.java, request = AddItem::class.java),
                route("last", ItemAdded::class.java),
                route("reply", CartReply::class.java),
            ),
        )
        merged.keysOf(CartState::class.java).assert().containsExactly("shop.cart")
        merged.keysOf(AddItem::class.java).assert().containsExactly("shop.cart.AddItem")
        merged.keysOf(ItemAdded::class.java).assert().containsExactly("shop.cart.ItemAdded")
        merged.route("show").response.assert().isEqualTo(refSchema("shop.cart"))
        merged.route("show").request.assert().isEqualTo(refSchema("shop.cart.AddItem"))
        merged.route("last").response.assert().isEqualTo(refSchema("shop.cart.ItemAdded"))
        val reply = merged.defs.getValue("shop.PayloadsAcrossModulesTest.CartReply") as Map<*, *>
        (reply["properties"] as Map<*, *>)["cart"].assert().isEqualTo(refSchema("shop.cart"))
        // The domain's entry describes the command, which the server module does not see.
        merged.wordsOf("shop.cart.AddItem").assert().isEqualTo("AddItem, as the domain's entry says.")
    }

    @Test
    fun `a value both modules describe, a described command within, is one definition`() {
        val merged = service(
            complete(
                ContextManifest(
                    "shop",
                    aggregates = listOf(aggregate("cart")),
                    routes = listOf(route("reply", CartReply::class.java)),
                ),
            ),
            server(route("again", CartReply::class.java)),
        )
        merged.keysOf(CartReply::class.java).assert().hasSize(1)
        merged.wordsOf("shop.cart.AddItem").assert().isEqualTo("AddItem, as the domain's entry says.")
    }

    @Test
    fun `a parameterized class of a state is one definition too`() {
        val pages = route("pages", CartPages::class.java)
        val both = complete(ContextManifest("shop", aggregates = listOf(aggregate("cart")), routes = listOf(pages)))
        val merged = service(domain(aggregate("cart")), server(pages))
        merged.defs.keys.filter { '(' in it }.assert().containsExactly("shop.PayloadsAcrossModulesTest.Page(shop.cart)")
        merged.defs.keys.assert().isEqualTo(both.defs.keys)
        merged.route("pages").assert().isEqualTo(both.route("pages"))
    }

    @Test
    fun `a class several aggregates take keeps its own key beside theirs`() {
        val close = listOf(command("Close", Close::class.java))
        val merged = service(
            domain(aggregate("cart", commands = close), aggregate("order", commands = close)),
            server(route("close", Item::class.java, request = Close::class.java)),
        )
        merged.keysOf(Close::class.java).assert()
            .containsExactlyInAnyOrder("shop.cart.Close", "shop.order.Close", "shop.PayloadsAcrossModulesTest.Close")
        merged.route("close").request.assert().isEqualTo(refSchema("shop.PayloadsAcrossModulesTest.Close"))
    }

    @Test
    fun `a definition that says something else than the domain's keeps its key`() {
        val server = server(route("show", CartState::class.java))
        val key = "shop.PayloadsAcrossModulesTest.CartState"
        val other = server.copyWith(
            defs = server.defs + (key to (server.defs.getValue(key) as Map<*, *>) + ("maxProperties" to 1)),
        )
        val merged = service(domain(aggregate("cart")), other)
        merged.keysOf(CartState::class.java).assert().containsExactlyInAnyOrder("shop.cart", key)
        merged.route("show").response.assert().isEqualTo(refSchema(key))
    }

    @Test
    fun `a class named as an aggregate's state in the server module is refused, not taken for the state`() {
        val server = server(route("show", CartState::class.java), route("reply", CartReply::class.java))
        val clashing = server.copyWith(
            defs = server.defs + ("shop.cart" to mapOf("type" to "object", CLASS_KEYWORD to "other.cart")),
        )
        assertThrows<ManifestConflictException> { service(domain(aggregate("cart")), clashing) }.message.assert()
            .contains("schema shop.cart is", CartState::class.java.name, "other.cart", "@Name")
    }

    /** The contract of the context that takes [Billing.Charge]. */
    private val billing = complete(
        ContextManifest(
            "billing",
            aggregates = listOf(
                AggregateManifest(
                    name = "invoice",
                    state = StateManifest(schemaRef(Item::class.java.name)),
                    commands = listOf(CommandManifest("Charge", schema = schemaRef(Billing.Charge::class.java.name))),
                ),
            ),
        ),
    )

    private val charging = complete(
        ContextManifest(
            "shop",
            aggregates = listOf(aggregate("cart")),
            subscriptions = listOf(
                SubscriptionManifest(
                    name = "ChargeSaga.onItemAdded",
                    kind = SubscriptionKind.SAGA,
                    source = SubscriptionSource("shop", listOf("cart")),
                    function = FunctionManifest(FunctionKind.SAGA, "shop", "ChargeSaga", "onItemAdded"),
                    derives = listOf(schemaRef(Billing.Charge::class.java.name)),
                ),
            ),
        ),
    )

    @Test
    fun `what only another context's command reaches takes no name from the context's other module`() {
        charging.keysOf(Billing.Amount::class.java).assert().containsExactly("shop.Money")
        val receipts = server(route("receipt", Receipt::class.java))
        val merged = service(charging, receipts, contracts = listOf(billing))
        merged.keysOf(Price::class.java).assert().containsExactly("shop.Money")
        merged.keysOf(Billing.Amount::class.java).assert().isEmpty()
        merged.contexts.single().subscriptions.single().derives.assert().containsExactly("billing.invoice.Charge")

        // No contract names the command, so its definition stays, and the two would have one key.
        assertThrows<ManifestConflictException> { service(charging, receipts) }.message.assert()
            .contains("shop.Money", Billing.Amount::class.java.name, Price::class.java.name, "@Name")
    }
}
