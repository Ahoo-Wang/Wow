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
import java.math.BigInteger
import java.net.URI
import java.net.URL
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Optional
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern

/**
 * Whether a value built in process and the one its JSON gives back are of one class and hold the same in every field,
 * whatever its marks; non-negative `BigDecimal` scales must match strictly (`BigDecimal.equals`), while negative-scale
 * decimals settle to scale-0 decimals or integer types (`WholeDecimals`), and a zero's sign says nothing. A class's own
 * `equals` is not asked, since it may pass over a member: a set's items and a map's entries are paired one to one by
 * what they hold, a key among it. One is of one comparison: it remembers the pairs it has met.
 */
internal class SameValues {
    private val met = IdentityHashMap<Any, MutableSet<Any>>()

    /** The pairs of [met] in the order they were met, for a trial that fails to forget its own ([isTried]). */
    private val order = ArrayDeque<Pair<Any, Any>>()

    fun areSame(built: Any?, read: Any?): Boolean = when {
        built === read -> true
        built == null || read == null -> false
        built is Number && read is Number -> areNumbersSame(built, read)
        kindOf(built) != kindOf(read) -> false
        built is Map<*, *> -> areEntriesSame(built, read as Map<*, *>)
        built is Set<*> -> arePaired(built.toList(), (read as Set<*>).toList(), ::areSame)
        else -> {
            val items = itemsOf(built)
            if (items == null) holdSame(built, read) else areAllSame(items, itemsOf(read).orEmpty())
        }
    }

    private fun areNumbersSame(built: Number, read: Number): Boolean = when {
        // Negative-scale decimals settle to scale-0 decimals or integer types; non-negative scales must match strictly.
        built is BigDecimal -> isSameDecimal(built, read)
        built.javaClass != read.javaClass -> false
        built is Double || built is Float -> isSameDouble(built.toDouble(), read.toDouble())
        // Neither has an `equals` of its own.
        built is AtomicInteger || built is AtomicLong -> built.toLong() == read.toLong()
        else -> holdSame(built, read)
    }

    private fun isSameDecimal(built: BigDecimal, read: Number): Boolean = when {
        read is BigDecimal && built == read -> true
        built.scale() < 0 -> when (read) {
            is BigDecimal -> read.scale() == 0 && built.compareTo(read) == 0
            is Int, is Long, is BigInteger -> built.compareTo(BigDecimal(read.toString())) == 0
            else -> false
        }
        built.scale() == 0 && (read is Int || read is Long || read is BigInteger) ->
            built.compareTo(BigDecimal(read.toString())) == 0
        else -> false
    }

    private fun areEntriesSame(built: Map<*, *>, read: Map<*, *>): Boolean =
        arePaired(
            built.map { it.key to it.value },
            read.map { it.key to it.value }
        ) { (key, value), (otherKey, other) ->
            areSame(key, otherKey) && areSame(value, other)
        }

    private fun areAllSame(built: List<Any?>, read: List<Any?>): Boolean =
        built.size == read.size && built.indices.all { areSame(built[it], read[it]) }

    /**
     * Whether each of [built] has one of [read] of its own that is the same, as [isSame] tells. Most often that is the
     * one at its place, since the JSON keeps the order. One that has none there is given another's, and that one
     * another, as far as it takes (an augmenting path): a decimal is the same as an integer, and no integer as it, so
     * the first that fits may be the only one that fits another.
     */
    private fun <T> arePaired(built: List<T>, read: List<T>, isSame: (T, T) -> Boolean): Boolean {
        if (built.size != read.size) return false
        val answers = HashMap<Pair<Int, Int>, Boolean>()
        fun isPair(one: Int, other: Int): Boolean =
            answers.getOrPut(one to other) { isTried { isSame(built[one], read[other]) } }

        val takenBy = HashMap<Int, Int>()
        fun place(one: Int, asked: MutableSet<Int>): Boolean = read.indices.any { other ->
            val isFree = other !in asked && isPair(one, other) && asked.add(other) &&
                takenBy[other]?.let { place(it, asked) } != false
            if (isFree) takenBy[other] = one
            isFree
        }

        val left = built.indices.filterNot { at -> isPair(at, at).also { if (it) takenBy[at] = at } }
        return left.all { place(it, HashSet()) }
    }

    /** What [compare] tells. Where that is no, the pairs it met are forgotten: nothing tells that they are the same. */
    private fun isTried(compare: () -> Boolean): Boolean {
        val before = order.size
        if (compare()) return true
        while (order.size > before) {
            val (built, read) = order.removeLast()
            met[built]?.remove(read)
        }
        return false
    }

    private fun holdSame(built: Any, read: Any): Boolean = when {
        // A URL or URI's serialized text, never its host address, default port, or case-folded escape spelling.
        built is URL && read is URL -> built.toExternalForm() == read.toExternalForm()
        built is URI && read is URI -> built.toString() == read.toString()
        JAVA_PACKAGES.any { built.javaClass.name.startsWith(it) } -> built == read
        // Met again as the same pair, as an object its parts refer back to is, it is compared where it was met first.
        // Keyed on the (built, read) identity pair so a shared instance in two members still checks each read copy.
        !isFirstMet(built, read) -> true
        else -> fieldsOf(built.javaClass).all { it.trySetAccessible() && areSame(it.get(built), it.get(read)) }
    }

    private fun isFirstMet(built: Any, read: Any): Boolean {
        val isFirst = met.computeIfAbsent(built) { Collections.newSetFromMap(IdentityHashMap()) }.add(read)
        if (isFirst) order.addLast(built to read)
        return isFirst
    }

    private companion object {
        val JAVA_PACKAGES = listOf("java.", "javax.")

        /** What a value is declared as when it is one of these, whichever class of it holds its items. */
        val CONTAINERS = listOf(Map::class.java, List::class.java, Set::class.java)

        fun kindOf(value: Any): Class<*> = CONTAINERS.firstOrNull { it.isInstance(value) } ?: value.javaClass

        /** By value, so `-0.0` is `0.0`, whose sign a store drops, and a `NaN` is the other. */
        fun isSameDouble(built: Double, read: Double): Boolean = built == read || built.isNaN() && read.isNaN()

        /**
         * What an ordered container, a reference or a value of the platform's with no `equals` of its own holds, in its
         * order; null of any other value.
         */
        fun itemsOf(value: Any): List<Any?>? = when (value) {
            is Collection<*> -> value.toList()
            is Optional<*> -> listOf(value.orElse(null))
            is AtomicReference<*> -> listOf(value.get())
            is AtomicBoolean -> listOf(value.get())
            is Pattern -> listOf(value.pattern(), value.flags())
            else -> if (value.javaClass.isArray) List(Array.getLength(value)) { Array.get(value, it) } else null
        }

        fun fieldsOf(type: Class<*>): Sequence<Field> = generateSequence(type) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .filterNot { Modifier.isStatic(it.modifiers) || it.type.isLazy() }

        /** Whether this is what a lazy property keeps, which is computed from the others. */
        fun Class<*>.isLazy(): Boolean = Lazy::class.java.isAssignableFrom(this)
    }
}
