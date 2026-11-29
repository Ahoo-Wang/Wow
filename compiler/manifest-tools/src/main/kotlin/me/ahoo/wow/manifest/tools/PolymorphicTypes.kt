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

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import java.lang.reflect.Modifier

/**
 * The classes Wow's JSON writes a value of a polymorphic type as, a type that declares a type id (`@JsonTypeInfo`), so
 * that a schema describes each of them (#7299):
 *
 * - a type that lists its subtypes (`@JsonSubTypes`): those, as the generator reads them;
 * - a sealed type that lists none, a Kotlin sealed class or interface or a Java sealed class or interface: its concrete
 *   subclasses at any depth, an `object` among them, as Wow's mapper finds them (the Kotlin module reads a Kotlin type's
 *   sealed subclasses, Jackson a Java type's permitted ones) and names each (`@JsonTypeName`, else its class's name
 *   without its package, `Outer$Inner`), which the generator's Jackson module writes as its discriminator;
 * - any other: none the build can know, since Jackson writes the class of each value. A schema of the base alone would
 *   make a masked read prune every property of a subtype, and an open one could not mask a `@Sensitive` field of a
 *   subtype it does not name, so the build refuses such a type ([problems]), and a sealed one whose type id no schema
 *   of its subclasses can name (a use other than `NAME` or `CLASS`, or an `EXTERNAL_PROPERTY`), or one with an abstract
 *   subclass that is not sealed.
 */
internal object PolymorphicTypes {
    private val NAMED_IDS = setOf(JsonTypeInfo.Id.NAME, JsonTypeInfo.Id.CLASS)

    /** The type id [type] declares itself; null when it declares none, or `NONE`. */
    private fun typeIdOf(type: Class<*>): JsonTypeInfo? =
        type.getDeclaredAnnotation(JsonTypeInfo::class.java)?.takeIf { it.use != JsonTypeInfo.Id.NONE }

    /** Whether [type] lists its subtypes (`@JsonSubTypes`). */
    fun listsSubtypes(type: Class<*>): Boolean = type.isAnnotationPresent(JsonSubTypes::class.java)

    /** The direct subclasses of the sealed [type], as Wow's mapper finds them; none for a type that is not sealed. */
    private fun sealedSubclasses(type: Class<*>): List<Class<*>> = when {
        type.isAnnotationPresent(Metadata::class.java) -> type.kotlin.sealedSubclasses.map { it.java }
        type.isSealed -> type.permittedSubclasses.orEmpty().toList()
        else -> emptyList()
    }

    /** The subclasses of the sealed [type] a value is written as: the subclasses of a sealed subclass, at any depth. */
    private fun leavesOf(type: Class<*>): List<Class<*>> = sealedSubclasses(type).flatMap { subclass ->
        if (sealedSubclasses(subclass).isEmpty()) listOf(subclass) else leavesOf(subclass)
    }.distinct()

    /**
     * The classes a value of [type] is written as when it is a sealed type that declares a type id and lists no
     * subtypes, a schema of which [problemOf] finds nothing to refuse; null for any other type.
     */
    fun sealedAlternatives(type: Class<*>): List<Class<*>>? {
        // A type of a type id that lists no subtypes and has no problem is a sealed one with leaves.
        if (typeIdOf(type) == null || listsSubtypes(type) || problemOf(type) != null) return null
        return leavesOf(type)
    }

    /**
     * The subtypes Wow's JSON writes a value of [type] as, that a walk of what it writes visits ([WrittenTypes]): a
     * Kotlin or Java sealed type's subclasses, and those its `@JsonSubTypes` lists.
     */
    fun subtypesOf(type: Class<*>): List<Class<*>> {
        val listed = type.getAnnotation(JsonSubTypes::class.java)?.value?.map { it.value.java }.orEmpty()
        return (sealedSubclasses(type) + listed).distinct()
    }

    /** Why no schema can describe what Wow's JSON writes of [type]; null when one can, or it declares no type id. */
    fun problemOf(type: Class<*>): String? {
        val typeId = typeIdOf(type) ?: return null
        if (listsSubtypes(type)) return null
        val leaves = leavesOf(type)
        val abstract = leaves.firstOrNull { it.isInterface || Modifier.isAbstract(it.modifiers) }
        return when {
            leaves.isEmpty() ->
                "it declares a type id (@JsonTypeInfo) and no subtypes, so Jackson writes the class of each value, " +
                    "which this build cannot know"

            abstract != null ->
                "its subclass ${abstract.name} is abstract and not sealed, so the classes its values are written as " +
                    "cannot be known"

            typeId.use !in NAMED_IDS || typeId.include == JsonTypeInfo.As.EXTERNAL_PROPERTY ->
                "its type id (use = ${typeId.use}, include = ${typeId.include}) is one no schema of its subclasses can " +
                    "name: declare use = NAME or CLASS"

            else -> null
        }
    }

    /**
     * Where the [roots], the classes a fragment refers to, hold a polymorphic type no schema can describe
     * ([problemOf]), anywhere in what Wow's JSON writes of them, each named by its path and the class; a class or a
     * property whose schema the module declares ([declared], the keys of `wow { schemaOverrides }`) is not looked into.
     */
    fun problems(roots: Collection<Class<*>>, declared: Set<String>): List<String> = buildList {
        val walk = WrittenTypes { step ->
            (step.type.name in declared || step.property in declared).also { skipped ->
                if (!skipped) problemOf(step.type)?.let { add("${step.path} (${step.type.name}): $it") }
            }
        }
        roots.distinct().forEach(walk::walk)
    }.distinct()

    /** The failure of [problems], naming each and the three ways out. */
    fun problem(problems: List<String>): String =
        "Polymorphic types no schema can describe: ${problems.joinToString("; ")}. Declare the classes a value is " +
            "written as with @JsonSubTypes, make the type a sealed class or interface, or declare its schema in " +
            "wow { schemaOverrides.put(\"<the class's binary name>\", \"<JSON Schema>\") }."
}
