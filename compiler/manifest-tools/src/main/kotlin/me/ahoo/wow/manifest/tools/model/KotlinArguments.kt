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

import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.AnnotatedParameter
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.KTypeParameter
import kotlin.reflect.KTypeProjection
import kotlin.reflect.full.allSupertypes
import kotlin.reflect.full.createType
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.full.starProjectedType
import kotlin.reflect.full.withNullability
import kotlin.reflect.jvm.kotlinFunction

/**
 * What the Kotlin type of a value says and its JVM type does not: whether each type argument takes null (#10549). To
 * Jackson `Base<Home>` and `Base<Home?>` are one type, and only the second lets an unwrapped `value: T` be null. The
 * walk of what is written ([WrittenModelWalk]) carries the Kotlin type of each value beside its [JavaType], from the
 * property that holds it on; null where none is known, as below a Java class's member.
 */
internal object KotlinArguments {
    /** How deep an argument is still told apart ([nullableIn]): deeper than that, a type only grows. */
    private const val DEEPEST = 8

    private val REFERENCES = listOf(Optional::class, AtomicReference::class)

    /**
     * [kotlin] as the type of a value of [type], which the walk may have gone on to from a value of it: what a value
     * class holds, where the JVM has no more than that, and a subtype with the arguments its supertype has. Null where
     * the two are not of one value, or nothing is known.
     */
    fun seenAs(type: JavaType, kotlin: KType?): KType? = seenAs(type.rawClass, kotlin)

    /** [kotlin] as the type of a value of [raw], unwrapping value classes and matching subtypes; null when unrelated. */
    fun seenAs(raw: Class<*>, kotlin: KType?): KType? =
        kotlin?.let { given -> reflected { unwrapSeenAs(raw, given) } }

    private fun unwrapSeenAs(raw: Class<*>, kotlin: KType): KType? {
        val kind = kotlin.classifier as? KClass<*> ?: return null
        val own = kind.javaObjectType
        return when {
            own == raw.kotlin.javaObjectType || own.isArray && raw.isArray -> kotlin
            own.isAssignableFrom(raw) -> subtypeOf(raw.kotlin, kotlin)
            own.isValueClass() -> {
                // A value class has a primary constructor of one parameter.
                val held = kind.primaryConstructor?.parameters?.singleOrNull()?.type ?: return null
                unwrapSeenAs(raw, resolved(held, argumentsOf(kotlin)))
            }
            else -> null
        }
    }

    /** The Kotlin supertype matching [supertype] on [raw], preserving argument nullability; null when absent. */
    fun supertypeOf(raw: Class<*>, supertype: Class<*>): KType? = reflected {
        val target = supertype.kotlin.javaObjectType
        raw.kotlin.allSupertypes.firstOrNull { (it.classifier as? KClass<*>)?.javaObjectType == target }
    }

    /** The Kotlin type of a value of [type] where its class has no type parameter, whatever holds it; null for another. */
    fun plainOf(type: JavaType): KType? =
        if (type.rawClass.typeParameters.isEmpty()) reflected { type.rawClass.kotlin.starProjectedType } else null

    /** [leaf] as a value of [base] is one: `Ok<Home?>` of a `Result<Home?>`, a parameter [base] does not name left open. */
    private fun subtypeOf(leaf: KClass<*>, base: KType): KType {
        val given = HashMap<KTypeParameter, KType>()
        leaf.allSupertypes.firstOrNull { it.classifier == base.classifier }?.let { match(it, base, given) }
        return leaf.createType(
            leaf.typeParameters.map { parameter ->
                given[parameter]?.let { KTypeProjection.invariant(it) } ?: KTypeProjection.STAR
            },
        )
    }

    /** What each type parameter in [pattern] is where [pattern] is [actual]. */
    private fun match(pattern: KType, actual: KType, given: MutableMap<KTypeParameter, KType>) {
        val parameter = pattern.classifier as? KTypeParameter
        if (parameter != null) {
            given.putIfAbsent(parameter, actual)
            return
        }
        pattern.arguments.zip(actual.arguments).forEach { (part, actualPart) ->
            val partType = part.type
            val actualType = actualPart.type
            if (partType != null && actualType != null) match(partType, actualType, given)
        }
    }

    /**
     * The type of what a value of [type] contains, a container or a reference [kotlin] is the type of: an array's or an
     * iterable's element, a map's value, a reference's content.
     */
    fun contentOf(type: JavaType, kotlin: KType?): KType? = seenAs(type, kotlin)?.let { seen ->
        reflected {
            when {
                type.isArrayType -> seen.arguments.singleOrNull()?.type
                type.isMapLikeType -> argumentOf(seen, Map::class, 1)
                type.isReferenceType -> REFERENCES.firstNotNullOfOrNull { argumentOf(seen, it, 0) }
                else -> argumentOf(seen, Iterable::class, 0)
            }
        }
    }

    /**
     * [type] with the upper bound of its type parameter in the place of each star it has: a `List<*>` is a `List<Any?>`,
     * whose elements take null. Only its own arguments: a star deeper in is met where the argument it is in is gone on
     * to, and a bound may name its own parameter, without end.
     */
    fun unstarred(type: KType): KType {
        val kind = type.classifier as? KClass<*> ?: return type
        if (type.arguments.none { it.type == null }) return type
        return reflected {
            val arguments = type.arguments.zip(kind.typeParameters) { argument, parameter ->
                if (argument.type == null) KTypeProjection.invariant(parameter.upperBounds.first()) else argument
            }
            kind.createType(arguments, type.isMarkedNullable)
        } ?: type
    }

    /** The argument at [index] that [type] gives [supertype], itself or one it inherits. */
    private fun argumentOf(type: KType, supertype: KClass<*>, index: Int): KType? {
        val kind = type.classifier as? KClass<*> ?: return null
        val seen = if (kind == supertype) type else kind.allSupertypes.firstOrNull { it.classifier == supertype }
        return seen?.arguments?.getOrNull(index)?.type?.let { resolved(it, argumentsOf(type)) }
    }

    /**
     * What a value of the class [raw], held as [kotlin], binds each type parameter to: its own by [kotlin]'s arguments,
     * and those of each supertype by what the class gives it (`Sub : Base<Home?>`), which is known without [kotlin].
     */
    fun bindingsOf(raw: KClass<*>, kotlin: KType?): Map<KTypeParameter, KType> {
        val own = kotlin?.let(::argumentsOf).orEmpty()
        return buildMap {
            reflected { raw.allSupertypes }.orEmpty().map(::argumentsOf).forEach { inherited ->
                inherited.forEach { (parameter, argument) -> put(parameter, resolved(argument, own)) }
            }
            putAll(own)
        }
    }

    /** The type each type parameter of [type]'s class is given by [type] itself; none for a star. */
    private fun argumentsOf(type: KType): Map<KTypeParameter, KType> {
        val kind = type.classifier as? KClass<*> ?: return emptyMap()
        return kind.typeParameters.zip(type.arguments)
            .mapNotNull { (parameter, argument) -> argument.type?.let { parameter to it } }.toMap()
    }

    /** [type] with each type parameter that [bindings] has in its place; one it does not have stays one. */
    fun resolved(type: KType, bindings: Map<KTypeParameter, KType>): KType {
        if (bindings.isEmpty()) return type
        return when (val classifier = type.classifier) {
            is KTypeParameter -> {
                val bound = bindings[classifier] ?: return type
                when {
                    type.isMarkedNullable -> bound.withNullability(true)
                    // Kotlin reflection tells a `T & Any` by its rendering alone, as it does a platform type.
                    type.toString().endsWith("& Any") -> bound.withNullability(false)
                    else -> bound
                }
            }
            is KClass<*> -> if (type.arguments.isEmpty()) {
                type
            } else {
                classifier.createType(
                    type.arguments.map { part -> part.copy(type = part.type?.let { resolved(it, bindings) }) },
                    type.isMarkedNullable,
                )
            }
            else -> type
        }
    }

    /**
     * Where the arguments of [kotlin] take null, each by its place among them (`.0`, `.0.1`); none for a type that has
     * none that does, or that is not known. The walk tells two uses of one [JavaType] apart by it, and only by it: what
     * no nullable argument is given to stays the one object it was.
     */
    fun nullableIn(kotlin: KType?): Set<String> =
        if (kotlin == null) emptySet() else buildSet<String> { addNullable(kotlin, "", 1, this) }

    private fun addNullable(type: KType, place: String, depth: Int, found: MutableSet<String>) {
        if (depth > DEEPEST) return
        type.arguments.forEachIndexed { index, argument ->
            argument.type?.let { given ->
                val at = "$place.$index"
                if (KotlinMembers.takesNull(given)) found += at
                addNullable(given, at, depth + 1, found)
            }
        }
    }

    /** [block]'s answer, or null for a class that Kotlin reflection cannot read, which it fails on with an error. */
    fun <T> reflected(block: () -> T): T? = runCatching(block).getOrNull()
}

/**
 * The class [raw] of an object the walk is at, held as [type]: null where the walk does not know, which leaves its own
 * type parameters open and still tells what it gives its supertypes'.
 */
internal class KotlinHolder(private val raw: Class<*>, type: KType?) {
    private val bindings by lazy { KotlinArguments.bindingsOf(raw.kotlin, type) }

    /**
     * The type of the property that Jackson holds [members] for, as this object holds it: by the Kotlin property behind
     * one of them, else by the Kotlin function or the creator's parameter one is. Null for a Java class's.
     */
    fun typeOf(members: List<AnnotatedMember>): KType? = resolved(
        members.firstNotNullOfOrNull { KotlinMembers.boundTypeOf(raw, it.member) }
            ?: members.filter { it.declaringClass.isAnnotationPresent(Metadata::class.java) }
                .firstNotNullOfOrNull(::declaredBy),
    )

    /** [type], one of a member of this class or of a supertype, as this object binds it. */
    fun resolved(type: KType?): KType? =
        type?.let { declared -> KotlinArguments.reflected { KotlinArguments.resolved(declared, bindings) } }

    private fun declaredBy(member: AnnotatedMember): KType? = KotlinArguments.reflected {
        when (member) {
            is AnnotatedParameter -> KotlinCreators.parameterOf(member)?.type
            is AnnotatedMethod -> member.annotated.takeIf { it.parameterCount == 0 }?.kotlinFunction?.returnType
            else -> null
        }
    }
}
