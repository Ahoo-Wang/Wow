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
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionHandlerManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.tools.compat.SchemaReferences
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import java.time.DayOfWeek

/**
 * A key of `$defs` says what the definition is, never who uses it: the context and the class decide it alone, so a
 * second aggregate, a route or a saga that takes a class leaves every key and every definition as it was.
 */
class DefinitionStabilityTest {
    data class Money(val cents: Long)

    data class Line(val sku: String, val price: Money, val discount: Money?)

    /** A service may have a class of its own named as one of Wow's. */
    data class ErrorInfo(val reason: String)

    data class Page<T>(val items: List<T>)

    sealed interface Tender {
        data class Card(val number: String)
    }

    /** Cancels it. */
    data class Cancel(val reason: String, val line: Line, val backup: Line?)

    data class Cancelled(val reason: String, val line: Line, val backup: Line?)

    class CartState(val id: String) {
        var line: Line = Line("", Money(0), null)
        var backup: Line? = null
        var card: Tender.Card = Tender.Card("")
        var backupCard: Tender.Card? = null
        var page: Page<Money?> = Page(emptyList())
        var previousPage: Page<Money?>? = null
        var level: SensitivityLevel = SensitivityLevel.DISPLAY
        var previousLevel: SensitivityLevel? = null
        var error: ErrorInfo? = null
        var firstError: ErrorInfo? = null
    }

    class OrderState(val id: String) {
        var line: Line = Line("", Money(0), null)
        var total: Money = Money(0)
        var card: Tender.Card = Tender.Card("")
        var page: Page<Money?> = Page(emptyList())
    }

    /** An enumeration of Java's is a definition of the context's as an application's is; an argument names it alone. */
    class ArgumentsState(val id: String) {
        var day: DayOfWeek? = null
        var otherDay: DayOfWeek? = null
        var days: Page<DayOfWeek>? = null
        var otherDays: Page<DayOfWeek>? = null
        var line: Page<Line>? = null
        var otherLine: Page<Line>? = null
        var lines: Page<Array<Line>>? = null
        var otherLines: Page<Array<Line>>? = null
        var lists: Page<List<Line?>>? = null
        var otherLists: Page<List<Line?>>? = null
        var state: Page<Thread.State>? = null
        var otherState: Page<Thread.State>? = null
        var map: Map<String, Map<String, Line>> = emptyMap()
    }

    data class CartReply(val cart: CartState, val previous: CartState?)

    private fun aggregate(name: String, state: Class<*>): AggregateManifest = AggregateManifest(
        name = name,
        state = StateManifest(schemaRef(state.name)),
        commands = listOf(
            CommandManifest("Cancel", schema = schemaRef(Cancel::class.java.name), description = "Cancels it."),
        ),
        events = listOf(EventManifest("Cancelled", schema = schemaRef(Cancelled::class.java.name))),
    )

    private val cart = aggregate("cart", CartState::class.java)
    private val order = aggregate("order", OrderState::class.java)

    private fun route(name: String, response: Class<*>): ServiceRouteManifest = ServiceRouteManifest(
        name = name,
        route = RouteManifest("GET", "/shop/$name"),
        response = Manifest.refSchema(response.name),
    )

    private fun saga(derives: List<String>, handlers: List<SubscriptionHandlerManifest> = emptyList()) =
        SubscriptionManifest(
            name = "CancelSaga.onCancelled",
            kind = SubscriptionKind.SAGA,
            source = SubscriptionSource("shop", listOf("cart")),
            function = FunctionManifest(FunctionKind.SAGA, "shop", "CancelSaga", "onCancelled"),
            derives = derives,
            handlers = handlers,
        )

    private fun complete(
        aggregates: List<AggregateManifest>,
        routes: List<ServiceRouteManifest> = emptyList(),
        subscriptions: List<SubscriptionManifest> = emptyList(),
    ): Manifest = SchemaIntrospector(javaClass.classLoader).complete(
        Manifest(
            contexts = listOf(
                ContextManifest("shop", aggregates = aggregates, routes = routes, subscriptions = subscriptions),
            ),
        ),
    ).also { SchemaReferences.check(it, "shop.json") }

    private fun Manifest.classOf(key: String): Any? = (defs[key] as? Map<*, *>)?.get(CLASS_KEYWORD)

    @Test
    fun `a second aggregate that takes the same classes changes no definition of the first`() {
        val alone = complete(listOf(cart))
        val beside = complete(listOf(cart, order))

        alone.defs.keys.filterNot(DefsKeys::isKey).assert().isEmpty()
        alone.defs.keys.assert().contains(
            "shop.cart",
            "shop.cart.Cancel",
            "shop.cart.Cancelled",
            "shop.DefinitionStabilityTest.Line",
            "shop.DefinitionStabilityTest.Money",
            "shop.DefinitionStabilityTest.Tender.Card",
            "shop.DefinitionStabilityTest.Page(shop.DefinitionStabilityTest.Money?)",
        )
        alone.defs.forEach { (key, schema) -> beside.defs[key].assert().describedAs(key).isEqualTo(schema) }
        beside.contexts.single().aggregates.single { it.name == "cart" }
            .assert().isEqualTo(alone.contexts.single().aggregates.single())
        (beside.defs.keys - alone.defs.keys).assert()
            .containsExactlyInAnyOrder("shop.order", "shop.order.Cancel", "shop.order.Cancelled")
    }

    @Test
    fun `an argument is keyed by its class, defined or not, a platform's by its simple name`() {
        val completed = complete(
            listOf(AggregateManifest("arguments", state = StateManifest(schemaRef(ArgumentsState::class.java.name)))),
        )
        completed.defs.keys.assert().containsExactlyInAnyOrder(
            "shop.arguments",
            "shop.DayOfWeek",
            "shop.Thread.State",
            "shop.DefinitionStabilityTest.Line",
            "shop.DefinitionStabilityTest.Money",
            "shop.DefinitionStabilityTest.Page(DayOfWeek)",
            "shop.DefinitionStabilityTest.Page(shop.DefinitionStabilityTest.Line)",
            "shop.DefinitionStabilityTest.Page(Array(shop.DefinitionStabilityTest.Line))",
            "shop.DefinitionStabilityTest.Page(List(shop.DefinitionStabilityTest.Line?))",
            "shop.DefinitionStabilityTest.Page(State)",
        )
        completed.defs.keys.filterNot(DefsKeys::isKey).assert().isEmpty()
    }

    enum class SingleTier { GOLD }

    @com.fasterxml.jackson.annotation.JsonTypeInfo(
        use = com.fasterxml.jackson.annotation.JsonTypeInfo.Id.NAME,
        property = "kind",
    )
    sealed interface OnceUnion {
        @com.fasterxml.jackson.annotation.JsonTypeName("only")
        data class Only(val amount: Int) : OnceUnion
    }

    class UsedOnceState(val id: String) {
        var line: Line = Line("", Money(0), null)
        var tier: SingleTier = SingleTier.GOLD
        var union: OnceUnion = OnceUnion.Only(1)
        var page: Page<Money?> = Page(emptyList())
    }

    class UsedTwiceState(val id: String) {
        var line: Line = Line("", Money(0), null)
        var secondLine: Line? = null
        var tier: SingleTier = SingleTier.GOLD
        var secondTier: SingleTier? = null
        var union: OnceUnion = OnceUnion.Only(1)
        var secondUnion: OnceUnion? = null
        var page: Page<Money?> = Page(emptyList())
        var secondPage: Page<Money?>? = null
    }

    @Test
    fun `a shared class, enum, union, or parameterized type has the exact same definition whether used once or twice`() {
        val once = complete(
            listOf(AggregateManifest("once", state = StateManifest(schemaRef(UsedOnceState::class.java.name))))
        )
        val twice = complete(
            listOf(AggregateManifest("twice", state = StateManifest(schemaRef(UsedTwiceState::class.java.name))))
        )
        val sharedKeys = listOf(
            "shop.DefinitionStabilityTest.Line",
            "shop.DefinitionStabilityTest.Money",
            "shop.DefinitionStabilityTest.SingleTier",
            "shop.DefinitionStabilityTest.OnceUnion",
            "shop.DefinitionStabilityTest.OnceUnion.Only",
            "shop.DefinitionStabilityTest.Page(shop.DefinitionStabilityTest.Money?)",
        )
        (once.defs.keys - "shop.once").assert().containsExactlyInAnyOrderElementsOf(sharedKeys)
        (twice.defs.keys - "shop.twice").assert().containsExactlyInAnyOrderElementsOf(sharedKeys)
        sharedKeys.forEach { key ->
            once.defs[key].assert().describedAs(key).isEqualTo(twice.defs[key])
        }
    }

    /** A class of containers of itself: one its constructor takes, with words of its own, and one it computes. */
    data class Category(
        val name: String,
        @Description("The categories within.") val children: List<Category>,
        val byName: Map<String, Category?>,
    ) {
        val leaves: List<Category> get() = children
    }

    class DirectTreeState(val id: String) {
        var root: Category = Category("", emptyList(), emptyMap())
    }

    class ListedTreeState(val id: String) {
        var roots: List<Category> = emptyList()
    }

    class MappedTreeState(val id: String) {
        var roots: Map<String, Category?> = emptyMap()
    }

    class NestedTreeState(val id: String) {
        var levels: Map<String, List<Category>> = emptyMap()
    }

    @Test
    fun `a recursive class has one definition whether it is first met alone, in a list, in a map or in both`() {
        val key = "shop.DefinitionStabilityTest.Category"
        val ref = Manifest.refSchema(key)
        val written = listOf(
            DirectTreeState::class.java,
            ListedTreeState::class.java,
            MappedTreeState::class.java,
            NestedTreeState::class.java,
        ).associate { state ->
            val aggregate = AggregateManifest("tree", state = StateManifest(schemaRef(state.name)))
            state.simpleName to complete(listOf(aggregate)).defs.getValue(key) as Map<*, *>
        }
        val direct = written.getValue("DirectTreeState")
        written.forEach { (state, definition) -> definition.assert().describedAs(state).isEqualTo(direct) }

        val properties = direct["properties"] as Map<*, *>
        // What the property says stands beside its list, never on what the list holds.
        properties["children"].assert()
            .isEqualTo(mapOf("type" to "array", "items" to ref, "description" to "The categories within."))
        properties["leaves"].assert().isEqualTo(mapOf("type" to "array", "items" to ref, "readOnly" to true))
        (properties["byName"] as Map<*, *>)["additionalProperties"].assert()
            .isEqualTo(mapOf("anyOf" to listOf(mapOf("type" to "null"), ref)))
    }

    @Test
    fun `a command or an event two aggregates take is a definition of each`() {
        val shared = complete(
            listOf(
                cart,
                AggregateManifest(
                    name = "order",
                    state = order.state,
                    commands = listOf(
                        CommandManifest(
                            "Cancel",
                            schema = schemaRef(Cancel::class.java.name),
                            description = "Cancels the order.",
                        ),
                    ),
                    events = order.events,
                ),
            ),
        )
        val context = shared.contexts.single()
        context.aggregates.flatMap { it.commands }.map { it.schema }.assert()
            .containsExactly(schemaRef("shop.cart.Cancel"), schemaRef("shop.order.Cancel"))
        context.aggregates.flatMap { it.events }.map { it.schema }.assert()
            .containsExactly(schemaRef("shop.cart.Cancelled"), schemaRef("shop.order.Cancelled"))
        shared.defs["shop.cart.Cancelled"].assert().isEqualTo(shared.defs["shop.order.Cancelled"])
        // Each is described as its own aggregate's entry says.
        fun described(key: String) = (shared.defs.getValue(key) as Map<*, *>)["description"]
        described("shop.cart.Cancel").assert().isEqualTo("Cancels it.")
        described("shop.order.Cancel").assert().isEqualTo("Cancels the order.")
        // Nothing holds either as a value, so neither has a definition beside its aggregates'.
        shared.classOf("shop.DefinitionStabilityTest.Cancel").assert().isNull()
    }

    @Test
    fun `Wow's own classes are keyed under wow, apart from a service's class of the same name`() {
        val completed = complete(listOf(cart), listOf(route("run", CommandResult::class.java)))
        completed.classOf("wow.query.annotation.SensitivityLevel").assert().isEqualTo(SensitivityLevel::class.java.name)
        completed.classOf("wow.result.CommandResult").assert().isEqualTo(CommandResult::class.java.name)
        completed.classOf("wow.result.Hop").assert().isEqualTo("me.ahoo.wow.api.result.Hop")
        completed.classOf("shop.DefinitionStabilityTest.ErrorInfo").assert().isEqualTo(ErrorInfo::class.java.name)
        completed.contexts.single().routes.single().response.assert()
            .isEqualTo(Manifest.refSchema("wow.result.CommandResult"))
        // The keys of Wow's classes are the same in every context, so two contexts' definitions of one are one.
        completed.defs.keys.filter { it.startsWith("shop.") && "CommandResult" in it }.assert().isEmpty()
    }

    @Test
    fun `a payload held as a value is referred to by its own key, and by its class's once it is several's`() {
        val routes = listOf(route("reply", CartReply::class.java))
        val single = complete(listOf(cart), routes)
        fun replied(manifest: Manifest): Any? {
            val reply = manifest.defs.getValue("shop.DefinitionStabilityTest.CartReply") as Map<*, *>
            return (reply["properties"] as Map<*, *>)["cart"]
        }
        replied(single).assert().isEqualTo(Manifest.refSchema("shop.cart"))
        single.defs.keys.assert().doesNotContain("shop.DefinitionStabilityTest.CartState")

        val archived = complete(listOf(cart, aggregate("archive", CartState::class.java)), routes)
        replied(archived).assert().isEqualTo(Manifest.refSchema("shop.DefinitionStabilityTest.CartState"))
        archived.defs["shop.cart"].assert().isEqualTo(single.defs["shop.cart"])
        archived.defs["shop.archive"].assert().isEqualTo(single.defs["shop.cart"])
        archived.defs["shop.DefinitionStabilityTest.CartState"].assert().isEqualTo(single.defs["shop.cart"])
    }

    @Test
    fun `a saga's reference to a command several aggregates take is its class's key`() {
        val byClass = schemaRef(Cancel::class.java.name)
        val member = SubscriptionHandlerManifest(
            name = "CancelSaga.onLate",
            derives = listOf(byClass),
            schedules = listOf(byClass),
            calls = listOf(schemaRef(TransferOwner::class.java.name)),
        )
        val completed = complete(listOf(cart, order), subscriptions = listOf(saga(listOf(byClass), listOf(member))))
        val key = "shop.DefinitionStabilityTest.Cancel"
        completed.classOf(key).assert().isEqualTo(Cancel::class.java.name)
        val saga = completed.contexts.single().subscriptions.single()
        saga.derives.assert().containsExactly(schemaRef(key))
        // A shared subscription's member handlers refer as their subscription does.
        saga.handlers.single().derives.assert().containsExactly(schemaRef(key))
        saga.handlers.single().schedules.assert().containsExactly(schemaRef(key))
        saga.handlers.single().calls.assert().containsExactly(schemaRef(Lifecycle.TRANSFER_OWNER))
    }
}
