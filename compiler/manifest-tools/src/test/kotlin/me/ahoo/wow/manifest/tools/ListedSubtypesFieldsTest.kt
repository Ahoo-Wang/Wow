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
import me.ahoo.wow.compiler.model.ModelSymbolProcessorProvider
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.codegen.StateFields
import me.ahoo.wow.manifest.tools.compat.SchemaReferences
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.StateQueryFields
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import java.net.URLClassLoader

/**
 * A state that holds a type listing its subtypes (`@JsonSubTypes`), a plain interface or an open class, as a domain
 * module's build meets it (#7869): one source run through the model processor, then the generation over the
 * processor's own fragment, constants and classes. The schema describes a property of a type listing two or more as
 * the alternatives of the classes listed (`anyOf`), which [StateFields] takes as a leaf, and the compiler's
 * `<State>Properties` ends the property's path there too; a type listing one is that class alone (`allOf` of it), whose
 * paths the schema holds, and the compiler's path continues into the type. Either way the fragment completes: every
 * constant names a path the state's schema holds. The compiler's `QueryPropertiesSubtypesTest` holds the constants of
 * the same shapes.
 */
@OptIn(ExperimentalCompilerApi::class)
class ListedSubtypesFieldsTest {
    /** What a build gives: the classes as compiled, [loader], and the definitions of the fragment as completed. */
    private class Built(val loader: ClassLoader, val defs: Map<String, Any?>) {
        /** The paths of the constants of [state]'s `<State>Properties`, in declaration order. */
        fun constants(state: String): List<String> = constantsOf(loader.loadClass("sample.${state}Properties"))

        /** The paths of [state]'s schema. */
        fun paths(state: String): List<String> {
            val stateKey = defs.entries.first { (_, v) -> (v as? Map<*, *>)?.get(CLASS) == "sample.$state" }.key
            return StateFields.of(Manifest.schemaRef(stateKey), defs).map { it.path }
        }

        /**
         * How the schema describes the elements of [state]'s list [elements]: the keyword that holds the classes
         * listed, the class it names for them all, and the class of each.
         */
        fun listed(state: String, elements: String): Triple<String, Any?, List<Any?>> {
            val schema = Polymorphs.property(defs, loader.loadClass("sample.$state"), elements)
            val keyword = listOf("anyOf", "allOf").single { it in schema }
            return Triple(keyword, schema[CLASS], Polymorphs.alternatives(defs, schema).map { it[CLASS] })
        }
    }

    private val built: Built by lazy { build(STUDIO) }

    /** The types that list one subtype, built apart: their fragment completes with or without the rule of #7869. */
    private val one: Built by lazy { build(BOARD) }

    private fun build(source: String): Built {
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(SourceFile.kotlin("Studio.kt", source))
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
        val loader = URLClassLoader(arrayOf(result.outputDirectory.toURI().toURL()), javaClass.classLoader)
        // As ManifestTools.completeFragment completes a fragment in the build's worker.
        val completed = SchemaIntrospector(loader).complete(ManifestJson.read(fragment))
        SchemaReferences.check(completed, fragment.name)
        val unqueryable = StateQueryFields.problems(completed, loader)
        check(unqueryable.isEmpty()) { StateQueryFields.problem(unqueryable) }
        return Built(loader, completed.defs)
    }

    @Test
    fun `the fragment of a state holding a plain interface that lists its subtypes completes`() {
        // The interface as its listed classes' alternatives, under its own name.
        built.listed("CanvasState", "shapes").assert()
            .isEqualTo(Triple("anyOf", "sample.Shape", listOf("sample.Circle", "sample.Square")))
        // No constant below the interface, held directly, as an element or nested: `shape.type` is none.
        val constants = built.constants("CanvasState")
        constants.assert().containsExactly(
            "state.id",
            "state.shape",
            "state.shapes",
            "state.frame",
            "state.frame.outline",
            "state.frame.label",
            "state.circle",
            "state.circle.radius",
            "state.circle.type",
        )
        built.paths("CanvasState").assert().containsExactlyInAnyOrderElementsOf(constants)
    }

    @Test
    fun `the fragment of a state holding an open class that lists its subtypes completes`() {
        built.listed("TillState", "payments").assert()
            .isEqualTo(Triple("anyOf", "sample.Payment", listOf("sample.Cash", "sample.Card")))
        // No constant below the class, held directly, as an element or nested: `payment.amount` is none.
        val constants = built.constants("TillState")
        constants.assert().containsExactly(
            "state.id",
            "state.payment",
            "state.payments",
            "state.receipt",
            "state.receipt.paid",
            "state.receipt.note",
            "state.card",
            "state.card.network",
            "state.card.amount",
        )
        // The type id Jackson writes beside a listed class's properties is a path with no constant, which passes.
        built.paths("TillState").assert().containsExactlyInAnyOrderElementsOf(constants + "state.card.kind")
    }

    @Test
    fun `the fragment of a state holding a type that lists one subtype completes, its constants below the property`() {
        // One class listed is still a union (`anyOf`), whose properties the schema holds below the property.
        one.listed("BoardState", "marks").assert().isEqualTo(Triple("anyOf", "sample.Mark", listOf("sample.Dot")))
        one.listed("BoardState", "fees").assert().isEqualTo(Triple("anyOf", "sample.Fee", listOf("sample.Tip")))
        // The constants of the type as declared, as before #7869: each names a path of the one class listed.
        val constants = one.constants("BoardState")
        constants.assert().containsExactly(
            "state.id",
            "state.mark",
            "state.mark.type",
            "state.marks",
            "state.marks.type",
            "state.fee",
            "state.fee.amount",
            "state.fees",
            "state.fees.amount",
        )
        // The listed class's own properties and the type id beside them are paths with no constant, which passes.
        one.paths("BoardState").assert().containsExactlyInAnyOrderElementsOf(
            constants + listOf(
                "state.mark.size",
                "state.marks.size",
                "state.fee.percent",
                "state.fee.kind",
                "state.fees.percent",
                "state.fees.kind",
            ),
        )
    }

    @Test
    fun `a type that lists one class twice is two alternatives, and ends its property's path`() {
        // The generator counts the entries, not the classes: two entries are alternatives, below which is no path.
        built.listed("RackState", "fasteners").assert()
            .isEqualTo(Triple("anyOf", "sample.Fastener", listOf("sample.Pin", "sample.Pin")))
        val constants = built.constants("RackState")
        constants.assert().containsExactly("state.id", "state.fastener", "state.fasteners")
        built.paths("RackState").assert().containsExactlyInAnyOrderElementsOf(constants)
    }

    private companion object {
        const val QUERY_FIELD = "me.ahoo.wow.api.query.QueryField"
        const val CLASS = "x-wow-class"

        /** The paths of the constants of the compiled `<State>Properties` [type], in declaration order. */
        fun constantsOf(type: Class<*>): List<String> {
            val instance = type.getField("INSTANCE").get(null)
            return type.declaredFields.filter { it.type.name == QUERY_FIELD }.map { field ->
                field.isAccessible = true
                field.type.getMethod("getPath").invoke(field.get(instance)) as String
            }
        }

        /**
         * A context of three aggregates: a state of a plain interface that lists its subtypes, one of an open class,
         * and one of a type that lists one class twice.
         */
        val STUDIO = """
            package sample

            import com.fasterxml.jackson.annotation.JsonSubTypes
            import com.fasterxml.jackson.annotation.JsonTypeInfo
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate

            @BoundedContext(name = "studio")
            object StudioContext

            interface Typed { val type: String }

            @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "type")
            @JsonSubTypes(JsonSubTypes.Type(Circle::class, name = "circle"), JsonSubTypes.Type(Square::class, name = "square"))
            interface Shape : Typed

            data class Circle(val radius: Int) : Shape { override val type: String = "circle" }
            data class Square(val side: Int) : Shape { override val type: String = "square" }

            class Frame {
                var outline: Shape? = null
                var label: String = ""
            }

            @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
            @JsonSubTypes(JsonSubTypes.Type(Cash::class, name = "cash"), JsonSubTypes.Type(Card::class, name = "card"))
            open class Payment(val amount: Int)

            class Cash(amount: Int, val tendered: Int) : Payment(amount)
            class Card(amount: Int, val network: String) : Payment(amount)

            class Receipt {
                var paid: Payment? = null
                var note: String = ""
            }

            @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
            @JsonSubTypes(JsonSubTypes.Type(Pin::class, name = "pin"), JsonSubTypes.Type(Pin::class, name = "pin"))
            interface Fastener { val length: Int }

            data class Pin(override val length: Int) : Fastener

            @CreateAggregate
            data class Sketch(val title: String)
            data class Sketched(val title: String)

            @AggregateRoot
            class Canvas(private val state: CanvasState) {
                fun onCommand(command: Sketch): Sketched = Sketched(command.title)
            }

            class CanvasState(val id: String) {
                var shape: Shape? = null
                var shapes: List<Shape> = emptyList()
                var frame: Frame = Frame()
                var circle: Circle = Circle(1)
                fun onSourcing(event: Sketched) = Unit
            }

            @CreateAggregate
            data class Open(val float: Int)
            data class Opened(val float: Int)

            @AggregateRoot
            class Till(private val state: TillState) {
                fun onCommand(command: Open): Opened = Opened(command.float)
            }

            class TillState(val id: String) {
                var payment: Payment? = null
                var payments: List<Payment> = emptyList()
                var receipt: Receipt = Receipt()
                var card: Card? = null
                fun onSourcing(event: Opened) = Unit
            }

            @CreateAggregate
            data class Mount(val title: String)
            data class Mounted(val title: String)

            @AggregateRoot
            class Rack(private val state: RackState) {
                fun onCommand(command: Mount): Mounted = Mounted(command.title)
            }

            class RackState(val id: String) {
                var fastener: Fastener? = null
                var fasteners: List<Fastener> = emptyList()
                fun onSourcing(event: Mounted) = Unit
            }
        """.trimIndent()

        /** A context of one aggregate, whose state holds an interface and an open class that each list one subtype. */
        val BOARD = """
            package sample

            import com.fasterxml.jackson.annotation.JsonSubTypes
            import com.fasterxml.jackson.annotation.JsonTypeInfo
            import me.ahoo.wow.api.annotation.AggregateRoot
            import me.ahoo.wow.api.annotation.BoundedContext
            import me.ahoo.wow.api.annotation.CreateAggregate

            @BoundedContext(name = "board")
            object BoardContext

            interface Typed { val type: String }

            @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "type")
            @JsonSubTypes(JsonSubTypes.Type(Dot::class, name = "dot"))
            interface Mark : Typed

            data class Dot(val size: Int) : Mark { override val type: String = "dot" }

            @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
            @JsonSubTypes(JsonSubTypes.Type(Tip::class, name = "tip"))
            open class Fee(val amount: Int)

            class Tip(amount: Int, val percent: Int) : Fee(amount)

            @CreateAggregate
            data class Hang(val title: String)
            data class Hung(val title: String)

            @AggregateRoot
            class Board(private val state: BoardState) {
                fun onCommand(command: Hang): Hung = Hung(command.title)
            }

            class BoardState(val id: String) {
                var mark: Mark? = null
                var marks: List<Mark> = emptyList()
                var fee: Fee? = null
                var fees: List<Fee> = emptyList()
                fun onSourcing(event: Hung) = Unit
            }
        """.trimIndent()
    }
}
