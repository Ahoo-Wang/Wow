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

import com.fasterxml.classmate.ResolvedType
import com.fasterxml.classmate.TypeResolver
import com.fasterxml.jackson.annotation.JsonRawValue
import com.github.victools.jsonschema.generator.CustomDefinition
import com.github.victools.jsonschema.generator.CustomDefinitionProviderV2
import com.github.victools.jsonschema.generator.CustomPropertyDefinition
import com.github.victools.jsonschema.generator.CustomPropertyDefinitionProvider
import com.github.victools.jsonschema.generator.FieldScope
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.SchemaGenerationContext
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.spi.json.WowEnums
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.util.Converter
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.KTypeParameter
import kotlin.reflect.full.primaryConstructor

/**
 * The schemas a module declares in `wow { schemaOverrides }`, and the generation's stops that ask for one: a schema is
 * declared, not guessed, wherever Jackson writes a value with a serializer of its own (#6372, #6377).
 *
 * - A key names a class by its binary name (`a.b.Money`), or a property: the class that declares the accessor Jackson
 *   writes it by, `#`, and the property's name as that class declares it, whatever its JSON name (`a.b.Order#id`). An
 *   inherited property is so named by the class that declares it, once for every subclass, and one a class overrides
 *   by that class, an interface's annotated getter by each class that implements it.
 * - A declared schema stands for the whole class, or the whole property as written on the wire, whenever its key is
 *   present: a property's list items and map values included. The generator adds to a declared property only what it
 *   adds to any property: `null` to the types of one that can be null, and the keywords of its query annotations
 *   ([QueryKeywords]). A property's key wins over its type's.
 * - A key that names nothing here is ignored: a convention plugin's shared block may name classes a module does not
 *   hold.
 * - Without a declaration, the generation stops for a class of the application that Jackson does not write as an
 *   object (a custom serializer, a `@JsonValue`), for any class, an interface, an abstract class and an enum among
 *   them, that Jackson writes with a serializer or a converter of its own (`@JsonSerialize`, its own or a
 *   supertype's), and for a property written by a serializer of its own (`@JsonSerialize` with `using`,
 *   `converter`, `contentUsing` or `contentConverter`, or `@JsonRawValue`). Each stop prints the line that declares
 *   it. A property's key serializer (`keyUsing`) is no stop: a JSON object's keys are strings, which the schema
 *   does not constrain.
 * - A value type, a class Jackson writes as the value of one member ([ValueMember]: a Kotlin value class's property,
 *   a `@JsonValue` member, its own, a superclass's or an interface's getter), is declared wherever the generator
 *   meets it as a type of its own, whatever that member's value is: no object (a string, a list), as before, or an
 *   object of another class or a map, which the generator would describe by the class's own properties, where nothing
 *   is written (#7819). The stop names the class, its member and the member's type. The generator meets a class with a
 *   `@JsonValue` member, an interface or an abstract class among them, wherever it is held, and a value class wherever
 *   the JVM holds it as itself: an element, a map's value, a type argument, a reference's referent, an any-getter's
 *   value. One place decides for every position, since what it sees is the class, never the use. A non-generic value
 *   class held as a property, nullable or computed, is its member's type on the JVM, which the generator describes as
 *   written. A generic value class whose value is of its type parameter ([erasedValueOf]) is held as a property as
 *   that parameter's erasure, which the generator describes as any value: the generation stops where its type argument
 *   names a class of the application, which may hold a sensitive value no read masks below any value, and a declared
 *   schema of the class stands for the property.
 * - A Jackson tree (`tools.jackson.databind`'s, which Wow's JSON writes as the JSON it holds) is described as Jackson
 *   writes it, with no declaration: an `ObjectNode` is an object, an `ArrayNode` an array, any other `JsonNode` any
 *   value ([treeSchemaOf]). A declared schema of one wins, as of any class. A Jackson 2 tree
 *   (`com.fasterxml.jackson.databind.JsonNode`) stops the generation, declared or not: Wow's JSON is Jackson 3's,
 *   which writes it as a bean of its getters, not as the JSON it holds.
 * - It also stops for a property holding a platform class, itself or as its container's element, that Wow's JSON
 *   writes as no object and that is no scalar Wow describes ([WireTypes.SCALARS]): a `Charset`, an `AtomicLong`, a
 *   `kotlin.time.Duration` in a list. The generator would describe it by its fields, which are not what is written.
 */
internal class SchemaOverrides(declared: Map<String, ObjectNode>, private val mapper: JsonMapper) {
    private val classes: Map<String, ObjectNode> = declared.filterKeys { PROPERTY !in it }
    private val properties: Map<String, ObjectNode> = declared.filterKeys { PROPERTY in it }
    private val descriptions = ConcurrentHashMap<Class<*>, BeanDescription>()

    /** Resolves a reference's referent where no argument is it, its cache going with this generation. */
    private val resolver = TypeResolver()

    /** The definition of a declared class, of a Wow enumeration, or none: the generator's own. */
    val types: CustomDefinitionProviderV2 = CustomDefinitionProviderV2 { type, _ -> definitionOf(type) }

    /** The definition of a declared property, or none: its type's. */
    fun <M : MemberScope<*, *>> members(): CustomPropertyDefinitionProvider<M> =
        CustomPropertyDefinitionProvider { member, _: SchemaGenerationContext -> definitionOf(member) }

    private fun definitionOf(type: ResolvedType): CustomDefinition? {
        val rawClass = type.erasedType
        check(!isJackson2Tree(rawClass)) {
            "Wow's JSON is Jackson 3's, which writes ${rawClass.name}, a Jackson 2 tree, as a bean of its getters " +
                "(\"nodeType\", \"object\", ...), not as the JSON it holds: hold a tools.jackson.databind.JsonNode, " +
                "ObjectNode or ArrayNode instead."
        }
        classes[rawClass.name]?.let { return CustomDefinition(it.deepCopy()) }
        // Written as the JSON it holds: inline, and named by no class, as a free shape is.
        treeSchemaOf(rawClass)?.let {
            return CustomDefinition(it, CustomDefinition.DefinitionType.INLINE, CustomDefinition.AttributeInclusion.NO)
        }
        // A Wow enumeration is written by its wire names; a domain's, by its constants' names.
        if (rawClass in WowEnums.TYPES) {
            val values = rawClass.enumConstants.map { it as Enum<*> }.filter { it.name != UNKNOWN }
            return CustomDefinition(
                mapper.createObjectNode().put("type", "string").apply {
                    putArray("enum").apply { values.forEach { add(WireNames.of(it)) } }
                },
            )
        }
        check(!isApplicationClass(rawClass) || isWrittenAsObject(rawClass, mapper)) {
            "Jackson does not write ${rawClass.name} as an object (a custom serializer or @JsonValue), so its " +
                "schema cannot be introspected: ${declaration(rawClass.name)}."
        }
        // Else written as its member's value, another class's object or a map, an interface's or an abstract class's
        // whatever it is: not as an object of its own properties (#7819).
        writtenByMember(rawClass)?.let { member ->
            error(
                "Jackson writes ${rawClass.name} as the value of its member $member, a ${member.typeName}, not as an " +
                    "object of its own properties, so its schema would not be what is written: " +
                    "${declaration(rawClass.name)}, or hold ${member.typeName} itself."
            )
        }
        check(!isOwnClass(rawClass) || !hasOwnSerializer(rawClass)) {
            "Jackson writes ${rawClass.name} with a serializer of its own (@JsonSerialize using or converter), " +
                "so its schema cannot be introspected: ${declaration(rawClass.name)}."
        }
        return null
    }

    /** Whether the module declares the schema of [type], a class. */
    fun declares(type: Class<*>): Boolean = type.name in classes

    /** Whether the module declares the schema of the property [member] is (`<class>#<property>`). */
    fun declares(member: MemberScope<*, *>): Boolean = accessorOf(member)?.let { (key, _) -> key in properties } == true

    /** The key a declaration of [member]'s property takes, and the accessor Jackson writes it by; null for none. */
    private fun accessorOf(member: MemberScope<*, *>): Pair<String, AnnotatedMember>? {
        val declaring = member.declaringType.erasedType
        if (!isOwnClass(declaring)) return null
        val property = propertyOf(declaring, member) ?: return null
        val accessor = property.accessor ?: return null
        return "${accessor.declaringClass.name}$PROPERTY${property.internalName}" to accessor
    }

    private fun definitionOf(member: MemberScope<*, *>): CustomPropertyDefinition? {
        val (key, accessor) = accessorOf(member) ?: return null
        properties[key]?.let { return CustomPropertyDefinition(it.deepCopy()) }
        check(!hasOwnSerializer(accessor)) {
            "Jackson writes $key with a serializer of its own (@JsonSerialize using, converter, contentUsing or " +
                "contentConverter, or @JsonRawValue), so its schema cannot be introspected: ${declaration(key)}."
        }
        wrappedDuration(KotlinMembers.typeOf(member))?.let { wrapper ->
            error(
                "Wow's JSON writes $key, a ${wrapper.name} over a kotlin.time.Duration, as Kotlin's internal " +
                    "encoding of the duration, which no unit reads: ${declaration(key)}, or hold a " +
                    "kotlin.time.Duration.",
            )
        }
        erasedValueOf(KotlinMembers.typeOf(member))?.let { erased ->
            // The class's declared schema stands for it held as a property too, as it does met as a type.
            classes[erased.wrapper.java.name]?.let { return CustomPropertyDefinition(it.deepCopy()) }
            error(
                "Wow's JSON writes $key, a ${KotlinMembers.typeOf(member)}, as the value of " +
                    "${ValueMember.of(erased.wrapper.java)}, of its type argument ${erased.argument}, which the JVM " +
                    "holds as ${member.type.erasedType.name} here, so its schema would be any value, below which no " +
                    "read masks a sensitive value the argument holds: ${declaration(key)} or " +
                    "${declaration(erased.wrapper.java.name)}, or hold ${erased.argument} itself.",
            )
        }
        unwritten(member.type)?.let { type ->
            error(
                "Wow's JSON does not write ${type.name}, which $key holds, as an object, and it is no scalar Wow " +
                    "describes, so its schema would not be what is written: ${declaration(key)}, or hold it as a " +
                    "String.",
            )
        }
        return null
    }

    /**
     * The value class [type] is, when it holds a `kotlin.time.Duration`, itself or through value classes: the Kotlin
     * module writes it unboxed, the duration's internal `long`, which the conversion of a `Duration` does not reach.
     */
    private fun wrappedDuration(type: KType?): Class<*>? {
        val wrapper = type?.classifier as? KClass<*> ?: return null
        var current: KClass<*> = wrapper
        while (current.isValue) {
            current = current.primaryConstructor?.parameters?.singleOrNull()?.type?.classifier as? KClass<*>
                ?: return null
            if (current == kotlin.time.Duration::class) return wrapper.java
        }
        return null
    }

    /** A generic value class held as a property, [wrapper], whose value is of its type argument [argument]. */
    private class ErasedValue(val wrapper: KClass<*>, val argument: KType)

    /**
     * The generic value class [type] is, itself or through value classes, whose value is of a type parameter of its own
     * (`value class Box<T>(val value: T)`), with the argument it is held with, when that argument names a class of the
     * application at any depth (`Box<Card>`, `Box<List<Card>>`): the JVM holds such a property as the parameter's
     * erasure, `Object` or its bound, and the generator describes it as any value, below which no read masks a
     * sensitive value such a class can hold. Null for any other: an argument of the platform's classes alone
     * (`Box<String>`, `Box<List<Long>>`) or none (`Box<*>`), which holds no sensitive value any value hides; a value of a
     * type the parameter is an argument of, which Kotlin holds with the argument (`value class Ids<T>(val ids: List<T>)`
     * as `List<Item>`); and a parameter that types nothing written (`value class Tagged<T>(val raw: String)`).
     */
    private fun erasedValueOf(type: KType?): ErasedValue? {
        var held: KType = type ?: return null
        while (true) {
            val current = held.classifier as? KClass<*> ?: return null
            if (!current.isValue) return null
            val value = current.primaryConstructor?.parameters?.singleOrNull()?.type ?: return null
            val parameter = value.classifier as? KTypeParameter
            if (parameter != null) {
                val argument = held.arguments.getOrNull(current.typeParameters.indexOf(parameter))?.type ?: return null
                return ErasedValue(current, argument).takeIf { namesOwnClass(argument) }
            }
            held = value
        }
    }

    /**
     * Whether [type] names a class of the application other than an enumeration, itself or among its type arguments; a
     * type parameter, of a class that holds the value class, may be one.
     */
    private fun namesOwnClass(type: KType): Boolean = when (val classifier = type.classifier) {
        is KClass<*> -> !WireTypes.isPlatform(classifier.java) && !classifier.java.isEnum ||
            type.arguments.any { argument -> argument.type?.let(::namesOwnClass) == true }
        else -> true
    }

    /**
     * The member Jackson writes [rawClass] by, its value in place of an object of its own properties ([ValueMember]: a
     * Kotlin value class's property, a `@JsonValue` member): for a class of the application of any kind but an
     * enumeration, whose constants the generator describes by their `@JsonValue`. Null for any other.
     */
    private fun writtenByMember(rawClass: Class<*>): ValueMember? =
        if (isOwnClass(rawClass) && !rawClass.isEnum) ValueMember.of(rawClass) else null

    /**
     * Why a value declared as [type] that is no property of a class, an any-getter's map ([AnyGetterValues]), stops the
     * generation as a property of [type] does: a platform class among its values that Wow's JSON writes as no object
     * and that is no scalar Wow describes ([unwritten]); null when none is.
     */
    fun unwrittenIn(type: ResolvedType): String? = unwritten(type)?.let {
        "Wow's JSON does not write ${it.name}, which they hold, as an object, and it is no scalar Wow describes, so " +
            "its schema would not be what is written: ${declaration(it.name)}, or hold it as a String."
    }

    /**
     * The platform class in [type], itself or an element of its container (a collection's, a reference's
     * ([ReferenceTypes]), a map's value, an array's), that Wow's JSON does not write as an object while the generator
     * describes it as one: no scalar of [WireTypes.SCALARS], no enumeration, no class of a declared schema. A `char[]`
     * is one: Jackson writes it as a string, though its format visitor calls it an array.
     */
    private fun unwritten(type: ResolvedType): Class<*>? {
        ReferenceTypes.describedReferentOf(type, resolver::resolve)?.let { return unwritten(it) }
        val rawClass = type.erasedType
        return when {
            rawClass == CharArray::class.java -> rawClass
            rawClass.isArray -> type.arrayElementType?.let(::unwritten)
            Map::class.java.isAssignableFrom(rawClass) -> type.typeParameters.getOrNull(1)?.let(::unwritten)
            rawClass in CONTAINERS || Collection::class.java.isAssignableFrom(rawClass) ->
                type.typeParameters.firstOrNull()?.let(::unwritten)
            else -> rawClass.takeUnless(::isDescribed)
        }
    }

    /**
     * Whether the generator describes [rawClass], no container, as Wow's JSON writes it: a primitive, an enumeration,
     * an application's class, a scalar, one it describes as any value, a declared one, or one written as an object.
     */
    private fun isDescribed(rawClass: Class<*>): Boolean =
        rawClass.isPrimitive || rawClass.isEnum || isOwnClass(rawClass) || rawClass in WireTypes.SCALARS ||
            rawClass in GENERATOR_TYPES || rawClass.name in classes || isWrittenAsObject(rawClass, WowJson.mapper)

    /** The property Jackson writes by [member]: a field of [declaring], or the getter of a computed property. */
    private fun propertyOf(declaring: Class<*>, member: MemberScope<*, *>): BeanPropertyDefinition? {
        val properties = descriptions.computeIfAbsent(declaring) {
            val config = mapper.serializationConfig()
            val introspector = config.classIntrospectorInstance()
            val type = mapper.typeFactory.constructType(it)
            introspector.introspectForSerialization(type, introspector.introspectClassAnnotations(type))
        }.findProperties()
        return if (member is FieldScope) {
            properties.firstOrNull { it.internalName == member.declaredName }
        } else {
            properties.firstOrNull { it.getter?.name == member.rawMember.name }
        }
    }

    private fun isApplicationClass(rawClass: Class<*>): Boolean =
        isOwnClass(rawClass) && !rawClass.isEnum && !rawClass.isInterface && !Modifier.isAbstract(rawClass.modifiers)

    /** A class of the application, of any kind: no primitive, array or platform class. */
    private fun isOwnClass(rawClass: Class<*>): Boolean =
        !rawClass.isPrimitive && !rawClass.isArray && PLATFORM_PACKAGES.none { rawClass.name.startsWith(it) }

    /**
     * The schema of a Jackson tree of [rawClass], as Wow's JSON writes it, the JSON it holds: an `ObjectNode` an
     * object, an `ArrayNode` an array, any other `JsonNode` (one of either, or a value node) any value, `{}`; null for
     * any other class.
     */
    private fun treeSchemaOf(rawClass: Class<*>): ObjectNode? = when {
        !JsonNode::class.java.isAssignableFrom(rawClass) -> null
        ObjectNode::class.java.isAssignableFrom(rawClass) -> mapper.createObjectNode().put(TYPE, "object")
        ArrayNode::class.java.isAssignableFrom(rawClass) -> mapper.createObjectNode().put(TYPE, "array")
        else -> mapper.createObjectNode()
    }

    /** Whether [rawClass] is a Jackson 2 tree, named so that this module needs no Jackson 2 on its class path. */
    private fun isJackson2Tree(rawClass: Class<*>): Boolean =
        generateSequence(rawClass) { it.superclass }.any { it.name == JACKSON_2_TREE }

    /** Whether Jackson's annotations give [rawClass] a serializer or a converter of its own. */
    private fun hasOwnSerializer(rawClass: Class<*>): Boolean {
        val config = mapper.serializationConfig()
        val annotations = config.classIntrospectorInstance()
            .introspectClassAnnotations(mapper.typeFactory.constructType(rawClass))
        val introspector = config.annotationIntrospector
        return introspector.findSerializer(config, annotations) != null ||
            introspector.findSerializationConverter(config, annotations) != null
    }

    /**
     * Whether a property's own annotations, which Jackson merges onto its [accessor] from its field, getter and
     * constructor parameter, give it a serializer of its own. Read from the annotations, not the introspector, which
     * also answers with the Kotlin module's own converters, such as a value class's, which the generator describes as
     * Jackson writes them.
     */
    private fun hasOwnSerializer(accessor: AnnotatedMember): Boolean {
        val serialize = accessor.getAnnotation(JsonSerialize::class.java)
        val serializes = serialize != null && (
            serialize.using.java != ValueSerializer.None::class.java ||
                serialize.contentUsing.java != ValueSerializer.None::class.java ||
                serialize.converter.java != Converter.None::class.java ||
                serialize.contentConverter.java != Converter.None::class.java
            )
        return serializes || accessor.getAnnotation(JsonRawValue::class.java)?.value == true
    }

    /**
     * Whether [writer] writes [rawClass] as an object, by its format visitor. A platform class is asked of Wow's JSON
     * (`WowJson.mapper`), which writes it. An application's class is asked of the generator's [mapper], which
     * describes it, the Kotlin module alone: Wow's JSON registers no module beyond its own and discovers none, so
     * the two differ only for the classes of Wow that it writes with serializers of its own (`AggregateRef`,
     * `Transport`, a published state). An `AggregateRef`'s writes the shape its class has, which the generator
     * describes; Wow's JSON, whose serializer has no format visitor, would call it no object and refuse every state
     * holding one (`WireScalarsTest`).
     */
    private fun isWrittenAsObject(rawClass: Class<*>, writer: JsonMapper): Boolean {
        var isObject = false
        writer.acceptJsonFormatVisitor(
            rawClass,
            object : JsonFormatVisitorWrapper.Base() {
                override fun expectObjectFormat(type: JavaType): JsonObjectFormatVisitor? {
                    isObject = true
                    return null
                }
            },
        )
        return isObject
    }

    private companion object {
        /** The separator of a property's key: the class's binary name, `#`, the property's declared name. */
        const val PROPERTY = "#"

        const val TYPE = "type"

        /** The base class of Jackson 2's trees, which Wow's JSON, Jackson 3's, does not write as JSON. */
        const val JACKSON_2_TREE = "com.fasterxml.jackson.databind.JsonNode"

        /** The value a reader older than its writer reads an unknown value as, which no writer writes. */
        const val UNKNOWN = "UNKNOWN"
        val PLATFORM_PACKAGES = listOf("java.", "javax.", "kotlin.")

        /**
         * The containers, beside a collection and a reference ([ReferenceTypes]), whose elements the generator
         * describes: their first type argument. An `Iterable` only as declared: a `Path` is one, which Jackson writes
         * as a string.
         */
        val CONTAINERS = setOf(Iterable::class.java, Sequence::class.java)

        /** The platform classes the generator describes as Jackson writes them, though no scalar of Wow's: any value. */
        val GENERATOR_TYPES = setOf(Any::class.java, Number::class.java, CharSequence::class.java, Void::class.java)

        fun declaration(key: String): String = "declare it in wow { schemaOverrides.put(\"$key\", \"<JSON Schema>\") }"
    }
}
