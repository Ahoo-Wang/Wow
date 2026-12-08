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

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.compiler.model.ModelSymbolProcessorProvider
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.RouteParameterManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.withoutClassNames
import me.ahoo.wow.openapi.ManifestOpenApi
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import java.net.URLClassLoader

/**
 * Neutral `$defs` keys (D349 ⑦, #8552): a schema's key is a neutral, stable model name while the JVM binary class name
 * lives in `x-wow-class` alone. Moving a command, event, state or nested class to another package leaves the Manifest's
 * `$defs` keys, the public Manifest (`withoutClassNames()`), OpenAPI component names and compatibility unchanged.
 */
@OptIn(ExperimentalCompilerApi::class)
class NeutralSchemaKeysTest {
    private fun compileBank(pkg: String): Manifest {
        val source = """
            package $pkg

            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate

            @BoundedContext(name = "bank")
            object BankContext

            data class Note(val text: String)

            @CreateAggregate
            data class Deposit(val amount: Int, val note: Note, val backup: Note?)

            data class Deposited(val amount: Int, val note: Note)

            class AccountState(val id: String) {
                var balance: Int = 0
                var lastNote: Note? = null

                fun onSourcing(event: Deposited) {
                    balance += event.amount
                    lastNote = event.note
                }
            }

            @AggregateRoot
            class Account(private val state: AccountState) {
                fun onCommand(command: Deposit): Deposited = Deposited(command.amount, command.note)
            }
        """.trimIndent()
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(SourceFile.kotlin("Bank.kt", source))
            configureKsp {
                symbolProcessorProviders += ModelSymbolProcessorProvider()
                processorOptions["wow.model"] = "generate"
            }
            jvmTarget = "21"
        }
        val result = compilation.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val fragment = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.parentFile.invariantSeparatorsPath.endsWith(Manifest.FRAGMENT_DIRECTORY) }
        val loader = URLClassLoader(arrayOf(result.outputDirectory.toURI().toURL()), javaClass.classLoader)
        return SchemaIntrospector(loader).complete(ManifestJson.read(fragment))
            .let { it.copyWith(service = ServiceInfo("bank-service")) }
    }

    @Test
    fun `moving a command, event, state and nested class to another package leaves $defs keys, public Manifest, OpenAPI and compatibility unchanged`() {
        val alpha = compileBank("alpha.bank")
        val beta = compileBank("beta.ledger")

        alpha.defs.keys.assert().contains(
            "bank.account",
            "bank.account.Deposit",
            "bank.account.Deposited",
            "bank.account.Note"
        )
        beta.defs.keys.assert().isEqualTo(alpha.defs.keys)
        alpha.defs.keys.filter { "alpha" in it || "beta" in it }.assert().isEmpty()

        // Binary class names live in x-wow-class only and reflect each package.
        (
            alpha.defs.getValue(
                "bank.account.Deposit"
            ) as Map<*, *>
            )[CLASS_KEYWORD].assert().isEqualTo("alpha.bank.Deposit")
        (
            beta.defs.getValue(
                "bank.account.Deposit"
            ) as Map<*, *>
            )[CLASS_KEYWORD].assert().isEqualTo("beta.ledger.Deposit")

        // The public Manifest (without x-wow-class) and OpenAPI document are byte-for-byte identical.
        val alphaPublic = ManifestJson.pretty(ManifestTree.write(alpha.withoutClassNames()))
        val betaPublic = ManifestJson.pretty(ManifestTree.write(beta.withoutClassNames()))
        betaPublic.assert().isEqualTo(alphaPublic)
        alphaPublic.assert().doesNotContain("alpha.bank", "beta.ledger")

        val alphaOpenApi = ManifestJson.pretty(ManifestOpenApi.write(alpha))
        val betaOpenApi = ManifestJson.pretty(ManifestOpenApi.write(beta))
        betaOpenApi.assert().isEqualTo(alphaOpenApi)
        alphaOpenApi.assert().doesNotContain("alpha.bank", "beta.ledger")

        // Compatibility sees zero changes from moving classes between packages.
        ManifestCompatibility.compare(alpha, beta).changes.assert().isEmpty()
    }

    data class SharedMoney(val cents: Long)

    @Name("MoneyAmount")
    data class RenamedMoney(val cents: Long)

    data class Page<T>(val items: List<T>)

    object FirstGroup {
        data class Item(val code: String)
    }

    object SecondGroup {
        data class Item(val title: String)
    }

    data class RouteReply(val ok: Boolean)

    class CartState(val id: String) {
        var total: SharedMoney = SharedMoney(0)
        var alt: SharedMoney? = null
        var renamed: RenamedMoney = RenamedMoney(0)
        var renamedAlt: RenamedMoney? = null
        var page: Page<String?> = Page(emptyList())
        var pageAlt: Page<String?>? = null
        var first: FirstGroup.Item = FirstGroup.Item("a")
        var firstAlt: FirstGroup.Item? = null
        var second: SecondGroup.Item = SecondGroup.Item("b")
        var secondAlt: SecondGroup.Item? = null
    }

    class InvoiceState(val id: String) {
        var total: SharedMoney = SharedMoney(0)
    }

    @Test
    fun `nested, shared, @Name, parameterized, colliding, route and system command schemas get neutral keys`() {
        val fragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "cart",
                            state = StateManifest(schemaRef(CartState::class.java.name)),
                            commands = listOf(SystemCommands.lifecycle("shop", "cart", Lifecycle.TRANSFER_OWNER)),
                        ),
                        AggregateManifest(
                            name = "invoice",
                            state = StateManifest(schemaRef(InvoiceState::class.java.name)),
                        ),
                    ),
                    subscriptions = listOf(
                        SubscriptionManifest(
                            name = "CartSaga.onCart",
                            kind = SubscriptionKind.SAGA,
                            source = SubscriptionSource("shop", listOf("cart")),
                            function = FunctionManifest(FunctionKind.SAGA, "shop", "CartSaga", "onCart"),
                            // Reference the same system command by its binary class name as KSP emits for sagas.
                            derives = listOf(schemaRef(TransferOwner::class.java.name)),
                        ),
                    ),
                    routes = listOf(
                        ServiceRouteManifest(
                            name = "health",
                            route = RouteManifest("GET", "/shop/health"),
                            response = mapOf("\$ref" to schemaRef(RouteReply::class.java.name)),
                        ),
                    ),
                ),
            ),
        )
        val completed = SchemaIntrospector(javaClass.classLoader).complete(fragment)
        SchemaReferences.check(completed, "shop.json")
        completed.defs.keys.filterNot(DefsKeys::isKey).assert().isEmpty()
        completed.defs.keys.assert().contains(
            "shop.cart",
            "shop.invoice",
            "shop.SharedMoney",
            "shop.cart.MoneyAmount",
            "shop.cart.Page(String?)",
            "shop.cart.FirstGroup.Item",
            "shop.cart.SecondGroup.Item",
            "shop.RouteReply",
            Lifecycle.TRANSFER_OWNER,
        ).doesNotContain(TransferOwner::class.java.name)
        // Collapsing the system command alias leaves the direct object schema under wow.lifecycle.TransferOwner.
        (completed.defs.getValue(Lifecycle.TRANSFER_OWNER) as Map<*, *>)["type"].assert().isEqualTo("object")
    }

    private fun collisionFragment(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "shop",
                aggregates = listOf(
                    AggregateManifest(
                        name = "order",
                        state = StateManifest(schemaRef("a.OrderState")),
                        commands = listOf(
                            CommandManifest("Place", schema = schemaRef("a.Place"), description = "Place order"),
                            CommandManifest("Amend", schema = schemaRef("a.Amend")),
                        ),
                        events = listOf(EventManifest("Place", schema = schemaRef("a.Place"))),
                    ),
                ),
                routes = listOf(
                    ServiceRouteManifest(
                        name = "list",
                        route = RouteManifest("GET", "/shop/orders"),
                        parameters = listOf(
                            RouteParameterManifest(
                                name = "kind",
                                location = RouteParameterManifest.Location.QUERY,
                                schema = mapOf("\$ref" to schemaRef("a.OrderKind")),
                            ),
                        ),
                    ),
                ),
            ),
            ContextManifest(
                name = "billing",
                aggregates = listOf(AggregateManifest("invoice", state = StateManifest(schemaRef("b.InvoiceState")))),
            ),
        ),
    )

    @Test
    fun `disambiguates collisions by reaching root, enclosing class, and numeric suffix, and rewrites route params`() {
        val defs = mapOf<String, Map<String, Any?>>(
            "a.OrderState" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "t1" to mapOf("\$ref" to schemaRef("p1.Tag")),
                    "t2" to mapOf("\$ref" to schemaRef("p2.Tag")),
                    "t3" to mapOf("\$ref" to schemaRef("p3.Tag")),
                    "shared" to mapOf("\$ref" to schemaRef("common.Currency")),
                    "pair" to mapOf(
                        "\$ref" to schemaRef("p1.Pair(p1.Box(p1.Tag),me.ahoo.wow.api.lifecycle.TransferOwner?)"),
                    ),
                ),
            ),
            "b.InvoiceState" to mapOf(
                "type" to "object",
                "properties" to mapOf("shared" to mapOf("\$ref" to schemaRef("common.Currency"))),
            ),
            "a.Place" to mapOf(
                "type" to "object",
                "properties" to mapOf("item" to mapOf("\$ref" to schemaRef("p1.Item"))),
            ),
            "a.Amend" to mapOf(
                "type" to "object",
                "properties" to mapOf("item" to mapOf("\$ref" to schemaRef("p2.Item"))),
            ),
            "p1.Item" to mapOf("type" to "object"),
            "p2.Item" to mapOf("type" to "object"),
            "p1.Tag" to mapOf("type" to "object"),
            "p2.Tag" to mapOf("type" to "object"),
            "p3.Tag" to mapOf("type" to "object"),
            "common.Currency" to mapOf("type" to "string"),
            "a.OrderKind" to mapOf("type" to "string", "enum" to listOf("STANDARD")),
            "p1.Box(p1.Tag)" to mapOf("type" to "object"),
            "p1.Pair(p1.Box(p1.Tag),me.ahoo.wow.api.lifecycle.TransferOwner?)" to mapOf(
                "type" to "object",
                "properties" to mapOf("first" to mapOf("\$ref" to schemaRef("p1.Box(p1.Tag)"))),
            ),
        )
        val rewritten = NeutralSchemaKeys.rewrite(collisionFragment(), defs) { null }.manifest
        rewritten.defs.keys.assert().contains(
            "shop.order",
            "shop.order.Place",
            "shop.order.Amend",
            "shop.order.Place.Item",
            "shop.order.Amend.Item",
            "shop.order.Tag",
            "shop.order.Tag_2",
            "shop.order.Tag_3",
            "billing.Currency",
            "shop.OrderKind",
            "shop.order.Box(shop.order.Tag)",
            "shop.order.Pair(shop.order.Box(shop.order.Tag),wow.lifecycle.TransferOwner?)",
        )
        val routeParam = rewritten.contexts.first { it.name == "shop" }.routes.single().parameters.single()
        routeParam.schema.assert().isEqualTo(mapOf("\$ref" to schemaRef("shop.OrderKind")))
    }

    @Test
    fun `keeps non-alias system schemas and leaves unresolved refs untouched`() {
        val fragment = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            name = "order",
                            state = StateManifest(schemaRef("a.OrderState")),
                            commands = listOf(
                                CommandManifest("Transfer", schema = schemaRef(TransferOwner::class.java.name)),
                            ),
                        ),
                    ),
                    subscriptions = listOf(
                        SubscriptionManifest(
                            name = "S.on",
                            kind = SubscriptionKind.SAGA,
                            source = SubscriptionSource(eventSchemas = listOf(schemaRef("missing.Event"))),
                            function = FunctionManifest(FunctionKind.SAGA, "shop", "S", "on"),
                            derives = listOf(schemaRef("missing.Cmd"), "shop.order.Direct"),
                        ),
                    ),
                ),
            ),
        )
        val defs = mapOf<String, Map<String, Any?>>(
            "a.OrderState" to mapOf(
                "type" to "object",
                "properties" to mapOf("ext" to mapOf("\$ref" to schemaRef("missing.Type"))),
            ),
            "wow.custom.Single" to mapOf("type" to "object"),
            "wow.custom.ExternalRef" to mapOf("\$ref" to "https://example.com/schema"),
            "wow.custom.OtherRef" to mapOf("\$ref" to schemaRef("a.OrderState")),
            TransferOwner::class.java.name to mapOf("type" to "object"),
        )
        val rewritten = NeutralSchemaKeys.rewrite(fragment, defs) { null }.manifest
        rewritten.defs.keys.assert().contains("shop.order", Lifecycle.TRANSFER_OWNER, "wow.custom.Single")
        val sub = rewritten.contexts.single().subscriptions.single()
        sub.source.eventSchemas.assert().containsExactly(schemaRef("missing.Event"))
        sub.derives.assert().containsExactly(schemaRef("missing.Cmd"), "shop.order.Direct")
    }
}
