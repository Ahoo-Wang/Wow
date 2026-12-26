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

package me.ahoo.wow.manifest.tools.generate

import me.ahoo.wow.manifest.tools.model.KotlinArguments
import me.ahoo.wow.manifest.tools.schema.WireTypes
import tools.jackson.databind.JavaType
import java.lang.reflect.Field
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType
import kotlin.reflect.KType
import kotlin.reflect.KTypeParameter

/**
 * A type a schema is written of: the class [raw] with its [arguments] bound, an array of [component]s, or, as an
 * argument, a type that takes null where it is used ([nullableValue]).
 *
 * [variable] names the parameter of a subclass this stands for while [SchemaTypes.subtypeOf] binds it; null otherwise.
 */
internal data class SchemaType(
    val raw: Class<*>,
    val arguments: List<SchemaType> = emptyList(),
    val component: SchemaType? = null,
    val variable: String? = null,
) {
    /** The type this argument holds or null beside it; null for any other type. */
    val nullableValue: SchemaType? get() = arguments.singleOrNull()?.takeIf { raw == NullableArgument::class.java }

    /** The type without the null it takes as an argument: what it holds then, else itself. */
    val value: SchemaType get() = nullableValue ?: this

    /** This type with nullable-argument wrappers stripped at every depth. */
    val plain: SchemaType
        get() = value.let { bare ->
            if (bare.arguments.isEmpty() && bare.component == null) {
                bare
            } else {
                bare.copy(arguments = bare.arguments.map { it.plain }, component = bare.component?.plain)
            }
        }

    /** The key of the type's definition: its binary name, with its arguments' keys, a nullable one followed by `?`. */
    val name: String get() = nullableValue?.let { it.name + "?" } ?: (raw.name + argumentNames())

    /** The type as `x-wow-class` names it: as its key does, a primitive by its box. */
    val className: String get() = WireTypes.binaryName(raw) + argumentNames()

    /** Whether any value at all is of the type. */
    val isAny: Boolean get() = raw == Any::class.java

    /** Whether the type is an array or a collection, which is written where it is used. */
    val isCollection: Boolean get() = component != null || Collection::class.java.isAssignableFrom(raw)

    /** Whether the type is a map. */
    val isMap: Boolean get() = Map::class.java.isAssignableFrom(raw)

    private fun argumentNames(): String =
        if (arguments.isEmpty()) "" else arguments.joinToString(",", "(", ")") { it.name }

    /** What a nullable argument is an instance of, its one argument the type it holds. */
    private class NullableArgument<T>

    companion object {
        /** The argument that holds a [type] or null (idempotent when [type] is already nullable). */
        fun nullableOf(type: SchemaType): SchemaType =
            if (type.nullableValue != null) type else SchemaType(NullableArgument::class.java, listOf(type))
    }
}

/** Resolves the types of members, supertypes and subclasses against the arguments a [SchemaType] binds. */
internal object SchemaTypes {
    private val ANY = SchemaType(Any::class.java)

    /** The class [raw] used with no arguments: each parameter of it is its first bound, any value where it has none. */
    fun of(raw: Class<*>): SchemaType = bounded(raw, emptySet())

    /** Resolves an arbitrary reflective [type] with no enclosing type variable bindings. */
    fun fromType(type: Type): SchemaType = resolve(type, emptyMap())

    /** Resolves a Jackson [JavaType] and optional Kotlin [kotlinType] into the exact [SchemaType] key. */
    fun fromJavaType(type: JavaType, kotlinType: KType?): SchemaType {
        val base = resolveJavaType(type)
        return marked(base, kotlinType) ?: base
    }

    /** The type of the field or the getter [member], as [owner] or a supertype of it declares it. */
    fun memberType(owner: SchemaType, member: Member, preferLowerBound: Boolean = false): SchemaType {
        val declared = (member as? Field)?.genericType ?: (member as Method).genericReturnType
        val holder = supertypeOf(owner, member.declaringClass) ?: of(member.declaringClass)
        return resolve(declared, bindingsOf(holder), preferLowerBound = preferLowerBound)
    }

    /** The arguments [type] binds the parameters of its [supertype] to; null when it is no subtype of it. */
    fun argumentsFor(type: SchemaType, supertype: Class<*>): List<SchemaType>? = supertypeOf(type, supertype)?.arguments

    /** What [type] binds the parameter [index] of its [supertype] to: any value where it says nothing. */
    fun argumentFor(type: SchemaType, supertype: Class<*>, index: Int): SchemaType =
        argumentsFor(type, supertype)?.getOrNull(index) ?: ANY

    /**
     * [subclass] as a value declared as [type] is one: its own parameters bound to what [type] binds the parameters
     * they stand for to; unbound where the two disagree.
     */
    fun subtypeOf(type: SchemaType, subclass: Class<*>): SchemaType {
        if (type.raw == subclass) return type
        val names = subclass.typeParameters.map { it.name }
        if (names.isEmpty()) return of(subclass)
        val open = SchemaType(subclass, names.map { SchemaType(Any::class.java, variable = it) })
        val declared = argumentsFor(open, type.raw) ?: return of(subclass)
        val bound = HashMap<String, SchemaType>()
        val agrees = type.arguments.zip(declared).all { (given, asked) -> bind(given, asked, bound) }
        return if (agrees) SchemaType(subclass, names.map { bound[it] ?: ANY }) else of(subclass)
    }

    /** [type] with the arguments [kotlinType] marks nullable as such, at any depth; null when none is. */
    fun marked(type: SchemaType, kotlinType: KType?): SchemaType? {
        val seen = KotlinArguments.seenAs(type.raw, kotlinType) ?: return null
        type.component?.let { element ->
            val declared = seen.arguments.singleOrNull()?.type ?: return null
            return type.copy(component = markProjection(element, declared)).takeIf { it != type }
        }
        if (type.arguments.isEmpty() || type.arguments.size != seen.arguments.size) return null
        val arguments = type.arguments.zip(seen.arguments) { argument, projection ->
            projection.type?.let { markProjection(argument, it) } ?: argument
        }
        return type.copy(arguments = arguments).takeIf { it != type }
    }

    /**
     * Whether [type]'s nullable-argument wrapper stays nullable when read as [kotlinType]: true when [kotlinType] is
     * absent, nullable, or an unconstrained type parameter (neither a concrete non-null class nor `T & Any`).
     */
    fun keepsArgumentNull(type: SchemaType, kotlinType: KType?): Boolean =
        type.nullableValue != null && (
            kotlinType == null ||
                kotlinType.isMarkedNullable ||
                kotlinType.classifier is KTypeParameter && !kotlinType.toString().endsWith("& Any")
            )

    /**
     * Marks [argument] nullable when [declared] is nullable (and not `Any?`), drops nullability when [declared] is a
     * concrete non-null class or `T & Any`, and preserves existing nullability while recursing into nested arguments.
     */
    private fun markProjection(argument: SchemaType, declared: KType): SchemaType {
        val bare = argument.value
        val inner = marked(bare, declared) ?: bare
        val keepNull = declared.isMarkedNullable || keepsArgumentNull(argument, declared)
        return if (keepNull && !inner.isAny) SchemaType.nullableOf(inner) else inner
    }

    private fun bind(given: SchemaType, asked: SchemaType, bound: MutableMap<String, SchemaType>): Boolean {
        if (asked.variable != null) {
            bound[asked.variable] = given
            return true
        }
        val givenBare = given.value
        val askedBare = asked.value
        if (givenBare.component != null && askedBare.component != null) {
            return bind(givenBare.component, askedBare.component, bound)
        }
        return givenBare.raw == askedBare.raw && givenBare.arguments.size == askedBare.arguments.size &&
            givenBare.arguments.zip(askedBare.arguments).all { (one, other) -> bind(one, other, bound) }
    }

    private fun resolveJavaType(type: JavaType): SchemaType {
        val raw = type.rawClass
        if (type.isArrayType) return SchemaType(raw, component = resolveJavaType(type.contentType))
        val params = type.bindings.typeParameters
        if (params.isEmpty()) return bounded(raw, emptySet())
        return SchemaType(raw, params.map(::resolveJavaType))
    }

    private fun supertypeOf(type: SchemaType, supertype: Class<*>): SchemaType? {
        if (type.raw == supertype) return type
        if (!supertype.isAssignableFrom(type.raw)) return null
        val bindings = bindingsOf(type)
        val resolved = (type.raw.genericInterfaces.asSequence() + listOfNotNull(type.raw.genericSuperclass))
            .firstNotNullOfOrNull { supertypeOf(resolve(it, bindings), supertype) }
            ?: return null
        return marked(resolved, KotlinArguments.supertypeOf(type.raw, supertype)) ?: resolved
    }

    private fun bindingsOf(type: SchemaType): Map<String, SchemaType> =
        type.raw.typeParameters.map { it.name }.zip(type.arguments).toMap()

    /** [raw] with each parameter its first bound, but of a class whose own bounds, those of [within], hold it. */
    private fun bounded(raw: Class<*>, within: Set<Type>): SchemaType = SchemaType(
        raw,
        if (raw in within) emptyList() else raw.typeParameters.map { resolve(it, emptyMap(), within + raw) },
        raw.componentType?.let { bounded(it, within) },
    )

    /**
     * [type] with its variables bound by [bindings], an unbound one its first bound; any value for one of [within],
     * the variables and classes whose bounds hold [type].
     */
    private fun resolve(
        type: Type,
        bindings: Map<String, SchemaType>,
        within: Set<Type> = emptySet(),
        preferLowerBound: Boolean = false,
    ): SchemaType = when (type) {
        is Class<*> -> bounded(type, within)
        is ParameterizedType -> SchemaType(
            type.rawType as Class<*>,
            type.actualTypeArguments.map { resolve(it, bindings, within, preferLowerBound) },
        )
        is GenericArrayType -> resolve(type.genericComponentType, bindings, within, preferLowerBound)
            .let { SchemaType(it.value.raw.arrayType(), component = it) }
        is WildcardType -> resolve(
            if (preferLowerBound) type.lowerBounds.firstOrNull() ?: type.upperBounds.first() else type.upperBounds.first(),
            bindings,
            within,
            preferLowerBound,
        )
        is TypeVariable<*> -> bindings[type.name]
            ?: if (type in within) ANY else resolve(type.bounds.first(), bindings, within + type, preferLowerBound)
        else -> error("The type $type is of no kind a schema is written of.")
    }
}
