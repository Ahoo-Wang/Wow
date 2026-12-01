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

import tools.jackson.databind.introspect.BeanPropertyDefinition
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.AnnotatedType
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Parameter

/**
 * Whether a Java property's value takes `null`, as Wow's JSON reads and writes it (#7706): a primitive never does; a
 * reference does, unless a mark the generator reads at run time names it never `null`, on any member Jackson takes the
 * property from (its field, its getter, its setter, its creator's parameter), as a declaration or on its type:
 * - Jakarta's `@NotNull`, `@NotEmpty` and `@NotBlank`, each of which refuses `null`;
 * - JSpecify's `@NonNull`, and a JSpecify `@NullMarked` scope (the class, a class it is nested in, its package, its
 *   module, the nearest of them that marks it, `@NullUnmarked` undoing it), where JSpecify's `@Nullable` makes a
 *   reference nullable again.
 *
 * JetBrains' marks, and those the Kotlin compiler writes, are kept in the class file only (class retention), so no
 * reflection reads them: a Java member they mark takes `null` here. The marks are matched by name, so none of their
 * libraries is a dependency. Only a property's own nullability is read: a list's elements are as written.
 */
internal object JavaNullability {
    private val NON_NULL = setOf(
        "jakarta.validation.constraints.NotNull",
        "jakarta.validation.constraints.NotEmpty",
        "jakarta.validation.constraints.NotBlank",
        "org.jspecify.annotations.NonNull",
    )
    private const val NULLABLE = "org.jspecify.annotations.Nullable"
    private const val NULL_MARKED = "org.jspecify.annotations.NullMarked"
    private const val NULL_UNMARKED = "org.jspecify.annotations.NullUnmarked"

    /**
     * Whether the Java property [property] of [declaring], of the JVM type [type], takes `null`; [own] is the member
     * the generator offers it by, a field or a getter, read when Jackson knows no property of it.
     */
    fun takesNull(
        type: Class<*>,
        declaring: Class<*>,
        property: BeanPropertyDefinition?,
        own: AnnotatedElement,
    ): Boolean {
        if (type.isPrimitive) return false
        val marks = marksOf(property, own)
        return when {
            NULLABLE in marks -> true
            marks.any { it in NON_NULL } -> false
            else -> !nullMarked(declaring)
        }
    }

    /** Whether [property] is taken by a creator: a record's component, a `@JsonCreator`'s parameter. */
    fun created(property: BeanPropertyDefinition?): Boolean = property?.constructorParameter != null

    /** The names of the marks on the members Jackson takes [property] from, or on [own], declared and on their types. */
    private fun marksOf(property: BeanPropertyDefinition?, own: AnnotatedElement): Set<String> {
        val members = listOfNotNull(
            own,
            property?.field?.annotated,
            property?.getter?.annotated,
            property?.setter?.annotated,
            property?.constructorParameter?.let { parameter ->
                (parameter.owner.annotated as? Executable)?.parameters?.getOrNull(parameter.index)
            },
        )
        return members.flatMap { member -> member.annotations.toList() + typeOf(member)?.annotations.orEmpty() }
            .mapTo(HashSet()) { it.annotationClass.java.name }
    }

    /** The type a member holds its value as: a field's, a getter's return, a setter's or a creator's parameter. */
    private fun typeOf(member: AnnotatedElement): AnnotatedType? = when (member) {
        is Field -> member.annotatedType
        is Method -> if (member.parameterCount == 1) member.parameters.single().annotatedType else member.annotatedReturnType
        is Parameter -> member.annotatedType
        else -> null
    }

    /** Whether [type] is within a JSpecify `@NullMarked` scope: the nearest of it, its enclosing classes, its package, its module. */
    private fun nullMarked(type: Class<*>): Boolean {
        val scopes = generateSequence(type) { it.enclosingClass } + sequenceOf(type.`package`, type.module)
        return scopes.filterNotNull().firstNotNullOfOrNull { scope ->
            val names = scope.annotations.map { it.annotationClass.java.name }
            when {
                NULL_UNMARKED in names -> false
                NULL_MARKED in names -> true
                else -> null
            }
        } ?: false
    }
}
