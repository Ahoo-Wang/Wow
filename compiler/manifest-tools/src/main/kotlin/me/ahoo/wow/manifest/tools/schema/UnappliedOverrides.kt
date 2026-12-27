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

import me.ahoo.wow.manifest.tools.generate.DeclaredSchemas
import me.ahoo.wow.manifest.tools.generate.Json
import me.ahoo.wow.manifest.tools.model.DescribedClass
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.BeanPropertyDefinition

/**
 * The declared schemas (`wow { schemaOverrides }`) that a run applied to nothing. What such a schema says is lost, the
 * values it marks sensitive (`x-wow-sensitive`) among it, and where the property is one Wow's JSON describes without a
 * declaration, a `JsonNode` say, nothing else stops the build. So each is told of by its key:
 *
 * - A property's key, `<class>#<property>`, of a class the build has, that is no key of a property that class declares:
 *   a misspelled or an ignored property, one that a supertype declares, a name the property has in the JSON alone. It
 *   applies to nothing in any module. The module's own fails the build, with the right key where there is one; one that
 *   only api jars hold ([ResolvedOverrides.classpathSources]) warns, naming them too, since the module cannot change a
 *   jar it depends on.
 * - Any other: a class's, a property's of a class the build does not have, or a right one of a property this module's
 *   contract does not hold. The build cannot tell whether it is meant for another module, as a convention that several
 *   share declares it. The module's own warns; an api jar's is for all who depend on it, and says nothing.
 *
 * A property's key is the one [DeclaredSchemas.keyOf] gives it, by the same descriptions of its class.
 */
internal class UnappliedOverrides(
    private val overrides: ResolvedOverrides,
    private val loadOrNull: (String) -> Class<*>?,
    private val warn: (String) -> Unit,
) {
    /** A property of a class as Jackson describes it: the [key] a schema of it is declared by, and its two names. */
    private class Keyed(
        declaring: Class<*>,
        val internalName: String,
        val wireName: String,
        val unwrappedType: Class<*>? = null,
    ) {
        val declaringName: String = declaring.name
        val key: String = "$declaringName#$internalName"
    }

    /** Warns of, or fails on, each of the run's keys that is not among the [applied], in the keys' order. */
    fun requireNoneInvalid(applied: Set<String>) {
        val refused = mutableListOf<String>()
        (overrides.schemas.keys - applied).sorted().forEach { key ->
            val problem = problemOf(key)
            val explicit = key in overrides.explicitKeys
            when {
                problem != null && explicit -> refused += "$key: $problem"
                problem != null -> warn(packagedWarning(key, problem))
                explicit -> warn(unusedWarning(key))
            }
        }
        check(refused.isEmpty()) {
            "Schema overrides that match no property: ${refused.joinToString("; ")}. Such an override applies to " +
                "nothing, and what its schema says is lost, each value it marks sensitive (x-wow-sensitive) among " +
                "it: key a property in wow { schemaOverrides } by the class that declares it, # and its declared " +
                "name, or remove the override."
        }
    }

    /**
     * Why [key] is no key of a property, with the right one where there is one; null for a class's key, for one of a
     * class the build does not have or cannot describe, and for a property's.
     */
    private fun problemOf(key: String): String? {
        if (SEPARATOR !in key) return null
        val owner = loadOrNull(key.substringBefore(SEPARATOR)) ?: return null
        val name = key.substringAfter(SEPARATOR)
        val nothing = "${owner.name} declares no property \"$name\" that Wow's JSON writes or reads"
        if (name.isEmpty() || !DeclaredSchemas.isOwn(owner)) return nothing
        val properties = describePropertiesOrNull(owner) ?: return null
        val named = properties.filter { it.internalName == name }
        named.firstOrNull { it.unwrappedType != null }?.let { unwrapped ->
            return unwrappedProblem(name, unwrapped.unwrappedType!!)
        }
        if (named.any { it.key == key }) return null
        named.firstOrNull()?.let {
            return "${it.declaringName} declares the property \"$name\", so its key is ${it.key}"
        }
        properties.firstOrNull { it.wireName == name }?.let {
            return if (it.unwrappedType != null) {
                unwrappedProblem(it.internalName, it.unwrappedType)
            } else {
                "\"$name\" is the JSON name of the property \"${it.internalName}\", so its key is ${it.key}"
            }
        }
        return nothing
    }

    private fun unwrappedProblem(propertyName: String, memberType: Class<*>): String =
        if (Map::class.java.isAssignableFrom(memberType) || Collection::class.java.isAssignableFrom(memberType) ||
            !DeclaredSchemas.isOwn(memberType)
        ) {
            "\"$propertyName\" is @JsonUnwrapped, so a property override does not apply to it: " +
                "drop @JsonUnwrapped and hold it as a regular property instead"
        } else {
            "\"$propertyName\" is @JsonUnwrapped, so a property override does not apply to it: " +
                "declare its type ${memberType.name} instead"
        }

    /**
     * Introspects [owner]'s properties, returning `null` when the class cannot be described or linked (for example an
     * unused class on the classpath referencing a compile-only member type absent at manifest-generation time).
     */
    @Suppress("TooGenericExceptionCaught")
    private fun describePropertiesOrNull(owner: Class<*>): List<Keyed>? = try {
        propertiesOf(owner)
    } catch (_: Exception) {
        null
    } catch (_: LinkageError) {
        null
    } catch (failure: Error) {
        if (failure.javaClass.name == KOTLIN_REFLECTION_ERROR) null else throw failure
    }

    /**
     * The properties Wow's JSON writes or reads of [owner], each by the member [DeclaredSchemas.keyOf] keys it by: the
     * one it is written by, else the one it is read by.
     */
    private fun propertiesOf(owner: Class<*>): List<Keyed> {
        val described = DescribedClass(owner, Json.mapper)
        val written = described.writtenProperties
            .filter { described.writes(it.internalName) || described.reads(it.internalName) }
            .mapNotNull { keyed(it, it.accessor) }
        val writtenNames = written.mapTo(HashSet()) { it.internalName }
        val read = described.readProperties
            .filter { it.internalName !in writtenNames && described.reads(it.internalName) }
            .mapNotNull { keyed(it, it.field ?: it.setter ?: it.mutator) }
        return written + read
    }

    private fun keyed(property: BeanPropertyDefinition, member: AnnotatedMember?): Keyed? = member?.let {
        val unwrappedType = property.primaryType.rawClass.takeIf { isUnwrapped(property) }
        Keyed(it.declaringClass, property.internalName, property.name, unwrappedType)
    }

    private fun isUnwrapped(property: BeanPropertyDefinition): Boolean {
        val config = Json.mapper.serializationConfig()
        val introspector = config.annotationIntrospector
        return listOfNotNull(property.field, property.getter, property.setter, property.constructorParameter)
            .any { introspector.findUnwrappingNameTransformer(config, it) != null }
    }

    private fun packagedWarning(key: String, problem: String): String =
        "The schema override $key, which ${overrides.classpathSources.getValue(key).joinToString(" and ")} packages, " +
            "applies to nothing: $problem. What its schema says is lost, each value it marks sensitive " +
            "(x-wow-sensitive) among it: correct it in the api module that declares it, or declare the property's " +
            "schema by its right key in this module's wow { schemaOverrides }."

    private fun unusedWarning(key: String): String {
        val owner = key.substringBefore(SEPARATOR)
        val reason = if (loadOrNull(owner) == null) {
            "the build has no class $owner"
        } else {
            "nothing in the module's contract is described by it"
        }
        return "The schema override $key in wow { schemaOverrides } was never applied in this module: $reason. " +
            "Correct the key, or remove the override where it is not needed."
    }

    private companion object {
        /** What stands between a class's binary name and a property's declared one in a property's key. */
        const val SEPARATOR = '#'

        /** Kotlin reflection's internal error class (an [Error], not a [LinkageError]). */
        const val KOTLIN_REFLECTION_ERROR = "kotlin.reflect.jvm.internal.KotlinReflectionInternalError"
    }
}
