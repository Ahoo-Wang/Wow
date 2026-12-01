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

import me.ahoo.wow.spi.json.StateJson
import kotlin.reflect.KClass
import kotlin.reflect.KProperty
import kotlin.reflect.KType
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter

/**
 * The build's check of a value class over an unsigned Kotlin number (#7724). Such a property's JVM type is the signed
 * carrier of the unsigned number (an `Int` for a `UInt`), so Jackson never sees the unsigned type: Wow's JSON writes
 * `UInt.MAX_VALUE` held in `value class Count(val value: UInt)` as `-1`, the schema describes the signed carrier, and
 * the nullable form does not read back at all. The unsigned number itself is written and read as the unsigned number.
 *
 * The generation refuses such a property ([problems]), nullable or not, on every class a command, an event, a state or
 * a response reaches, before any schema override is consulted, since an override would only describe what is written
 * wrongly. A property Jackson does not write or read (`@JsonIgnore`) passes.
 */
internal object UnsignedValueClasses {
    private val UNSIGNED: Set<KClass<*>> = setOf(UInt::class, ULong::class, UShort::class, UByte::class)

    /** The properties of the classes [roots] reach, as Wow's JSON writes them ([WrittenTypes]), so typed. */
    fun problems(roots: Collection<Class<*>>): List<String> = buildList {
        val seen = HashSet<Class<*>>()
        val walk = WrittenTypes { step ->
            if (seen.add(step.type)) addAll(signed(step.type))
            false
        }
        roots.distinct().forEach(walk::walk)
    }.distinct()

    /** Fails with [problem] when [problems] finds any of [roots]' properties so typed. */
    fun refuse(roots: Collection<Class<*>>) {
        val found = problems(roots)
        check(found.isEmpty()) { problem(found) }
    }

    /** The failure of [problems]: each property, why, and the ways out. */
    fun problem(problems: List<String>): String =
        "Properties whose type is a value class over an unsigned number, which Wow's JSON writes as its signed " +
            "carrier (UInt.MAX_VALUE as -1) and whose nullable form does not read back: " +
            "${problems.joinToString("; ")}. " +
            "Hold the unsigned number itself, or a value class over a Long or a String; no schema override lets it " +
            "through."

    /** The properties of [type] Jackson writes or reads whose type is a value class over an unsigned number. */
    private fun signed(type: Class<*>): List<String> {
        if (!type.isAnnotationPresent(Metadata::class.java)) return emptyList()
        val properties = runCatching { type.kotlin.memberProperties }.getOrNull() ?: return emptyList()
        val widths = properties.mapNotNull { property -> unsignedUnder(property.returnType)?.let { property to it } }
        if (widths.isEmpty()) return emptyList()
        val members = jacksonMembers(type)
        return widths.filter { (property, _) -> property.seenIn(members) }
            .map { (property, width) -> "${type.name}#${property.name}, a value class over ${width.simpleName}" }
    }

    /** The unsigned type a value class [type] holds, through value classes over value classes; null for another. */
    private fun unsignedUnder(type: KType): KClass<*>? {
        val value = type.classifier as? KClass<*> ?: return null
        if (!value.isValue || value in UNSIGNED) return null
        val held = value.primaryConstructor?.parameters?.singleOrNull()?.type ?: return null
        val heldClass = held.classifier as? KClass<*>
        return if (heldClass in UNSIGNED) heldClass else unsignedUnder(held)
    }

    /** The JVM members Wow's JSON writes or reads [type]'s properties through, as Jackson's description has them. */
    private fun jacksonMembers(type: Class<*>): Set<Any> {
        val config = StateJson.mapper.serializationConfig()
        val introspector = config.classIntrospectorInstance()
        val javaType = config.constructType(type)
        return introspector.introspectForSerialization(javaType, introspector.introspectClassAnnotations(javaType))
            .findProperties().flatMap { listOfNotNull<Any>(it.getter?.member, it.field?.member) }.toSet()
    }

    /** Whether Jackson writes or reads this property through its getter or its field. */
    private fun KProperty<*>.seenIn(members: Set<Any>): Boolean =
        listOfNotNull<Any>(javaGetter, javaField).any { it in members }
}
