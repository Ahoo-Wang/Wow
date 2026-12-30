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

package me.ahoo.wow.compiler.model

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import me.ahoo.test.asserts.assert
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import java.io.OutputStream

/**
 * The files a generated model and a state's query fields declare to KSP include the class a supertype written through a
 * type alias names, beside the alias's own (#10006), so an incremental build writes them again when either changes:
 * KSP's `getAllSuperTypes()` gives such a supertype as the alias alone.
 */
@OptIn(ExperimentalCompilerApi::class)
class AliasedSupertypeOriginsTest {
    private fun source(name: String, content: String) = SourceFile.kotlin(name, content.trimIndent())

    private val sources = listOf(
        source(
            "ShopContext.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.BoundedContext

            @BoundedContext(name = "shop")
            object ShopContext
            """,
        ),
        source(
            "Cart.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateId
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate data class OpenCart(@AggregateId val id: String)
            data class CartOpened(val id: String)

            @AggregateRoot
            class Cart(private val state: CartState) : RootBase() {
                fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)
            }
            """,
        ),
        source(
            "CartState.kt",
            """
            package sample

            class CartState : StateBase() {
                fun onSourcing(event: CartOpened) = Unit
            }
            """,
        ),
        source("RootParent.kt", "package sample\n\nabstract class RootParent\n"),
        // No property of its own: its file is an origin as a supertype's, not as a class a query path walks into.
        source("StateParent.kt", "package sample\n\nabstract class StateParent\n"),
        source("Aliases.kt", "package sample\n\ntypealias RootBase = RootParent\ntypealias StateBase = StateParent\n"),
    )

    private val accessSources = listOf(
        source(
            "ShopContext.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.BoundedContext

            @BoundedContext(name = "shop")
            object ShopContext
            """,
        ),
        source(
            "Order.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateId
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.CreateAggregate

            @CreateAggregate data class OpenOrder(@AggregateId val id: String)
            data class OrderOpened(val id: String)

            @AggregateRoot
            class Order(private val state: OrderState) : RootBase() {
                fun onCommand(command: OpenOrder): OrderOpened = OrderOpened(command.id)
            }
            """,
        ),
        source(
            "OrderState.kt",
            """
            package sample

            class OrderState : StateBase() {
                fun onSourcing(event: OrderOpened) = Unit
            }
            """,
        ),
        source("RootParent.kt", "package sample\n\nabstract class RootParent\n"),
        source(
            "StateParent.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.Access

            abstract class StateParent {
                @Access val department: DeptAlias = DeptId(Region.NORTH)
                @Access val regions: RegionList = listOf(Region.NORTH)
                @Access val day: java.time.DayOfWeek = java.time.DayOfWeek.MONDAY
            }
            """,
        ),
        source(
            "Aliases.kt",
            "package sample\n\ntypealias RootBase = RootParent\ntypealias StateBase = StateParent\n",
        ),
        source(
            "AccessAliases.kt",
            """
            package sample

            typealias DeptAlias = DeptId
            typealias RegionAlias = Region
            typealias RegionList = List<RegionAlias>
            """,
        ),
        source("DeptId.kt", "package sample\n\n@JvmInline value class DeptId(val region: RegionAlias)\n"),
        source("Region.kt", "package sample\n\nenum class Region { NORTH, SOUTH }\n"),
    )

    /** A code generator that records the origins each file it writes declares, by file name. */
    private class Recording(private val delegate: CodeGenerator) : CodeGenerator by delegate {
        val origins = linkedMapOf<String, List<String>>()

        override fun createNewFile(
            dependencies: Dependencies,
            packageName: String,
            fileName: String,
            extensionName: String,
        ): OutputStream {
            origins[fileName] = dependencies.originatingFiles.map { it.fileName }
            return delegate.createNewFile(dependencies, packageName, fileName, extensionName)
        }
    }

    private fun compileOrigins(sources: List<SourceFile>): Map<String, List<String>> {
        val recorded = linkedMapOf<String, List<String>>()
        val provider = SymbolProcessorProvider { environment ->
            val recording = Recording(environment.codeGenerator)
            val delegate = ModelSymbolProcessor(
                mode = ModelSymbolProcessor.Mode.GENERATE,
                codeGenerator = recording,
                logger = environment.logger,
                manifest = ModelSymbolProcessor.ManifestOptions(null, null, KotlinVersion.CURRENT),
            )
            object : SymbolProcessor by delegate {
                override fun finish() {
                    delegate.finish()
                    recorded += recording.origins
                }
            }
        }
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            this.sources = sources
            configureKsp { symbolProcessorProviders += provider }
            jvmTarget = "21"
        }
        val result = compilation.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        return recorded
    }

    @Test
    fun `a model and a state's query fields declare the files of supertypes written through aliases`() {
        val recorded = compileOrigins(sources)
        // The class an alias names, and the alias itself: a change to either changes what is generated.
        recorded.getValue("CartModel").assert().contains("RootParent.kt", "StateParent.kt", "Aliases.kt")
        recorded.getValue("CartStateProperties").assert().contains("StateParent.kt", "Aliases.kt")
    }

    @Test
    fun `every alias a supertype is written through is an origin, one of its type arguments too, and nothing else`() {
        fun file(name: String, declaration: String) = source("$name.kt", "package sample\n\n$declaration\n")
        val chained = listOf(
            sources.first(),
            source(
                "Cart.kt",
                """
                package sample

                import me.ahoo.wow.api.annotation.AggregateId
                import me.ahoo.wow.api.annotation.AggregateRoot
                import me.ahoo.wow.api.annotation.CreateAggregate

                @CreateAggregate data class OpenCart(@AggregateId val id: String)
                data class CartOpened(val id: String)

                @AggregateRoot
                class Cart(private val state: CartState) {
                    fun onCommand(command: OpenCart): CartOpened = CartOpened(command.id)
                }
                """,
            ),
            file("CartState", "class CartState : OuterBase() {\n    fun onSourcing(event: CartOpened) = Unit\n}"),
            file("OuterBase", "typealias OuterBase = InnerBase"),
            file("InnerBase", "typealias InnerBase = Keyed<KeyAlias>"),
            file("Keyed", "abstract class Keyed<K>"),
            file("KeyAlias", "typealias KeyAlias = Key"),
            // The query fields read no property of a key.
            file("Key", "class Key(val code: String)"),
            file("Unrelated", "class Unrelated(val note: String)"),
        )
        val recorded = compileOrigins(chained)
        val hierarchy = arrayOf("Cart.kt", "CartState.kt", "OuterBase.kt", "InnerBase.kt", "Keyed.kt", "KeyAlias.kt")
        recorded.getValue("CartStateProperties").assert().containsExactlyInAnyOrder(*hierarchy)
        recorded.getValue("CartModel").assert().contains(*hierarchy)
    }

    @Test
    fun `state access declares aliased supertypes, type aliases, value classes, and enums as origins`() {
        val recorded = compileOrigins(accessSources)
        recorded.getValue("OrderStateAccess").assert().containsExactlyInAnyOrder(
            "Order.kt",
            "OrderState.kt",
            "RootParent.kt",
            "StateParent.kt",
            "Aliases.kt",
            "AccessAliases.kt",
            "DeptId.kt",
            "Region.kt",
        )
    }
}
