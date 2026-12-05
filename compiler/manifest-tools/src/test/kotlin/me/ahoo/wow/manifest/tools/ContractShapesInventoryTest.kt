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
import me.ahoo.wow.compiler.model.symbol.JacksonAnnotationKinds
import me.ahoo.wow.compiler.model.symbol.JacksonLeafTypes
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
 * The two sets of rows that class what Wow's JSON writes, each owned by its reader, are held to one vocabulary
 * ([ContractShapes]) and to each other: the compiler's ([JacksonAnnotationKinds], [JacksonLeafTypes]), which sees
 * annotations and declarations, and the Manifest generation's ([WrittenShapes]), which sees the serializers the mappers
 * build.
 *
 * - A fixture of each shape produces it on each side, by what that side reads of it: the serializers, property writers
 *   and type serializers [StateJson.mapper] builds for it and the annotations the Manifest tools read; the annotations
 *   and supertypes the compiler reads. What a side cannot see is an exact list, which fails once the side sees it.
 * - Every serializer, writer and type serializer a fixture meets has a row, and every row is met by a fixture.
 * - Every Jackson annotation, serializer, writer and type serializer the code of the compiler and of the Manifest tools
 *   names has a row on its side ([ConstantPools] says what that scan cannot see).
 * - Where both sides list the same thing (the platform's packages, an annotation both read), they agree, or the
 *   difference is the one listed here and in the follow-up issue.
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

    /**
     * What each side reads of a class: the classes of the [serializers] the mapper builds to write it (writers and type
     * serializers too), the [annotations] on it and its members, bundles opened, and the [supertypes] of it and of its
     * fields' types; the shapes the Manifest tools' rows give them ([written]), and the compiler's ([compiled]), which
     * also reads the annotations of each field's class and its members.
     */
    private data class Met(
        val serializers: Set<String>,
        val annotations: Set<String>,
        val supertypes: Set<String>,
        val written: Set<Shape>,
        val compiled: Set<Shape>,
    )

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
        val annotations = annotationsOf(type)
        // The compiler reads a field's class too, and its members, as it decides whether a path continues into it.
        val fieldTypes = type.declaredFields.map { it.type }.filterNot { it.isPrimitive || isPlatform(it) }
        val compiledAnnotations = annotations + fieldTypes.flatMap(::annotationsOf)
        val supertypes = (sequenceOf(type) + type.declaredFields.asSequence().map { it.type }).flatMap(::hierarchy)
            .map { it.canonicalName ?: it.name }.toSet()
        val written = classes.mapNotNull { WrittenShapes.SERIALIZERS[it] } +
            annotations.flatMap { WrittenShapes.ANNOTATIONS[it].orEmpty() }
        val compiled = compiledAnnotations.flatMap { JacksonAnnotationKinds.kindsOf(it)?.shapes.orEmpty() } +
            supertypes.mapNotNull { JacksonLeafTypes.LEAF_SUPERTYPES[it] ?: JacksonLeafTypes.WOW_WRITTEN[it] }
        return Met(classes, annotations, supertypes, written.toSet(), compiled.toSet())
    }

    /** The annotations on [type] and on its fields, methods and constructors' parameters, bundles opened. */
    private fun annotationsOf(type: Class<*>): Set<String> {
        val annotated = sequenceOf<AnnotatedElement>(type) + type.declaredFields.asSequence() +
            type.declaredMethods.asSequence() + type.declaredConstructors.asSequence().flatMap { it.parameters.asSequence() }
        return annotated.flatMap { element -> element.annotations.asSequence() }
            .flatMap { opened(it.annotationClass.java, emptySet()) }.map { it.name }.toSet()
    }

    private fun isPlatform(type: Class<*>) = JacksonLeafTypes.PLATFORM_PACKAGES.any { type.name.startsWith(it) }

    /** [type], its superclasses and its interfaces, at any depth. */
    private fun hierarchy(type: Class<*>): Sequence<Class<*>> =
        sequenceOf(type) + (listOfNotNull(type.superclass) + type.interfaces).asSequence().flatMap(::hierarchy)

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

    /** The shapes whose fixtures produce none on a side, by what that side's rows give what it reads. */
    private fun unseen(side: (Met) -> Set<Shape>): Set<Shape> =
        fixtures.filter { (shape, classes) -> classes.none { shape in side(all.getValue(it)) } }.keys

    @Test
    fun `a fixture of each shape produces it on the Manifest tools' side, but the shapes no class tells`() {
        fixtures.keys.assert().containsExactlyInAnyOrderElementsOf(Shape.entries - Shape.UNKNOWN)
        unseen(Met::written).assert().containsExactlyInAnyOrderElementsOf(WrittenShapes.UNCLASSED)
    }

    /**
     * The shapes the compiler's rows produce for no fixture: a bean and an enumeration are what it reads of a
     * declaration, by its kind, with no row.
     */
    private val compilerUnseen = setOf(Shape.BEAN, Shape.ENUM)

    @Test
    fun `a fixture of each shape produces it on the compiler's side, but the shapes it reads without a row`() {
        unseen(Met::compiled).assert().isEqualTo(compilerUnseen)
    }

    /**
     * The scalars Wow describes that the Kotlin module writes through a converter, a [Shape.VALUE] row by its class: a
     * judge of what is written tells them apart by the converter, not by the serializer's class.
     */
    private val converted = setOf(kotlin.time.Duration::class.java)

    @Test
    fun `each scalar Wow describes is written by a serializer of a scalar row`() {
        converted.assert().allSatisfy { type -> all.getValue(type).written.assert().contains(Shape.VALUE) }
        (WireTypes.SCALARS.keys - converted).assert().allSatisfy { type ->
            val met = all.getValue(type)
            met.written.assert().describedAs("what writes ${type.name}: ${met.serializers}").contains(Shape.SCALAR)
        }
    }

    @Test
    fun `every serializer a fixture meets has a row, and every row is met by a fixture`() {
        val met = all.values.flatMap { it.serializers }.toSet()
        met.filter(::isSerializerKind).assert().allSatisfy { name ->
            WrittenShapes.SERIALIZERS.keys.assert().describedAs("a row of $name").contains(name)
        }
        WrittenShapes.SERIALIZERS.keys.assert().allSatisfy { name ->
            met.assert().describedAs("a fixture that meets $name").contains(name)
        }
    }

    private fun isJackson(name: String) = JacksonAnnotationKinds.JACKSON_PACKAGES.any { name.startsWith("$it.") }

    @Test
    fun `the Jackson annotations the Manifest tools' code names are its rows, and its serializers have rows`() {
        val named = ConstantPools.namedBy(WireTypes::class.java)
        // A nested annotation (JsonSubTypes.Type) is an argument's type, never a mark of its own.
        named.classes.filter { isJackson(it) && '$' !in it && Class.forName(it).isAnnotation }.assert()
            .containsExactlyInAnyOrderElementsOf(WrittenShapes.ANNOTATIONS.keys)
        named.classes.filter { it.startsWith("tools.jackson.") }.filter(::isSerializerKind).assert()
            .allSatisfy { name -> WrittenShapes.SERIALIZERS.keys.assert().describedAs("a row of $name").contains(name) }
    }

    @Test
    fun `every Jackson annotation the compiler's code names, as a class or as text, has a row of its own`() {
        val named = ConstantPools.namedBy(JacksonAnnotationKinds::class.java)
        // A class's simple name, not a package's prefix ("com.fasterxml.jackson.annotation.") or a nested class's.
        val annotations = (named.classes + named.strings).filter { name ->
            isJackson(name) && '$' !in name && name.substringAfterLast('.').firstOrNull()?.isUpperCase() == true &&
                name.substringBeforeLast('.').substringAfterLast('.').first().isLowerCase()
        }
        annotations.assert().isNotEmpty().allSatisfy { name ->
            JacksonAnnotationKinds.TABLE.keys.assert().describedAs("a row of $name").contains(name)
        }
    }

    @Test
    fun `no annotation row of either side names the unknown shape`() {
        // The unknown shape is what no row classes: a row that names it says the class is refused as unclassed.
        (JacksonAnnotationKinds.TABLE.values.flatMap { it.shapes } + WrittenShapes.ANNOTATIONS.values.flatten())
            .assert().doesNotContain(Shape.UNKNOWN)
    }

    @Test
    fun `an annotation both sides read is read for shapes the compiler's row gives it`() {
        WrittenShapes.ANNOTATIONS.forEach { (name, shapes) ->
            val compiled = JacksonAnnotationKinds.TABLE[name]?.shapes
            compiled.assert().describedAs("the compiler's row of $name").isNotNull()
            shapes.assert().describedAs(name).isSubsetOf(compiled)
        }
    }

    @Test
    fun `the platform's packages are the same on both sides, and only the Manifest tools' walks skip Jackson's`() {
        JacksonLeafTypes.PLATFORM_PACKAGES.toSet().assert().isEqualTo(WrittenShapes.PLATFORM_PACKAGES.toSet())
        // Disagreement 1 of the follow-up: the compiler continues a path into a tools.jackson class that is no tree.
        (WrittenShapes.UNWALKED_PACKAGES - JacksonLeafTypes.PLATFORM_PACKAGES.toSet()).assert()
            .containsExactly("tools.jackson.")
        JacksonLeafTypes.LEAF_SUPERTYPES[WrittenShapes.JACKSON_2_TREE].assert().isEqualTo(Shape.UNKNOWN)
    }
}
