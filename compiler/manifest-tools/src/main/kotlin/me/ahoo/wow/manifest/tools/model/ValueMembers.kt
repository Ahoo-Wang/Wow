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

package me.ahoo.wow.manifest.tools.model

import com.fasterxml.jackson.annotation.JsonKey
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.wow.api.query.annotation.Sensitive
import java.lang.reflect.AccessibleObject
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import kotlin.reflect.KProperty
import kotlin.reflect.KType
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.kotlinFunction

/**
 * The member a value type is written by, as Jackson writes it, one value: a `@JsonValue` field or method, of the type
 * or a superclass, or the type's method implementing an interface's `@JsonValue` getter, whose annotations Jackson
 * reads as the method's own; else a Kotlin value class's property. A value class's `@JsonValue` function wins over its
 * property, as the Kotlin module writes it. A `@JsonValue(false)` disables the member it is on and the ones it
 * overrides: the nearest declaration of a method decides, as Jackson merges a method's annotations. Its field and its
 * getter, wherever Kotlin puts an annotation of the property; the members of supertypes its getter overrides
 * ([OverriddenMembers]), whose `@Sensitive` it carries as a property does; and its type, which may be a container
 * (`List<Code>`): its Kotlin type, which keeps a value class the JVM erases, and its JVM type with its generics.
 */
internal class ValueMember private constructor(
    /** The value type the member writes. */
    private val type: Class<*>,
    /** The class that declares the member, the type itself or a supertype. */
    val owner: Class<*>,
    private val name: String,
    private val elements: List<AnnotatedElement>,
    /** The members of supertypes the member's getter overrides. */
    val overridden: List<OverriddenMember>,
    /** The member's Kotlin type; null for a member of a Java class. */
    val kotlinType: KType?,
    /** The member's JVM type, with its generics. */
    val javaType: Type,
    /** Whether the member is a `@JsonValue` member, not a value class's property. */
    val byJsonValue: Boolean,
) {
    /** The class of the member's JVM type: its raw class, or `Object` for a type variable or a wildcard. */
    val rawType: Class<*> = when (javaType) {
        is Class<*> -> javaType
        is ParameterizedType -> javaType.rawType as Class<*>
        else -> Any::class.java
    }

    /** The annotations on the member's field and getter, or on its method. */
    val annotations: List<Annotation> = run {
        val recordField = elements.filterIsInstance<Field>().firstOrNull { it.declaringClass.isRecord }
        val recordAccessor = recordField?.let { KotlinMembers.recordAccessorOf(it.declaringClass, it.name) }
        if (recordAccessor != null) {
            KotlinMembers.mergeRecordAnnotations(
                recordField.annotations.asList(),
                recordAccessor.annotations.asList(),
            )
        } else {
            elements.flatMap { it.annotations.asList() }
        }
    }

    /**
     * A field or a method of the value type or of its superclasses, other than the member's own, that carries
     * `@Sensitive` (directly or through an annotation class), as a failure names it; null when none does. Jackson
     * writes the type by the member alone, so no read would honour that declaration.
     */
    fun stray(): String? {
        val members: List<Member> = generateSequence(type) { it.superclass }.toList()
            .flatMap { owner -> owner.declaredFields.toList() + owner.declaredMethods.toList() }
        return members.firstOrNull { member ->
            val element: AnnotatedElement = member as AnnotatedElement
            element !in elements &&
                !member.isSynthetic &&
                (member !is Method || !member.isBridge) &&
                element.annotations.any(::declaresSensitive)
        }?.let { "${it.declaringClass.name}.${nameOf(it)}" }
    }

    /** Whether any declaration or type-use annotation on the member marks its value `@Nullable` (Java/JSpecify). */
    val isNullableAnnotated: Boolean
        get() = elements.any { element ->
            val typeUse = when (element) {
                is Method -> element.annotatedReturnType.annotations.asList()
                is Field -> element.annotatedType.annotations.asList()
                else -> emptyList()
            }
            (element.annotations.asList() + typeUse).any { it.annotationClass.java.simpleName == "Nullable" }
        }

    /** The member's type as a failure names it: its Kotlin type, else its JVM type. */
    val typeName: String get() = kotlinType?.toString() ?: javaType.typeName

    /** The member as a failure names it: `<class>.<property>`, or `<class>.<method>()`. */
    override fun toString(): String = "${owner.name}.$name"

    companion object {
        /** The member [type] is written by; null for a type that is no value class and has no `@JsonValue` member. */
        fun of(type: Class<*>): ValueMember? = jsonValueMember(type) ?: valueClassMember(type)

        /** The `@JsonKey` member of [type], of it or a supertype, a field or a method; null when it has none. */
        fun jsonKeyOf(type: Class<*>): Member? = supertypesOf(type)
            .flatMap { it.declaredFields.asSequence<AccessibleObject>() + it.declaredMethods.asSequence() }
            .firstOrNull { it.getAnnotation(JsonKey::class.java)?.value == true } as Member?

        /** [type] and all of its superclasses and interfaces in breadth-first order, each once. */
        fun supertypesOf(type: Class<*>): Sequence<Class<*>> = sequence {
            val seen = HashSet<Class<*>>()
            val queue = ArrayDeque<Class<*>>()
            queue.add(type)
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                if (!seen.add(current)) continue
                yield(current)
                current.superclass?.let(queue::addLast)
                current.interfaces.forEach(queue::addLast)
            }
        }

        private fun valueClassMember(type: Class<*>): ValueMember? {
            if (!type.isValueClass()) return null
            // A value class has one backing field: the property it wraps.
            val (property, field) = type.kotlin.declaredMemberProperties
                .firstNotNullOf { property -> property.javaField?.let { property to it } }
            val getter = property.javaGetter
            return ValueMember(
                type = type,
                owner = type,
                name = property.name,
                elements = listOfNotNull(field, getter),
                overridden = getter?.let { OverriddenMembers.of(type, it, field.name, property.name) }.orEmpty(),
                kotlinType = property.returnType,
                javaType = field.genericType,
                byJsonValue = false,
            )
        }

        /** The `@JsonValue` member [type] is written by, with the Kotlin property behind it. */
        private fun jsonValueMember(type: Class<*>): ValueMember? {
            val written = writtenMemberOf(type) ?: return null
            val owner = written.declaringClass
            val property = owner.kotlinProperties().firstOrNull { it.javaGetter == written || it.javaField == written }
            val recordElements = KotlinMembers.recordComponentElementsOf(written)
            val getter = written as? Method
                ?: property?.javaGetter
                ?: recordElements.filterIsInstance<Method>().firstOrNull()
            val field = property?.javaField ?: written as? Field ?: recordElements.filterIsInstance<Field>().firstOrNull()
            return ValueMember(
                type = type,
                owner = owner,
                name = property?.name ?: nameOf(written),
                elements = (
                    listOfNotNull(written as AnnotatedElement, property?.javaField, property?.javaGetter) +
                        recordElements
                    ).distinct(),
                overridden = getter?.let {
                    OverriddenMembers.of(owner, it, field?.name, property?.name ?: field?.name ?: it.name)
                }.orEmpty(),
                kotlinType = property?.returnType ?: written.kotlinFunctionReturnType(owner),
                javaType = (written as? Method)?.genericReturnType ?: (written as Field).genericType,
                byJsonValue = true,
            )
        }

        /**
         * The `@JsonValue` method or field of [type] or of the nearest superclass that declares one; else the method
         * of [type] implementing a getter that an interface of it declares `@JsonValue` on, or that getter itself. A
         * method a subclass declares `@JsonValue(false)` is none, nor are the ones of superclasses and interfaces it
         * overrides, by name and parameters.
         */
        private fun writtenMemberOf(type: Class<*>): Member? {
            val classes = generateSequence(type) { it.superclass }.toList()
            val disabled = HashSet<String>()
            classes.forEach { owner ->
                val methods = owner.declaredMethods.filterNot { it.isBridge }
                jsonValueMethodAmong(methods.filter { signatureOf(it) !in disabled })?.let { return it }
                methods.filter { it.getAnnotation(JsonValue::class.java)?.value == false }
                    .mapTo(disabled) { signatureOf(it) }
                owner.declaredFields.firstOrNull { it.getAnnotation(JsonValue::class.java)?.value == true }?.let { return it }
            }
            val declared = OverriddenMembers.supertypes(type).filter { it.isInterface }
                .firstNotNullOfOrNull { jsonValueMethodAmong(it.declaredMethods.asList()) } ?: return null
            if (signatureOf(declared) in disabled) return null
            return classes.firstNotNullOfOrNull { OverriddenMembers.getterAmong(it.declaredMethods.asList(), declared.name) }
                ?: declared
        }

        /** A method's name and parameter types, by which one overrides another. */
        private fun signatureOf(method: Method): String =
            method.name + method.parameterTypes.joinToString(separator = ",", prefix = "(", postfix = ")")

        /**
         * The enabled `@JsonValue` method among [methods], the declared methods of one type, in any order: not a
         * bridge. A Java method that implements a generic one also declares the bridge of the erased signature, which
         * javac gives the method's annotations; the order in which the JVM lists the two is unspecified.
         */
        fun jsonValueMethodAmong(methods: List<Method>): Method? =
            methods.firstOrNull { !it.isBridge && it.getAnnotation(JsonValue::class.java)?.value == true }

        /**
         * A field's name, or a method's with `()`: a value class's function by its name in Kotlin, without the suffix
         * of the static method the JVM holds it in (`card-impl`).
         */
        private fun nameOf(member: Member): String =
            if (member is Method) "${member.name.substringBefore('-')}()" else member.name

        /** The properties a Kotlin class declares; none for a Java class. */
        private fun Class<*>.kotlinProperties(): Collection<KProperty<*>> =
            if (isAnnotationPresent(Metadata::class.java)) kotlin.declaredMemberProperties else emptyList()

        /** The Kotlin return type of [this] method when declared in a Kotlin class (keeping value classes); null otherwise. */
        private fun Member.kotlinFunctionReturnType(owner: Class<*>): KType? =
            (this as? Method)?.takeIf { owner.isAnnotationPresent(Metadata::class.java) }
                ?.let { method -> runCatching { method.kotlinFunction?.returnType }.getOrNull() }
    }
}

/** Whether [annotation] is `@Sensitive`, or an annotation class that carries it. */
internal fun declaresSensitive(annotation: Annotation): Boolean =
    annotation is Sensitive || annotation.annotationClass.java.isAnnotationPresent(Sensitive::class.java)

/** The `@Sensitive` [annotations] declare, directly or through an annotation class they carry, each once. */
internal fun sensitivesOf(annotations: List<Annotation>): List<Sensitive> = annotations.flatMap { annotation ->
    listOf(annotation).filterIsInstance<Sensitive>() +
        annotation.annotationClass.java.annotations.filterIsInstance<Sensitive>()
}.distinct()

/**
 * Whether this class is a Kotlin value class; false for a class Kotlin reflection cannot read, such as a synthetic
 * class of the compiler's.
 */
internal fun Class<*>.isValueClass(): Boolean = runCatching { kotlin.isValue }.getOrDefault(false)
