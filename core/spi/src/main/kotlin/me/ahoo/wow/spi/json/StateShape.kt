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
import tools.jackson.databind.type.ResolvedRecursiveType
import java.lang.reflect.Modifier
import java.util.EnumSet
import java.util.TreeMap
import java.util.TreeSet

/**
 * The text [StateJson.fingerprint] hashes, whose form is told there. An instance describes one type ([of]): it numbers
 * the polymorphic values it meets.
 *
 * Which classes a value is written as, and by which type ids, is what [mapper] itself answers, so nothing here finds
 * subtypes a second way. The Manifest's generator does, for its schemas: a test holds the two equal. [StatePlaces] asks
 * here too, for what `@Sensitive` declares of the same values; what it asks says nothing of the text.
 */
internal class StateShape(private val mapper: JsonMapper) {
    val context = mapper._serializationContext()
    private val config = context.config
    private val introspector = context.annotationIntrospector

    /** The number of each polymorphic value met so far, in the order the text begins them. */
    private var numbers = emptyMap<PlaceKey, Int>()

    fun of(type: Class<*>): String = describe(placeOf(mapper.constructType(type), Position.PLAIN), emptyList())

    /** The shape of the value at [place], met within [path]. */
    private fun describe(place: Place, path: List<PlaceKey>): String = when {
        place.levelsUp > 0 -> "^${place.levelsUp}"
        place.union == null -> describeType(place, path)
        else -> describeUnion(place, place.union, path)
    }

    /** The shape of a value written as the type of [place] itself. */
    private fun describeType(place: Place, path: List<PlaceKey>): String {
        val level = path.lastIndexOf(place.key)
        if (level >= 0) {
            return "^${path.size - level}"
        }
        val type = place.type
        val within = path + place.key
        val parts = place.parts.map { describe(it, within) }
        return when {
            type.isArrayType -> parts.single() + "[]"
            isNamed(type) -> type.rawClass.name + if (parts.isEmpty()) "" else parts.joinToString(",", "<", ">")
            else -> describeClass(type, within)
        }
    }

    private fun describeClass(type: JavaType, within: List<PlaceKey>): String {
        if (referentOf(type) != null) {
            return type.rawClass.name
        }
        val visitor = visit(type)
        return when {
            visitor.isObject -> visitor.properties.entries.joinToString(",", "{", "}") { (name, property) ->
                "$name:${describe(placeOf(property.type, positionOf(property.member)), within)}"
            }

            visitor.constants.isNotEmpty() -> visitor.constants.joinToString(",", "enum(", ")")
            else -> type.rawClass.name
        }
    }

    /**
     * Whether [type] is known by its class name and its parts, not by what the class holds: primitives, platform
     * classes, and domain container classes that Jackson writes as containers (not by a serializer, converter,
     * `@JsonValue`, or POJO format of their own).
     */
    fun isNamed(type: JavaType): Boolean = type.isPrimitive ||
        StateJson.isPlatform(type.rawClass) ||
        type.isContainerType && !isWrittenByItself(type) && !visit(type).isObject

    /** What [type] unwraps to when it is a domain reference subclass written as its referent. */
    private fun referentOf(type: JavaType): JavaType? = type.contentType?.takeIf {
        type.isReferenceType && !StateJson.isPlatform(type.rawClass) && !hasOwnSerializer(type)
    }

    /**
     * The place of a value of [declared] at [position], a part of values of the types [around] it, outermost first.
     *
     * A polymorphic value or a concrete type written with a type id is a union leaf whose body is described when the
     * text first begins it; any other value is its [bodyOf] directly.
     */
    private fun placeOf(
        declared: JavaType,
        position: Position,
        around: List<TypeKey> = emptyList(),
        unwrapping: Set<TypeKey> = emptySet(),
    ): Place {
        val type = unwrapRecursive(declared)
        val union = unionOf(type, position) ?: return bodyOf(type, position, around, unwrapping)
        val carries = type.isContainerType || ValueClasses.writtenAs(type, context) != null
        return place(
            type = type,
            key = typeKey(type),
            union = union,
            parts = emptyList(),
            position = if (carries) position.held else Position.PLAIN,
        )
    }

    /**
     * [type] itself, with no type id or one told already: a value class is what it is written as
     * ([ValueClasses.writtenAs]), and no level of its own; a domain reference subclass is likewise what it refers to.
     * One may so hold itself, in a container, or through a generic value class ([unwrapping]): the same type is then
     * the place around it, or its class name where no container stood between.
     */
    private fun bodyOf(
        type: JavaType,
        position: Position,
        around: List<TypeKey>,
        unwrapping: Set<TypeKey>,
    ): Place {
        val key = typeKey(type)
        if (key !in unwrapping) {
            if (!position.isWhole) {
                ValueClasses.writtenAs(type, context)?.let {
                    return placeOf(it, position.held, around, unwrapping + key)
                }
            }
            referentOf(type)?.let {
                return placeOf(it, position.content, around, unwrapping + key)
            }
        }
        val level = around.lastIndexOf(key)
        return if (level >= 0) {
            place(type, key, union = null, parts = emptyList(), levelsUp = around.size - level)
        } else {
            place(type, key, union = null, parts = partsOf(type, position, around + key))
        }
    }

    /**
     * What a value of [type] at [position] holds: an array's elements, a platform class's type arguments, or a domain
     * container's key and element types regardless of whether the subclass declares type parameters of its own
     * (#11050).
     */
    private fun partsOf(type: JavaType, position: Position, around: List<TypeKey> = emptyList()): List<Place> = when {
        type.isArrayType -> listOf(placeOf(type.contentType, position.content, around))
        isNamed(type) -> {
            val arguments = if (StateJson.isPlatform(type.rawClass)) {
                type.bindings.typeParameters
            } else {
                listOfNotNull(type.keyType, type.contentType)
            }
            val content = arguments.lastIndexOf(type.contentType)
            arguments.mapIndexed { index, argument ->
                val part = when {
                    index == content ->
                        if (EnumSet::class.java.isAssignableFrom(type.rawClass)) Position.WHOLE else position.content
                    // A key serializer writes a map's key: as a name, with no type id.
                    type.isMapLikeType -> Position.WHOLE
                    else -> position.beside
                }
                placeOf(argument, part, around)
            }
        }

        else -> emptyList()
    }

    /**
     * A polymorphic value met before is its number: families that hold each other would otherwise be described within
     * each other time and again.
     */
    private fun describeUnion(place: Place, union: Union, path: List<PlaceKey>): String {
        numbers[place.key]?.let { return "#$it" }
        numbers += place.key to numbers.size + 1
        val within = path + place.key
        val alternatives = union.alternatives
        val texts = if (alternatives.mapNotNullTo(HashSet()) { it.id }.size == alternatives.size) {
            alternatives.sortedBy { it.id }.map { describeAlternative(it, place, within) }
        } else {
            // Only the texts themselves tell such alternatives apart, so none may depend on one before it: each starts
            // from the numbers the value began with, and describes again what another holds too.
            val before = numbers
            alternatives.map {
                numbers = before
                describeAlternative(it, place, within)
            }.sorted().also { numbers = before }
        }
        return texts.joinToString(",", "oneOf(${union.where}", ")")
    }

    private fun describeAlternative(alternative: Alternative, place: Place, within: List<PlaceKey>): String {
        val type = specialized(place.type, alternative.type)
        val mark = if (alternative.isDefault) "*" else ""
        val id = alternative.id?.let { escaped(it) + ":" }.orEmpty()
        val position = if (alternative.type == place.type.rawClass) place.position else Position.PLAIN
        return mark + id + describe(bodyOf(type, position, emptyList(), emptySet()), within)
    }

    /** [name], a type id or its property's, with a `\` before each character the text would take for its own. */
    private fun escaped(name: String): String = name.replace(DELIMITER, """\\$0""")

    /**
     * What a value declared as [type] at [position] is written as, where [Position.holder] is the property whose
     * annotations speak of it; null when it is written as [type] alone with no type id, as far as [mapper] knows.
     */
    fun unionOf(type: JavaType, position: Position): Union? {
        if (isExcludedFromUnion(type, position)) {
            return null
        }
        val holder = position.holder
        val annotated = context.introspectClassAnnotations(type)
        val member = holder.takeUnless { type.isContainerType }
        val typeInfo = member?.let { introspector.findPolymorphicTypeInfo(config, it) }
            ?: introspector.findPolymorphicTypeInfo(config, annotated)
        val defaultType = typeInfo?.defaultImpl?.takeUnless { it == Void::class.java }
        val classes = (subtypesOf(type, annotated, member) + listOfNotNull(defaultType))
            .filterTo(LinkedHashSet()) { isWrittenAs(type.rawClass, it) }
        if (classes.isEmpty()) {
            return null
        }
        val serializer = typeSerializerOf(type, holder)
        if (!hasUnionShape(type, annotated, classes, serializer)) {
            return null
        }
        val ids = serializer?.typeIdResolver
        val alternatives = classes.mapTo(LinkedHashSet()) { Alternative(it, idOf(ids, it), it == defaultType) }
        return Union(if (ids == null) "" else whereOf(serializer, typeInfo), alternatives)
    }

    private fun isExcludedFromUnion(type: JavaType, position: Position): Boolean = position.isWhole ||
        type.isReferenceType ||
        type.isContainerType && position.isContent && position.holder?.let(::hasPropertyTypeInfo) == true ||
        ValueClasses.writtenAs(type, context) != null && context.findTypeSerializer(type) == null

    private fun typeSerializerOf(type: JavaType, holder: AnnotatedMember?): TypeSerializer? =
        if (holder == null) context.findTypeSerializer(type) else context.findPropertyTypeSerializer(type, holder)

    private fun hasUnionShape(
        type: JavaType,
        annotated: AnnotatedClass,
        classes: Set<Class<*>>,
        serializer: TypeSerializer?,
    ): Boolean = if (classes.all { it == type.rawClass }) {
        serializer?.typeIdResolver != null && !StateJson.isPlatform(type.rawClass)
    } else {
        serializer != null || isWrittenAsSubtype(type, annotated)
    }

    /** Whether [type] declares a serializer or converter of its own (which precedes reference serializers). */
    private fun hasOwnSerializer(
        type: JavaType,
        annotated: AnnotatedClass = context.introspectClassAnnotations(type),
    ): Boolean = introspector.findSerializer(config, annotated) != null ||
        introspector.findSerializationConverter(config, annotated) != null

    /** Whether [type] writes itself by a serializer, converter or `@JsonValue` of its own. */
    private fun isWrittenByItself(
        type: JavaType,
        annotated: AnnotatedClass = context.introspectClassAnnotations(type),
    ): Boolean = hasOwnSerializer(type, annotated) ||
        context.introspectBeanDescription(type, annotated).findJsonValueAccessor() != null

    /**
     * Whether a value declared as [type] and written without a type id is an object of its own class's properties. A
     * concrete [type] is read back as itself. An abstract one may say itself what each of its values is written as, by
     * a serializer, a converter or a `@JsonValue` of its own: a scalar, or an object that no subtype tells.
     */
    private fun isWrittenAsSubtype(type: JavaType, annotated: AnnotatedClass): Boolean =
        type.isAbstract && !isWrittenByItself(type, annotated) && visit(type).isObject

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
            else -> " " + escaped(
                serializer.propertyName
                    ?: typeInfo?.propertyName?.ifEmpty { null }
                    ?: typeInfo?.idType?.defaultPropertyName.orEmpty(),
            )
        }
        return "${serializer.typeInclusion}$name;"
    }

    /**
     * Where the value of the property read by [member] stands. One that a serializer or converter of the property's own
     * writes is its declared type, as is a container's content written so: what is written there, the subtypes do not
     * tell.
     *
     * An annotation names such a converter by its class. An instance is the Kotlin module's: it boxes a value class
     * again that the getter returns unboxed, and what is written is still the value within, with its type id.
     */
    fun positionOf(member: AnnotatedMember): Position {
        val isWhole = introspector.findSerializer(config, member) != null ||
            introspector.findSerializationConverter(config, member) is Class<*>
        if (isWhole) {
            return Position.WHOLE
        }
        val isContentWhole = introspector.findContentSerializer(config, member) != null ||
            introspector.findSerializationContentConverter(config, member) != null
        return Position(member.takeIf(::hasTypeAnnotations), isContentWhole = isContentWhole)
    }

    private fun hasPropertyTypeInfo(member: AnnotatedMember): Boolean =
        introspector.findPolymorphicTypeInfo(config, member) != null ||
            introspector.findTypeResolverBuilder(config, member) != null ||
            introspector.findTypeIdResolver(config, member) != null

    private fun hasTypeAnnotations(member: AnnotatedMember): Boolean =
        hasPropertyTypeInfo(member) || member.hasAnnotation(JsonSubTypes::class.java)

    /** The class [type] of a value declared as [declared], with the type arguments [declared] gives it. */
    fun specialized(declared: JavaType, type: Class<*>): JavaType =
        unwrapRecursive(context.constructSpecializedType(declared, type))

    fun unwrapRecursive(declared: JavaType): JavaType {
        var current = declared
        while (current is ResolvedRecursiveType) {
            current = current.selfReferencedType ?: break
        }
        return current
    }

    /**
     * Structural identity of [declared]: its raw class and recursively normalized type arguments (or array component
     * type), independent of Jackson's `TypeFactory` cache state and `ResolvedRecursiveType` object identity.
     */
    fun typeKey(declared: JavaType, seen: List<JavaType> = emptyList()): TypeKey {
        val type = unwrapRecursive(declared)
        val idx = seen.indexOfFirst { it === type }
        if (idx >= 0) {
            return TypeKey(type.rawClass, emptyList(), backRef = seen.size - idx)
        }
        val nextSeen = seen + type
        val args = when {
            type.isArrayType -> listOf(typeKey(type.contentType, nextSeen))
            type.rawClass.typeParameters.isEmpty() -> emptyList()
            else -> type.bindings.typeParameters.map { typeKey(it, nextSeen) }
        }
        return TypeKey(type.rawClass, args)
    }

    /** What [mapper] says it writes a value of [type] as. */
    fun visit(type: JavaType): Visitor = Visitor().also { mapper.acceptJsonFormatVisitor(type, it) }

    private fun place(
        type: JavaType,
        key: TypeKey,
        union: Union?,
        parts: List<Place>,
        position: Position = Position.PLAIN,
        levelsUp: Int = 0,
    ): Place = Place(
        type,
        union,
        parts,
        position,
        PlaceKey(key, union, parts.map { it.key }, position, levelsUp),
        levelsUp,
    )

    /** Structural key for a [JavaType] used for cycle detection and [PlaceKey] equality. */
    data class TypeKey(val rawClass: Class<*>, val args: List<TypeKey>, val backRef: Int = 0)

    /**
     * Structural identity of a [Place] (independent of Jackson's `TypeFactory` cache): two places of one type are one
     * unless a property's annotations make a value in them another union or another body.
     */
    private data class PlaceKey(
        val type: TypeKey,
        val union: Union?,
        val parts: List<PlaceKey>,
        val position: Position = Position.PLAIN,
        val levelsUp: Int = 0,
    )

    /**
     * A value met: its declared [type], its [union] where polymorphic or written with a type id, the [parts] its text
     * is made of, the [position] carried into its body, its structural [key], and how many [levelsUp] it stands for
     * when cyclic.
     */
    private class Place(
        val type: JavaType,
        val union: Union?,
        val parts: List<Place>,
        val position: Position,
        val key: PlaceKey,
        val levelsUp: Int = 0,
    )

    /** What a polymorphic value is written as, and [where] its type id is; a set, since Jackson keeps no order. */
    data class Union(val where: String, val alternatives: Set<Alternative>)

    data class Alternative(val type: Class<*>, val id: String?, val isDefault: Boolean)

    /**
     * Where a value stands: [holder] is the property whose annotations speak of it, and [isWhole] tells that the
     * property writes it by a serializer of its own ([isContentWhole], what it contains). Jackson takes a property's
     * type id and subtypes for the property's value and, where that is a container or a reference, for its [content], no
     * deeper; and [ValueClasses] for what a value class [held] there is written as, as if that stood in its place.
     */
    data class Position(
        val holder: AnnotatedMember? = null,
        val isWhole: Boolean = false,
        val isContentWhole: Boolean = false,
        val isContent: Boolean = false,
    ) {
        /** The position of the elements, the map's values or the content referred to. */
        val content: Position
            get() = when {
                isWhole || isContentWhole -> WHOLE
                isContent -> PLAIN
                else -> copy(isContent = true)
            }

        /** The position of what a value class here holds: the property's value again, so its content is as well. */
        val held: Position get() = copy(isContent = false)

        /** The position of any other type argument but a map's key. */
        val beside: Position get() = if (isWhole) this else PLAIN

        companion object {
            val PLAIN = Position()
            val WHOLE = Position(isWhole = true)
        }
    }

    /** Collects the serialized properties of a bean, or the serialized constants of an enum. */
    class Visitor : JsonFormatVisitorWrapper.Base() {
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

    private companion object {
        /** What ends a type id or its property's name in the text, what marks a default, and the mark of these. */
        val DELIMITER = Regex("""^\*|[\\,:;]""")
    }
}
