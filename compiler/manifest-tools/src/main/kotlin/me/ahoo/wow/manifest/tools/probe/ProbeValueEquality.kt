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

package me.ahoo.wow.manifest.tools.probe

import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JsonNode
import java.lang.reflect.Modifier
import java.math.BigDecimal
import java.net.URL
import java.util.Calendar
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Objects
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference
import java.lang.reflect.Array as JvmArray

/**
 * Deep structural and JSON-fallback equality helpers for [StateSnapshotProbe], and the field-wise one of
 * [CustomInclusionProbe].
 */
internal object ProbeValueEquality {
    fun valuesEqual(actual: Any?, expected: Any?): Boolean = when {
        actual === expected -> true
        actual == null || expected == null -> false
        actual is AtomicReference<*> && expected is AtomicReference<*> -> valuesEqual(actual.get(), expected.get())
        actual is Optional<*> && expected is Optional<*> -> optionalEquals(actual, expected)
        actual.javaClass.isArray && expected.javaClass.isArray -> arrayEquals(actual, expected)
        else -> writtenEquals(actual, expected) ?: containerEquals(actual, expected)
            ?: if (usesIdentityEquals(actual, expected)) jsonEqual(actual, expected) else Objects.equals(actual, expected)
    }

    /**
     * Whether [actual] and [expected] are of one class and hold the same in every field, at any depth: unlike
     * [valuesEqual], no `equals` of the domain's is asked, which may pass over a member. Decimals compare by value, and a
     * platform class as [valuesEqual] has it. What a lazy property keeps is computed from the rest.
     */
    fun heldEqual(actual: Any?, expected: Any?): Boolean = HeldFields().areSame(actual, expected)

    /** One comparison of [heldEqual], which remembers the pairs it met: an object its parts refer back to ends there. */
    private class HeldFields {
        private val met = IdentityHashMap<Any, MutableSet<Any>>()

        fun areSame(actual: Any?, expected: Any?): Boolean {
            if (actual === expected) return true
            if (actual == null || expected == null) return false
            if (actual is BigDecimal && expected is BigDecimal) return actual.compareTo(expected) == 0
            return areItemsSame(actual, expected) ?: areFieldsSame(actual, expected)
        }

        /** Whether two containers hold the same; null of a value that is none. */
        private fun areItemsSame(actual: Any, expected: Any): Boolean? {
            if (actual is Map<*, *> && expected is Map<*, *>) {
                return actual.size == expected.size &&
                    expected.all { (key, value) -> key in actual && areSame(actual[key], value) }
            }
            if (actual is Set<*> && expected is Set<*>) {
                // Each pair apart: one that differs says nothing of the next.
                return actual.size == expected.size &&
                    expected.all { item -> actual.any { HeldFields().areSame(it, item) } }
            }
            val items = itemsOf(actual) ?: return null
            val others = itemsOf(expected) ?: return false
            return items.size == others.size && items.zip(others).all { (one, other) -> areSame(one, other) }
        }

        private fun areFieldsSame(actual: Any, expected: Any): Boolean = when {
            actual.javaClass != expected.javaClass || actual is Enum<*> -> false
            PLATFORM.any { actual.javaClass.name.startsWith(it) } -> valuesEqual(actual, expected)
            !met.computeIfAbsent(actual) { Collections.newSetFromMap(IdentityHashMap()) }.add(expected) -> true
            else -> generateSequence<Class<*>>(actual.javaClass) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .filterNot { Modifier.isStatic(it.modifiers) || Lazy::class.java.isAssignableFrom(it.type) }
                .all { it.trySetAccessible() && areSame(it.get(actual), it.get(expected)) }
        }

        /** What a list, another ordered collection, an array or a reference holds, in its order; null of any other. */
        private fun itemsOf(value: Any): List<Any?>? = when (value) {
            is Collection<*> -> value.toList()
            is Optional<*> -> listOf(value.orElse(null))
            is AtomicReference<*> -> listOf(value.get())
            else -> if (value.javaClass.isArray) {
                List(JvmArray.getLength(value)) { index -> JvmArray.get(value, index) }
            } else {
                null
            }
        }
    }

    /** The packages whose classes keep their fields to themselves. */
    private val PLATFORM = listOf("java.", "javax.", "tools.jackson.")

    /** By what Wow's JSON writes of them: a URL's text, not its host's address; a calendar's instant. */
    private fun writtenEquals(actual: Any, expected: Any): Boolean? = when {
        actual is URL && expected is URL -> actual.toExternalForm() == expected.toExternalForm()
        actual is Calendar && expected is Calendar -> actual.timeInMillis == expected.timeInMillis
        else -> null
    }

    private fun optionalEquals(actual: Optional<*>, expected: Optional<*>): Boolean =
        actual.isPresent == expected.isPresent && (!actual.isPresent || valuesEqual(actual.get(), expected.get()))

    private fun containerEquals(actual: Any, expected: Any): Boolean? = when {
        actual is List<*> && expected is List<*> ->
            actual.size == expected.size && actual.indices.all { valuesEqual(actual[it], expected[it]) }
        actual is Set<*> && expected is Set<*> -> setEquals(actual, expected)
        actual is Map<*, *> && expected is Map<*, *> ->
            actual.size == expected.size && expected.entries.all { (k, v) -> k in actual && valuesEqual(actual[k], v) }
        actual is Collection<*> && expected is Collection<*> -> collectionEquals(actual, expected)
        else -> null
    }

    private fun collectionEquals(actual: Collection<*>, expected: Collection<*>): Boolean {
        if (actual.size != expected.size) return false
        val left = actual.iterator()
        val right = expected.iterator()
        while (left.hasNext() && right.hasNext()) {
            if (!valuesEqual(left.next(), right.next())) return false
        }
        return !left.hasNext() && !right.hasNext()
    }

    private fun setEquals(actual: Set<*>, expected: Set<*>): Boolean =
        actual.size == expected.size && expected.all { exp -> actual.any { act -> valuesEqual(act, exp) } }

    private fun usesIdentityEquals(actual: Any, expected: Any): Boolean =
        actual.javaClass == expected.javaClass &&
            attempt { actual.javaClass.getMethod("equals", Any::class.java).declaringClass == Any::class.java } == true

    private fun jsonEqual(actual: Any, expected: Any): Boolean = attempt {
        val actualTree = StateJson.mapper.valueToTree<JsonNode>(actual)
        val expectedTree = StateJson.mapper.valueToTree<JsonNode>(expected)
        actualTree == expectedTree && !actualTree.isNull && !actualTree.isMissingNode &&
            (!actualTree.isObject || !actualTree.isEmpty)
    } == true

    private fun arrayEquals(a: Any, b: Any): Boolean {
        val len = JvmArray.getLength(a)
        if (len != JvmArray.getLength(b)) return false
        return (0 until len).all { index -> valuesEqual(JvmArray.get(a, index), JvmArray.get(b, index)) }
    }
}
