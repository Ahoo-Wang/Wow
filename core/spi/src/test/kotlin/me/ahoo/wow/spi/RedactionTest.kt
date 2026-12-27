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

class RedactionTest {
    @Test
    fun `redacted preserves class names, stack traces and suppressed throwables while dropping every message`() {
        val inner = IllegalArgumentException("secret-inner-value")
        val suppressed = IllegalStateException("secret-suppressed-value")
        val outer = RuntimeException("secret-outer-value", inner).apply { addSuppressed(suppressed) }

        val copy = outer.redacted()
        copy.message.assert().isEqualTo(RuntimeException::class.java.name)
        copy.stackTrace.assert().isEqualTo(outer.stackTrace)
        val kept = copy.suppressed.single()
        kept.message.assert().isEqualTo(IllegalStateException::class.java.name)
        kept.stackTrace.assert().isEqualTo(suppressed.stackTrace)

        val cause = copy.cause!!
        cause.message.assert().isEqualTo(IllegalArgumentException::class.java.name)
        cause.stackTrace.assert().isEqualTo(inner.stackTrace)
        cause.cause.assert().isNull()
        cause.suppressed.assert().isEmpty()
    }

    @Test
    fun `redacted stops at self-cycles, multi-node cycles, and the 16-cause depth bound`() {
        val self = object : RuntimeException("self-secret") {
            override val cause: Throwable get() = this
        }
        val selfRedacted = self.redacted()
        selfRedacted.message.assert().isEqualTo(self.javaClass.name)
        selfRedacted.cause.assert().isNull()

        val first = IllegalStateException("first-secret")
        val second = IllegalArgumentException("second-secret", first)
        first.initCause(second)
        val cycleChain = generateSequence(first.redacted()) { it.cause }.toList()
        cycleChain.map { it.message }.assert().containsExactly(
            IllegalStateException::class.java.name,
            IllegalArgumentException::class.java.name,
        )

        var deep: Throwable = IllegalStateException("leaf-secret")
        repeat(40) { deep = IllegalStateException("level-$it-secret", deep) }
        val bounded = generateSequence(deep.redacted()) { it.cause }.toList()
        bounded.assert().hasSize(17)
        bounded.forEach { node ->
            node.message.assert().isEqualTo(IllegalStateException::class.java.name)
        }
    }

    @Test
    fun `redacted copies a throwable met twice once, as the cause it is`() {
        val shared = IllegalArgumentException("secret-shared")
        val root = IllegalStateException("secret-root", shared).apply { addSuppressed(shared) }

        val copy = root.redacted()
        copy.cause!!.message.assert().isEqualTo(IllegalArgumentException::class.java.name)
        copy.suppressed.assert().isEmpty()
    }

    @Test
    fun `redacted bounds how many suppressed throwables it copies, and how deep`() {
        val wide = IllegalStateException("secret-wide")
        repeat(200) { wide.addSuppressed(IllegalArgumentException("secret-$it")) }
        // Itself and 63 of them.
        wide.redacted().suppressed.assert().hasSize(63)

        var deep: Throwable = IllegalStateException("secret-leaf")
        repeat(40) { index ->
            val inner = deep
            deep = IllegalStateException("secret-$index").apply { addSuppressed(inner) }
        }
        generateSequence(deep.redacted()) { it.suppressed.singleOrNull() }.toList().assert().hasSize(17)
    }

    @Test
    fun `redacted reads the root cause getter only once`() {
        var reads = 0
        val inner = IllegalArgumentException("secret")
        val root = object : RuntimeException("root-secret") {
            override val cause: Throwable?
                get() {
                    reads++
                    return inner
                }
        }
        val copy = root.redacted()
        reads.assert().isEqualTo(1)
        copy.cause!!.message.assert().isEqualTo(IllegalArgumentException::class.java.name)
    }
}
