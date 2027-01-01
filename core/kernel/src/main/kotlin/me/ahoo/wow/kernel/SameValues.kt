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

package me.ahoo.wow.kernel

import java.lang.reflect.Array
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Optional

/**
 * Whether a value built in process and the one its JSON gives back are of one class and hold the same in every field,
 * whatever its marks; decimals by value. A class's own `equals` is not asked, since it may pass over a member. One is of
 * one comparison: it remembers the pairs it has met.
 */
internal class SameValues {
    private val met = IdentityHashMap<Any, MutableSet<Any>>()

    fun areSame(built: Any?, read: Any?): Boolean = when {
        built === read -> true
        built == null || read == null -> false
        // Where nothing says a decimal is meant, it reads as an integer.
        built is BigDecimal -> read is Number && built.compareTo(read.toDecimal()) == 0
        kindOf(built) != kindOf(read) -> false
        built is Map<*, *> -> areMapsSame(built, read as Map<*, *>)
        built is Set<*> -> areSetsSame(built, read as Set<*>)
        else -> {
            val items = itemsOf(built)
            if (items == null) holdSame(built, read) else areAllSame(items, itemsOf(read).orEmpty())
        }
    }

    private fun areMapsSame(built: Map<*, *>, read: Map<*, *>): Boolean =
        built.size == read.size && built.all { (key, value) -> key in read && areSame(value, read[key]) }

    private fun areSetsSame(built: Set<*>, read: Set<*>): Boolean =
        built.size == read.size && built.all { item -> read.any { SameValues().areSame(item, it) } }

    private fun areAllSame(built: List<Any?>, read: List<Any?>): Boolean =
        built.size == read.size && built.indices.all { areSame(built[it], read[it]) }

    private fun holdSame(built: Any, read: Any): Boolean = when {
        JAVA_PACKAGES.any { built.javaClass.name.startsWith(it) } -> built == read
        // Met again as the same pair, as an object its parts refer back to is, it is compared where it was met first.
        // Keyed on the (built, read) identity pair so a shared instance in two members still checks each read copy.
        !met.computeIfAbsent(built) { Collections.newSetFromMap(IdentityHashMap()) }.add(read) -> true
        else -> fieldsOf(built.javaClass).all { it.trySetAccessible() && areSame(it.get(built), it.get(read)) }
    }

    private fun Number.toDecimal(): BigDecimal = this as? BigDecimal ?: BigDecimal(toString())

    private companion object {
        val JAVA_PACKAGES = listOf("java.", "javax.")

        /** What a value is declared as when it is one of these, whichever class of it holds its items. */
        val CONTAINERS = listOf(Map::class.java, List::class.java, Set::class.java)

        fun kindOf(value: Any): Class<*> = CONTAINERS.firstOrNull { it.isInstance(value) } ?: value.javaClass

        /** What an ordered container or an optional holds, in its order; null of any other value. */
        fun itemsOf(value: Any): List<Any?>? = when (value) {
            is Collection<*> -> value.toList()
            is Optional<*> -> listOf(value.orElse(null))
            else -> if (value.javaClass.isArray) List(Array.getLength(value)) { Array.get(value, it) } else null
        }

        fun fieldsOf(type: Class<*>): Sequence<Field> = generateSequence(type) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .filterNot { Modifier.isStatic(it.modifiers) || it.type.isLazy() }

        /** Whether this is what a lazy property keeps, which is computed from the others. */
        fun Class<*>.isLazy(): Boolean = Lazy::class.java.isAssignableFrom(this)
    }
}
