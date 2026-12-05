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

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.ContractShapes
import me.ahoo.wow.manifest.ContractShapes.Shape
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.PropertyWriter
import tools.jackson.databind.ser.bean.BeanSerializerBase
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.Modifier

/**
 * The table of contract shapes ([ContractShapes]) is closed both ways, against what Wow's state mapper builds and what
 * Wow's code reads:
 *
 * - a fixture of each shape, written by [StateJson.mapper], produces it, by the serializers, property writers and type
 *   serializers the mapper builds for it or by an annotation it carries;
 * - every serializer, writer and type serializer a fixture meets has a row, and every row is met by a fixture, so the
 *   table names nothing the mapper does not build;
 * - every Jackson annotation and every concrete serializer, writer or type serializer the code of the compiler and of
 *   the Manifest tools names has a row, so no site reads a shape the table does not hold.
 */
class ContractShapesInventoryTest {
    /** The fixtures of each shape, the unknown one aside, which is what no row names. */
    private val fixtures: Map<Shape, List<Class<*>>> = mapOf(
        Shape.BEAN to listOf(CsBean::class.java, CsWideBean::class.java),
        Shape.RENAME to listOf(CsRename::class.java),
        Shape.IGNORAL to listOf(CsIgnoral::class.java),
        Shape.INCLUSION to listOf(CsInclusion::class.java),
        Shape.ACCESS to listOf(CsAccess::class.java),
        Shape.SCALAR to WireTypes.SCALARS.keys.toList(),
        Shape.ENUM to listOf(CsEnum::class.java),
        Shape.CONTAINER to listOf(CsContainer::class.java),
        Shape.REFERENCE to listOf(CsReference::class.java),
        Shape.UNION to listOf(CsUnion::class.java, CsByProperty::class.java),
        Shape.UNWRAPPED to listOf(CsUnwrapped::class.java),
        Shape.OPEN_OBJECT to listOf(CsOpenObject::class.java),
        Shape.TREE to listOf(CsTree::class.java),
        Shape.VALUE to listOf(CsValue::class.java),
        Shape.OBJECT_IDENTITY to listOf(CsObjectIdentity::class.java),
        Shape.VIEW to listOf(CsView::class.java),
        Shape.FILTER to listOf(CsFilter::class.java),
        Shape.MANAGED_REFERENCE to listOf(CsManagedReference::class.java),
        Shape.SHAPE_FORMAT to listOf(CsShapeFormat::class.java),
    )

    /** What writing a class meets: the classes of its [serializers] (writers and type serializers too), and [shapes]. */
    private data class Met(val serializers: Set<String>, val shapes: Set<Shape>)

    /**
     * What [StateJson.mapper] builds to write [type]: its root serializer (with its type serializer), each property's
     * writer, the writer's serializer and type serializer; and the shapes of those classes' rows and of the annotations
     * on [type] and its members, bundles opened.
     */
    private fun met(type: Class<*>): Met {
        val mapper = StateJson.mapper
        val context = mapper._serializationContext()
        val javaType = mapper.constructType(type)
        val classes = LinkedHashSet<String>()
        val typed: ValueSerializer<*> = context.findTypedValueSerializer(javaType, false)
        val bean: ValueSerializer<*> = context.findRootValueSerializer(javaType)
        classes += typed.javaClass.name
        classes += bean.javaClass.name
        context.findTypeSerializer(javaType)?.let { classes += it.javaClass.name }
        (bean as? BeanSerializerBase)?.properties()?.forEach { writer ->
            classes += writer.javaClass.name
            if (writer is BeanPropertyWriter) {
                val serializer = writer.serializer ?: context.findPrimaryPropertySerializer(writer.type, writer)
                classes += serializer.javaClass.name
                writer.typeSerializer?.let { classes += it.javaClass.name }
            }
        }
        val annotated = sequenceOf<AnnotatedElement>(type) + type.declaredFields.asSequence() +
            type.declaredMethods.asSequence() + type.declaredConstructors.asSequence().flatMap { it.parameters.asSequence() }
        val annotations = annotated.flatMap { element -> element.annotations.asSequence() }
            .flatMap { opened(it.annotationClass.java, emptySet()) }
        val shapes = classes.mapNotNull { ContractShapes.SERIALIZERS[it] } +
            annotations.flatMap { ContractShapes.annotation(it.name)?.shapes.orEmpty() }
        return Met(classes, shapes.toSet())
    }

    /** [annotation] and, for a bundle (`@JacksonAnnotationsInside`), what it carries, at any depth. */
    private fun opened(annotation: Class<*>, seen: Set<Class<*>>): Sequence<Class<*>> =
        if (annotation in seen || !annotation.isAnnotationPresent(JacksonAnnotationsInside::class.java)) {
            sequenceOf(annotation)
        } else {
            sequenceOf(annotation) + annotation.annotations.asSequence()
                .flatMap { opened(it.annotationClass.java, seen + annotation) }
        }

    private val all: Map<Class<*>, Met> = fixtures.values.flatten().associateWith(::met)

    /** Whether [name] is a concrete serializer, property writer or type serializer: the kinds of class a row names. */
    private fun isSerializerKind(name: String): Boolean {
        val type = runCatching { Class.forName(name) }.getOrNull() ?: return false
        val kind = ValueSerializer::class.java.isAssignableFrom(type) || PropertyWriter::class.java.isAssignableFrom(type) ||
            TypeSerializer::class.java.isAssignableFrom(type)
        return kind && !type.isInterface && !Modifier.isAbstract(type.modifiers)
    }

    @Test
    fun `a fixture of each shape produces it`() {
        fixtures.keys.assert().containsExactlyInAnyOrderElementsOf(Shape.entries - Shape.UNKNOWN)
        fixtures.forEach { (shape, classes) ->
            classes.flatMap { all.getValue(it).shapes }.assert().describedAs("the shapes of $classes").contains(shape)
        }
    }

    /**
     * The scalars Wow describes that the Kotlin module writes through a converter, a [Shape.VALUE] row by its class: a
     * judge of what is written tells them apart by the converter, not by the serializer's class.
     */
    private val converted = setOf(kotlin.time.Duration::class.java)

    @Test
    fun `each scalar Wow describes is written by a serializer of a scalar row`() {
        converted.assert().allSatisfy { type -> all.getValue(type).shapes.assert().contains(Shape.VALUE) }
        (WireTypes.SCALARS.keys - converted).assert().allSatisfy { type ->
            val met = all.getValue(type)
            met.shapes.assert().describedAs("what writes ${type.name}: ${met.serializers}").contains(Shape.SCALAR)
        }
    }

    @Test
    fun `every serializer a fixture meets has a row, and every row is met by a fixture`() {
        val met = all.values.flatMap { it.serializers }.toSet()
        met.filter(::isSerializerKind).assert().allSatisfy { name ->
            ContractShapes.SERIALIZERS.keys.assert().describedAs("a row of $name").contains(name)
        }
        ContractShapes.SERIALIZERS.keys.assert().allSatisfy { name ->
            met.assert().describedAs("a fixture that meets $name").contains(name)
        }
    }

    @Test
    fun `every Jackson annotation and serializer the compiler's and the Manifest tools' code names has a row`() {
        val named = ConstantPools.namedBy(Class.forName("me.ahoo.wow.compiler.model.symbol.QueryBeans")) +
            ConstantPools.namedBy(WireTypes::class.java)
        // A nested annotation (JsonSubTypes.Type) is an argument's type, never a mark of its own.
        val annotations = named.filter { name -> ContractShapes.JACKSON_PACKAGES.any { name.startsWith("$it.") } }
            .filter { '$' !in it && Class.forName(it).isAnnotation }
        annotations.assert().isNotEmpty().allSatisfy { name ->
            ContractShapes.ANNOTATIONS.keys.assert().describedAs("a row of $name").contains(name)
        }
        named.filter { it.startsWith("tools.jackson.") }.filter(::isSerializerKind).assert().allSatisfy { name ->
            ContractShapes.SERIALIZERS.keys.assert().describedAs("a row of $name").contains(name)
        }
    }
}
