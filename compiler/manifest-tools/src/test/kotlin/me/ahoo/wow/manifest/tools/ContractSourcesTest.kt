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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.PublishedManifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.SnapshotManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.codegen.ContractSources
import me.ahoo.wow.manifest.tools.codegen.StateFields
import me.ahoo.wow.manifest.tools.schema.KotlinNames
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ContractSourcesTest {
    @TempDir
    lateinit var directory: File

    // The state of the compiler's QueryPropertiesTest, whose <State>Properties names these paths.
    enum class Status { NEW, PAID }

    @JvmInline
    value class Sku(val value: String)

    data class Line(val sku: Sku, val quantity: Int, val parent: Line? = null)

    data class Address(val city: String, @JsonProperty("zip") val postalCode: String)

    @JsonIgnoreProperties("draft")
    class OrderState(val id: String) {
        var customerId: String? = null
            private set
        var status: Status = Status.NEW
        var address: Address? = null
        var lines: List<Line> = emptyList()
        var attributes: Map<String, String> = emptyMap()
        var tags: Set<String> = emptySet()
        var totalURLCount: Int = 0

        // Members Wow's JSON leaves out are vals: a var it leaves out is in no snapshot, which the build refuses (#9181).
        @JsonIgnore
        val secret: String = ""
        val draft: String = ""

        @Suppress("unused")
        private val hidden: Int = 0
        val computed: Int get() = 1
    }

    private fun aggregate(
        name: String = "order",
        state: String = OrderState::class.java.name,
        queries: List<QueryManifest> = listOf(QueryManifest("snapshot"), QueryManifest("events")),
    ) = AggregateManifest(
        name = name,
        description = "An order */ of the shop",
        state = StateManifest(Manifest.schemaRef(state)),
        snapshot = SnapshotManifest(enabled = true),
        commands = listOf(CommandManifest("PlaceOrder", schema = Manifest.schemaRef("shop.api.order.PlaceOrder"))),
        events = listOf(EventManifest("OrderPlaced", schema = Manifest.schemaRef("shop.api.OrderPlaced"))),
        queries = queries,
        ownership = Ownership.TENANT,
    )

    /** The contract of a context `shop-ordering` of [aggregates], its schemas introspected as the plugin does. */
    private fun contract(vararg aggregates: AggregateManifest): Manifest {
        val context = ContextManifest("shop-ordering", description = "Takes orders", aggregates = aggregates.toList())
        val baseDefs = mapOf(
            "shop.api.order.PlaceOrder" to mapOf("type" to "object", CLASS_KEYWORD to "shop.api.order.PlaceOrder"),
            "shop.api.OrderPlaced" to mapOf("type" to "object", CLASS_KEYWORD to "shop.api.OrderPlaced"),
        )
        val missingStates = aggregates.map { Manifest.schemaKey(it.state.schema) }
            .filter { runCatching { Class.forName(it) }.isFailure }
            .associateWith { mapOf("type" to "object", CLASS_KEYWORD to it) }
        val fragment = Manifest(contexts = listOf(context), defs = baseDefs + missingStates)
        return SchemaIntrospector(javaClass.classLoader).complete(fragment)
    }

    /** The `<Context>Contract` of the one context of [contract]. */
    private fun contractOf(contract: Manifest, queryFields: Boolean): ContractSources.Source =
        ContractSources.of(contract.contexts.single(), contract.defs, PACKAGES, queryFields)

    @Test
    fun `the state's paths should be named as the compiler names them`() {
        val completed = contract(aggregate())
        val stateRef = completed.contexts.single().aggregates.single().state.schema
        StateFields.of(stateRef, completed.defs).map { it.path }.associateBy(
            me.ahoo.wow.manifest.QueryFieldNames::constantOf,
        ).assert().isEqualTo(
            // QueryPropertiesTest's `a state's properties are its serialized paths under state`, without the system fields.
            mapOf(
                "STATE__ID" to "state.id",
                "STATE__CUSTOMER_ID" to "state.customerId",
                "STATE__STATUS" to "state.status",
                "STATE__ADDRESS" to "state.address",
                "STATE__ADDRESS__CITY" to "state.address.city",
                "STATE__ADDRESS__ZIP" to "state.address.zip",
                "STATE__LINES" to "state.lines",
                "STATE__LINES__SKU" to "state.lines.sku",
                "STATE__LINES__QUANTITY" to "state.lines.quantity",
                "STATE__LINES__PARENT" to "state.lines.parent",
                "STATE__ATTRIBUTES" to "state.attributes",
                "STATE__TAGS" to "state.tags",
                "STATE__TOTAL_URL_COUNT" to "state.totalURLCount",
                // A computed property Jackson writes into the snapshot: read-only, and queried as any other.
                "STATE__COMPUTED" to "state.computed",
            ),
        )
    }

    @Test
    fun `a state's unwrapped properties, in its schema's allOf parts, should be paths as its JSON writes them`() {
        // #7524: the reader queries them as any other property, so the contract names them (QueryFieldNames).
        val completed = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(PrefixedHome::class.java))
        StateFields.of(
            completed.contexts.single().aggregates.single().state.schema,
            completed.defs
        ).map { it.path }.assert()
            .containsExactlyInAnyOrder("state.sku", "state.home_street", "state.home_zip", "state.home_note")
    }

    @Test
    fun `each constant should be typed as the state's view types its property`() {
        val text = contractOf(contract(aggregate()), queryFields = true).text
        text.assert().contains(
            "public val STATE__ID: me.ahoo.wow.api.query.QueryField<kotlin.String> = me.ahoo.wow.api.query.QueryField.of(\"state.id\")",
            "public val STATE__CUSTOMER_ID: me.ahoo.wow.api.query.QueryField<kotlin.String?> = me.ahoo.wow.api.query.QueryField.of(\"state.customerId\")",
            "public val STATE__LINES__QUANTITY: me.ahoo.wow.api.query.QueryField<kotlin.Int> = me.ahoo.wow.api.query.QueryField.of(\"state.lines.quantity\")",
            "public val STATE__ATTRIBUTES: me.ahoo.wow.api.query.QueryField<kotlin.collections.Map<kotlin.String, kotlin.String>> = me.ahoo.wow.api.query.QueryField.of(\"state.attributes\")",
        )
        // The view copies the enumeration, and the constant names the copy, as a reader of the view compares it.
        val view = Regex(
            "public val STATE__STATUS: me.ahoo.wow.api.query.QueryField<([^>]+)>"
        ).find(text)!!.groupValues[1]
        view.assert().endsWith(".Status")
    }

    @Test
    fun `a schema walk should follow nullable alternatives and stop at leaves, cycles and missing definitions`() {
        val defs = mapOf(
            "S" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "owner" to mapOf("anyOf" to listOf(mapOf("type" to "null"), mapOf("\$ref" to "#/\$defs/P"))),
                    "kind" to mapOf("oneOf" to listOf(mapOf("\$ref" to "#/\$defs/A"), mapOf("\$ref" to "#/\$defs/B"))),
                    "1st" to mapOf("type" to "string"),
                    "first-name" to mapOf("type" to "string"),
                    "grid" to mapOf("type" to "array", "items" to mapOf("type" to "array", "items" to mapOf("\$ref" to "#/\$defs/P"))),
                    "missing" to mapOf("\$ref" to "#/\$defs/Missing"),
                ),
            ),
            "P" to mapOf("type" to "object", "properties" to mapOf("self" to mapOf("\$ref" to "#/\$defs/P"), "name" to mapOf("type" to "string"))),
        )
        StateFields.of("#/\$defs/S", defs).map { it.path }.assert().containsExactly(
            "state.owner",
            "state.owner.self",
            "state.owner.name",
            "state.kind",
            "state.first-name",
            "state.grid",
            "state.grid.self",
            "state.grid.name",
            "state.missing",
        )
        StateFields.of("#/\$defs/Missing", defs).assert().isEmpty()
    }

    @Test
    fun `the context object should hold the aggregate's type, ref, facts and query fields`() {
        val source = contractOf(contract(aggregate()), queryFields = true)
        source.path.assert().isEqualTo("shop/api/ShopOrderingContract.kt")
        source.text.assert().startsWith("// Generated by the Wow Gradle plugin").contains(
            "package shop.api\n",
            " * Takes orders\n",
            "public object ShopOrderingContract {",
            "public const val NAME: kotlin.String = \"shop-ordering\"",
            " * An order *&#47; of the shop\n",
            "public object Order : me.ahoo.wow.api.query.SnapshotProperties() {",
            "public const val CONTEXT: kotlin.String = ShopOrderingContract.NAME",
            "public const val NAME: kotlin.String = \"order\"",
            "public val TYPE: me.ahoo.wow.api.aggregate.AggregateType = me.ahoo.wow.api.aggregate.AggregateType(CONTEXT, NAME)",
            "public val OWNERSHIP: me.ahoo.wow.api.aggregate.Ownership = me.ahoo.wow.api.aggregate.Ownership.TENANT",
            "public val ID_SOURCE: me.ahoo.wow.api.aggregate.AggregateIdSource = me.ahoo.wow.api.aggregate.AggregateIdSource.ASSIGNED",
            "public const val SNAPSHOT: kotlin.Boolean = true",
            "public val QUERY_MODELS: kotlin.collections.List<kotlin.String> = kotlin.collections.listOf(\"snapshot\", \"events\")",
            "public fun ref(tenantId: kotlin.String, id: kotlin.String): me.ahoo.wow.api.aggregate.AggregateRef = TYPE.ref(tenantId, id)",
            "public fun unassigned(tenantId: kotlin.String): me.ahoo.wow.api.aggregate.AggregateRef = TYPE.unassigned(tenantId)",
            "public const val QUALIFIED_NAME: kotlin.String = \"shop-ordering.order\"",
            "public object Commands {",
            "public const val PLACE_ORDER: kotlin.String = \"shop-ordering.order.PlaceOrder\"",
            "public val STATE__ADDRESS__ZIP: me.ahoo.wow.api.query.QueryField<kotlin.String> = me.ahoo.wow.api.query.QueryField.of(\"state.address.zip\")",
        )
    }

    @Test
    fun `an aggregate whose id is its owner's should say so`() {
        val owned = aggregate().copyWith(ownership = Ownership.OWNER, idSource = AggregateIdSource.OWNER)
        contractOf(contract(owned), queryFields = false).text.assert().contains(
            "public val ID_SOURCE: me.ahoo.wow.api.aggregate.AggregateIdSource = me.ahoo.wow.api.aggregate.AggregateIdSource.OWNER",
        )
    }

    @Test
    fun `descriptions holding block comment openers or closers should be escaped in KDoc`() {
        val glob = aggregate().copyWith(description = "Accepts /files/* and /*/ paths")
        val text = contractOf(contract(glob), queryFields = false).text
        text.assert().contains(" * Accepts /files&#47;* and &#47;*&#47; paths\n")
        text.assert().doesNotContain("/files/*").doesNotContain("/*/")
    }

    private fun subscription(name: String, kind: SubscriptionKind = SubscriptionKind.SAGA): SubscriptionManifest {
        val (processor, function) = name.substringBeforeLast('.', "") to name.substringAfterLast('.')
        return SubscriptionManifest(
            name = name,
            kind = kind,
            source = SubscriptionSource(context = "shop-ordering", aggregates = listOf("order")),
            function = FunctionManifest(FunctionKind.SAGA, "shop-ordering", processor.ifEmpty { name }, function),
        )
    }

    /** The `<Context>Contract` of a context `shop-ordering` with [subscriptions]. */
    private fun waitsOf(vararg subscriptions: SubscriptionManifest): String {
        val contract = contract(aggregate())
        val context = contract.contexts.single().copyWith(subscriptions = subscriptions.toList())
        return ContractSources.of(context, contract.defs, PACKAGES, queryFields = false).text
    }

    @Test
    fun `the context object should hold its wait hops, a stage's and each subscription's`() {
        val text = waitsOf(
            subscription("OrderProcessSaga.onOrderSubmitted"),
            subscription("OrderSummaryProjection.onEvent", SubscriptionKind.PROJECTION),
        )
        text.assert().contains(
            "public object Wait {",
            "public val ACCEPTED: me.ahoo.wow.api.result.Hop = me.ahoo.wow.api.result.Hop.accepted(ShopOrderingContract.NAME)",
            "public val COMMITTED: me.ahoo.wow.api.result.Hop = me.ahoo.wow.api.result.Hop.committed(ShopOrderingContract.NAME)",
            "public val SNAPSHOT: me.ahoo.wow.api.result.Hop = me.ahoo.wow.api.result.Hop.snapshot(ShopOrderingContract.NAME)",
            "public val QUERYABLE: me.ahoo.wow.api.result.Hop = me.ahoo.wow.api.result.Hop.queryable(ShopOrderingContract.NAME)",
            "/** Until `OrderProcessSaga.onOrderSubmitted`, a saga, handled the commit. */",
            "public val ORDER_PROCESS_SAGA__ON_ORDER_SUBMITTED: me.ahoo.wow.api.result.Hop = " +
                "me.ahoo.wow.api.result.Hop.handled(\"OrderProcessSaga.onOrderSubmitted\", ShopOrderingContract.NAME)",
            "/** Until `OrderSummaryProjection.onEvent`, a projection, handled the commit. */",
            "public val ORDER_SUMMARY_PROJECTION__ON_EVENT: me.ahoo.wow.api.result.Hop",
        )
        // A context without subscriptions still has its stages.
        waitsOf().assert().contains("public object Wait {", "public val QUERYABLE:")
            .doesNotContain("Hop.handled(")
    }

    @Test
    fun `a saga's receipt handler should have a hop when it handles a commit, and none when it handles rejections alone`() {
        val text = waitsOf(
            subscription("OrderSaga.onPaid"),
            subscription("OrderSaga.onReserveRejected").copyWith(rejected = emptyList()),
            subscription("OrderSaga.onReserved").copyWith(committed = emptyList()),
            subscription("OrderSaga.onRestockSettled").copyWith(rejected = emptyList(), committed = emptyList()),
        )
        text.assert().contains(
            "public val ORDER_SAGA__ON_PAID: me.ahoo.wow.api.result.Hop",
            "public val ORDER_SAGA__ON_RESERVED: me.ahoo.wow.api.result.Hop",
            "public val ORDER_SAGA__ON_RESTOCK_SETTLED: me.ahoo.wow.api.result.Hop",
        ).doesNotContain("ON_RESERVE_REJECTED", "onReserveRejected")
    }

    @Test
    fun `a subscription's hop is named after its processor and its function`() {
        ContractSources.waitName("OrderProcessSaga.onOrderSubmitted").assert()
            .isEqualTo("ORDER_PROCESS_SAGA__ON_ORDER_SUBMITTED")
        ContractSources.waitName("HTTPNotifier.onOrderShipped").assert().isEqualTo("HTTP_NOTIFIER__ON_ORDER_SHIPPED")
        ContractSources.waitName("audit").assert().isEqualTo("AUDIT")
    }

    @Test
    fun `two subscriptions, or a subscription and a stage, of one constant name should fail the generation`() {
        assertThrows<IllegalStateException> {
            waitsOf(subscription("OrderSaga.onPaid"), subscription("Order_Saga.on_paid"))
        }.message.assert().contains(
            "The subscription Order_Saga.on_paid of shop-ordering and the subscription OrderSaga.onPaid",
            "ShopOrderingContract.Wait.ORDER_SAGA__ON_PAID",
        )
        assertThrows<IllegalStateException> { waitsOf(subscription("snapshot")) }
            .message.assert().contains("the stage SNAPSHOT")
    }

    @Test
    fun `command constants are named in upper snake case`() {
        ContractSources.commandName("SubmitOrder").assert().isEqualTo("SUBMIT_ORDER")
        ContractSources.commandName("ApplyHTTPSpec").assert().isEqualTo("APPLY_HTTP_SPEC")
        ContractSources.commandName("V2Import").assert().isEqualTo("V2_IMPORT")
        ContractSources.commandName("2fa-reset").assert().isEqualTo("_2FA_RESET")
    }

    @Test
    fun `rejection codes should be constants of the aggregates' and the context's Errors objects`() {
        val errors = listOf(
            ErrorManifest("shop-ordering.order.invalid-items", 422, "An order has items."),
            ErrorManifest("shop-ordering.order.wrong-status", 409),
            ErrorManifest("shop-ordering.closed", 503, "The shop is closed."),
            ErrorManifest("shop-ordering.order.nested.code", 422),
            ErrorManifest("shop-ordering.404", 404),
        )
        val context = ContextManifest("shop-ordering", aggregates = listOf(aggregate()), errors = errors)
        val text = contractOf(Manifest(contexts = listOf(context)), queryFields = false).text
        text.assert().contains(
            "    /** The rejection codes the context shares. */\n    @me.ahoo.wow.api.annotation.WowGenerated\n    public object Errors {",
            "        /** The shop is closed. (HTTP 503) */\n        public const val CLOSED: kotlin.String = \"shop-ordering.closed\"",
            "public const val ORDER__NESTED__CODE: kotlin.String = \"shop-ordering.order.nested.code\"",
            "public const val _404: kotlin.String = \"shop-ordering.404\"",
            "        /** The aggregate's rejection codes, each the full code. */\n        @me.ahoo.wow.api.annotation.WowGenerated\n        public object Errors {",
            "            /** An order has items. (HTTP 422) */\n" +
                "            public const val INVALID_ITEMS: kotlin.String = \"shop-ordering.order.invalid-items\"",
            "public const val WRONG_STATUS: kotlin.String = \"shop-ordering.order.wrong-status\"",
        )
        // A context without codes has no Errors object.
        contractOf(contract(aggregate()), queryFields = false).text.assert().doesNotContain("Errors")
    }

    @Test
    fun `without wow-query-api, or with a withheld state, there should be no query fields`() {
        val plain = contractOf(contract(aggregate()), queryFields = false).text
        plain.assert().contains("public object Order {").doesNotContain("QueryField", "SnapshotProperties")
        val withheld = contract(aggregate()).let {
            val stateKey = Manifest.schemaKey(it.contexts.single().aggregates.single().state.schema)
            it.copyWith(
                defs = it.defs + (stateKey to mapOf("type" to "object", CLASS_KEYWORD to OrderState::class.java.name))
            )
        }
        contractOf(withheld, queryFields = true).text.assert()
            .contains("public object Order : me.ahoo.wow.api.query.SnapshotProperties() {").doesNotContain("STATE__")
    }

    @Test
    fun `an aggregate's commands are constants of its Commands object, mounted ones left out, none without commands`() {
        fun source(vararg commands: CommandManifest) = contractOf(
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "inventory",
                        aggregates = listOf(
                            AggregateManifest(
                                name = "stock",
                                state = StateManifest(Manifest.schemaRef("StockState")),
                                commands = commands.toList(),
                            ),
                        ),
                    ),
                ),
            ),
            queryFields = false,
        ).text
        source(
            CommandManifest("Reserve", schema = Manifest.schemaRef("Reserve")),
            CommandManifest("Release", schema = Manifest.schemaRef("Release")),
            CommandManifest("Import", schema = Manifest.schemaRef("Import"), mounted = true),
        ).assert().contains(
            "public const val RELEASE: kotlin.String = \"inventory.stock.Release\"\n\n" +
                "            /** `Reserve` */\n" +
                "            public const val RESERVE: kotlin.String = \"inventory.stock.Reserve\"",
        ).doesNotContain("IMPORT")
        source().assert().doesNotContain("object Commands")
    }

    @Test
    fun `a context's code should be in its contract package, wherever its classes are`() {
        // Its classes are in no package: the package is the one its domain module declares.
        val aggregate = AggregateManifest(
            name = "stock-item",
            state = StateManifest(Manifest.schemaRef("StockState")),
            commands = listOf(CommandManifest("Reserve", schema = Manifest.schemaRef("Reserve"))),
            events = listOf(EventManifest("Reserved", schema = Manifest.schemaRef("Reserved"))),
        )
        val source = contractOf(
            Manifest(contexts = listOf(ContextManifest("inventory", aggregates = listOf(aggregate)))),
            queryFields = false,
        )
        source.path.assert().isEqualTo("inventory/api/InventoryContract.kt")
        source.text.assert().contains("package inventory.api\n", "public object StockItem {")
    }

    @Test
    fun `a segment of the contract package that is a Kotlin keyword should be quoted`() {
        val context = contract(aggregate()).contexts.single()
        val source = ContractSources.of(
            context,
            contract(aggregate()).defs,
            mapOf(context.name to "shop.object.in"),
            false
        )
        source.path.assert().isEqualTo("shop/object/in/ShopOrderingContract.kt")
        source.text.assert().contains("package shop.`object`.`in`\n")
        KotlinNames.qualified("a.fun.Outer\$val").assert().isEqualTo("a.`fun`.Outer.`val`")
        KotlinNames.qualified("com.example.order.OrderView").assert().isEqualTo("com.example.order.OrderView")
    }

    @Test
    fun `the package should be the one the context's classes share`() {
        PeerContracts.packageOf(listOf("shop.api.AddItem", "shop.api.cart.ItemAdded")).assert().isEqualTo("shop.api")
        PeerContracts.packageOf(listOf("shop.api.AddItem", "billing.Pay")).assert().isEmpty()
        PeerContracts.packageOf(listOf("AddItem")).assert().isEmpty()
        PeerContracts.packageOf(emptyList()).assert().isEmpty()
    }

    @Test
    fun `names should become Pascal case`() {
        ContractSources.pascal("eshop-inventory").assert().isEqualTo("EshopInventory")
        ContractSources.pascal("order_item.line").assert().isEqualTo("OrderItemLine")
        ContractSources.pascal("cart").assert().isEqualTo("Cart")
    }

    @Test
    fun `the tools should write a file per context and per state view, and clear what an earlier run left`() {
        val output = File(directory, "out").apply { mkdirs() }
        val resources = File(directory, "resources").apply { mkdirs() }
        val stale = File(output, "Stale.kt").apply { writeText("") }
        val staleList = File(resources, PeerContracts.STATE_VIEWS_RESOURCE).apply {
            parentFile.mkdirs()
            writeText("shop.api.StaleView\n")
        }
        val contractFile = File(directory, "contract.json").also { ManifestJson.write(contract(aggregate()), it) }
        val classpath = System.getProperty("java.class.path").split(File.pathSeparator).map(::File)
        val packages = File(directory, "contract-package.properties").apply { writeText("shop-ordering=shop.api\n") }
        ManifestTools.generateContractSources(
            listOf(contractFile, File(directory, "absent.json")),
            listOf(packages),
            classpath,
            output,
            resources,
        )
            .assert().isEqualTo(2)
        stale.exists().assert().isFalse()
        File(output, "shop/api/ShopOrderingContract.kt").readText().assert().contains("STATE__LINES__SKU")
        File(output, "shop/api/OrderStateView.kt").readText().assert()
            .contains("@me.ahoo.wow.api.read.StateView(\"shop-ordering.order\")")
        // The jar lists the view it generates, and only it, by its binary name.
        staleList.readText().assert().isEqualTo("#format 1\nshop.api.OrderStateView\n")
        // Without wow-query-api on the class path, no query field.
        ManifestTools.generateContractSources(listOf(contractFile), listOf(packages), emptyList(), output, resources)
        File(output, "shop/api/ShopOrderingContract.kt").readText().assert().doesNotContain("STATE__")
        ManifestTools.generateContractSources(emptyList(), emptyList(), classpath, output, resources).assert().isZero()
        output.exists().assert().isFalse()
        resources.exists().assert().isFalse()
    }

    @Test
    fun `the views' list should name each generated view, sorted, and no state that has none`() {
        val withheld = aggregate().copyWith(name = "withheld", state = StateManifest(Manifest.schemaRef("Withheld")))
        val empty = aggregate().copyWith(name = "empty", state = StateManifest(Manifest.schemaRef("Empty")))
        val base = contract(aggregate())
        val baseStateRef = base.contexts.single().aggregates.single().state.schema
        val context = base.contexts.single().let {
            it.copyWith(
                aggregates = it.aggregates + withheld + empty,
                published = it.published + PublishedManifest("withheld", "t", includeState = false),
            )
        }
        val manifest = base.copyWith(
            contexts = listOf(context),
            defs = base.defs + ("Withheld" to base.defs.getValue(Manifest.schemaKey(baseStateRef))) +
                ("Empty" to mapOf("type" to "object", CLASS_KEYWORD to "Empty")),
        )
        val views = ContractSources.viewsOf(manifest, PACKAGES)
        views.assert().containsExactly("shop.api.OrderStateView")
        val generated = ContractSources.of(manifest, PACKAGES, queryFields = false) { false }
            .map { it.path }.filter { it.endsWith("View.kt") }
        generated.assert().containsExactly("shop/api/OrderStateView.kt")
    }

    private companion object {
        /** The contract package of each context of the tests, as its domain module declares it. */
        val PACKAGES = mapOf("shop-ordering" to "shop.api", "probe" to "probe.api", "inventory" to "inventory.api")
    }
}
