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

import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.type.ResolvedRecursiveType
import java.lang.reflect.Field
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Method
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType

/**
 * Whether a type is another of its class or a deeper one, where a walk that goes from type to type stops so that it
 * ends on every input: a class whose arguments grow at each level (`Face<T>` writing a `Face<List<T>>`) gives a deeper
 * type at each step, and one whose arguments stay, swap or are fixed gives none, so the walk goes into each type of
 * it once (`Face<Knock>`, then the `Face<Plain>` it writes).
 *
 * A type is deeper than another of its class where each of its arguments holds the other's at that place, whole or
 * within it as a homeomorphic embedding (`Knock` within `List<Knock>`, `Duo<Knock, Plain>` within
 * `Duo<List<Knock>, Plain>`), and it names no class the other does not: a fixed argument that holds its holder's
 * argument beside another class (`Face<Duo<Knock, Plain>>` below `Face<Knock>`) is no deeper, and the walk goes into it.
 * Every walk that stops at such a type ends: among the finitely many classes and sets of classes its types name, an
 * endless walk would meet two types of one class naming one set, the later holding the earlier (Kruskal's tree
 * theorem, Higman's lemma for the arguments), and stop there.
 *
 * A type its member declares over no type variable ([isFixed]) is the same whatever its owner's arguments, one of the
 * finitely many the program names so, and holds no argument of the types above it: a walk that goes into each such
 * type where it is not in it already, deeper or not (`Face<Duo<Duo<Knock, Plain>, Plain>>` below
 * `Face<Duo<Knock, Plain>>`), as it went into each type once, and holds the others to the types it went into since the
 * last such type, meets finitely many of them on its way down, and still ends: below the last, it stops so.
 */
internal object DeeperTypes {
    /** Whether [type] is [than] or a deeper type of its class. */
    fun isAtLeast(type: JavaType, than: JavaType): Boolean =
        type.rawClass == than.rawClass && classesOf(than).containsAll(classesOf(type)) && couples(than, type)

    /** Whether [member] declares its type over no type variable: a getter's or a field's, none of another member. */
    fun isFixed(member: AnnotatedMember?): Boolean {
        val declared = when (val annotated = member?.annotated) {
            is Method -> annotated.genericReturnType
            is Field -> annotated.genericType
            else -> return false
        }
        return !namesVariable(declared)
    }

    /** Whether [type] names a type variable: itself, or as an argument, an owner, an element or a bound. */
    private fun namesVariable(type: Type): Boolean = when (type) {
        is TypeVariable<*> -> true
        is ParameterizedType ->
            type.actualTypeArguments.any { namesVariable(it) } || type.ownerType?.let { namesVariable(it) } == true
        is GenericArrayType -> namesVariable(type.genericComponentType)
        is WildcardType -> (type.upperBounds + type.lowerBounds).any { namesVariable(it) }
        else -> false
    }

    /** Whether [small] is embedded in [big]: at its root, with each argument embedded in [big]'s, or in an argument. */
    private fun embeds(small: JavaType, big: JavaType): Boolean =
        couples(small, big) || argumentsOf(big).any { embeds(small, it) }

    /** Whether [small] and [big] are of one class, each argument of [small] embedded in [big]'s at that place. */
    private fun couples(small: JavaType, big: JavaType): Boolean {
        val smallArguments = argumentsOf(small)
        val bigArguments = argumentsOf(big)
        return small.isArrayType == big.isArrayType && (small.isArrayType || small.rawClass == big.rawClass) &&
            smallArguments.size == bigArguments.size &&
            smallArguments.indices.all { embeds(smallArguments[it], bigArguments[it]) }
    }

    /** The classes [type] names: its own, but for an array's, and its arguments', at any depth. */
    private fun classesOf(type: JavaType): Set<Class<*>> =
        argumentsOf(type).flatMapTo(HashSet()) { classesOf(it) }.apply { if (!type.isArrayType) add(type.rawClass) }

    /** An array's element type, else [type]'s arguments; none of a type that refers back to itself. */
    private fun argumentsOf(type: JavaType): List<JavaType> = when {
        type is ResolvedRecursiveType -> emptyList()
        type.isArrayType -> listOf(type.contentType)
        else -> type.bindings.typeParameters
    }
}
