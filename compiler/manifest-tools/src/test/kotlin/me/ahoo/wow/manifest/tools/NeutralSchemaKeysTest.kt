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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIncludeProperties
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
import me.ahoo.wow.manifest.PASSES_OVER_KEYWORD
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
import me.ahoo.wow.manifest.tools.compat.SchemaReferences
import me.ahoo.wow.manifest.tools.schema.NeutralSchemaKeys
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.withoutClassNames
import me.ahoo.wow.openapi.ManifestOpenApi
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
            "bank.Note"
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

    @JsonIncludeProperties("code")
    data class ListedVoid(val code: String) {
        val label: String get() = "$code!"
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LenientClose(val reason: String)

    class VoidState(val id: String)

    /** Which Jackson annotation a class carries is the service's internals, as its name is (#10399). */
    @Test
    fun `the contract says which names a class passes over, and the public documents do not`() {
        val invoice = AggregateManifest(
            name = "invoice",
            state = StateManifest(schemaRef(VoidState::class.java.name)),
            commands = listOf(
                CommandManifest(name = "Void", schema = schemaRef(ListedVoid::class.java.name)),
                CommandManifest(name = "Close", schema = schemaRef(LenientClose::class.java.name)),
            ),
        )
        val contract = SchemaIntrospector(javaClass.classLoader)
            .complete(Manifest(contexts = listOf(ContextManifest(name = "shop", aggregates = listOf(invoice)))))

        val names = contract.defs.mapValues { (_, schema) -> (schema as Map<*, *>)[PASSES_OVER_KEYWORD] }
        names.filterValues { it != null }.toString().assert()
            .isEqualTo("{shop.invoice.Close=unknown, shop.invoice.Void=unlisted}")
        listOf(ManifestTree.write(contract.withoutClassNames()), ManifestOpenApi.write(contract)).forEach {
            ManifestJson.pretty(it).assert().contains("shop.invoice.Void")
                .doesNotContain(PASSES_OVER_KEYWORD, CLASS_KEYWORD)
        }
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
    fun `nested, shared, @Name, parameterized, route and system command schemas get neutral keys`() {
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
            "shop.NeutralSchemaKeysTest.SharedMoney",
            "shop.MoneyAmount",
            "shop.NeutralSchemaKeysTest.Page(String?)",
            "shop.NeutralSchemaKeysTest.FirstGroup.Item",
            "shop.NeutralSchemaKeysTest.SecondGroup.Item",
            "shop.NeutralSchemaKeysTest.RouteReply",
            Lifecycle.TRANSFER_OWNER,
        ).doesNotContain(TransferOwner::class.java.name)
        // Collapsing the system command alias leaves the direct object schema under wow.lifecycle.TransferOwner.
        (completed.defs.getValue(Lifecycle.TRANSFER_OWNER) as Map<*, *>)["type"].assert().isEqualTo("object")
    }

    private fun twoContexts(): Manifest = Manifest(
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
    fun `each context keys what it holds, an argument is named as its class, and route params are rewritten`() {
        val defs = mapOf<String, Map<String, Any?>>(
            "a.OrderState" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "tag" to mapOf("\$ref" to schemaRef("p1.Tag")),
                    "shared" to mapOf("\$ref" to schemaRef("common.Currency")),
                    "pair" to mapOf(
                        "\$ref" to schemaRef("p1.Pair(p1.Box(p1.Tag),me.ahoo.wow.api.lifecycle.TransferOwner?)"),
                    ),
                    "page" to mapOf("\$ref" to schemaRef("p1.Page(java.util.List(p1.Outer\$Inner?),a.Place,a.Uses)")),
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
                "properties" to mapOf("item" to mapOf("\$ref" to schemaRef("p1.Item"))),
            ),
            "p1.Item" to mapOf("type" to "object"),
            "p1.Tag" to mapOf("type" to "object"),
            "common.Currency" to mapOf("type" to "string"),
            "a.OrderKind" to mapOf("type" to "string", "enum" to listOf("STANDARD")),
            "p1.Box(p1.Tag)" to mapOf("type" to "object"),
            "p1.Page(java.util.List(p1.Outer\$Inner?),a.Place,a.Uses)" to mapOf("type" to "object"),
            "p1.Pair(p1.Box(p1.Tag),me.ahoo.wow.api.lifecycle.TransferOwner?)" to mapOf(
                "type" to "object",
                "properties" to mapOf("first" to mapOf("\$ref" to schemaRef("p1.Box(p1.Tag)"))),
            ),
        )
        val rewritten = NeutralSchemaKeys.rewrite(twoContexts(), defs) { null }
        rewritten.defs.keys.assert().containsExactlyInAnyOrder(
            "shop.order",
            "shop.order.Place",
            "shop.order.Amend",
            "shop.Item",
            "shop.Tag",
            "shop.Currency",
            "shop.OrderKind",
            "shop.Box(shop.Tag)",
            "shop.Pair(shop.Box(shop.Tag),wow.lifecycle.TransferOwner?)",
            // An argument no definition holds (`a.Uses`, written in place) is named as it would be defined.
            "shop.Page(List(shop.Outer.Inner?),shop.order.Place,shop.Uses)",
            "billing.invoice",
            "billing.Currency",
        )
        rewritten.defs.keys.filterNot(DefsKeys::isKey).assert().isEmpty()
        val routeParam = rewritten.contexts.first { it.name == "shop" }.routes.single().parameters.single()
        routeParam.schema.assert().isEqualTo(mapOf("\$ref" to schemaRef("shop.OrderKind")))
    }

    @Test
    fun `keys a system command by its name and leaves unresolved refs untouched`() {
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
            TransferOwner::class.java.name to mapOf("type" to "object"),
        )
        val rewritten = NeutralSchemaKeys.rewrite(fragment, defs) { null }
        rewritten.defs.keys.assert().containsExactlyInAnyOrder("shop.order", Lifecycle.TRANSFER_OWNER)
        rewritten.contexts.single().aggregates.single().commands.single().schema
            .assert().isEqualTo(schemaRef(Lifecycle.TRANSFER_OWNER))
        val sub = rewritten.contexts.single().subscriptions.single()
        sub.source.eventSchemas.assert().containsExactly(schemaRef("missing.Event"))
        sub.derives.assert().containsExactly(schemaRef("missing.Cmd"), "shop.order.Direct")
    }

    private fun contractTemplatesSource(pkg: String): String = """
        package $pkg
        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.BoundedContext
        import me.ahoo.wow.api.annotation.CreateAggregate
        @BoundedContext(name = "infra") object InfraContext
        data class ContractClause(val title: String)
        /** Create a contract template. */
        @CreateAggregate data class CreateContractTemplate(val name: String, val clause: ContractClause)
        /** Contract template created. */
        data class ContractTemplateCreated(val name: String, val clause: ContractClause)
        data class ApprovePurchaseTemplate(val approver: String)
        data class PurchaseTemplateApproved(val approver: String)
        object PurchaseOnly {
            data class Archive(val reason: String)
            data class Archived(val reason: String)
        }
        object SalesOnly {
            data class Archive(val reason: String)
            data class Archived(val reason: String)
        }
        class PurchaseContractTemplateState(val id: String) {
            var name: String = ""
            var archived: Boolean = false
            fun onSourcing(event: ContractTemplateCreated) { name = event.name }
            fun onSourcing(event: PurchaseTemplateApproved) { name = event.approver }
            fun onSourcing(event: PurchaseOnly.Archived) { archived = true }
        }
        @AggregateRoot class PurchaseContractTemplate(private val state: PurchaseContractTemplateState) {
            fun onCommand(command: CreateContractTemplate) = ContractTemplateCreated(command.name, command.clause)
            fun onCommand(command: ApprovePurchaseTemplate) = PurchaseTemplateApproved(command.approver)
            fun onCommand(command: PurchaseOnly.Archive) = PurchaseOnly.Archived(command.reason)
        }
        class SalesContractTemplateState(val id: String) {
            var name: String = ""
            var archived: Boolean = false
            fun onSourcing(event: ContractTemplateCreated) { name = event.name }
            fun onSourcing(event: SalesOnly.Archived) { archived = true }
        }
        @AggregateRoot class SalesContractTemplate(private val state: SalesContractTemplateState) {
            fun onCommand(command: CreateContractTemplate) = ContractTemplateCreated(command.name, command.clause)
            fun onCommand(command: SalesOnly.Archive) = SalesOnly.Archived(command.reason)
        }
    """.trimIndent()

    private fun compileContractTemplates(pkg: String): Manifest {
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(SourceFile.kotlin("ContractTemplates.kt", contractTemplatesSource(pkg)))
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
            .let { it.copyWith(service = ServiceInfo("infra-service")) }
    }

    @Test
    fun `a command or an event class shared across aggregates is a definition of each`() {
        val alpha = compileContractTemplates("alpha.infra")
        val beta = compileContractTemplates("beta.contracts")

        alpha.defs.keys.filterNot { it.startsWith("wow.") }.assert().containsExactlyInAnyOrder(
            "infra.purchase_contract_template",
            "infra.sales_contract_template",
            "infra.purchase_contract_template.CreateContractTemplate",
            "infra.sales_contract_template.CreateContractTemplate",
            "infra.purchase_contract_template.ContractTemplateCreated",
            "infra.sales_contract_template.ContractTemplateCreated",
            "infra.ContractClause",
            "infra.purchase_contract_template.ApprovePurchaseTemplate",
            "infra.purchase_contract_template.PurchaseTemplateApproved",
            "infra.purchase_contract_template.Archive",
            "infra.purchase_contract_template.Archived",
            "infra.sales_contract_template.Archive",
            "infra.sales_contract_template.Archived",
        )
        beta.defs.keys.assert().isEqualTo(alpha.defs.keys)

        val infra = alpha.contexts.single()
        infra.aggregates.forEach { aggregate ->
            val commands = aggregate.commands.filterNot { it.system }.associate { it.name to it.schema }
            val events = aggregate.events.associate { it.name to it.schema }
            (commands + events).forEach { (name, schema) ->
                schema.assert().isEqualTo(schemaRef("infra.${aggregate.name}.$name"))
            }
        }

        ManifestCompatibility.compare(alpha, beta).changes.assert().isEmpty()
    }

    private fun sharingAggregate(name: String, stateClass: String, description: String, renamed: String) =
        AggregateManifest(
            name = name,
            state = StateManifest(schemaRef(stateClass)),
            commands = listOf(
                CommandManifest("CreateTemplate", schema = schemaRef("a.CreateTemplate"), description = "Create"),
                CommandManifest("DivergentDesc", schema = schemaRef("a.DivergentDesc"), description = description),
                CommandManifest(renamed, schema = schemaRef("a.DivergentName")),
                CommandManifest("SharedUnresolved", schema = schemaRef("a.UnresolvedShared")),
            ),
            events = listOf(EventManifest("TemplateCreated", schema = schemaRef("a.TemplateCreated"))),
        )

    private fun sharingFragment(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "infra",
                aggregates = listOf(
                    sharingAggregate("purchase_contract_template", "a.PurchaseState", "Purchase desc", "RenamedA"),
                    sharingAggregate("sales_contract_template", "a.SalesState", "Sales desc", "RenamedB"),
                ),
                subscriptions = listOf(
                    SubscriptionManifest(
                        name = "TemplateSaga.onCreated",
                        kind = SubscriptionKind.SAGA,
                        source = SubscriptionSource(eventSchemas = listOf(schemaRef("a.TemplateCreated"))),
                        function = FunctionManifest(FunctionKind.SAGA, "infra", "TemplateSaga", "onCreated"),
                        derives = listOf(schemaRef("a.CreateTemplate")),
                    ),
                ),
            ),
        ),
        defs = mapOf("infra.Kept" to mapOf("type" to "string")),
    )

    private fun sharedDefs(): Map<String, Map<String, Any?>> = mapOf(
        "a.PurchaseState" to mapOf("type" to "object"),
        "a.SalesState" to mapOf("type" to "object"),
        "a.CreateTemplate" to mapOf(
            "type" to "object",
            "properties" to mapOf(
                "item" to mapOf("\$ref" to schemaRef("p1.Item")),
                "kept" to mapOf("\$ref" to schemaRef("infra.Kept")),
            ),
        ),
        "a.TemplateCreated" to mapOf(
            "type" to "object",
            "properties" to mapOf("item" to mapOf("\$ref" to schemaRef("p1.Item"))),
        ),
        "a.DivergentDesc" to mapOf("type" to "object"),
        "a.DivergentName" to mapOf("type" to "object"),
        "p1.Item" to mapOf("type" to "object"),
    )

    @Test
    fun `a shared payload is described by each entry, and by its class only where a member names it so`() {
        val rewritten = NeutralSchemaKeys.rewrite(sharingFragment(), sharedDefs()) { null }
        val each = listOf("infra.purchase_contract_template", "infra.sales_contract_template")
        rewritten.defs.keys.assert().containsExactlyInAnyOrderElementsOf(
            each + each.flatMap { listOf("$it.CreateTemplate", "$it.TemplateCreated", "$it.DivergentDesc") } +
                listOf("${each[0]}.RenamedA", "${each[1]}.RenamedB") +
                // The saga names these two by their classes, which two aggregates take.
                listOf("infra.CreateTemplate", "infra.TemplateCreated", "infra.Item", "infra.Kept"),
        )
        fun described(key: String) = (rewritten.defs.getValue(key) as Map<*, *>)["description"]
        described("${each[0]}.DivergentDesc").assert().isEqualTo("Purchase desc")
        described("${each[1]}.DivergentDesc").assert().isEqualTo("Sales desc")
        described("${each[0]}.CreateTemplate").assert().isEqualTo("Create")
        described("infra.CreateTemplate").assert().isNull()
        val infra = rewritten.contexts.single()
        infra.aggregates.forEach { aggregate ->
            aggregate.commands.single { it.name == "SharedUnresolved" }.schema
                .assert().isEqualTo(schemaRef("infra.${aggregate.name}.SharedUnresolved"))
        }
        val sub = infra.subscriptions.single()
        sub.source.eventSchemas.assert().containsExactly(schemaRef("infra.TemplateCreated"))
        sub.derives.assert().containsExactly(schemaRef("infra.CreateTemplate"))
    }

    @Test
    fun `a definition the fragment holds already keeps its key, which no other class takes`() {
        assertThrows<IllegalStateException> {
            NeutralSchemaKeys.rewrite(
                sharingFragment().copyWith(defs = mapOf("infra.Item" to mapOf("type" to "string"))),
                sharedDefs(),
            ) { null }
        }.message.assert().contains("infra.Item", "p1.Item")
    }
}
