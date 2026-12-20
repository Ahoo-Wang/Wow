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

import me.ahoo.wow.manifest.tools.probe.WrittenTypes
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.BeanPropertyDefinition
import kotlin.reflect.KClass
import kotlin.reflect.KProperty
import kotlin.reflect.KType
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor

/**
 * The build's check of a value class over an unsigned Kotlin number (#7724). Such a property's JVM type is the signed
 * carrier of the unsigned number (an `Int` for a `UInt`), so Jackson never sees the unsigned type: Wow's JSON writes
 * `UInt.MAX_VALUE` held in `value class Count(val value: UInt)` as `-1`, the schema describes the signed carrier, and
 * the nullable form does not read back at all. The unsigned number itself is written and read as the unsigned number.
 *
 * The generation refuses such a property ([problems]), nullable or not, on every class a command, an event, a state or
 * a response reaches, before any schema override is consulted, since an override would only describe what is written
 * wrongly. So it does one whose type holds such a value class as an element, a map's key or value or a type argument,
 * nested, a supertype's included (`List<Count>`, `Page<Count>`, `class Reserve : Paged<Count>`): each is written as its signed carrier too, which a reader outside Wow reads as that
 * number. A property counts when Jackson writes it or reads it (a write-only one, a creator's parameter), as both of
 * its descriptions have it; one it neither writes nor reads (`@JsonIgnore`) passes.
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

    /**
     * The properties of [type] Jackson writes or reads whose type holds a value class over an unsigned number: as the
     * property's own type, or as an element, a map's key or value, or a type argument of it, nested. Kotlin's declared
     * type tells of a property held unboxed, whose JVM type is the signed carrier; Jackson's resolved type tells of a
     * type argument a supertype binds, a Java subclass's among them, which has no Kotlin type to read.
     */
    private fun signed(type: Class<*>): List<String> {
        // A class Jackson cannot describe is another check's to refuse (a Jackson 2 tree, say), as it says.
        val described = runCatching { descriptionsOf(type) }.getOrNull() ?: return emptyList()
        val names = described.mapTo(HashSet()) { it.internalName }
        val declared = kotlinPropertiesOf(type).filter { it.name in names }.mapNotNull { property ->
            unsignedIn(property.returnType)?.let { width ->
                Found(property.name, width, unsignedUnder(property.returnType) != null, property.returnType.toString())
            }
        }
        val resolved = described.mapNotNull { property ->
            // A property Jackson cannot resolve (conflicting accessors) is another check's to refuse, as above.
            val resolvedType = runCatching { property.primaryType }.getOrNull() ?: return@mapNotNull null
            unsignedIn(resolvedType, HashSet())?.let { width ->
                Found(
                    property.internalName,
                    width,
                    unsignedOf(resolvedType.rawClass) != null,
                    resolvedType.toCanonical()
                )
            }
        }
        return (declared + resolved).distinctBy { it.name }.map { found ->
            val where = if (found.direct) "" else " in its type ${found.declared}"
            "${type.name}#${found.name}, a value class over ${found.width.simpleName}$where"
        }
    }

    /** A property [name] whose type holds a value class over [width]: as its own type ([direct]), or in [declared]. */
    private class Found(val name: String, val width: KClass<*>, val direct: Boolean, val declared: String)

    /** [type]'s Kotlin properties, none for a class Kotlin reflection does not read (a Java class). */
    private fun kotlinPropertiesOf(type: Class<*>): Collection<KProperty<*>> =
        if (type.isAnnotationPresent(Metadata::class.java)) {
            runCatching { type.kotlin.memberProperties }.getOrNull().orEmpty()
        } else {
            emptyList()
        }

    /** The unsigned type a value class in [type] holds: [type] itself, or one of its type arguments, nested. */
    private fun unsignedIn(type: KType): KClass<*>? =
        unsignedUnder(type) ?: type.arguments.firstNotNullOfOrNull { argument -> argument.type?.let(::unsignedIn) }

    /** The unsigned type a value class in Jackson's resolved [type] holds: it, or a type it contains, nested. */
    private fun unsignedIn(type: JavaType, seen: MutableSet<JavaType>): KClass<*>? {
        if (!seen.add(type)) return null
        unsignedOf(type.rawClass)?.let { return it }
        val contained = listOfNotNull(type.contentType, type.keyType) + type.bindings.typeParameters
        return contained.firstNotNullOfOrNull { unsignedIn(it, seen) }
    }

    /** The unsigned type a value class [type] holds, through value classes over value classes; null for another. */
    private fun unsignedUnder(type: KType): KClass<*>? = (type.classifier as? KClass<*>)?.let(::unsignedOf)

    /** The unsigned type the class [raw] holds when it is a Kotlin value class over one; null for another. */
    private fun unsignedOf(raw: Class<*>): KClass<*>? =
        if (raw.isAnnotationPresent(Metadata::class.java)) runCatching { unsignedOf(raw.kotlin) }.getOrNull() else null

    private fun unsignedOf(value: KClass<*>): KClass<*>? {
        if (!value.isValue || value in UNSIGNED) return null
        val held = value.primaryConstructor?.parameters?.singleOrNull()?.type ?: return null
        val heldClass = held.classifier as? KClass<*>
        return if (heldClass in UNSIGNED) heldClass else unsignedUnder(held)
    }

    /**
     * [type]'s properties as Jackson's descriptions for writing and reading have them: a property only read (write-only,
     * or a creator's parameter alone) is read as wrongly as one written is written.
     */
    private fun descriptionsOf(type: Class<*>): List<BeanPropertyDefinition> {
        val mapper = StateJson.mapper
        val written = mapper.serializationConfig().let { config ->
            val introspector = config.classIntrospectorInstance()
            val javaType = config.constructType(type)
            introspector.introspectForSerialization(javaType, introspector.introspectClassAnnotations(javaType))
        }
        val read = mapper.deserializationConfig().let { config ->
            val introspector = config.classIntrospectorInstance()
            val javaType = config.constructType(type)
            introspector.introspectForDeserialization(javaType, introspector.introspectClassAnnotations(javaType))
        }
        return written.findProperties() + read.findProperties()
    }
}
