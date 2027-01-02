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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URI
import java.util.Optional
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern

/** What [SameValues] takes for the same. */
class SameValuesTest {
    enum class Role { UNKNOWN, BUYER, SELLER }

    /** Its own `equals` passes over [role]. */
    class Passing(val id: String, val role: Role = Role.BUYER) {
        override fun equals(other: Any?): Boolean = other is Passing && other.id == id
        override fun hashCode(): Int = id.hashCode()
    }

    data class Note(val text: String)
    class Held(val note: Note)

    /** One that its peers refer back to, through a set. */
    class Peer(val id: String) {
        val peers: MutableSet<Peer> = linkedSetOf()
    }

    private fun same(built: Any?, read: Any?): Boolean = SameValues().areSame(built, read)

    /** The first of peers of [ids], each of which has them all, in the order of [ids] or the other way round. */
    private fun ring(vararg ids: String, reversed: Boolean = false): Peer {
        val all = ids.map(::Peer)
        all.forEach { it.peers += if (reversed) all.reversed() else all }
        return all.first()
    }

    @Test
    fun `numbers should preserve BigDecimal scale, settle negative scale only, and never fail`() {
        // Non-negative scales must match exactly (BigDecimal.equals semantics); scale-0 matches integer reads.
        same(BigDecimal("1.0"), BigDecimal("1.0")).assert().isTrue()
        same(BigDecimal("1.0"), BigDecimal("1.00")).assert().isFalse()
        same(BigDecimal("5.00"), BigDecimal("5")).assert().isFalse()
        same(BigDecimal("5.00"), 5).assert().isFalse()
        same(BigDecimal("5.00"), 6).assert().isFalse()
        same(BigDecimal("5"), 5).assert().isTrue()
        same(BigDecimal("5"), 5L).assert().isTrue()
        same(BigDecimal("5"), BigInteger.valueOf(5)).assert().isTrue()
        // Equal negative-scale decimals match each other, and settle to scale-0 decimals or integer types (#10418).
        same(BigDecimal("1E+3"), BigDecimal("1E+3")).assert().isTrue()
        same(BigDecimal("1E+3"), BigDecimal("10E+2")).assert().isFalse()
        same(BigDecimal("1E+3"), BigDecimal("1000")).assert().isTrue()
        same(BigDecimal("1E+3"), 1000).assert().isTrue()
        same(BigDecimal("1E+3"), 1000L).assert().isTrue()
        same(BigDecimal("1E+3"), BigInteger.valueOf(1000)).assert().isTrue()
        same(BigDecimal("1E+3"), BigDecimal("1000.0")).assert().isFalse()
        same(BigDecimal("1E+3"), 1000.0).assert().isFalse()
        // An integer is never read as a decimal.
        same(5, BigDecimal("5")).assert().isFalse()
        same(5, 5L).assert().isFalse()
        same(Double.NaN, Double.NaN).assert().isTrue()
        same(Float.NaN, Float.NaN).assert().isTrue()
        same(Double.NaN, 1.0).assert().isFalse()
        same(-0.0, 0.0).assert().isTrue()
        same(-0.0f, 0.0f).assert().isTrue()
        same(1.0, 1.0f).assert().isFalse()
        same(doubleArrayOf(Double.NaN, -0.0), doubleArrayOf(Double.NaN, 0.0)).assert().isTrue()
        listOf(Double.NaN, Double.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).forEach { number ->
            same(BigDecimal.ONE, number).assert().describedAs("$number").isFalse()
            same(BigDecimal("1E+3"), number).assert().describedAs("$number").isFalse()
            same(number, BigDecimal.ONE).assert().describedAs("$number").isFalse()
        }
    }

    @Test
    fun `the items of a set should be paired one to one`() {
        // Both built ones are the same as the one integer.
        same(setOf(1000, BigDecimal("1E+3")), setOf(1000, 7)).assert().isFalse()
        same(setOf(BigDecimal.ONE, Double.NaN), setOf(Double.NaN, BigDecimal.ONE)).assert().isTrue()
        // The negative-scale decimal takes the integer first, and gives it up for the only one that it is the same as.
        same(linkedSetOf(BigDecimal("1E+3"), 1000), linkedSetOf(1000, BigDecimal("1000"))).assert().isTrue()
        same(linkedSetOf("a", "b", "c"), linkedSetOf("c", "a", "b")).assert().isTrue()
        same(setOf("a"), setOf("a", "b")).assert().isFalse()
        same(emptySet<Any>(), emptySet<Any>()).assert().isTrue()
        same(setOf(null, "a"), setOf("a", null)).assert().isTrue()
        same(setOf("a"), listOf("a")).assert().isFalse()
    }

    @Test
    fun `the entries of a map should be paired by what their keys and values hold`() {
        same(linkedMapOf("a" to 1, "b" to 2), linkedMapOf("b" to 2, "a" to 1)).assert().isTrue()
        same(mapOf("a" to 1, "b" to 2), mapOf("a" to 2, "b" to 1)).assert().isFalse()
        same(mapOf("a" to null), mapOf("b" to null)).assert().isFalse()
        same(mapOf("a" to BigDecimal("1E+3")), mapOf("a" to 1000)).assert().isTrue()
        same(mapOf("a" to BigDecimal("1.0")), mapOf("a" to BigDecimal("1.00"))).assert().isFalse()
        // A key whose `equals` passes over its role is found in the other map all the same.
        val built = mapOf(Passing("a", Role.UNKNOWN) to 1)
        val read = mapOf(Passing("a", Role.BUYER) to 1)
        read.keys.assert().isEqualTo(built.keys)
        same(built, read).assert().isFalse()
        same(built, mapOf(Passing("a", Role.UNKNOWN) to 1)).assert().isTrue()
    }

    @Test
    fun `a cycle through a set should end, in whatever order its items are`() {
        same(ring("a"), ring("a")).assert().isTrue()
        same(ring("a", "b", "c"), ring("a", "b", "c")).assert().isTrue()
        same(ring("a", "b", "c"), ring("a", "b", "c", reversed = true)).assert().isTrue()
        same(ring("a", "b", "c"), ring("a", "b", "d")).assert().isFalse()
        same(ring("a", "b"), ring("a", "b", "c")).assert().isFalse()
    }

    @Test
    fun `a pair met in a trial that fails should be compared again where it is met next`() {
        val x = Note("x")
        val y = Note("y")
        // In the sets, the first of one is tried against the first of the other, whose notes differ.
        val built = listOf(linkedSetOf(Held(x), Held(Note("y"))), Held(x))
        same(built, listOf(linkedSetOf(Held(y), Held(Note("x"))), Held(y))).assert().isFalse()
        same(built, listOf(linkedSetOf(Held(y), Held(Note("x"))), Held(Note("x")))).assert().isTrue()
    }

    @Test
    fun `what a reference and a platform value with no equals of its own hold should be compared`() {
        same(AtomicReference(Held(Note("a"))), AtomicReference(Held(Note("a")))).assert().isTrue()
        same(AtomicReference(Held(Note("a"))), AtomicReference(Held(Note("b")))).assert().isFalse()
        same(AtomicReference<Any?>(null), AtomicReference<Any?>(null)).assert().isTrue()
        same(Optional.of(Held(Note("a"))), Optional.of(Held(Note("b")))).assert().isFalse()
        same(AtomicReference("a"), Optional.of("a")).assert().isFalse()
        same(AtomicInteger(1), AtomicInteger(1)).assert().isTrue()
        same(AtomicLong(1), AtomicLong(2)).assert().isFalse()
        same(AtomicBoolean(true), AtomicBoolean(true)).assert().isTrue()
        same(AtomicBoolean(true), AtomicBoolean(false)).assert().isFalse()
        same(Pattern.compile("a+"), Pattern.compile("a+")).assert().isTrue()
        same(Pattern.compile("a+"), Pattern.compile("a+", Pattern.CASE_INSENSITIVE)).assert().isFalse()
        same(URI("https://127.0.0.1:443/a").toURL(), URI("https://127.0.0.1/a").toURL()).assert().isFalse()
        same(URI("https://127.0.0.1/a").toURL(), URI("https://127.0.0.1/a").toURL()).assert().isTrue()
        same(URI("https://127.0.0.1/a").toURL(), "https://127.0.0.1/a").assert().isFalse()
        same(URI.create("/a%2Fb"), URI.create("/a%2fb")).assert().isFalse()
        same(URI.create("/a%2fb"), URI.create("/a%2fb")).assert().isTrue()
        same(URI.create("/a%2fb"), "/a%2fb").assert().isFalse()
        same(1.0f, 1.0f).assert().isTrue()
        same(1.0f, 2.0f).assert().isFalse()
        same(Double.NaN, 1.0).assert().isFalse()
        same(1L, 1).assert().isFalse()
        same(listOf(1), listOf(1, 2)).assert().isFalse()
        same(arrayOf(1), arrayOf(1, 2)).assert().isFalse()
        same(mapOf("a" to 1), listOf("a")).assert().isFalse()
        same(Role.BUYER, Role.SELLER).assert().isFalse()
        same(linkedSetOf<Any>(BigDecimal("1E+3"), 1000), linkedSetOf<Any>(1000, 1000L)).assert().isTrue()
        same(linkedSetOf<Any>(BigDecimal("1E+3"), 1000), linkedSetOf<Any>(1000, 2000L)).assert().isFalse()
        same(linkedSetOf<Any>(1, BigDecimal("1.0"), 3), linkedSetOf<Any>(BigDecimal("1.0"), 1, 2)).assert().isFalse()
    }
}
