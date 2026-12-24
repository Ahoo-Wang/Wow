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

package me.ahoo.wow.spi.json

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.AnnotatedClass
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor
import tools.jackson.databind.jsonFormatVisitors.JsonStringFormatVisitor
import tools.jackson.databind.jsontype.TypeIdResolver
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.jsontype.impl.ClassNameIdResolver
import tools.jackson.databind.jsontype.impl.SimpleNameIdResolver
import tools.jackson.databind.jsontype.impl.TypeNameIdResolver
import java.lang.reflect.Modifier
import java.util.TreeMap
import java.util.TreeSet

/**
 * The text [StateJson.fingerprint] hashes, whose form is told there. An instance describes one type ([of]): it numbers
 * the polymorphic values it meets.
 *
 * Which classes a value is written as, and by which type ids, is what [mapper] itself answers, so nothing here finds
 * subtypes a second way. The Manifest's generator does, for its schemas: a test holds the two equal.
 */
internal class StateShape(private val mapper: JsonMapper) {
    private val context = mapper._serializationContext()
    private val config = context.config
    private val introspector = context.annotationIntrospector

    /** The number of each polymorphic value met so far, in the order the text begins them. */
    private var numbers = emptyMap<Place, Int>()

    fun of(type: Class<*>): String = describe(mapper.constructType(type), Position.PLAIN, emptyList())

    /** The shape of a value declared as [type] at [position], met within [path]. */
    private fun describe(type: JavaType, position: Position, path: List<Place>): String {
        val union = if (position.isWhole) null else unionOf(type, position.holder)
        return if (union == null) describeType(type, position, path) else describeUnion(Place(type, union), union, path)
    }

    /** The shape of a value written as [type] itself. */
    private fun describeType(type: JavaType, position: Position, path: List<Place>): String {
        val place = Place(type)
        val level = path.lastIndexOf(place)
        if (level >= 0) {
            return "^${path.size - level}"
        }
        val within = path + place
        if (type.isArrayType) {
            return describe(type.contentType, position.content, within) + "[]"
        }
        if (type.isPrimitive || type.isContainerType || StateJson.isPlatform(type.rawClass)) {
            return type.rawClass.name + describeArguments(type, position, within)
        }
        val visitor = visit(type)
        return when {
            visitor.isObject -> visitor.properties.entries.joinToString(",", "{", "}") { (name, property) ->
                "$name:${describe(property.type, positionOf(property.member), within)}"
            }

            visitor.constants.isNotEmpty() -> visitor.constants.joinToString(",", "enum(", ")")
            else -> type.rawClass.name
        }
    }

    private fun describeArguments(type: JavaType, position: Position, within: List<Place>): String {
        val arguments = type.bindings.typeParameters
        if (arguments.isEmpty()) {
            return ""
        }
        val content = arguments.lastIndexOf(type.contentType)
        return arguments.withIndex().joinToString(",", "<", ">") { (index, argument) ->
            describe(argument, if (index == content) position.content else position.beside, within)
        }
    }

    /**
     * A polymorphic value met before is its number: families that hold each other would otherwise be described within
     * each other time and again.
     */
    private fun describeUnion(place: Place, union: Union, path: List<Place>): String {
        numbers[place]?.let { return "#$it" }
        numbers += place to numbers.size + 1
        val within = path + place
        val alternatives = union.alternatives
        val texts = if (alternatives.mapNotNullTo(HashSet()) { it.id }.size == alternatives.size) {
            alternatives.sortedBy { it.id }.map { describeAlternative(it, place.type, within) }
        } else {
            // Only the texts themselves tell such alternatives apart, so none may depend on one before it: each starts
            // from the numbers the value began with, and describes again what another holds too.
            val before = numbers
            alternatives.map {
                numbers = before
                describeAlternative(it, place.type, within)
            }.sorted().also { numbers = before }
        }
        return texts.joinToString(",", "oneOf(${union.where}", ")")
    }

    private fun describeAlternative(alternative: Alternative, base: JavaType, within: List<Place>): String {
        val type = context.constructSpecializedType(base, alternative.type)
        val mark = if (alternative.isDefault) "*" else ""
        val id = alternative.id?.let { "$it:" }.orEmpty()
        return mark + id + describeType(type, Position.PLAIN, within)
    }

    /**
     * What a value declared as [type] is written as, where [holder] is the property whose annotations speak of it;
     * null when that is [type] alone, as far as [mapper] knows.
     */
    private fun unionOf(type: JavaType, holder: AnnotatedMember?): Union? {
        if (type.isContainerType || type.isReferenceType) {
            return null
        }
        val annotated = context.introspectClassAnnotations(type)
        val typeInfo = holder?.let { introspector.findPolymorphicTypeInfo(config, it) }
            ?: introspector.findPolymorphicTypeInfo(config, annotated)
        val defaultType = typeInfo?.defaultImpl?.takeUnless { it == Void::class.java }
        val classes = (subtypesOf(type, annotated, holder) + listOfNotNull(defaultType))
            .filterTo(LinkedHashSet()) { isWrittenAs(type.rawClass, it) }
        if (classes.all { it == type.rawClass }) {
            return null
        }
        val serializer = if (holder == null) {
            context.findTypeSerializer(type)
        } else {
            context.findPropertyTypeSerializer(type, holder)
        }
        // Without a type id, a concrete type is read back as itself, and an abstract one may be written as a scalar.
        if (serializer == null && !(type.isAbstract && visit(type).isObject)) {
            return null
        }
        val ids = serializer?.typeIdResolver
        val alternatives = classes.mapTo(LinkedHashSet()) { Alternative(it, idOf(ids, it), it == defaultType) }
        return Union(if (ids == null) "" else whereOf(serializer, typeInfo), alternatives)
    }

    /** [type] and the subtypes [mapper] knows of it: by its class unless that is a platform one, and by [holder]. */
    private fun subtypesOf(type: JavaType, annotated: AnnotatedClass, holder: AnnotatedMember?): List<Class<*>> {
        val resolver = config.subtypeResolver
        val byClass = if (StateJson.isPlatform(type.rawClass)) {
            emptyList()
        } else {
            resolver.collectAndResolveSubtypesByClass(config, annotated)
        }
        val byHolder = if (holder?.hasAnnotation(JsonSubTypes::class.java) == true) {
            resolver.collectAndResolveSubtypesByClass(config, holder, type)
        } else {
            emptyList()
        }
        return (byClass + byHolder).map { it.type }
    }

    /**
     * Whether a value declared as [base] may be one of the class [type] itself: Jackson also names the abstract classes
     * between, what only shares a supertype with [base], and the classes of an enum's constants.
     */
    private fun isWrittenAs(base: Class<*>, type: Class<*>): Boolean = base.isAssignableFrom(type) &&
        (type.isEnum || !Modifier.isAbstract(type.modifiers) && !Enum::class.java.isAssignableFrom(type))

    /** The id [type] is written with; null when only a value would tell it, to a resolver of the domain's own. */
    private fun idOf(ids: TypeIdResolver?, type: Class<*>): String? = when (ids) {
        is TypeNameIdResolver, is SimpleNameIdResolver, is ClassNameIdResolver ->
            ids.idFromValueAndType(context, null, type)

        else -> null
    }

    /**
     * Where [serializer] writes the type id. An existing property's name is only in [typeInfo], since the bean writes
     * that property itself; it is part of the shape, as the reader takes the subtype from it.
     */
    private fun whereOf(serializer: TypeSerializer, typeInfo: JsonTypeInfo.Value?): String {
        val name = when (serializer.typeInclusion) {
            JsonTypeInfo.As.WRAPPER_OBJECT, JsonTypeInfo.As.WRAPPER_ARRAY -> ""
            else -> " " + (
                serializer.propertyName
                    ?: typeInfo?.propertyName?.ifEmpty { null }
                    ?: typeInfo?.idType?.defaultPropertyName
                )
        }
        return "${serializer.typeInclusion}$name;"
    }

    /**
     * Where the value of the property read by [member] stands. One that a serializer or converter of the property's own
     * writes is what its declared type says, as is a container's content written so: no type id is written there.
     */
    private fun positionOf(member: AnnotatedMember): Position {
        val isWhole = introspector.findSerializer(config, member) != null ||
            introspector.findSerializationConverter(config, member) != null
        val isContentWhole = introspector.findContentSerializer(config, member) != null ||
            introspector.findSerializationContentConverter(config, member) != null
        return when {
            isWhole -> Position.WHOLE
            isContentWhole -> Position(member, content = Position.WHOLE)
            else -> Position(member, content = Position(member, content = Position.PLAIN))
        }
    }

    private fun visit(type: JavaType): Visitor = Visitor().also { mapper.acceptJsonFormatVisitor(type, it) }

    /** A type met, with its [union] where it stands for a polymorphic value. */
    private data class Place(val type: JavaType, val union: Union? = null)

    /** What a polymorphic value is written as, and [where] its type id is; a set, since Jackson keeps no order. */
    private data class Union(val where: String, val alternatives: Set<Alternative>)

    private data class Alternative(val type: Class<*>, val id: String?, val isDefault: Boolean)

    /**
     * Where a value stands: [holder] is the property whose annotations speak of it, and [isWhole] tells that the
     * property writes it by a serializer of its own. Jackson takes a property's type id and subtypes for the property's
     * value and, where that is a container or a reference, for its [content], no deeper.
     */
    private class Position(
        val holder: AnnotatedMember? = null,
        val isWhole: Boolean = false,
        content: Position? = null,
    ) {
        /** The position of the elements, the map's values or the content referred to. */
        val content: Position = content ?: this

        /** The position of any other type argument, a map's key. */
        val beside: Position get() = if (isWhole) this else PLAIN

        companion object {
            val PLAIN = Position()
            val WHOLE = Position(isWhole = true)
        }
    }

    /** Collects the serialized properties of a bean, or the serialized constants of an enum. */
    private class Visitor : JsonFormatVisitorWrapper.Base() {
        val properties = TreeMap<String, BeanProperty>()
        val constants = TreeSet<String>()
        var isObject = false

        override fun expectObjectFormat(type: JavaType): JsonObjectFormatVisitor {
            isObject = true
            return object : JsonObjectFormatVisitor.Base(context) {
                override fun property(prop: BeanProperty) {
                    properties[prop.name] = prop
                }

                override fun optionalProperty(prop: BeanProperty) {
                    properties[prop.name] = prop
                }
            }
        }

        override fun expectStringFormat(type: JavaType): JsonStringFormatVisitor =
            object : JsonStringFormatVisitor.Base() {
                override fun enumTypes(enums: Set<String>) {
                    constants += enums
                }
            }
    }
}
