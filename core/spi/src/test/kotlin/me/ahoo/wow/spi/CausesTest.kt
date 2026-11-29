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

package me.ahoo.wow.spi

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** The one bounded walk of a cause chain ([causesOf]): each failure once, by identity, and at most sixteen deep. */
class CausesTest {
    @Test
    fun `a chain that loops should be walked each failure once`() {
        val a = IllegalStateException("a")
        val b = IllegalStateException("b")
        val c = IllegalStateException("c")
        a.initCause(b)
        b.initCause(c)
        c.initCause(a)
        causesOf(a).toList().assert().containsExactly(a, b, c)
    }

    @Test
    fun `a chain should be walked at most sixteen deep`() {
        val deep = (1..40).fold<Int, Throwable>(IllegalStateException("root")) { cause, n ->
            IllegalStateException("$n", cause)
        }
        causesOf(deep).count().assert().isEqualTo(16)
        causesOf(IllegalStateException("alone")).count().assert().isEqualTo(1)
    }

    @Test
    fun `failures that are equal should still be walked, as distinct by identity`() {
        class Same(message: String, cause: Throwable? = null) : RuntimeException(message, cause) {
            override fun equals(other: Any?): Boolean = other is Same
            override fun hashCode(): Int = 0
        }
        val chain = Same("outer", Same("inner", Same("root")))
        causesOf(chain).map { it.message }.toList().assert().containsExactly("outer", "inner", "root")
    }
}
