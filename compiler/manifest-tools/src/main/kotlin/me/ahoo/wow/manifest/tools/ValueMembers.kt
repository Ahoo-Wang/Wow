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

import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.wow.api.query.annotation.Sensitive
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Type
import kotlin.reflect.KProperty
import kotlin.reflect.KType
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter

/**
 * The member a value type is written by, as Jackson writes it, one value: a Kotlin value class's property, or a
 * `@JsonValue` field or method. Its field and its getter, wherever Kotlin puts an annotation of the property, and its
 * type, which may be a container (`List<Code>`): its Kotlin type, which keeps a value class the JVM erases, and its JVM
 * type with its generics.
 */
internal class ValueMember private constructor(
    private val owner: Class<*>,
    private val name: String,
    elements: List<AnnotatedElement>,
    /** The member's Kotlin type; null for a member of a Java class or a function. */
    val kotlinType: KType?,
    /** The member's JVM type, with its generics. */
    val javaType: Type,
) {
    private val annotations: List<Annotation> = elements.flatMap { it.annotations.asList() }

    /**
     * The one `@Sensitive` the member declares, on itself or through an annotation class it carries; null when none.
     *
     * @throws IllegalStateException when it declares several.
     */
    fun sensitive(): Sensitive? {
        val declared = annotations.flatMap { annotation ->
            listOf(annotation).filterIsInstance<Sensitive>() +
                annotation.annotationClass.java.annotations.filterIsInstance<Sensitive>()
        }.distinct()
        check(declared.size <= 1) { "$this declares several @Sensitive." }
        return declared.singleOrNull()
    }

    /** The member as a failure names it: `<class>.<property>`. */
    override fun toString(): String = "${owner.name}.$name"

    companion object {
        /** The member [type] is written by; null for a type that is no value class and has no `@JsonValue` member. */
        fun of(type: Class<*>): ValueMember? = valueClassMember(type) ?: jsonValueMember(type)

        private fun valueClassMember(type: Class<*>): ValueMember? {
            if (!type.isValueClass()) return null
            // A value class has one backing field: the property it wraps.
            val (property, field) = type.kotlin.declaredMemberProperties
                .firstNotNullOf { property -> property.javaField?.let { property to it } }
            return ValueMember(
                type,
                property.name,
                listOfNotNull(field, property.javaGetter),
                property.returnType,
                field.genericType,
            )
        }

        /**
         * The `@JsonValue` method or field of [type] or of the nearest superclass that declares one, with the Kotlin
         * property behind it, whose field and getter hold the property's other annotations.
         */
        private fun jsonValueMember(type: Class<*>): ValueMember? {
            for (owner in generateSequence(type) { it.superclass }) {
                val method = owner.declaredMethods.firstOrNull { it.isAnnotationPresent(JsonValue::class.java) }
                val written: Member = method
                    ?: owner.declaredFields.firstOrNull { it.isAnnotationPresent(JsonValue::class.java) }
                    ?: continue
                val property = owner.kotlinProperties()
                    .firstOrNull { it.javaGetter == written || it.javaField == written }
                return ValueMember(
                    owner,
                    property?.name ?: written.name,
                    listOfNotNull(written as AnnotatedElement, property?.javaField, property?.javaGetter).distinct(),
                    property?.returnType,
                    method?.genericReturnType ?: (written as Field).genericType,
                )
            }
            return null
        }

        /** The properties a Kotlin class declares; none for a Java class. */
        private fun Class<*>.kotlinProperties(): Collection<KProperty<*>> =
            if (isAnnotationPresent(Metadata::class.java)) kotlin.declaredMemberProperties else emptyList()
    }
}

/**
 * Whether this class is a Kotlin value class; false for a class Kotlin reflection cannot read, such as a synthetic
 * class of the compiler's.
 */
internal fun Class<*>.isValueClass(): Boolean = runCatching { kotlin.isValue }.getOrDefault(false)
