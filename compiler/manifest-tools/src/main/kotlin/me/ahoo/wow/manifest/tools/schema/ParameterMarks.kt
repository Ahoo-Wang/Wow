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

import com.fasterxml.jackson.annotation.JacksonAnnotation
import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import me.ahoo.wow.manifest.tools.probe.WrittenTypes
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.BeanPropertyDefinition
import java.lang.reflect.Constructor

/**
 * The build's check of a Jackson annotation Jackson does not read (#7681). Kotlin compiles a constructor that takes a
 * value class into two: a private one of the value classes' underlying types, which Jackson reads the class through,
 * and a public synthetic one that adds a `DefaultConstructorMarker`, which Kotlin callers call. An annotation with the
 * `@param:` use-site target is put on the synthetic one's parameter alone, so Jackson does not see it: a write-only
 * value is written wherever Wow's JSON writes the class (an event, a state, a response, a schedule's stored command),
 * and a renamed property keeps its name.
 *
 * The generation refuses such an annotation ([problems]) on every class a command, an event, a state or a response
 * reaches, unless a member Jackson pairs with the property carries it too (its field, its getter, its setter, a
 * parameter Jackson reads), as one with no use-site target does, which Kotlin puts on the field as well. An annotation
 * counts when it is Jackson's own (`@JacksonAnnotation`, those of `com.fasterxml.jackson.annotation` and
 * `tools.jackson.databind.annotation`) or one that bundles them (`@JacksonAnnotationsInside`).
 */
internal object ParameterMarks {
    /** The JVM class Kotlin adds as a synthetic constructor's last parameter. */
    private const val MARKER = "kotlin.jvm.internal.DefaultConstructorMarker"

    /**
     * Where the classes [roots] reach, as Wow's JSON writes them ([WrittenTypes]), carry an annotation Jackson does not
     * read: each class, the parameter and the annotation.
     */
    fun problems(roots: Collection<Class<*>>): List<String> = buildList {
        val seen = HashSet<Class<*>>()
        val walk = WrittenTypes { step ->
            if (seen.add(step.type)) addAll(lost(step.type))
            false
        }
        roots.distinct().forEach(walk::walk)
    }.distinct()

    /** The failure of [problems]: each annotation, why it is lost, and the ways out. */
    fun problem(problems: List<String>): String =
        "Classes whose constructor parameters carry a Jackson annotation Jackson does not read: " +
            "${problems.joinToString("; ")}. Kotlin compiles a constructor that takes a value class into a private " +
            "one, which Jackson reads, and a synthetic one, and puts an annotation with the @param: use-site target " +
            "on the synthetic one alone, so the mark is lost: a write-only value is written, and a renamed property " +
            "keeps its name. Write the annotation with no use-site target, which Kotlin puts on the field too, or " +
            "with @field: or @get:."

    /**
     * The Jackson annotations of [type]'s synthetic constructors' parameters that neither the constructor Jackson reads
     * nor any member Jackson pairs with the property carries.
     */
    private fun lost(type: Class<*>): List<String> {
        val twins = type.declaredConstructors
            .filter { it.isSynthetic && it.parameterTypes.lastOrNull()?.name == MARKER }
        if (twins.isEmpty()) return emptyList()
        val config = WowJson.mapper.deserializationConfig()
        val introspector = config.classIntrospectorInstance()
        val javaType = config.constructType(type)
        val properties = introspector.introspectForDeserialization(
            javaType,
            introspector.introspectClassAnnotations(javaType),
        ).findProperties()
        return twins.flatMap { twin ->
            val read = readOf(type, twin) ?: return@flatMap emptyList()
            twin.parameterAnnotations.dropLast(1).withIndex().flatMap { (index, annotations) ->
                val property = properties.firstOrNull { it.readsAt(read, index) }
                val parameter = "${type.name}: its constructor's parameter ${property?.name ?: "#$index"}"
                annotations.filter { isJackson(it) && property?.carries(it.annotationClass.java) != true }
                    .map { "$parameter, @${it.annotationClass.java.simpleName}" }
            }
        }
    }

    /** The constructor of [type] [twin] stands for: of its parameters but the marker, not synthetic. */
    private fun readOf(type: Class<*>, twin: Constructor<*>): Constructor<*>? {
        val parameters = twin.parameterTypes.dropLast(1)
        return type.declaredConstructors.firstOrNull { !it.isSynthetic && it.parameterTypes.toList() == parameters }
    }

    /** Whether this property is read through [constructor]'s parameter at [index]. */
    private fun BeanPropertyDefinition.readsAt(constructor: Constructor<*>, index: Int): Boolean =
        constructorParameters.asSequence().any { it.owner.annotated == constructor && it.index == index }

    /** Whether a member Jackson pairs with this property carries [annotation]. */
    private fun BeanPropertyDefinition.carries(annotation: Class<out Annotation>): Boolean =
        (listOfNotNull<AnnotatedMember>(getter, setter, field) + constructorParameters.asSequence())
            .any { it.hasAnnotation(annotation) }

    /** Whether [annotation] is Jackson's own, or one that bundles Jackson's. */
    private fun isJackson(annotation: Annotation): Boolean {
        val type = annotation.annotationClass.java
        return type.isAnnotationPresent(JacksonAnnotation::class.java) ||
            type.isAnnotationPresent(JacksonAnnotationsInside::class.java)
    }
}
