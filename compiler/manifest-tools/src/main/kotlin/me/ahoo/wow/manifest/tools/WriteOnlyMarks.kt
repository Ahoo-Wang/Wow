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

import com.fasterxml.jackson.annotation.JsonProperty
import com.github.victools.jsonschema.generator.FieldScope
import com.github.victools.jsonschema.generator.MethodScope
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.AnnotatedConstructor
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.AnnotatedParameter
import tools.jackson.databind.introspect.BeanPropertyDefinition
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import kotlin.reflect.jvm.javaGetter

/**
 * The schema's `writeOnly` as Wow's JSON reads and writes the class being described, and the write-only marks Wow's
 * JSON does not take, which stop the generation (#7835).
 *
 * A property is write-only when Wow's JSON reads it from a body and writes none of it, as Jackson's own descriptions of
 * the class being described say ([JacksonReads]), whichever class declares the property and wherever its marks stand;
 * no annotation is read by any other path. The field's property is read, or written, when any property Jackson holds
 * for it by the field's name is: Jackson splits a property whose accessors it names apart into one of each name.
 *
 * A property Wow's JSON writes is not write-only, and a `WRITE_ONLY` mark of it is one Wow's JSON does not take: every
 * read would answer the value and every published stream carry it, though its author marked it to be answered by
 * none. The generation refuses each such property, of every class it describes (a state, an event, a command, what
 * they hold and an any-getter's values), naming where the mark stands ([problems]), when Jackson's own descriptions
 * still hold the mark:
 *
 * - a member Jackson holds for the property in the class's description for reading or for writing (the field, the
 *   getter, the setter, the creator's parameter) says `WRITE_ONLY` by Jackson's own annotation introspector: a
 *   `WRITE_ONLY` field under a `READ_WRITE` or `READ_ONLY` getter, a `WRITE_ONLY` setter under a `READ_WRITE` or
 *   `READ_ONLY` getter, a `WRITE_ONLY` parameter beside a `READ_WRITE` field;
 * - or a supertype's own descriptions take the property as write-only, by such a member of theirs: a superclass's
 *   constructor parameter so marked, which is not the class's creator, or a superclass's field so marked that the
 *   class declares anew.
 *
 * The guard is what those descriptions hold, and no second reading of the annotations: a mark Jackson has dropped
 * before it describes the class is not seen, and the class builds, written and unmarked. For example: a write-only
 * bundle declared before a rename, whose `@JsonProperty` Jackson's collector replaces by the one declared last; an
 * interface's or a superclass's getter the class overrides with its own `@JsonProperty`, `READ_WRITE` or plain; a
 * superclass's `WRITE_ONLY` field under a `READ_WRITE` superclass getter, declared anew; a superclass's `WRITE_ONLY`
 * constructor parameter beside a `READ_WRITE` superclass getter or field; a `WRITE_ONLY` setter beside a `READ_ONLY`
 * creator's parameter; the primary constructor's parameter where a secondary `@JsonCreator` is the creator; a
 * computed property's `WRITE_ONLY` setter or parameter, which no field of the schema stands for.
 *
 * One per generation, so the classes of the project's class loader it keeps go with that generation.
 */
internal class WriteOnlyMarks {
    private val reads = ConcurrentHashMap<Class<*>, BeanDescription>()
    private val writes = ConcurrentHashMap<Class<*>, BeanDescription>()

    /** Where each write-only mark Wow's JSON does not take stands, by the class's and the property's name. */
    private val untaken = ConcurrentSkipListMap<String, String>()

    /**
     * Whether [field]'s property is read-only in the class being described: Wow's JSON writes it and does not read it
     * back (#7852).
     */
    fun readOnly(field: FieldScope): Boolean {
        val type = field.declarationDetails.schemaTargetType.erasedType
        val name = field.declaredName
        return written(type, name) && !read(type, name)
    }

    /**
     * Whether [field]'s property is write-only in the class being described. A write-only mark of a property Wow's
     * JSON writes (directly or through a split Kotlin getter such as `@get:JvmName` or `internal val`, #7852) is
     * noted, for [problems].
     */
    fun writeOnly(field: FieldScope): Boolean {
        val type = field.declarationDetails.schemaTargetType.erasedType
        val name = field.declaredName
        if (!written(type, name)) {
            splitGetterMark(type, field, name)?.let { mark -> untaken.putIfAbsent("${type.name}.$name", mark) }
            return read(type, name)
        }
        untakenMark(type, name)?.let { mark -> untaken.putIfAbsent("${type.name}.$name", mark) }
        return false
    }

    /**
     * Notes a write-only mark Wow's JSON does not take on a computed property ([JacksonNames.computed]) that Wow's
     * JSON writes, such as a `WRITE_ONLY` setter or creator parameter paired with a readable getter (#7852).
     */
    fun noteComputed(method: MethodScope, internalName: String) {
        val type = method.declarationDetails.schemaTargetType.erasedType
        untakenMark(type, internalName)?.let { mark -> untaken.putIfAbsent("${type.name}.$internalName", mark) }
    }

    /** Each property Wow's JSON writes that a write-only mark it does not take stands on, with where it stands. */
    fun problems(): List<String> = untaken.map { (property, mark) -> "$property, $mark" }

    /** Fails, naming each of [problems], when Wow's JSON writes a property a write-only mark stands on. */
    fun requireTaken() {
        val problems = problems()
        check(problems.isEmpty()) { problem(problems) }
    }

    private fun read(type: Class<*>, name: String): Boolean = JacksonReads.reads(reading(type), name)

    private fun written(type: Class<*>, name: String): Boolean = JacksonReads.writes(writing(type), name)

    private fun reading(type: Class<*>): BeanDescription = reads.computeIfAbsent(type) { JacksonReads.reading(it) }

    private fun writing(type: Class<*>): BeanDescription = writes.computeIfAbsent(type) { JacksonReads.writing(it) }

    /** Where a write-only mark of property [name] of [type] stands, Wow's JSON writing the property; null for none. */
    private fun untakenMark(type: Class<*>, name: String): String? =
        markIn(type, name)?.let { "marked WRITE_ONLY on $it" }
            ?: supertypes(type).firstNotNullOfOrNull { supertype ->
                markIn(supertype, name)?.takeIf { read(supertype, name) && !written(supertype, name) }
                    ?.let { "marked WRITE_ONLY on $it, where ${supertype.name} reads it and writes none of it" }
            }

    /**
     * Where a `WRITE_ONLY` mark stands on [field] (internal [name] of [type]) while Wow's JSON still writes the
     * Kotlin property's value under another wire name through its split JVM getter (e.g. `@get:JvmName` or an
     * `internal` property's mangled getter, #7852); null when none is written.
     */
    private fun splitGetterMark(type: Class<*>, field: FieldScope, name: String): String? {
        val getter = KotlinMembers.propertyOf(field)?.javaGetter ?: return null
        val description = writing(type)
        val writtenAs = description.findProperties().firstOrNull { property ->
            property.internalName != name &&
                property.getter?.annotated == getter &&
                JacksonReads.writes(description, property.internalName)
        } ?: return null
        val mark = markIn(type, name) ?: return null
        return "marked WRITE_ONLY on $mark, while Wow's JSON writes it as '${writtenAs.name}'"
    }

    /**
     * The first member Jackson holds for property [name] of [type], in its description for reading or for writing,
     * whose access its own annotation introspector reads as `WRITE_ONLY`; null for none.
     */
    private fun markIn(type: Class<*>, name: String): String? {
        val described = listOf(
            WowJson.mapper.deserializationConfig() to reading(type),
            WowJson.mapper.serializationConfig() to writing(type),
        )
        return described.firstNotNullOfOrNull { (config, description) ->
            description.findProperties().filter { it.internalName == name }
                .flatMap(::membersOf)
                .firstOrNull { config.writeOnly(it) }
                ?.let(::where)
        }
    }

    private fun MapperConfig<*>.writeOnly(member: AnnotatedMember): Boolean =
        annotationIntrospector.findPropertyAccess(this, member) == JsonProperty.Access.WRITE_ONLY

    /** The members Jackson holds for [property]: its field, getter, setter and creators' parameters. */
    private fun membersOf(property: BeanPropertyDefinition): List<AnnotatedMember> =
        listOfNotNull(property.field, property.getter, property.setter) +
            property.constructorParameters.asSequence().toList()

    /** [member], named for an author: a field, a method, or a creator's parameter by its position. */
    private fun where(member: AnnotatedMember): String = when (member) {
        is AnnotatedParameter -> when (val owner = member.owner) {
            is AnnotatedConstructor -> "the parameter ${member.index} of the constructor of ${owner.declaringClass.name}"
            else -> "the parameter ${member.index} of ${owner.declaringClass.name}.${owner.name}"
        }
        // Jackson merges a method's marks with those of the methods it overrides into one member.
        is AnnotatedMethod -> "the method ${member.declaringClass.name}.${member.name} or one it overrides"
        else -> "the field ${member.declaringClass.name}.${member.name}"
    }

    /** The superclasses and interfaces of [type], nearest first, but the platform's. */
    private fun supertypes(type: Class<*>): List<Class<*>> {
        val found = LinkedHashSet<Class<*>>()
        val next = ArrayDeque(listOf(type))
        while (next.isNotEmpty()) {
            val current = next.removeFirst()
            (listOfNotNull(current.superclass) + current.interfaces)
                .filter { supertype -> PLATFORM.none { supertype.name.startsWith(it) } && found.add(supertype) }
                .forEach(next::addLast)
        }
        return found.toList()
    }

    companion object {
        private val PLATFORM = WrittenShapes.PLATFORM_PACKAGES

        /** The failure of [problems]: each property and where its mark stands, then the two ways out. */
        fun problem(problems: List<String>): String =
            "Write-only marks Wow's JSON does not take: ${problems.joinToString("; ")}. Wow's JSON writes each such " +
                "property, so every read would answer it and every published stream carry it, though its mark says " +
                "no read does (#7835). If the value is a secret, leave one write-only mark where Jackson takes it, " +
                "on the getter or on the class's own creator's parameter, and no other access mark of the property " +
                "saying otherwise (a READ_WRITE or READ_ONLY getter, field, setter or parameter): Wow's JSON then " +
                "writes none of it. If it is not, remove the mark."
    }
}
