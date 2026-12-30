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
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import me.ahoo.test.asserts.assert
import me.ahoo.wow.compiler.model.aggregate.RootStateResolver
import me.ahoo.wow.compiler.model.source.QueryPropertiesSource
import me.ahoo.wow.compiler.model.symbol.QueryLeaves
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import java.io.OutputStream

/**
 * The origins a state's `<State>Properties` declares to KSP: every file its paths are read from, the root's, the
 * state's, each class a path walks into with its supertypes, and a type a path ends at by the alternatives it lists,
 * so an incremental build writes it again when any of them changes.
 */
@OptIn(ExperimentalCompilerApi::class)
class QueryPropertiesOriginsTest {
    private fun source(name: String, content: String) = SourceFile.kotlin(name, content.trimIndent())

    private val sources = listOf(
        source(
            "Cargo.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot

            data class Load(val sku: String)
            data class Loaded(val sku: String)

            @AggregateRoot
            class Cargo(private val state: CargoState) {
                fun onCommand(command: Load): Loaded = Loaded(command.sku)
            }
            """,
        ),
        source(
            "CargoState.kt",
            """
            package sample

            class CargoState(val id: String) {
                var item: Item? = null
                    private set
                var seal: Seal? = null
                    private set

                fun onSourcing(event: Loaded) { item = Item(event.sku, 1) }
            }
            """,
        ),
        source(
            "Seal.kt",
            """
            package sample

            import com.fasterxml.jackson.annotation.JsonSubTypes
            import com.fasterxml.jackson.annotation.JsonTypeInfo

            @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
            @JsonSubTypes(JsonSubTypes.Type(Wax::class, name = "wax"), JsonSubTypes.Type(Lead::class, name = "lead"))
            interface Seal {
                val code: String
            }
            """,
        ),
        source(
            "Seals.kt",
            "package sample\n\nclass Wax(override val code: String) : Seal\n\nclass Lead(override val code: String) : Seal\n",
        ),
        source("Item.kt", "package sample\n\nclass Item(val sku: String, override val count: Int) : Counted\n"),
        source("Counted.kt", "package sample\n\ninterface Counted {\n    val count: Int\n}\n"),
        source("Unrelated.kt", "package sample\n\nclass Unrelated(val note: String)\n"),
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

    /** Writes the `<State>Properties` of each aggregate root, as the model processor does, through [Recording]. */
    private class Writer(private val environment: SymbolProcessorEnvironment) : SymbolProcessor {
        override fun process(resolver: Resolver): List<KSAnnotated> {
            val recording = Recording(environment.codeGenerator)
            resolver.getSymbolsWithAnnotation("me.ahoo.wow.api.annotation.AggregateRoot")
                .filterIsInstance<KSClassDeclaration>().forEach { root ->
                    val state = RootStateResolver.stateOf(root)
                    QueryPropertiesSource.generate(recording, state, root, mutableSetOf(), QueryLeaves.parse(null))
                        .assert().isEmpty()
                }
            recorded += recording.origins
            return emptyList()
        }
    }

    private companion object {
        val recorded = linkedMapOf<String, List<String>>()
    }

    /** The origins of the query fields of [state], compiled from [sources]. */
    private fun originsOf(state: String, sources: List<SourceFile>): List<String> {
        recorded.clear()
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            this.sources = sources
            configureKsp { symbolProcessorProviders += SymbolProcessorProvider(::Writer) }
            jvmTarget = "21"
        }
        val result = compilation.compile()
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        return recorded.getValue("${state}Properties")
    }

    /** `Box.kt`, an aggregate root; `BoxState.kt`, its state of [members]; and `Unrelated.kt`, which neither reads. */
    private fun box(members: String): List<SourceFile> = listOf(
        source(
            "Box.kt",
            """
            package sample

            import me.ahoo.wow.api.annotation.AggregateRoot

            data class Fill(val sku: String)
            data class Filled(val sku: String)

            @AggregateRoot
            class Box(private val state: BoxState) {
                fun onCommand(command: Fill): Filled = Filled(command.sku)
            }
            """,
        ),
        source(
            "BoxState.kt",
            "package sample\n\nclass BoxState(val id: String) {\n$members\n    fun onSourcing(event: Filled) = Unit\n}\n",
        ),
        source("Unrelated.kt", "package sample\n\nclass Unrelated(val note: String)\n"),
    )

    /** The file `<name>.kt` that holds [declaration] alone. */
    private fun file(name: String, declaration: String) = source("$name.kt", "package sample\n\n$declaration\n")

    @Test
    fun `a state's query fields should declare every file their paths are read from`() {
        // The root's file, the state's, the class a path walks into and that class's supertype, and the type a path
        // ends at by the alternatives it lists, which continues when it lists one fewer (#7869); not the files of the
        // classes it lists, nor a file of the module no path reads.
        originsOf("CargoState", sources).assert()
            .containsExactlyInAnyOrder("Cargo.kt", "CargoState.kt", "Item.kt", "Counted.kt", "Seal.kt")
    }

    @Test
    fun `a state's query fields should declare typealias and JsonIgnoreType files as origins`() {
        val aliasAndIgnoredSources = box(
            """
            var destination: OuterAlias? = null
            var secret: SecretAlias? = null
            """,
        ) + listOf(
            file("OuterAlias", "typealias OuterAlias = InnerAlias"),
            file("InnerAlias", "typealias InnerAlias = Address"),
            file("Address", "class Address(val city: String)"),
            file("SecretAlias", "typealias SecretAlias = SecretBox"),
            file("SecretBox", "class SecretBox(val token: String) : IgnoredBase()"),
            file("IgnoredBase", "@com.fasterxml.jackson.annotation.JsonIgnoreType\nopen class IgnoredBase"),
        )
        originsOf("BoxState", aliasAndIgnoredSources).assert().containsExactlyInAnyOrder(
            "Box.kt",
            "BoxState.kt",
            "OuterAlias.kt",
            "InnerAlias.kt",
            "Address.kt",
            "SecretAlias.kt",
            "SecretBox.kt",
            "IgnoredBase.kt",
        )
    }

    @Test
    fun `the aliases a path's type and its elements are written through should be origins`() {
        val sources = box(
            """
            var home: Home? = null
            var lines: List<LineAlias> = emptyList()
            var stops: StopList = emptyList()
            var totals: Totals? = null
            """,
        ) + listOf(
            // A property's class, direct; an element's, and one inside the alias of its list.
            file("Home", "typealias Home = Address"),
            file("Address", "class Address(val city: String)"),
            file("LineAlias", "typealias LineAlias = Line"),
            file("Line", "class Line(val sku: String)"),
            file("StopList", "typealias StopList = List<StopAlias>"),
            file("StopAlias", "typealias StopAlias = Stop"),
            file("Stop", "class Stop(val port: String)"),
            // A collection of the application's whose supertype is written through an alias.
            file("Totals", "class Totals : TotalList()"),
            file("TotalList", "typealias TotalList = java.util.ArrayList<TotalAlias>"),
            file("TotalAlias", "typealias TotalAlias = Total"),
            file("Total", "class Total(val amount: Long)"),
        )
        originsOf("BoxState", sources).assert().containsExactlyInAnyOrder(
            "Box.kt",
            "BoxState.kt",
            "Home.kt",
            "Address.kt",
            "LineAlias.kt",
            "Line.kt",
            "StopList.kt",
            "StopAlias.kt",
            "Stop.kt",
            "Totals.kt",
            "TotalList.kt",
            "TotalAlias.kt",
            "Total.kt",
        )
    }

    @Test
    fun `the type of a property left out for it should be an origin, wherever its mark stands`() {
        val ignored = "@com.fasterxml.jackson.annotation.JsonIgnoreType"
        val sources = box(
            """
            var marked: Marked? = null
            var inherited: Inherited? = null
            var aliased: MarkedAlias? = null
            var chained: OuterMarked? = null
            var hidden: Hidden? = null
            """,
        ) + listOf(
            file("Marked", "$ignored\nclass Marked(val token: String)"),
            file("Inherited", "class Inherited(val token: String) : BaseAlias()"),
            file("BaseAlias", "typealias BaseAlias = Base"),
            file("Base", "$ignored\nopen class Base"),
            file("MarkedAlias", "typealias MarkedAlias = AliasedMarked"),
            file("AliasedMarked", "$ignored\nclass AliasedMarked(val token: String)"),
            file("OuterMarked", "typealias OuterMarked = InnerMarked"),
            file("InnerMarked", "typealias InnerMarked = ChainedMarked"),
            file("ChainedMarked", "$ignored\nclass ChainedMarked(val token: String)"),
            // The mark itself is written through an alias, which may come to name another annotation.
            file("Hidden", "@Hide\nclass Hidden(val token: String)"),
            file("Hide", "typealias Hide = com.fasterxml.jackson.annotation.JsonIgnoreType"),
        )
        originsOf("BoxState", sources).assert().containsExactlyInAnyOrder(
            "Box.kt",
            "BoxState.kt",
            "Marked.kt",
            "Inherited.kt",
            "BaseAlias.kt",
            "Base.kt",
            "MarkedAlias.kt",
            "AliasedMarked.kt",
            "OuterMarked.kt",
            "InnerMarked.kt",
            "ChainedMarked.kt",
            "Hidden.kt",
            "Hide.kt",
        )
    }

    @Test
    fun `an application's annotation should be an origin, on a class or a member, by its name or an alias`() {
        val inside = "@com.fasterxml.jackson.annotation.JacksonAnnotationsInside"
        val sources = box(
            """
            var label: Label? = null
            @get:Shown
            var title: String = ""
            @get:AsText
            var weight: Long = 0
            """,
        ) + listOf(
            // Jackson reads neither yet: each would change what is written once it bundled a Jackson annotation.
            // A class annotation written through a type alias keeps its alias in KSP2's annotationType.
            file("Label", "@AuditAlias\nclass Label(val text: String)"),
            file("AuditAlias", "typealias AuditAlias = Audited"),
            file("Audited", "annotation class Audited"),
            file("Shown", "annotation class Shown"),
            file(
                "AsText",
                "$inside\n@com.fasterxml.jackson.annotation.JsonFormat(" +
                    "shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)\nannotation class AsText",
            ),
        )
        originsOf("BoxState", sources).assert().containsExactlyInAnyOrder(
            "Box.kt",
            "BoxState.kt",
            "Label.kt",
            "AuditAlias.kt",
            "Audited.kt",
            "Shown.kt",
            "AsText.kt",
        )
    }
}
