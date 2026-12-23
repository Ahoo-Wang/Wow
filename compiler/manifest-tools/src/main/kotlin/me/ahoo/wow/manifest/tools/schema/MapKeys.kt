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
package me.ahoo.wow.manifest.tools.schema

import com.fasterxml.classmate.ResolvedType
import com.fasterxml.jackson.annotation.JsonKey
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.SchemaGenerationContext
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.manifest.tools.probe.WrittenShapes
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.AccessibleObject
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.kotlinFunction

/**
 * The classes a map may be keyed by (#7833), and why a map stops the generation for its key. Wow's JSON writes a key as
 * text: a scalar Wow describes ([WireTypes.SCALARS]) as its value, an enumeration by its constant's name or its
 * `@JsonValue`, a value type by its member's value ([ValueMember]: a Kotlin value class's property, a `@JsonValue`
 * member), and a class whose author says how (a `@JsonKey` member, or a key serializer of its class,
 * `@JsonSerialize(keyUsing = …)`) as that says. Any other class, a data class, an interface, `Any` or a value type over
 * one, has no key serializer, and Jackson writes it by its `toString`: a key that may hold any of its values
 * (`ExtraCard(holder=h, number=N-1)`), which no schema describes, since a JSON object's keys are free text, and no mask
 * reaches, since a key is a name. So a map keyed by one stops the generation, a property's at any depth of its
 * containers ([QueryKeywords]) and an any-getter's ([AnyGetterValues]). A key serializer the property or the any-getter
 * gives its map (`@JsonSerialize(keyUsing = …)` on its field, getter, a Kotlin constructor's parameter, or the
 * any-getter's member, as Jackson merges them) is the author's word on how its keys are written, as it is for the
 * property's own schema ([SchemaOverrides]): no stop. A schema the module declares for the property or the key's class
 * does not lift it: Jackson writes the key by its `toString` whatever a schema says. Whatever writes a key, a key of a
 * sensitive value type, or one whose `@JsonKey` member is `@Sensitive` or of a sensitive value type, is refused: a
 * key is a name no mask reaches.
 */
internal object MapKeys {
    private const val TYPE = "type"
    private const val STRING = "string"
    private const val ENUM = "enum"
    private const val COMMENT = "\$comment"

    /** What the schema of a key says whose text a key serializer of its property writes. */
    const val AUTHORED = "the text a key serializer of the property writes"

    /** Whether Wow's JSON writes a key of [type] as text that names a value of it, not by its `toString`. */
    fun isText(type: Class<*>): Boolean = when {
        type in UNKEYED_SCALARS -> false
        type in WireTypes.SCALARS || isKeyedByAuthor(type) -> true
        // A reference, which [ReferenceTypes] stops on as a key, with its own way out.
        StateJson.mapper.typeFactory.constructType(type).isReferenceType -> true
        else -> ValueMember.of(type)?.let { member ->
            val declared = (member.kotlinType?.classifier as? KClass<*>)?.java ?: member.rawType
            isText(declared)
        } ?: type.isEnum
    }

    /**
     * What a map's schema says of its key of [type] (`propertyNames`), a name being text whatever it is parsed as: the
     * names an enumeration's constants are written by, a value type's as its member's, a scalar written as a string by
     * its format, with its class where another shares it, and a number or a boolean by the class that parses its text,
     * never as a JSON number, which no name is. A key whose text its author writes is a string: by a serializer of its
     * class, named by that class; by one of its property ([authored]), said to be. Null for a key the build cannot tell
     * (`Any`, a type variable).
     */
    fun schemaOf(type: Type, context: SchemaGenerationContext, authored: Boolean = false): ObjectNode? {
        val key = rawOf(type) ?: return null
        val schema = context.generatorConfig.createObjectNode().put(TYPE, STRING)
        val member = memberTypeOf(key)
        return when {
            authored -> schema.put(COMMENT, AUTHORED)
            member != null -> schemaOf(member, context)
            isKeyedByAuthor(key) -> schema.put(WireTypes.CLASS_KEYWORD, key.name)
            key.isEnum -> {
                val names = key.enumConstants.map(::nameOf)
                if (names.isNotEmpty()) schema.putArray(ENUM).let { names.forEach(it::add) }
                schema
            }
            else -> WireTypes.SCALARS[key]?.let { scalar -> scalarOf(key, scalar, schema) }
        }
    }

    /** The type of the member whose text a key of [key] is: its `@JsonKey` member, else a value type's. */
    private fun memberTypeOf(key: Class<*>): Type? {
        keyMemberOf(key)?.let { member ->
            return KotlinMembers.propertyOf(member)?.returnType?.let(::rawOf) ?: typeOf(member)
        }
        if (key.isEnum || isKeyedByAuthor(key)) return null
        return ValueMember.of(key)?.let { member -> member.kotlinType?.let(::rawOf) ?: member.javaType }
    }

    /** [schema], a string's, with what tells a [scalar] of the class [key]: its format, its class, both or neither. */
    private fun scalarOf(key: Class<*>, scalar: WireTypes.Scalar, schema: ObjectNode): ObjectNode {
        val text = scalar.type == WireTypes.JsonType.STRING
        if (text && scalar.format != null) schema.put(WireTypes.FORMAT, scalar.format)
        if (!text || WireTypes.isNamed(key) || WireTypes.sharesFormat(key)) {
            schema.put(WireTypes.CLASS_KEYWORD, key.kotlin.javaObjectType.name)
        }
        return schema
    }

    /** The name Wow's JSON writes the [constant] of an enumeration by as a key: asked of it, whatever renames it. */
    private fun nameOf(constant: Any): String =
        StateJson.mapper.valueToTree<JsonNode>(mapOf(constant to true)).propertyNames().single()

    private fun rawOf(type: KType): Class<*>? = (type.classifier as? KClass<*>)?.java

    private fun rawOf(type: Type): Class<*>? = when (type) {
        is ResolvedType -> (TypeArguments.nullableValue(type) ?: type).erasedType
        is Class<*> -> type
        is ParameterizedType -> type.rawType as? Class<*>
        else -> null
    }

    private fun typeOf(member: Member): Type = (member as? Method)?.genericReturnType ?: (member as Field).genericType

    /** Whether [annotations] give a map a key serializer of its own. */
    fun hasKeySerializer(annotations: List<Annotation>): Boolean = annotations.filterIsInstance<JsonSerialize>()
        .any { it.keyUsing.java != ValueSerializer.None::class.java }

    /** Whether [type] says how it is written as a key: a `@JsonKey` member, or its class's key serializer. */
    private fun isKeyedByAuthor(type: Class<*>): Boolean = keyMemberOf(type) != null || supertypesOf(type).any {
        it.getAnnotation(JsonSerialize::class.java)?.keyUsing?.java.let { serializer ->
            serializer != null && serializer != ValueSerializer.None::class.java
        }
    }

    private fun supertypesOf(type: Class<*>): Sequence<Class<*>> = sequence {
        val seen = HashSet<Class<*>>()
        val queue = ArrayDeque<Class<*>>()
        queue.add(type)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (!seen.add(current)) continue
            yield(current)
            current.superclass?.let(queue::addLast)
            current.interfaces.forEach(queue::addLast)
        }
    }

    /** The `@JsonKey` member of [type], of it or a supertype, a field or a method; null when it has none. */
    private fun keyMemberOf(type: Class<*>): Member? = supertypesOf(type)
        .flatMap { it.declaredFields.asSequence<AccessibleObject>() + it.declaredMethods.asSequence() }
        .firstOrNull { it.getAnnotation(JsonKey::class.java)?.value == true } as Member?

    /**
     * The `@JsonKey` member of [type] that is sensitive, as a stop names it: `@Sensitive` on it, or on its Kotlin
     * property's field or getter, itself or through an annotation class, or of a value type [sensitive] takes as one,
     * by its Kotlin type where Kotlin declares it (a value class the JVM unboxes); null when none is.
     */
    private fun sensitiveKeyMemberOf(type: Class<*>, sensitive: (Class<*>) -> Boolean): String? {
        val member = keyMemberOf(type) ?: return null
        val property = KotlinMembers.propertyOf(member)
        val function = (member as? Method)?.kotlinFunction
        val sites = listOfNotNull(member as AnnotatedElement, property?.javaField, property?.javaGetter)
        val marked = sites.flatMap { it.annotations.asList() }
            .any { it is Sensitive || it.annotationClass.java.isAnnotationPresent(Sensitive::class.java) }
        val declared = (property?.returnType ?: function?.returnType)?.classifier as? KClass<*>
        val valueType = declared?.java ?: (member as? Method)?.returnType ?: (member as Field).type
        return "${type.name}.${member.name}".takeIf { marked || sensitive(valueType) }
    }

    /**
     * The annotations of the parameter of a Kotlin class's primary constructor that [scope]'s property is declared by,
     * which Jackson merges into the property as it does its field's and its getter's; none for a Java class, whose
     * parameters' names the JVM keeps only when compiled to.
     */
    fun parameterAnnotationsOf(scope: MemberScope<*, *>): List<Annotation> {
        val name = KotlinMembers.propertyOf(scope)?.name ?: return emptyList()
        return scope.declaringType.erasedType.kotlin.primaryConstructor?.parameters?.firstOrNull { it.name == name }
            ?.annotations.orEmpty()
    }

    /**
     * Why a map keyed by one of [keys] stops the generation, said after "keys a map by": a key of a sensitive value
     * type ([sensitive]), or one whose `@JsonKey` member is sensitive, whatever writes it; else, unless [annotations],
     * those of the property or the any-getter, give the map a key serializer of its own, a key Wow's JSON writes by
     * its `toString` ([isText]). Null when none does.
     */
    fun stopOf(keys: List<Class<*>>, annotations: List<Annotation>, sensitive: (Class<*>) -> Boolean): String? {
        keys.firstOrNull(sensitive)?.let { return "the sensitive value type ${it.name}, $UNMASKED" }
        keys.firstNotNullOfOrNull { key ->
            sensitiveKeyMemberOf(
                key,
                sensitive
            )?.let { "${key.name}, whose @JsonKey member $it is sensitive, $UNMASKED" }
        }?.let { return it }
        if (hasKeySerializer(annotations)) return null
        return keys.firstOrNull { !isText(it) }?.let { "${it.name}, ${why(it)}" }
    }

    /**
     * Why a map keyed by [key], a class Wow's JSON does not write as its value's text, stops the generation, and the
     * ways out open to its author: a `@JsonKey` member only for a class of the application.
     */
    private fun why(key: Class<*>): String {
        val own = PLATFORM_PACKAGES.none { key.name.startsWith(it) }
        val keyed = if (own) "give ${key.simpleName} a @JsonKey member or " else "give "
        val reason = when (key) {
            kotlin.time.Duration::class.java ->
                "which Wow's JSON writes as a key using Kotlin's internal raw encoding instead of ISO-8601 text"
            in WireTypes.BOUNDS ->
                "which Wow's JSON writes as a key unboxed to a signed primitive, corrupting values above the signed " +
                    "maximum"
            else ->
                "which Wow's JSON writes as a key by its toString, having no key serializer of ${key.simpleName}, " +
                    "so a key may hold any of its values, which no schema describes and no mask reaches"
        }
        return "$reason: key the map by a String, a number, an enumeration or a value type written as one, " +
            "${keyed}the property or the any-getter a key serializer (@JsonSerialize(keyUsing = …)), or hold the " +
            "entries as a list of objects, the key a property."
    }

    /** What a key that is sensitive stops with: no mask reaches a name. */
    private const val UNMASKED = "and a key is a name no mask reaches: key the map by a value that is not sensitive, " +
        "or hold its entries as a list of objects, the value a property."

    /**
     * Scalars in [WireTypes.SCALARS] whose map key Wow's JSON does not write as the value's text (#7840):
     * - [java.util.TimeZone] falls back to `toString()` and has no key deserializer;
     * - [kotlin.time.Duration] is unboxed to Kotlin's internal raw `Long` encoding;
     * - Kotlin's unsigned numbers (`UByte`, `UShort`, `UInt`, `ULong`) are unboxed to signed primitives and fail
     *   round-trip deserialization for values above the signed maximum;
     * - [Number] is abstract and has no key deserializer;
     * - [ByteArray] falls back to `Object.toString()` (`[B@...`) and has no key deserializer.
     */
    private val UNKEYED_SCALARS: Set<Class<*>> = setOf(
        java.util.TimeZone::class.java,
        kotlin.time.Duration::class.java,
        Number::class.java,
        ByteArray::class.java,
    ) + WireTypes.BOUNDS.keys

    private val PLATFORM_PACKAGES = WrittenShapes.PLATFORM_PACKAGES
}
