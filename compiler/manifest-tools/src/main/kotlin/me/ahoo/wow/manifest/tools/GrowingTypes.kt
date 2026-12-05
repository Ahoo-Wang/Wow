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

import com.fasterxml.jackson.annotation.JsonIgnore
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType

/**
 * Which classes Jackson would build an ever deeper type of, told from their declarations alone, before Jackson is
 * asked anything of them: `WmDeep<T>`'s `next: WmDeep<List<T>>`, or the same through another class or a supertype.
 * Jackson builds `WmDeep<List<List<…>>>` at each level as it resolves such a type, until its stack ends wherever it
 * then is, and a walk of what it writes would never end.
 *
 * The graph is that of expansive inheritance (Kennedy and Pierce): a node is a class's type parameter, and wherever a
 * class's declaration holds `D<…, τ, …>` with its own parameter `X` in `τ`, an edge goes from `X` to `D`'s parameter
 * at `τ`'s place, expanding when `τ` is more than `X` itself (`? extends X` is `X`). A class grows when one of its
 * parameters lies on a cycle with an expanding edge. A recursive type whose arguments stay the same (a node holding a
 * list of itself, `WoNode<T>`'s `children: List<WoNode<T>>`) has no such cycle, and neither has one whose arguments
 * swap (`next: Pair<B, A>`) or are fixed (`inner: Fixed<List<String>>`).
 *
 * A declaration is what Jackson reads of a class by default and by its annotations: its public fields and
 * constructors, its public getters (an `is…` one of any type, as Wow's JSON reads it), its setters, the members a Jackson
 * annotation marks, none that `@JsonIgnore` marks, and its supertypes; a wildcard by its upper bound (`? super X` is
 * read as `Object`). So only the classes Jackson's own introspection reaches are read. A mix-in or a serializer of its
 * own is not read here: what Jackson builds of those, the walk's guard holds ([WrittenModelWalk]).
 */
internal class GrowingTypes {
    private val growing = HashMap<Class<*>, Boolean>()

    /** Whether Jackson would build an ever deeper type of [type] as it resolves it, judged once and kept. */
    fun isGrowing(type: Class<*>): Boolean {
        if (type !in growing) analyse(type)
        return growing.getValue(type)
    }

    /** A class's type parameter: a node of the graph. */
    private data class Parameter(val owner: Class<*>, val index: Int)

    private data class Edge(val to: Parameter, val expanding: Boolean)

    /** Every class [root]'s declarations reach that is not yet judged, judged at once: a cycle lies within them. */
    private fun analyse(root: Class<*>) {
        val edges = HashMap<Parameter, MutableList<Edge>>()
        val reached = LinkedHashSet<Class<*>>()
        val pending = ArrayDeque(listOf(root))
        while (pending.isNotEmpty()) {
            val type = pending.removeFirst()
            // A class judged before had every class it reaches judged with it, so no cycle passes through it now.
            if (type in growing || !reached.add(type) || isPlatform(type)) continue
            val own = type.typeParameters.toList()
            heldBy(type).forEach { held -> occurrences(held, type, own, edges, pending) }
        }
        val grown = grownOf(edges)
        reached.forEach { growing[it] = it in grown }
    }

    /** The types [type]'s declaration holds, as Jackson reads it. */
    private fun heldBy(type: Class<*>): List<Type> = buildList {
        type.genericSuperclass?.let(::add)
        addAll(type.genericInterfaces)
        type.declaredFields.filter { !Modifier.isStatic(it.modifiers) && isRead(it, Modifier.isPublic(it.modifiers)) }
            .forEach { add(it.genericType) }
        type.declaredConstructors.filter { isRead(it, Modifier.isPublic(it.modifiers)) }
            .forEach { addAll(it.genericParameterTypes) }
        type.declaredMethods.filter { !Modifier.isStatic(it.modifiers) && isRead(it, isAccessor(it)) }.forEach {
            add(it.genericReturnType)
            addAll(it.genericParameterTypes)
        }
    }

    /** A public getter (`get…` or `is…`, of any type), or a setter of any visibility, as Wow's JSON finds them. */
    private fun isAccessor(method: Method): Boolean {
        val name = method.name
        val public = Modifier.isPublic(method.modifiers)
        return when (method.parameterCount) {
            0 -> public && (name.startsWith("get") || name.startsWith("is"))
            1 -> name.startsWith("set")
            else -> false
        }
    }

    /** Whether Jackson reads [member]: [byDefault], or marked by one of its annotations; never marked `@JsonIgnore`. */
    private fun isRead(member: AnnotatedElement, byDefault: Boolean): Boolean {
        val annotations = member.annotations
        if (annotations.any { it is JsonIgnore && it.value }) return false
        return byDefault || annotations.any { JACKSON_ANNOTATIONS.any(it.annotationClass.java.name::startsWith) }
    }

    /** Each `D<…>` [held] holds at any depth: its edges from [owner]'s parameters, and its class to read next. */
    private fun occurrences(
        held: Type,
        owner: Class<*>,
        own: List<TypeVariable<*>>,
        edges: MutableMap<Parameter, MutableList<Edge>>,
        pending: ArrayDeque<Class<*>>,
    ) {
        when (held) {
            is Class<*> -> pending += if (held.isArray) held.componentType else held
            is ParameterizedType -> {
                val raw = held.rawType as Class<*>
                pending += raw
                held.actualTypeArguments.forEachIndexed { index, argument ->
                    val bare = bareOf(argument)
                    own.forEachIndexed { from, variable ->
                        if (mentions(argument, variable)) {
                            edges.getOrPut(Parameter(owner, from)) { mutableListOf() } +=
                                Edge(Parameter(raw, index), expanding = bare != variable)
                        }
                    }
                    occurrences(argument, owner, own, edges, pending)
                }
            }
            is GenericArrayType -> occurrences(held.genericComponentType, owner, own, edges, pending)
            is WildcardType -> held.upperBounds.forEach { occurrences(it, owner, own, edges, pending) }
        }
    }

    /** [argument] with a wildcard's upper bound taken for it: `? extends X` reads as `X`. */
    private fun bareOf(argument: Type): Type {
        val bounds = (argument as? WildcardType)?.upperBounds ?: return argument
        return bounds.singleOrNull { it != Any::class.java } ?: argument
    }

    private fun mentions(held: Type, variable: TypeVariable<*>): Boolean = when (held) {
        is TypeVariable<*> -> held == variable
        is ParameterizedType -> held.actualTypeArguments.any { mentions(it, variable) }
        is GenericArrayType -> mentions(held.genericComponentType, variable)
        is WildcardType -> held.upperBounds.any { mentions(it, variable) }
        else -> false
    }

    /** The classes with a parameter on a cycle of [edges] that holds an expanding edge: the components' (Tarjan). */
    private fun grownOf(edges: Map<Parameter, List<Edge>>): Set<Class<*>> {
        val component = HashMap<Parameter, Int>()
        val index = HashMap<Parameter, Int>()
        val low = HashMap<Parameter, Int>()
        val stack = ArrayDeque<Parameter>()
        val onStack = HashSet<Parameter>()
        var counter = 0
        fun connect(node: Parameter) {
            index[node] = counter
            low[node] = counter
            counter++
            stack.addLast(node)
            onStack += node
            edges[node].orEmpty().forEach { edge ->
                if (edge.to !in index) {
                    connect(edge.to)
                    low[node] = minOf(low.getValue(node), low.getValue(edge.to))
                } else if (edge.to in onStack) {
                    low[node] = minOf(low.getValue(node), index.getValue(edge.to))
                }
            }
            if (low[node] == index[node]) {
                do {
                    val member = stack.removeLast()
                    onStack -= member
                    component[member] = index.getValue(node)
                } while (member != node)
            }
        }
        edges.keys.forEach { if (it !in index) connect(it) }
        val expanding = edges.flatMap { (from, out) ->
            out.filter { it.expanding && component[it.to] == component[from] }.map { component.getValue(from) }
        }.toSet()
        return component.filterValues { it in expanding }.keys.mapTo(HashSet()) { it.owner }
    }

    /** A class of the platform's, whose declarations hold none of the application's classes. */
    private fun isPlatform(type: Class<*>): Boolean =
        type.isPrimitive || WrittenShapes.UNWALKED_PACKAGES.any { type.name.startsWith(it) }

    private companion object {
        /** The packages of the annotations that mark a member Jackson reads or writes. */
        val JACKSON_ANNOTATIONS = listOf("com.fasterxml.jackson.annotation.", "tools.jackson.databind.annotation.")
    }
}
