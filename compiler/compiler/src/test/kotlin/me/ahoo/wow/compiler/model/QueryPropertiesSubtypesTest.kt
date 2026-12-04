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

import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import me.ahoo.test.asserts.assert
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.Test

/**
 * `<State>Properties` ends a path at a property of a type that lists its subtypes (`@JsonSubTypes` on it), a plain
 * interface or an open class as a sealed type or an abstract class (#7869): Jackson writes a value held as it as one
 * of the classes listed, so the state's schema describes the property as their alternatives, where the manifest tools
 * take no path further. The property keeps its own constant, and no constant names a path below it; a listed class
 * held as itself is a class of its own properties still. The manifest tools' `ListedSubtypesFieldsTest` runs the same
 * shapes through the processor and the generation.
 */
@OptIn(ExperimentalCompilerApi::class)
class QueryPropertiesSubtypesTest {
    /** A library's interface that lists its subtypes: the processor reads it from the class path, not from sources. */
    private val library = SourceFile.kotlin(
        "Shapes.kt",
        """
        package shapes

        import com.fasterxml.jackson.annotation.JsonSubTypes
        import com.fasterxml.jackson.annotation.JsonTypeInfo

        interface Typed { val type: String }

        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "type")
        @JsonSubTypes(JsonSubTypes.Type(Oval::class, name = "oval"), JsonSubTypes.Type(Line::class, name = "line"))
        interface Outline : Typed

        data class Oval(val width: Int) : Outline { override val type: String = "oval" }
        data class Line(val length: Int) : Outline { override val type: String = "line" }
        """.trimIndent(),
    )

    /** A Java interface that lists its subtypes. */
    private val stroke = SourceFile.java(
        "Stroke.java",
        """
        package sample;

        import com.fasterxml.jackson.annotation.JsonSubTypes;
        import com.fasterxml.jackson.annotation.JsonTypeInfo;

        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "type")
        @JsonSubTypes({
            @JsonSubTypes.Type(value = Solid.class, name = "solid"),
            @JsonSubTypes.Type(value = Dashed.class, name = "dashed")
        })
        public interface Stroke {
            String getType();
        }
        """.trimIndent(),
    )

    private val states = SourceFile.kotlin(
        "States.kt",
        """
        package sample

        import com.fasterxml.jackson.annotation.JsonSubTypes
        import com.fasterxml.jackson.annotation.JsonTypeInfo
        import me.ahoo.wow.api.annotation.AggregateRoot
        import shapes.Outline

        interface Typed { val type: String }

        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "type")
        @JsonSubTypes(JsonSubTypes.Type(Circle::class, name = "circle"), JsonSubTypes.Type(Square::class, name = "square"))
        interface Shape : Typed

        data class Circle(val radius: Int) : Shape { override val type: String = "circle" }
        data class Square(val side: Int) : Shape { override val type: String = "square" }

        typealias AnyShape = Shape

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

        // The annotation written through a type alias is the annotation, as the class file holds it.
        typealias Listed = JsonSubTypes

        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
        @Listed(JsonSubTypes.Type(Bold::class, name = "bold"), JsonSubTypes.Type(Thin::class, name = "thin"))
        interface Weight { val points: Int }

        data class Bold(override val points: Int) : Weight
        data class Thin(override val points: Int) : Weight

        data class Solid(val width: Int) : Stroke { override fun getType(): String = "solid" }
        data class Dashed(val gap: Int) : Stroke { override fun getType(): String = "dashed" }

        class CanvasState(val id: String) {
            var shape: Shape? = null
            var required: Shape = Circle(1)
            var shapes: List<Shape> = emptyList()
            var frame: Frame = Frame()
            var aliased: AnyShape? = null
            // A listed class held as itself: its own properties, the type id among them.
            var circle: Circle = Circle(1)
            fun onSourcing(event: CanvasDone) = Unit
        }

        class TillState(val id: String) {
            var payment: Payment? = null
            var payments: Set<Payment> = emptySet()
            var receipt: Receipt = Receipt()
            // A listed class held as itself: its own properties and its superclass's.
            var card: Card? = null
            fun onSourcing(event: TillDone) = Unit
        }

        class SheetState(val id: String) {
            var outline: Outline? = null
            var outlines: List<Outline> = emptyList()
            var weight: Weight? = null
            var stroke: Stroke? = null
            fun onSourcing(event: SheetDone) = Unit
        }

        data class CanvasDo(val n: Int)
        data class CanvasDone(val n: Int)
        data class TillDo(val n: Int)
        data class TillDone(val n: Int)
        data class SheetDo(val n: Int)
        data class SheetDone(val n: Int)

        @AggregateRoot
        class Canvas(private val state: CanvasState) { fun onCommand(command: CanvasDo): CanvasDone = CanvasDone(1) }

        @AggregateRoot
        class Till(private val state: TillState) { fun onCommand(command: TillDo): TillDone = TillDone(1) }

        @AggregateRoot
        class Sheet(private val state: SheetState) { fun onCommand(command: SheetDo): SheetDone = SheetDone(1) }
        """.trimIndent(),
    )

    private val result: JvmCompilationResult by lazy {
        val (_, result) = compileModelAgainst(
            "generate",
            listOf(compileLibrary(library)),
            ManifestFragmentFixtures.context,
            states,
            stroke,
        )
        result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
        result
    }

    private fun paths(state: String): List<String> = result.paths("sample.${state}Properties")

    @Test
    fun `a plain interface that lists its subtypes ends its property's path, held directly, as an element or nested`() {
        paths("CanvasState").assert().isEqualTo(
            listOf(
                "state.id",
                "state.shape",
                "state.required",
                "state.shapes",
                "state.frame",
                "state.frame.outline",
                "state.frame.label",
                "state.aliased",
                "state.circle",
                "state.circle.radius",
                "state.circle.type",
            ),
        )
    }

    @Test
    fun `an open class that lists its subtypes ends its property's path, held directly, as an element or nested`() {
        paths("TillState").assert().isEqualTo(
            listOf(
                "state.id",
                "state.payment",
                "state.payments",
                "state.receipt",
                "state.receipt.paid",
                "state.receipt.note",
                "state.card",
                "state.card.network",
                "state.card.amount",
            ),
        )
    }

    @Test
    fun `a library's or a Java interface, and one listing through a type alias of the annotation, end the path too`() {
        paths("SheetState").assert().isEqualTo(
            listOf("state.id", "state.outline", "state.outlines", "state.weight", "state.stroke"),
        )
    }

    /** The paths of the generated object's own constants, in declaration order. */
    private fun JvmCompilationResult.paths(name: String): List<String> {
        val type = classLoader.loadClass(name)
        val instance = type.getField("INSTANCE").get(null)
        val queryField = classLoader.loadClass("me.ahoo.wow.api.query.QueryField")
        val path = queryField.getMethod("getPath")
        return type.declaredFields.filter { it.type == queryField }.map { field ->
            field.isAccessible = true
            path.invoke(field.get(instance)) as String
        }
    }
}
