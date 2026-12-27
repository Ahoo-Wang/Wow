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

import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.compiler.model.ModelSymbolProcessorProvider
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.compat.SchemaReferences
import me.ahoo.wow.manifest.tools.schema.NeutralSchemaKeys
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.URLClassLoader

/**
 * Two classes a context's definitions would name alike stop the build, which names both and the way out: a suffix that
 * told them apart would depend on the other class being there. `@Name` on one, or on a class around it, is the way out.
 */
@OptIn(ExperimentalCompilerApi::class)
class SameKeyClassesTest {
    object Billing {
        @Name("Address")
        data class BillingAddress(val street: String)
    }

    object Shipping {
        @Name("Address")
        data class ShippingAddress(val street: String, val dock: Int)

        @Name("Dock")
        data class DockAddress(val street: String, val dock: Int)

        /** What it holds is named after its own name. */
        @Name("Parcel")
        data class ParcelV2(val label: Label, val backup: Label?) {
            data class Label(val text: String)
        }

        /** A subtype that holds its base is described twice by the generator, which numbers it. */
        @Name("Tree")
        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
        sealed interface TreeV2 {
            data class Leaf(val size: Int) : TreeV2

            data class Node(val children: List<TreeV2>) : TreeV2
        }
    }

    class ClashingState(val id: String) {
        var billing: Billing.BillingAddress = Billing.BillingAddress("")
        var formerBilling: Billing.BillingAddress? = null
        var shipping: Shipping.ShippingAddress = Shipping.ShippingAddress("", 0)
        var formerShipping: Shipping.ShippingAddress? = null
    }

    class NamedState(val id: String) {
        var billing: Billing.BillingAddress = Billing.BillingAddress("")
        var formerBilling: Billing.BillingAddress? = null
        var dock: Shipping.DockAddress = Shipping.DockAddress("", 0)
        var formerDock: Shipping.DockAddress? = null
        var parcel: Shipping.ParcelV2 = Shipping.ParcelV2(Shipping.ParcelV2.Label(""), null)
        var tree: Shipping.TreeV2 = Shipping.TreeV2.Leaf(0)
    }

    /** A generic type a subtype of which holds it: the generator describes `Node<String>` twice, and numbers it. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    sealed interface Expr<T> {
        data class Leaf<T>(val value: T) : Expr<T>

        data class Node<T>(val children: List<Expr<T>>) : Expr<T>
    }

    class ExprState(val id: String) {
        var expr: Expr<String> = Expr.Leaf("")
        var former: Expr<String>? = null
    }

    @Name("Address/V2")
    data class MisnamedAddress(val street: String)

    @Name("")
    data class UnnamedAddress(val street: String)

    class MisnamedState(val id: String) {
        var address: MisnamedAddress = MisnamedAddress("")
        var former: MisnamedAddress? = null
    }

    class UnnamedState(val id: String) {
        var address: UnnamedAddress = UnnamedAddress("")
        var former: UnnamedAddress? = null
    }

    private fun obj(vararg refs: String): Map<String, Any?> = mapOf(
        "type" to "object",
        "properties" to refs.withIndex().associate { (at, key) -> "p$at" to Manifest.refSchema(key) },
    )

    private fun order(
        commands: List<CommandManifest> = emptyList(),
        events: List<EventManifest> = emptyList(),
    ): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "shop",
                aggregates = listOf(
                    AggregateManifest(
                        name = "order",
                        state = StateManifest(schemaRef("a.OrderState")),
                        commands = commands,
                        events = events,
                    ),
                ),
            ),
        ),
    )

    private fun refusal(fragment: Manifest, defs: Map<String, Map<String, Any?>>): String =
        assertThrows<IllegalStateException> { NeutralSchemaKeys.rewrite(fragment, defs) { null } }.message.orEmpty()

    @Test
    fun `two classes of one name in a context stop the build, naming both and what to do`() {
        val message = assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader)
                .complete(SchemaIntrospectorFixtures.stateFragment(ClashingState::class.java))
        }.message.orEmpty()
        message.assert().contains(
            "shop.Address",
            Billing.BillingAddress::class.java.name,
            Shipping.ShippingAddress::class.java.name,
            "@Name",
        )
    }

    @Test
    fun `a name of its own tells one apart, and what a named class encloses`() {
        val completed = SchemaIntrospector(javaClass.classLoader)
            .complete(SchemaIntrospectorFixtures.stateFragment(NamedState::class.java))
        fun classOf(key: String) = (completed.defs[key] as? Map<*, *>)?.get(CLASS_KEYWORD)
        classOf("shop.Address").assert().isEqualTo(Billing.BillingAddress::class.java.name)
        classOf("shop.Dock").assert().isEqualTo(Shipping.DockAddress::class.java.name)
        classOf("shop.Parcel.Label").assert().isEqualTo(Shipping.ParcelV2.Label::class.java.name)
        classOf("shop.Tree").assert().isEqualTo(Shipping.TreeV2::class.java.name)
        completed.defs.keys.filter { "TreeV2" in it }.assert().isEmpty()
        completed.defs.keys.assert().anyMatch { it.startsWith("shop.Tree.Node") }
    }

    @Test
    fun `a parameterized class described twice is no clash with itself`() {
        val completed = SchemaIntrospector(javaClass.classLoader)
            .complete(SchemaIntrospectorFixtures.stateFragment(ExprState::class.java))
        completed.defs.keys.filterNot(DefsKeys::isKey).assert().isEmpty()
        completed.defs.keys.filter { ".Node" in it }.assert().containsExactlyInAnyOrder(
            "shop.SameKeyClassesTest.Expr.Node-1(String)",
            "shop.SameKeyClassesTest.Expr.Node-2(String)",
        )
        SchemaReferences.check(completed, "shop.json")
    }

    @Test
    fun `a name of a class a payload holds is held to the rule of every name`() {
        listOf(
            MisnamedState::class.java to "@Name(\"Address/V2\") of ${MisnamedAddress::class.java.name} is not a name",
            UnnamedState::class.java to "@Name(\"\") of ${UnnamedAddress::class.java.name} is not a name",
        ).forEach { (state, problem) ->
            assertThrows<IllegalStateException> {
                SchemaIntrospector(javaClass.classLoader).complete(SchemaIntrospectorFixtures.stateFragment(state))
            }.message.assert().contains(problem, "Write a name of that form.")
        }
    }

    @Test
    fun `every clash is told at once`() {
        val message = refusal(
            order(),
            mapOf(
                "a.OrderState" to obj("a.Tag", "b.Tag", "c.Tag", "a.Line", "b.Line", "a.Only"),
                "a.Tag" to obj(),
                "b.Tag" to obj(),
                "c.Tag" to obj(),
                "a.Line" to obj(),
                "b.Line" to obj(),
                "a.Only" to obj(),
            ),
        )
        message.assert().contains("shop.Tag", "a.Tag", "b.Tag", "c.Tag", "shop.Line", "a.Line", "b.Line")
            .doesNotContain("a.Only")
    }

    @Test
    fun `a command and an event of one name, and a class named as an aggregate's state, are refused too`() {
        refusal(
            order(
                commands = listOf(CommandManifest("Close", schema = schemaRef("a.command.Close"))),
                events = listOf(EventManifest("Close", schema = schemaRef("a.event.Close"))),
            ),
            mapOf("a.OrderState" to obj(), "a.command.Close" to obj(), "a.event.Close" to obj()),
        ).assert().contains("shop.order.Close", "the command a.command.Close", "the event a.event.Close", "@Name")

        refusal(
            order(),
            mapOf("a.OrderState" to obj("a.order"), "a.order" to obj()),
        ).assert().contains("shop.order", "the state a.OrderState", "a.order")
    }

    @Test
    fun `one class as a command and an event of one name is one definition`() {
        val rewritten = NeutralSchemaKeys.rewrite(
            order(
                commands = listOf(CommandManifest("Close", schema = schemaRef("a.Close"), description = "Closes it.")),
                events = listOf(EventManifest("Close", schema = schemaRef("a.Close"))),
            ),
            mapOf("a.OrderState" to obj("a.Close"), "a.Close" to obj()),
        ) { null }
        rewritten.defs.keys.assert().containsExactly("shop.order", "shop.order.Close")
        rewritten.defs["shop.order"].assert().isEqualTo(obj("shop.order.Close"))
        (rewritten.defs.getValue("shop.order.Close") as Map<*, *>)["description"].assert().isEqualTo("Closes it.")
    }

    @Test
    fun `parameterized classes clash by their arguments`() {
        refusal(
            order(),
            mapOf(
                "a.OrderState" to obj("a.Page(a.Item)", "a.Page(b.Item)"),
                "a.Page(a.Item)" to obj(),
                "a.Page(b.Item)" to obj(),
            ),
        ).assert().contains("shop.Page(shop.Item)", "a.Page(a.Item)", "a.Page(b.Item)")
    }

    /** A domain two packages of which each hold an `Address`, the second one annotated with [named]. */
    private fun compiled(named: String): Manifest {
        fun address(pkg: String, annotation: String) = SourceFile.kotlin(
            "$pkg.kt",
            "package $pkg\n${annotation}data class Address(val city: String)",
        )
        val domain = SourceFile.kotlin(
            "Orders.kt",
            """
            package orders
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate
            @BoundedContext(name = "shop") object ShopContext
            @CreateAggregate
            data class Place(val bill: billing.Address, val ship: shipping.Address, val dock: shipping.Address?)
            data class Placed(val bill: billing.Address, val ship: shipping.Address)
            class OrderState(val id: String) {
                var bill: billing.Address? = null
                fun onSourcing(event: Placed) { bill = event.bill }
            }
            @AggregateRoot class Order(private val state: OrderState) {
                fun onCommand(command: Place) = Placed(command.bill, command.ship)
            }
            """.trimIndent(),
        )
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(address("billing", ""), address("shipping", named), domain)
            configureKsp {
                symbolProcessorProviders += ModelSymbolProcessorProvider()
                processorOptions["wow.model"] = "generate"
            }
            jvmTarget = "21"
        }
        val result = compilation.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        val fragment = compilation.workingDir.walkTopDown()
            .single { it.isFile && it.extension == "json" && "/${Manifest.FRAGMENT_DIRECTORY}/" in it.invariantSeparatorsPath }
        return URLClassLoader(arrayOf(result.outputDirectory.toURI().toURL()), javaClass.classLoader).use {
            SchemaIntrospector(it).complete(ManifestJson.read(fragment))
        }
    }

    @Test
    fun `a domain whose two packages each hold a class of one name builds once one is named`() {
        assertThrows<IllegalStateException> { compiled(named = "") }.message.assert()
            .contains("- shop.Address: ", "billing.Address and shipping.Address", "@Name")
        val named = compiled(named = "@me.ahoo.wow.api.annotation.Name(\"ShippingAddress\") ")
        named.defs.keys.assert().contains("shop.Address", "shop.ShippingAddress")
    }
}
