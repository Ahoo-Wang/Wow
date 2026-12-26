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
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.result.FunctionKind
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PeerContractsTest {
    private val mounted = CommandManifest("Import", schema = Manifest.schemaRef("sample.Import"), mounted = true)

    /** The sample fragment with a mounted command, a scheduled saga and schemas referenced or not. */
    private fun fragment(context: String = "shop"): Manifest {
        val cart = Manifests.cart(context).let { it.copyWith(commands = it.commands + mounted) }
        val fragment = Manifests.fragment(
            context,
            listOf(cart),
            defs = mapOf(
                "sample.CartState" to mapOf(
                    "type" to "object",
                    CLASS_KEYWORD to "sample.CartState",
                    "\$defs" to mapOf("x" to Manifest.refSchema("sample.Item")),
                ),
                "sample.Item" to mapOf("type" to "object", CLASS_KEYWORD to "sample.Item"),
                "sample.CreateCart" to mapOf("type" to "object", CLASS_KEYWORD to "sample.CreateCart"),
                "sample.AddItem" to mapOf("type" to "object", CLASS_KEYWORD to "sample.AddItem"),
                "sample.CartCreated" to mapOf("type" to "object", CLASS_KEYWORD to "sample.CartCreated"),
                "sample.ItemAdded" to mapOf("type" to "object", CLASS_KEYWORD to "sample.ItemAdded"),
                "sample.Import" to mapOf("type" to "object", CLASS_KEYWORD to "sample.Import"),
                "sample.Unreferenced" to mapOf("type" to "object", CLASS_KEYWORD to "sample.Unreferenced"),
            ),
        )
        val scheduled = SubscriptionManifest(
            name = "Expiry.onSchedule",
            kind = SubscriptionKind.SAGA,
            source = SubscriptionSource(),
            function = FunctionManifest(FunctionKind.SAGA, context, "Expiry", "onSchedule"),
            schedules = listOf("$context.cart.PutItem"),
            retry = RetryManifest(maxAttempts = 3),
            job = JobManifest("expiry", "0 0 * * * *"),
            start = SubscriptionStart.END,
        )
        val shop = fragment.contexts.single()
        return fragment.copyWith(
            contexts =
            listOf(
                ContextManifest(
                    shop.name,
                    shop.description,
                    shop.aggregates,
                    shop.subscriptions + scheduled,
                    shop.published,
                    shop.errors,
                ),
            ),
        )
    }

    @Test
    fun `the contract should keep what a peer reads and leave out the rest`() {
        val contract = PeerContracts.contractOf(listOf(fragment()))
        contract.service.assert().isNull()
        val context = contract.contexts.single()
        context.name.assert().isEqualTo("shop")
        context.published.map { it.aggregate }.assert().containsExactly("cart")
        context.errors.map { it.code }.assert().containsExactly("cart.empty")
        val cart = context.aggregates.single()
        // The domain commands and the system commands, each with the routes a peer's client sends it to.
        cart.commands.map { it.name }.assert().containsExactly(
            "CreateCart",
            "PutItem",
            *Manifests.LIFECYCLE.toTypedArray()
        )
        cart.commands.all { it.routes.isNotEmpty() }.assert().isTrue()
        cart.commands.first().produces.assert().containsExactly("CartCreated")
        cart.commands[1].aliases.assert().containsExactly("AddItem")
        cart.events.map { it.revision }.assert().containsExactly(1, 2)
        // The query models a peer reads, without their routes; and who the aggregate belongs to.
        cart.queries.map { it.model }.assert().containsExactly(QueryRoutes.SNAPSHOT, QueryRoutes.EVENTS)
        cart.queries.flatMap { it.routes }.assert().isEmpty()
        cart.ownership.assert().isEqualTo(Ownership.OWNER)
        cart.state.fingerprint.assert().isEqualTo("abc123")
        val saga = context.subscriptions.first { it.name == "CheckoutSaga.onRefundRejected" }
        saga.rejected.assert().containsExactly(Manifest.schemaRef("sales.Refund"))
        context.subscriptions.first { it.name == "CheckoutSaga.onOrderPaid" }.source.nullableState.assert().isTrue()
        val scheduled = context.subscriptions.first { it.name == "Expiry.onSchedule" }
        scheduled.schedules.assert().isNull()
        scheduled.retry.assert().isNull()
        scheduled.job.assert().isNull()
        scheduled.start.assert().isNull()
        // The referenced schemas and those they refer to; neither the mounted command's nor an unreferenced one.
        contract.defs.keys.assert().containsExactly(
            "sample.AddItem",
            "sample.CartCreated",
            "sample.CartState",
            "sample.CreateCart",
            "sample.Item",
            "sample.ItemAdded",
        )
    }

    @Test
    fun `the contract should withhold the state of an aggregate published without it`() {
        val shop = fragment().contexts.single()
        val cart = shop.aggregates.single().copyWith(ownership = Ownership.TENANT)
        val stateless = fragment().copyWith(
            contexts =
            listOf(
                shop.copyWith(
                    aggregates = listOf(cart),
                    published = shop.published.map { it.copyWith(includeState = false) }
                )
            ),
        )
        val contract = PeerContracts.contractOf(listOf(stateless))
        val aggregate = contract.contexts.single().aggregates.single()
        aggregate.ownership.assert().isEqualTo(Ownership.TENANT)
        aggregate.state.schema.assert().isEqualTo(Manifest.schemaRef("sample.CartState"))
        // An object of undisclosed structure, and none of the definitions only the state refers to.
        contract.defs["sample.CartState"].assert().isEqualTo(mapOf("type" to "object"))
        contract.defs.keys.assert().containsExactly(
            "sample.AddItem",
            "sample.CartCreated",
            "sample.CartState",
            "sample.CreateCart",
            "sample.ItemAdded",
        )
    }

    @Test
    fun `a withheld state or unreferenced definition named only in values stays out of the contract (#7798)`() {
        val createCart = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "kind" to mapOf("type" to "string", "const" to Manifest.schemaRef("sample.CartState")),
                "note" to mapOf("type" to "string", "examples" to listOf(Manifest.schemaRef("sample.Unreferenced"))),
                "fallback" to mapOf("type" to "object", "default" to Manifest.refSchema("sample.CartState")),
                "bare" to mapOf("type" to "array", "items" to Manifest.schemaRef("sample.Unreferenced")),
                "default" to Manifest.refSchema("sample.Item"),
            ),
        )
        val shop = fragment().contexts.single()
        val stateless = fragment().let { fragment ->
            fragment.copyWith(
                contexts = listOf(shop.copyWith(published = shop.published.map { it.copyWith(includeState = false) })),
                defs = fragment.defs + ("sample.CreateCart" to createCart),
            )
        }
        val contract = PeerContracts.contractOf(listOf(stateless))
        contract.defs["sample.CartState"].assert().isEqualTo(mapOf("type" to "object"))
        contract.defs.keys.assert().containsExactly(
            "sample.AddItem",
            "sample.CartCreated",
            "sample.CartState",
            "sample.CreateCart",
            "sample.Item",
            "sample.ItemAdded",
        )
    }

    @Test
    fun `a withheld state that a command also refers to should keep its schema`() {
        val shop = fragment().contexts.single()
        val cart = shop.aggregates.single().let { it.copyWith(state = StateManifest(it.commands.first().schema)) }
        val stateless = fragment().copyWith(
            contexts =
            listOf(
                shop.copyWith(
                    aggregates = listOf(cart),
                    published = shop.published.map { it.copyWith(includeState = false) }
                )
            ),
        )
        PeerContracts.contractOf(listOf(stateless)).defs.keys.assert().containsExactly(
            "sample.AddItem",
            "sample.CartCreated",
            "sample.CreateCart",
            "sample.ItemAdded",
        )
    }

    @Test
    fun `the contract of several fragments should hold their contexts by name`() {
        val contract = PeerContracts.contractOf(listOf(fragment("sales"), fragment("billing")))
        contract.contexts.map { it.name }.assert().containsExactly("billing", "sales")
        PeerContracts.contractOf(emptyList()).contexts.assert().isEmpty()
    }

    @Test
    fun `the classes of a context should be its commands' and events'`() {
        val contract = PeerContracts.contractOf(listOf(fragment()))
        PeerContracts.classesOf(contract.contexts.single(), contract.schemas).assert()
            .containsExactly("sample.CreateCart", "sample.AddItem", "sample.CartCreated", "sample.ItemAdded")
    }

    @Test
    fun `a contract should keep the markers of what it keeps, where they stand`() {
        val shop = fragment()
        val marked = shop.copyWith(
            requires = listOf("m"),
            contexts = shop.contexts.map { context ->
                context.copyWith(
                    requires = listOf("c"),
                    aggregates = context.aggregates.map { it.copyWith(requires = listOf("a")) },
                )
            },
        )
        // A fragment the contract keeps nothing of gives it no marker.
        val contract = PeerContracts.contractOf(listOf(marked, Manifest(requires = listOf("unkept"))))
        contract.requires.assert().containsExactly("m")
        contract.contexts.single().requires.assert().containsExactly("c")
        contract.contexts.single().aggregates.single().requires.assert().containsExactly("a")

        val sales = ManifestFragment(
            "sales",
            PeerContracts.contractOf(listOf(fragment("sales").copyWith(requires = listOf("z", "m")))),
        )
        val foreign = ManifestFragment(
            "audit",
            Manifest(
                requires = listOf("foreign"),
                contexts = listOf(
                    ContextManifest(
                        "audit",
                        requires = listOf("foreign-context"),
                        aggregates = listOf(
                            AggregateManifest(
                                "log",
                                state = StateManifest(Manifest.schemaRef("other.LogState")),
                                commands = listOf(CommandManifest("Write", schema = Manifest.schemaRef("other.Write"))),
                            ),
                        ),
                    ),
                ),
                defs = mapOf(
                    "other.LogState" to mapOf("type" to "object", CLASS_KEYWORD to "other.LogState"),
                    "other.Write" to mapOf("type" to "object", CLASS_KEYWORD to "other.Write"),
                ),
            ),
        )
        val assembled = PeerContracts.assemble(
            ":api",
            listOf(ManifestFragment("shop", contract), sales, foreign),
            emptyMap(),
        ) {
            it.startsWith("sample.")
        }!!
        // The markers of the contracts it keeps a context of, united; none of the context it leaves out.
        assembled.requires.assert().containsExactly("m", "z")
        assembled.contexts.map { it.name to it.requires }.assert()
            .containsExactly("sales" to emptyList(), "shop" to listOf("c"))
        ManifestTree.write(assembled)["requires"].assert().isEqualTo(listOf("m", "z"))
    }

    private fun contract(source: String, vararg contexts: String) = ManifestFragment(
        source,
        PeerContracts.contractOf(contexts.map { fragment(it) }),
    )

    /** A context of [aggregates], each `name` with its state `shop.<State>` and its classes in `shop.api`. */
    private fun viewed(vararg aggregates: Pair<String, String>, published: List<PublishedManifest> = emptyList()) =
        ContextManifest(
            "shop",
            aggregates = aggregates.map { (name, state) ->
                Manifests.cart("shop", name).copyWith(
                    state = StateManifest(Manifest.schemaRef(state)),
                    commands = emptyList(),
                    events = listOf(
                        EventManifest("${name}Created", schema = Manifest.schemaRef("shop.api.${name}Created"))
                    ),
                )
            },
            published = published,
        )

    private val fields = mapOf("type" to "object", "properties" to mapOf("id" to mapOf("type" to "string")))

    @Test
    fun `each state the contract publishes should be viewed as its class's name followed by View`() {
        val defs = mapOf(
            "shop.OrderState" to fields + (CLASS_KEYWORD to "shop.domain.Order"),
            "shop.CartState" to fields + (CLASS_KEYWORD to "shop.domain.CartState"),
            "shop.Empty" to mapOf("type" to "object", CLASS_KEYWORD to "shop.domain.Empty"),
            "shop.Secret" to fields + (CLASS_KEYWORD to "shop.domain.Secret"),
            "shop.api.orderCreated" to mapOf("type" to "object", CLASS_KEYWORD to "shop.api.orderCreated"),
            "shop.api.cartCreated" to mapOf("type" to "object", CLASS_KEYWORD to "shop.api.cartCreated"),
        )
        val context = viewed(
            "order" to "shop.OrderState",
            "cart" to "shop.CartState",
            "empty" to "shop.Empty",
            "secret" to "shop.Secret",
            published = listOf(PublishedManifest("secret", "t", includeState = false)),
        )
        PeerContracts.viewsOf(context, Schemas(defs), "shop.contract").assert()
            .isEqualTo(mapOf("order" to "shop.api.OrderView", "cart" to "shop.api.CartStateView"))
    }

    @Test
    fun `a view whose aggregate's classes share no package should be in the context's contract package`() {
        val scattered = viewed("order" to "shop.OrderState").let { context ->
            context.copyWith(
                aggregates = context.aggregates.map { aggregate ->
                    aggregate.copyWith(
                        events = aggregate.events + EventManifest("Moved", schema = Manifest.schemaRef("Moved"))
                    )
                },
            )
        }
        val defs = mapOf(
            "shop.OrderState" to fields + (CLASS_KEYWORD to "shop.OrderState"),
            "shop.api.orderCreated" to mapOf("type" to "object", CLASS_KEYWORD to "shop.api.orderCreated"),
            "Moved" to mapOf("type" to "object", CLASS_KEYWORD to "Moved"),
        )
        PeerContracts.viewsOf(scattered, Schemas(defs), "shop.contract").assert()
            .isEqualTo(mapOf("order" to "shop.contract.OrderStateView"))
        assertThrows<IllegalStateException> { PeerContracts.contractPackageOf(scattered, emptyMap()) }
            .message.assert().isEqualTo(
                "The context shop has no contract package: build its domain module with this version of the Wow " +
                    "Gradle plugin, which writes its wow { contractPackage } beside its contract.",
            )
    }

    @Test
    fun `a state two aggregates share, or two states of one view name, should have no view`() {
        val shared = viewed("order" to "shop.order", "copy" to "shop.copy")
        assertThrows<IllegalStateException> {
            PeerContracts.viewsOf(
                shared,
                Schemas(
                    mapOf(
                        "shop.order" to fields + (CLASS_KEYWORD to "shop.OrderState"),
                        "shop.copy" to fields + (CLASS_KEYWORD to "shop.OrderState"),
                    ),
                ),
                "shop.contract",
            )
        }
            .message.assert().contains("share the state shop.OrderState")
        val clash = viewed("order" to "shop.order", "other" to "shop.other")
        assertThrows<IllegalStateException> {
            PeerContracts.viewsOf(
                clash,
                Schemas(
                    mapOf(
                        "shop.order" to fields + (CLASS_KEYWORD to "shop.a.OrderState"),
                        "shop.other" to fields + (CLASS_KEYWORD to "shop.b.OrderState"),
                        "shop.api.orderCreated" to mapOf("type" to "object", CLASS_KEYWORD to "shop.api.orderCreated"),
                        "shop.api.otherCreated" to mapOf("type" to "object", CLASS_KEYWORD to "shop.api.otherCreated"),
                    ),
                ),
                "shop.contract",
            )
        }.message.assert().contains("would both be viewed as shop.api.OrderStateView")
    }

    @Test
    fun `an api module should carry the contexts whose classes are all its own`() {
        val owned = setOf("sample.CreateCart", "sample.AddItem", "sample.CartCreated", "sample.ItemAdded")
        val assembled = PeerContracts.assemble(
            ":shop-api",
            listOf(contract("shop", "shop")),
            emptyMap(),
            owned::contains,
        )!!
        assembled.contexts.map { it.name }.assert().containsExactly("shop")
        assembled.defs.keys.assert().containsExactly(
            "sample.AddItem",
            "sample.CartCreated",
            "sample.CartState",
            "sample.CreateCart",
            "sample.Item",
            "sample.ItemAdded",
        )
        assembled.errors.assert().isEqualTo(Manifests.fragment().errors)
        // A context with none of its classes is another api module's.
        PeerContracts.assemble(":other-api", listOf(contract("shop", "shop")), emptyMap()) { false }.assert().isNull()
        // A context without commands and events is any api module's.
        val empty = ManifestFragment("empty", Manifest(contexts = listOf(ContextManifest("audit"))))
        PeerContracts.assemble(":other-api", listOf(empty), emptyMap()) { false }!!.contexts.map { it.name }
            .assert().containsExactly("audit")
    }

    @Test
    fun `a context with classes outside the api module, or declared twice, should fail`() {
        val owned = setOf("sample.CreateCart", "sample.AddItem", "sample.CartCreated")
        val failure = assertThrows<IllegalStateException> {
            PeerContracts.assemble(
                ":shop-api",
                listOf(contract("a", "shop"), contract("b", "sales")),
                emptyMap(),
                owned::contains,
            )
        }
        failure.message.assert().contains(
            "The contract of :shop-api cannot be assembled:",
            "- context shop of a has classes that are not in :shop-api: sample.ItemAdded",
            "- context sales of b has classes that are not in :shop-api: sample.ItemAdded",
        )
        assertThrows<IllegalStateException> {
            PeerContracts.assemble(":shop-api", listOf(contract("a", "shop"), contract("b", "shop")), emptyMap()) {
                true
            }
        }.message.assert().contains("- context shop of :shop-api is declared by a and b")
    }

    @Test
    fun `two contracts with different schemas of one class should fail`() {
        val other = contract("b", "sales").manifest.let {
            it.copyWith(defs = it.defs + ("sample.CartState" to mapOf("type" to "string")))
        }
        assertThrows<IllegalStateException> {
            PeerContracts.assemble(":api", listOf(contract("a", "shop"), ManifestFragment("b", other)), emptyMap()) {
                true
            }
        }.message.assert().contains("- schema sample.CartState of b differs from that of another contract of :api")
    }

    @Test
    fun `a contract should name the service that hosts its contexts, one per api module`() {
        PeerContracts.contractOf(listOf(fragment()), "shop-service").service.assert()
            .isEqualTo(ServiceInfo("shop-service"))
        PeerContracts.contractOf(listOf(fragment()), " ").service.assert().isNull()
        fun named(source: String, context: String, service: String?) = contract(source, context).let {
            ManifestFragment(it.source, PeerContracts.contractOf(listOf(fragment(context)), service))
        }
        PeerContracts.assemble(
            ":api",
            listOf(named("a", "shop", "shop-service"), named("b", "sales", null)),
            emptyMap(),
        ) { true }!!
            .service.assert().isEqualTo(ServiceInfo("shop-service"))
        assertThrows<IllegalStateException> {
            PeerContracts.assemble(
                ":api",
                listOf(named("a", "shop", "shop-service"), named("b", "sales", "sales-service")),
                emptyMap(),
            ) {
                true
            }
        }.message.assert().contains(
            "the contracts of :api name different services: shop-service (a), sales-service (b)"
        )
    }

    private fun peer(source: String, vararg contexts: String): ManifestFragment =
        ManifestFragment(source, Manifest(contexts = contexts.map { ContextManifest(it) }))

    @Test
    fun `the contracts outside the served contexts should leave out those contexts and the contracts left with none`() {
        val own = peer("shop-api", "shop")
        val outside = PeerContracts.outside(
            listOf("shop"),
            listOf(
                peer("inventory-api", "inventory"),
                own,
                peer("again", "shop"),
                peer("monolith-api", "shop", "audit")
            ),
        )
        outside.map { it.source }.assert().containsExactly("inventory-api", "monolith-api")
        outside.last().manifest.contexts.map { it.name }.assert().containsExactly("audit")
        PeerContracts.conflicts(outside).assert().isEmpty()
    }

    @Test
    fun `two contracts declaring one context should conflict`() {
        PeerContracts.conflicts(listOf(peer("inventory-api", "stock"), peer("warehouse-api", "stock", "bin")))
            .assert().containsExactly("context stock is declared by the contracts inventory-api and warehouse-api")
        PeerContracts.RESOURCE.assert().isEqualTo("META-INF/wow/contract.json")
        PeerContracts.STATE_VIEWS_RESOURCE.assert().isEqualTo("META-INF/wow/state-views.txt")
    }

    @Test
    fun `stateViews should fail naming a state schema that carries no x-wow-class`() {
        val noClass = ContextManifest(
            "shop",
            aggregates = listOf(
                AggregateManifest("cart", state = StateManifest(Manifest.schemaRef("shop.cart"))),
            ),
        )
        val defs = mapOf(
            "shop.cart" to mapOf("type" to "object", "properties" to mapOf("id" to mapOf("type" to "string"))),
        )
        assertThrows<IllegalStateException> {
            PeerContracts.viewsOf(noClass, Schemas(defs), "sample")
        }.message.assert().contains("shop.cart", CLASS_KEYWORD)
    }

    @Test
    fun `viewsOf should count fields in allOf and ref parts (#9010, #9011)`() {
        val defs = mapOf<String, Any?>(
            "shop.Base" to mapOf("type" to "object", "properties" to mapOf("id" to mapOf("type" to "string"))),
            "shop.EmptyRef" to mapOf("type" to "object", "properties" to emptyMap<String, Any?>()),
            "shop.AllOfState" to mapOf(
                "type" to "object",
                "allOf" to listOf(mapOf("properties" to mapOf("secret" to mapOf("type" to "string", "writeOnly" to true)))),
                CLASS_KEYWORD to "shop.domain.AllOfState",
            ),
            "shop.NestedAllOfState" to mapOf(
                "type" to "object",
                "allOf" to listOf(mapOf("allOf" to listOf(mapOf("properties" to mapOf("code" to mapOf("type" to "string")))))),
                CLASS_KEYWORD to "shop.domain.NestedAllOfState",
            ),
            "shop.RefAllOfState" to mapOf(
                "type" to "object",
                "allOf" to listOf(mapOf("\$ref" to Manifest.schemaRef("shop.Base"))),
                CLASS_KEYWORD to "shop.domain.RefAllOfState",
            ),
            "shop.DirectRefState" to mapOf("\$ref" to Manifest.schemaRef("shop.Base"), CLASS_KEYWORD to "shop.domain.DirectRefState"),
            "shop.EmptyRefAllOfState" to mapOf(
                "\$ref" to Manifest.schemaRef("shop.EmptyRef"),
                "allOf" to listOf(mapOf("properties" to mapOf("extra" to mapOf("type" to "string")))),
                CLASS_KEYWORD to "shop.domain.EmptyRefAllOfState",
            ),
        )
        val context = viewed(
            "allOf" to "shop.AllOfState",
            "nestedAllOf" to "shop.NestedAllOfState",
            "refAllOf" to "shop.RefAllOfState",
            "directRef" to "shop.DirectRefState",
            "emptyRefAllOf" to "shop.EmptyRefAllOfState",
        )
        PeerContracts.viewsOf(context, Schemas(defs), "shop.contract").assert().isEqualTo(
            mapOf(
                "allOf" to "shop.contract.AllOfStateView",
                "nestedAllOf" to "shop.contract.NestedAllOfStateView",
                "refAllOf" to "shop.contract.RefAllOfStateView",
                "directRef" to "shop.contract.DirectRefStateView",
                "emptyRefAllOf" to "shop.contract.EmptyRefAllOfStateView",
            ),
        )
    }

    @Test
    fun `viewsOf should skip empty, missing, and cyclic allOf or ref schemas (#9010, #9011)`() {
        val defs = mapOf<String, Any?>(
            "shop.EmptyAllOf" to mapOf(
                "type" to "object",
                "properties" to emptyMap<String, Any?>(),
                "allOf" to listOf(mapOf("type" to "object"), "ignored-non-map"),
                CLASS_KEYWORD to "shop.domain.EmptyAllOf",
            ),
            "shop.CycleA" to mapOf(
                "type" to "object",
                "allOf" to listOf(mapOf("\$ref" to Manifest.schemaRef("shop.CycleB"))),
                CLASS_KEYWORD to "shop.domain.CycleA",
            ),
            "shop.CycleB" to mapOf(
                "type" to "object",
                "allOf" to listOf(mapOf("\$ref" to Manifest.schemaRef("shop.CycleA"))),
            ),
        )
        val context = viewed(
            "emptyAllOf" to "shop.EmptyAllOf",
            "missing" to "shop.MissingState",
            "cycle" to "shop.CycleA",
        )
        PeerContracts.viewsOf(context, Schemas(defs), "shop.contract").assert().isEmpty()
    }

    @Test
    fun `contractOf refuses conflicting defs across fragments and merges equivalent ones (#9824)`() {
        val first = fragment("shop")
        val sameSchema = fragment("billing")
        PeerContracts.contractOf(listOf(first, sameSchema)).defs["sample.Item"]
            .assert().isEqualTo(mapOf("type" to "object", CLASS_KEYWORD to "sample.Item"))

        val conflicting = sameSchema.copyWith(
            defs = sameSchema.defs + (
                "sample.Item" to mapOf(
                    "type" to "object",
                    "properties" to mapOf("sku" to mapOf("type" to "string")),
                    CLASS_KEYWORD to "sample.Item",
                )
                ),
        )
        assertThrows<IllegalStateException> {
            PeerContracts.contractOf(listOf(first, conflicting))
        }.message.assert().contains("Cannot build peer contract", "sample.Item", "fragment[1]", "fragment[0]")
    }
}
