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

import me.ahoo.wow.manifest.tools.model.ValueMember
import tools.jackson.databind.JsonNode
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.KTypeParameter
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.full.starProjectedType

/**
 * What the JVM holds a property of a Kotlin value class as, against what Wow's JSON writes of it (#7819). A value class
 * held as a property, nullable or computed, is held as its member's type, unboxed, which the generator describes; that
 * is what Jackson writes, but in two shapes, on which [SchemaOverrides] stops, a declared schema of the property or the
 * class standing:
 *
 * - [erasedOf]: a generic value class whose value is of its own type parameter (`value class Box<T>(val value: T)`),
 *   that parameter unbounded, is held as `Object`, which the generator describes as any value. It stops where its type
 *   argument can hold an object of the application's ([holdsObject]), which may hold a sensitive value no read masks
 *   below any value. A bounded parameter is held as its bound, which the generator describes.
 * - [jsonValueOf]: a value class with a `@JsonValue` function, which the Kotlin module writes in place of its property,
 *   where that function's type is not the class the JVM holds. It is the property's own, or one the JVM holds boxed.
 *
 * Each walks the property's Kotlin type through value classes over value classes, which the JVM holds as the innermost.
 *
 * These are stops for want of a schema, of a value that is written well. One that does not read back as itself, or is
 * written without its type id, is refused before them, whatever is declared ([UnreadValueClasses], #11049): so what
 * [erasedOf] still finds is only written, a computed property's, or is read by the value class's own `@JsonCreator` or
 * `@JsonDeserialize`, and what [jsonValueOf] finds has a reader of its own or is a response's.
 */
internal object ValueClassProperties {
    /** A generic value class held as a property, [wrapper], whose value is of its type argument [argument]. */
    class Erased(val wrapper: KClass<*>, val argument: KType)

    /** A value class held as a property, [wrapper], that Jackson writes by its `@JsonValue` function [member]. */
    class Valued(val wrapper: KClass<*>, val member: ValueMember)

    /**
     * The generic value class [type] is, itself or through value classes, whose value is of a type parameter of its own,
     * with the argument it is held with, when the JVM holds the property as [held], `Object`, and that argument can hold
     * an object of the application's (`Box<Card>`, `Box<List<Card>>`). Null for any other: an argument that holds no
     * such object (`Box<String>`, `Box<List<Long>>`, `Box<Box<String>>`, `Box<JsonNode>`, `Box<*>`), which any value
     * describes with nothing to mark below it; a bounded parameter, held as its bound; a value of a type the parameter is
     * an argument of, which Kotlin holds with the argument (`value class Ids<T>(val ids: List<T>)` as `List<Item>`); and
     * a parameter that types nothing written (`value class Tagged<T>(val raw: String)`).
     */
    fun erasedOf(type: KType?, held: Class<*>): Erased? {
        if (held != Any::class.java) return null
        var current: KType = type ?: return null
        while (true) {
            val wrapper = current.classifier as? KClass<*> ?: return null
            val value = valueOf(wrapper) ?: return null
            val parameter = value.classifier as? KTypeParameter
            if (parameter != null) {
                val argument = current.arguments.getOrNull(wrapper.typeParameters.indexOf(parameter))?.type ?: return null
                return Erased(wrapper, argument).takeIf { holdsObject(argument) }
            }
            current = value
        }
    }

    /**
     * The value class [type] is, itself or through value classes, that Jackson writes by a `@JsonValue` function in place
     * of its property ([ValueMember]), when that function's type is not [held], the class the JVM holds the property as.
     * Null for any other, and for one with such a function that another value class holds unboxed: the JVM holds what
     * that one holds, and Jackson asks no function of it.
     */
    fun jsonValueOf(type: KType?, held: Class<*>): Valued? {
        var current: KType = type ?: return null
        while (true) {
            val wrapper = current.classifier as? KClass<*> ?: return null
            val value = valueOf(wrapper) ?: return null
            val member = ValueMember.of(wrapper.java)?.takeIf { it.byJsonValue }
            if (member != null && (current === type || wrapper.java == held)) {
                return Valued(wrapper, member).takeIf { member.rawType != held }
            }
            current = value
        }
    }

    /** The Kotlin type of the value [wrapper] wraps when it is a value class; null for any other class. */
    private fun valueOf(wrapper: KClass<*>): KType? =
        if (wrapper.isValue) wrapper.primaryConstructor?.parameters?.singleOrNull()?.type else null

    /**
     * Whether a value of [type] can be an object of the application's, written by its properties, at any depth: itself,
     * a container's, an array's or a map's element, or what a value type writes ([ValueMember]), its type parameters
     * bound by [bindings]; a type parameter bound by none, of a class that holds the value class, may be one. Not a
     * scalar, an enumeration written as a scalar, a Jackson tree (written as the JSON it holds), any value or one of the
     * platform's classes over none of these, nor a value type written as itself (a list of itself), which holds no more
     * than it does around.
     */
    fun holdsObject(type: KType): Boolean = holdsObject(type, emptyMap(), HashSet())

    private fun holdsObject(
        type: KType,
        bindings: Map<KTypeParameter, KType?>,
        within: MutableSet<Pair<KType, Map<KTypeParameter, KType?>>>,
    ): Boolean {
        val classifier = type.classifier
        if (classifier is KTypeParameter) {
            return if (classifier in bindings) {
                bindings.getValue(classifier)?.let { holdsObject(it, emptyMap(), within) } == true
            } else {
                true
            }
        }
        if (!within.add(type to bindings)) return false
        // A classifier is a class, or a type parameter, above.
        val kotlinClass = classifier as KClass<*>
        val raw = kotlinClass.java
        return when {
            JsonNode::class.java.isAssignableFrom(raw) -> false
            raw.isArray || WireTypes.isPlatform(raw) ->
                type.arguments.any { argument -> argument.type?.let { holdsObject(it, bindings, within) } == true }
            else -> {
                val member = ValueMember.of(raw) ?: return !raw.isEnum
                // A Java member has no Kotlin type: its class, as declared.
                val written = member.kotlinType ?: member.rawType.kotlin.starProjectedType
                holdsObject(written, kotlinClass.typeParameters.zip(type.arguments.map { it.type }).toMap(), within)
            }
        }
    }
}
