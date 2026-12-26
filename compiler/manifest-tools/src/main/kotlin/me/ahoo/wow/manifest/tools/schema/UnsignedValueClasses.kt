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

import me.ahoo.wow.manifest.tools.model.DescribedClass
import me.ahoo.wow.manifest.tools.model.ValueClassJson
import me.ahoo.wow.manifest.tools.model.ValueMember
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenNode
import me.ahoo.wow.manifest.tools.model.WrittenPlaces
import me.ahoo.wow.manifest.tools.model.isValueClass
import me.ahoo.wow.manifest.tools.probe.EnteredValues
import me.ahoo.wow.manifest.tools.probe.WrappedValues
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.BeanPropertyDefinition
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.reflect.KClass
import kotlin.reflect.KProperty
import kotlin.reflect.KType
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor
import kotlin.time.Duration

/**
 * The build's check of a value class over an unsigned Kotlin number (#7724), and of a `@JsonValue` member returning an
 * unsigned Kotlin number or `kotlin.time.Duration` (directly or through a value class over one, #10531). Such a value
 * class property's JVM type is the signed carrier of the unsigned number (an `Int` for a `UInt`), so Jackson never sees
 * the unsigned type: Wow's JSON writes `UInt.MAX_VALUE` held in `value class Count(val value: UInt)` as `-1`, the
 * schema describes the signed carrier, and the nullable form does not read back at all. Likewise, a non-null
 * `@JsonValue` member returning `UInt`, `ULong`, `UShort`, `UByte`, or `kotlin.time.Duration` (or a value class over
 * one, nullable or not) has a raw JVM carrier, so Jackson writes its raw JVM value (`UInt.MAX_VALUE` as `-1`, a
 * duration as Kotlin's internal `Long`), which Wow's JSON refuses to read back as those types; a nullable `@JsonValue`
 * member of the five types themselves (`UInt?`..`Duration?`) is boxed on the JVM and writes and reads properly.
 *
 * The generation refuses such a property ([problems]), nullable or not, and such a `@JsonValue` member asked by Wow's
 * JSON ([jsonValueProblems]), on every class a command, an event, a state or a response reaches, before any schema
 * override is consulted, since an override would only describe what is written wrongly.
 */
internal object UnsignedValueClasses {
    private val UNSIGNED: Set<KClass<*>> = setOf(UInt::class, ULong::class, UShort::class, UByte::class)
    private val RAW_JSON_VALUE: Set<KClass<*>> = UNSIGNED + Duration::class

    /** The properties of the classes [roots] reach, as Wow's JSON writes them ([WrittenPlaces]), so typed. */
    fun problems(roots: Collection<Class<*>>, models: WrittenModels): List<String> = buildList {
        val seen = HashSet<Class<*>>()
        val walk = WrittenPlaces(models) { step ->
            if (seen.add(step.type)) addAll(signed(step.type))
            false
        }
        roots.distinct().forEach(walk::walk)
    }.distinct()

    /** The `@JsonValue` members Wow's JSON asks on what [roots] hold that write a raw JVM value. */
    fun jsonValueProblems(roots: Collection<Class<*>>, models: WrittenModels): List<String> =
        AskedMembers(models).also { roots.distinct().forEach(it::walk) }.found.toList()

    private class AskedMembers(private val models: WrittenModels) {
        val found = LinkedHashSet<String>()
        private val objects = Collections.newSetFromMap(IdentityHashMap<WrittenNode.Object, Boolean>())
        private val entered = EnteredValues()

        fun walk(root: Class<*>) = models.of(root, StateJson.mapper, StateJson.mapper).let { walk(it, it.root, false) }

        private fun walk(model: WrittenModel, node: WrittenNode, hasKeyUsing: Boolean) {
            when (node) {
                is WrittenNode.Bean -> walkObject(model, model.objectOf(node))
                is WrittenNode.Array -> walk(model, node.element, false)
                is WrittenNode.Map -> {
                    if (!hasKeyUsing && !MapKeys.isKeyedByAuthor(node.key.type.rawClass)) {
                        ask(node.key.type.rawClass)
                    }
                    walk(model, node.value, false)
                }
                is WrittenNode.Reference -> walk(model, node.content, false)
                is WrittenNode.Union -> node.branches.forEach { walk(model, it.node, false) }
                is WrittenNode.Declared -> walkDeclared(model, node)
                is WrittenNode.Enum -> ask(node.type.rawClass)
                is WrittenNode.Object, is WrittenNode.Unknown, is WrittenNode.Scalar, is WrittenNode.Tree -> Unit
            }
        }

        private fun walkObject(model: WrittenModel, owner: WrittenNode.Object) {
            if (!objects.add(owner)) return
            owner.properties.forEach { property ->
                walk(model, property.node, hasKeyUsing(property.accessor))
            }
            listOfNotNull(owner.anyGetterValue, owner.anySetterValue)
                .mapNotNull { WrappedValues.entryOf(model, it) }.forEach { walk(model, it, false) }
        }

        private fun walkDeclared(model: WrittenModel, node: WrittenNode.Declared) {
            if (!entered.enter(node)) return
            if (node.by == WrittenNode.DeclaredBy.JSON_VALUE || node.by == WrittenNode.DeclaredBy.VALUE_FUNCTION) {
                ask(node.type.rawClass)
            }
            WrappedValues.writtenIn(model, node)?.let { walk(model, it, false) }
        }

        private fun ask(type: Class<*>) {
            rawJsonValueOf(type)?.let(found::add)
        }
    }

    /** Fails with [problem] or [jsonValueProblem] when [roots] reach a refused unsigned value class or `@JsonValue`. */
    fun refuse(roots: Collection<Class<*>>, models: WrittenModels) {
        val found = problems(roots, models)
        check(found.isEmpty()) { problem(found) }
        val jsonValues = jsonValueProblems(roots, models)
        check(jsonValues.isEmpty()) { jsonValueProblem(jsonValues) }
    }

    /** The failure of [problems]: each property, why, and the ways out. */
    fun problem(problems: List<String>): String =
        "Properties whose type is a value class over an unsigned number, which Wow's JSON writes as its signed " +
            "carrier (UInt.MAX_VALUE as -1) and whose nullable form does not read back: " +
            "${problems.joinToString("; ")}. " +
            "Hold the unsigned number itself, or a value class over a Long or a String; no schema override lets it " +
            "through."

    /** The failure of [jsonValueProblems]: each `@JsonValue` member, why, and the ways out. */
    fun jsonValueProblem(problems: List<String>): String =
        "Members marked @JsonValue whose type is an unsigned number or kotlin.time.Duration, which Jackson writes " +
            "as their raw JVM value (UInt.MAX_VALUE as -1, a duration as Kotlin's internal Long) and Wow's JSON " +
            "refuses to read back as those types: ${problems.joinToString("; ")}. " +
            "Return one of the five types as nullable (for example UInt? or kotlin.time.Duration?, not a value " +
            "class over one), a Long or a String, or hold the type directly without @JsonValue; no schema override " +
            "lets it through."

    private fun rawJsonValueOf(type: Class<*>, seen: MutableSet<Class<*>> = HashSet()): String? {
        if (!seen.add(type) || hasOwnSerializer(type)) return null
        val member = ValueMember.of(type)?.takeIf { it.byJsonValue } ?: return null
        if (hasMemberOwnSerializer(member)) return null
        val given = member.kotlinType ?: return null
        val raw = rawIn(given) ?: given.arguments.firstNotNullOfOrNull { it.type?.let(::rawValueClassIn) }
        if (raw != null) {
            val kind = if (raw == Duration::class) "kotlin.time.Duration" else raw.simpleName
            return "$member, whose @JsonValue returns $kind"
        }
        return member.rawType.takeIf { it.isEnum }?.let { rawJsonValueOf(it, seen) }
    }

    /** What Jackson writes raw of a value [type] gives: a value class gives what it holds, itself boxed or not. */
    private fun rawIn(type: KType): KClass<*>? {
        val given = type.classifier as? KClass<*> ?: return null
        if (given in RAW_JSON_VALUE) return given.takeUnless { type.isMarkedNullable }
        if (!given.java.isValueClass()) return null
        return given.primaryConstructor?.parameters?.singleOrNull()?.type?.let(::rawIn)
    }

    /** A value class over one of [RAW_JSON_VALUE] inside [type] (itself or nested type arguments). */
    private fun rawValueClassIn(type: KType): KClass<*>? {
        val given = type.classifier as? KClass<*>
        if (given != null && given !in RAW_JSON_VALUE && given.java.isValueClass()) {
            given.primaryConstructor?.parameters?.singleOrNull()?.type?.let(::rawIn)?.let { return it }
        }
        return type.arguments.firstNotNullOfOrNull { it.type?.let(::rawValueClassIn) }
    }

    private fun hasMemberOwnSerializer(member: ValueMember): Boolean =
        member.annotations.filterIsInstance<JsonSerialize>().any(ValueClassJson::isWriter)

    private fun hasKeyUsing(member: AnnotatedMember?): Boolean = member != null &&
        StateJson.mapper.serializationConfig().let { config ->
            config.annotationIntrospector.findKeySerializer(config, member) != null
        }

    private fun hasOwnSerializer(type: Class<*>): Boolean {
        val config = StateJson.mapper.serializationConfig()
        val annotations = config.classIntrospectorInstance()
            .introspectClassAnnotations(StateJson.mapper.typeFactory.constructType(type))
        val introspector = config.annotationIntrospector
        return introspector.findSerializer(config, annotations) != null ||
            introspector.findSerializationConverter(config, annotations) != null
    }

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
    private fun descriptionsOf(type: Class<*>): List<BeanPropertyDefinition> =
        DescribedClass(type, StateJson.mapper).let { it.writtenProperties + it.readProperties }
}
