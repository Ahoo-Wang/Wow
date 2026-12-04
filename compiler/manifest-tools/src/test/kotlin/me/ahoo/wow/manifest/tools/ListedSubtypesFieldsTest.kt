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
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test
import java.net.URLClassLoader

/**
 * A state that holds a type listing its subtypes (`@JsonSubTypes`), a plain interface or an open class, as a domain
 * module's build meets it (#7869): one source run through the model processor, then the generation over the
 * processor's own fragment, constants and classes. The schema describes such a property as the alternatives of the
 * classes listed, which [StateFields] takes as a leaf, and the compiler's `<State>Properties` ends the property's path
 * there too, so the fragment completes: every constant names a path the state's schema holds. The compiler's
 * `QueryPropertiesSubtypesTest` holds the constants of the same shapes.
 */
@OptIn(ExperimentalCompilerApi::class)
class ListedSubtypesFieldsTest {
    /**
     * What a build gives of a state: its [constants]' paths, as compiled, the [paths] of its schema, as completed, and
     * the class its schema names for the elements of its list ([listed]) with the classes of their [alternatives].
     */
    private data class Built(
        val constants: List<String>,
        val paths: List<String>,
        val listed: Any?,
        val alternatives: List<Any?>,
    )

    private val built: Map<String, Built> by lazy {
        val compilation = KotlinCompilation().apply {
            inheritClassPath = true
            sources = listOf(SourceFile.kotlin("Studio.kt", STUDIO))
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
        // As ManifestTools.completeFragment completes a fragment in the build's worker.
        val completed = SchemaIntrospector(loader).complete(ManifestJson.read(fragment))
        SchemaReferences.check(completed, fragment.name)
        val unqueryable = StateQueryFields.problems(completed, loader)
        check(unqueryable.isEmpty()) { StateQueryFields.problem(unqueryable) }
        mapOf("CanvasState" to "shapes", "TillState" to "payments").mapValues { (state, elements) ->
            val name = "sample.$state"
            val schema = Polymorphs.property(completed.defs, loader.loadClass(name), elements)
            Built(
                constants = constantsOf(loader.loadClass("${name}Properties")),
                paths = StateFields.of(Manifest.schemaRef(name), completed.defs).map { it.path },
                listed = schema[CLASS],
                alternatives = Polymorphs.alternatives(completed.defs, schema).map { it[CLASS] },
            )
        }
    }

    @Test
    fun `the fragment of a state holding a plain interface that lists its subtypes completes`() {
        val canvas = built.getValue("CanvasState")
        // The interface as its listed classes' alternatives, under its own name.
        canvas.listed.assert().isEqualTo("sample.Shape")
        canvas.alternatives.assert().containsExactly("sample.Circle", "sample.Square")
        // No constant below the interface, held directly, as an element or nested: `shape.type` is none.
        canvas.constants.assert().containsExactly(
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
        canvas.paths.assert().containsExactlyInAnyOrderElementsOf(canvas.constants)
    }

    @Test
    fun `the fragment of a state holding an open class that lists its subtypes completes`() {
        val till = built.getValue("TillState")
        till.listed.assert().isEqualTo("sample.Payment")
        till.alternatives.assert().containsExactly("sample.Cash", "sample.Card")
        // No constant below the class, held directly, as an element or nested: `payment.amount` is none.
        till.constants.assert().containsExactly(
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
        till.paths.assert().containsExactlyInAnyOrderElementsOf(till.constants + "state.card.kind")
    }

    /** The paths of the constants of the compiled `<State>Properties` [type], in declaration order. */
    private fun constantsOf(type: Class<*>): List<String> {
        val instance = type.getField("INSTANCE").get(null)
        return type.declaredFields.filter { it.type.name == QUERY_FIELD }.map { field ->
            field.isAccessible = true
            field.type.getMethod("getPath").invoke(field.get(instance)) as String
        }
    }

    private companion object {
        const val QUERY_FIELD = "me.ahoo.wow.api.query.QueryField"
        const val CLASS = "x-wow-class"

        /** A context of two aggregates: a state of a plain interface that lists its subtypes, one of an open class. */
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
        """.trimIndent()
    }
}
