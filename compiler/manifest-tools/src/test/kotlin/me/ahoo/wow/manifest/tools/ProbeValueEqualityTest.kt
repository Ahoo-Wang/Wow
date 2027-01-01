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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.probe.ProbeValueEquality
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.net.URI
import java.util.Optional
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.regex.Pattern

/** Edge cases for field-wise structural equality ([ProbeValueEquality.heldEqual]). */
class ProbeValueEqualityTest {
    class FoldedKey(val text: String) {
        override fun equals(other: Any?): Boolean = other is FoldedKey && text.equals(other.text, ignoreCase = true)
        override fun hashCode(): Int = text.lowercase().hashCode()
    }

    class CyclicBox(val name: String) {
        var links: Set<CyclicBox> = emptySet()
    }

    @Test
    fun `numbers, atomics, patterns, sets, maps, and cycles should compare bijectively and structurally`() {
        fun same(a: Any?, b: Any?) = ProbeValueEquality.heldEqual(a, b)

        same(1, BigDecimal("1.0")).assert().isTrue()
        same(1, "1").assert().isFalse()
        same(1L, 1).assert().isFalse()
        same(Double.NaN, BigDecimal("1.0")).assert().isFalse()
        same(Double.NaN, Double.NaN).assert().isTrue()
        same(Double.NaN, 1.0).assert().isFalse()
        same(1.0f, 1.0f).assert().isTrue()
        same(1.0f, 2.0f).assert().isFalse()
        same(-0.0, 0.0).assert().isTrue()
        same(1.5, 2.5).assert().isFalse()
        same(1, 1.0).assert().isFalse()
        same(AtomicInteger(3), AtomicInteger(3)).assert().isTrue()
        same(AtomicInteger(3), AtomicInteger(4)).assert().isFalse()
        same(AtomicLong(3L), AtomicLong(3L)).assert().isTrue()
        same(AtomicBoolean(true), AtomicBoolean(true)).assert().isTrue()
        same(AtomicBoolean(true), AtomicBoolean(false)).assert().isFalse()
        same(Pattern.compile("a.*"), Pattern.compile("a.*")).assert().isTrue()
        same(Pattern.compile("a.*"), Pattern.compile("a.*", Pattern.CASE_INSENSITIVE)).assert().isFalse()
        same(URI("https://127.0.0.1:443/a").toURL(), URI("https://127.0.0.1/a").toURL()).assert().isFalse()
        same(URI("https://127.0.0.1/a").toURL(), URI("https://127.0.0.1/a").toURL()).assert().isTrue()
        same(URI("https://127.0.0.1/a").toURL(), "https://127.0.0.1/a").assert().isFalse()
        same(URI.create("/a%2Fb"), URI.create("/a%2fb")).assert().isFalse()
        same(URI.create("/a%2fb"), URI.create("/a%2fb")).assert().isTrue()
        same(URI.create("/a%2fb"), "/a%2fb").assert().isFalse()
        same("/a%2fb", URI.create("/a%2fb")).assert().isFalse()

        // Ordered container mismatches
        same(listOf(1), listOf(1, 2)).assert().isFalse()
        same(listOf(1), arrayOf(1)).assert().isTrue()
        same(listOf(1), "not-a-list").assert().isFalse()
        same(mapOf("a" to 1), listOf("a")).assert().isFalse()
        same(setOf("a"), "not-a-set").assert().isFalse()
        same(Optional.of(1), Optional.of(1)).assert().isTrue()
        same(Optional.of(1), Optional.empty<Int>()).assert().isFalse()
        same(Optional.of(1), "x").assert().isFalse()
        same(Thread.State.NEW, Thread.State.RUNNABLE).assert().isFalse()

        // One-to-one augmenting-path matching for sets (incl. reassignment & backtrack failure)
        same(linkedSetOf<Any>(1, 7), linkedSetOf<Any>(1, BigDecimal("1.0"))).assert().isFalse()
        same(linkedSetOf<Any>(1, BigDecimal("1.0")), linkedSetOf<Any>(BigDecimal("1.0"), 1)).assert().isTrue()
        same(linkedSetOf<Any>(1, 1L), linkedSetOf<Any>(BigDecimal("1.0"), 1)).assert().isTrue()
        same(linkedSetOf<Any>(1, 1L), linkedSetOf<Any>(BigDecimal("1.0"), 2)).assert().isFalse()
        same(linkedSetOf<Any>(1, BigDecimal("1.0"), 3), linkedSetOf<Any>(BigDecimal("1.0"), 1, 2)).assert().isFalse()
        same(linkedSetOf<Any>(Double.NaN, BigDecimal("1.0")), linkedSetOf<Any>(BigDecimal("1.0"), Double.NaN))
            .assert().isTrue()

        // Structural map key comparison (ignores domain equals)
        same(mapOf(FoldedKey("abc") to 1), mapOf(FoldedKey("ABC") to 1)).assert().isFalse()
        same(mapOf(FoldedKey("abc") to 1), mapOf(FoldedKey("abc") to 2)).assert().isFalse()
        same(mapOf(FoldedKey("abc") to 1), mapOf(FoldedKey("abc") to 1, FoldedKey("d") to 2)).assert().isFalse()
        same(mapOf(FoldedKey("abc") to 1), mapOf(FoldedKey("abc") to 1)).assert().isTrue()

        // Cycle through sets (including failed trial rollback)
        val a = CyclicBox("x").apply { links = setOf(this) }
        val b = CyclicBox("x").apply { links = setOf(this) }
        val c = CyclicBox("y").apply { links = setOf(this) }
        same(a, b).assert().isTrue()
        same(a, c).assert().isFalse()
        val d = CyclicBox("x").apply { links = setOf(CyclicBox("p"), this) }
        val e = CyclicBox("x").apply { links = setOf(CyclicBox("q"), this) }
        same(d, e).assert().isFalse()
    }
}
