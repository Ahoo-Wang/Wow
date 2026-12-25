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

import kotlinx.coroutines.CancellationException
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.time.Duration
import java.util.concurrent.CompletionException

/** One definition of a fatal failure: a VirtualMachineError but a StackOverflowError, nothing else. */
class FatalsTest {
    @Test
    fun `a virtual machine error is fatal`() {
        Fatals.isFatal(OutOfMemoryError()).assert().isTrue()
        Fatals.isFatal(InternalError()).assert().isTrue()
        Fatals.isFatal(UnknownError()).assert().isTrue()
    }

    @Test
    fun `a stack overflow is not fatal`() {
        Fatals.isFatal(StackOverflowError()).assert().isFalse()
    }

    @Test
    fun `another error is not fatal`() {
        Fatals.isFatal(LinkageError()).assert().isFalse()
        Fatals.isFatal(NoClassDefFoundError()).assert().isFalse()
        Fatals.isFatal(NotImplementedError()).assert().isFalse()
    }

    @Test
    fun `an exception is not fatal`() {
        Fatals.isFatal(IllegalStateException()).assert().isFalse()
        Fatals.isFatal(CancellationException("cancelled")).assert().isFalse()
    }

    @Test
    fun `fatalIn returns direct, wrapped, suppressed, and wide suppressed fatal errors by identity`() {
        val direct = OutOfMemoryError("direct")
        Fatals.fatalIn(direct).assert().isSameAs(direct)

        val completionFatal = OutOfMemoryError("completion")
        Fatals.fatalIn(CompletionException(completionFatal)).assert().isSameAs(completionFatal)

        // Reactor-like wrapper (RuntimeException wrapping fatal cause)
        val wrappedFatal = InternalError("reactor-wrap")
        Fatals.fatalIn(RuntimeException("reactive", wrappedFatal)).assert().isSameAs(wrappedFatal)

        val suppressedFatal = UnknownError("suppressed")
        val withSuppressed = IllegalStateException("outer").apply { addSuppressed(suppressedFatal) }
        Fatals.fatalIn(withSuppressed).assert().isSameAs(suppressedFatal)

        // Wide direct suppressed fan-out (> 256 siblings) never drops a trailing fatal error.
        val wideFatal = OutOfMemoryError("301st")
        val wide = IllegalStateException("wide").apply {
            repeat(300) { addSuppressed(IllegalStateException("sibling-$it")) }
            addSuppressed(wideFatal)
        }
        Fatals.fatalIn(wide).assert().isSameAs(wideFatal)

        // Multiple roots: checks earlier root before deeper failure on later root.
        val first = IllegalStateException("first")
        val second = RuntimeException("second", direct)
        Fatals.fatalIn(first, second).assert().isSameAs(direct)

        // Non-fatal leaf fast path returns null.
        Fatals.fatalIn(IllegalArgumentException("plain")).assert().isNull()
        Fatals.fatalIn(StackOverflowError("deep")).assert().isNull()
    }

    @Test
    fun `fatalIn terminates on cycles and freshly generated cause chains`() {
        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            val a = IllegalStateException("a")
            val b = IllegalStateException("b", a)
            a.addSuppressed(b)
            Fatals.fatalIn(a).assert().isNull()

            val oom = OutOfMemoryError("behind-cycle")
            b.addSuppressed(oom)
            Fatals.fatalIn(a).assert().isSameAs(oom)

            class FreshCause : RuntimeException("fresh") {
                override val cause: Throwable
                    get() = FreshCause()
            }
            Fatals.fatalIn(FreshCause()).assert().isNull()
        }
    }

    @Test
    fun `fatalIn does not follow CancellationException to a non-cancellation cause, but checks suppressed fatals`() {
        val parentOom = OutOfMemoryError("parent-oom")
        Fatals.fatalIn(CancellationException("parent", parentOom)).assert().isNull()
        Fatals.fatalIn(RuntimeException("wrapped", CancellationException("parent", parentOom))).assert().isNull()

        val ownOom = OutOfMemoryError("own-cleanup-oom")
        val cancelWithSuppressed = CancellationException("cancelled").apply { addSuppressed(ownOom) }
        Fatals.fatalIn(cancelWithSuppressed).assert().isSameAs(ownOom)

        val innerCancel = CancellationException("inner").apply { addSuppressed(ownOom) }
        val nestedCancel = CancellationException("outer", innerCancel)
        Fatals.fatalIn(nestedCancel).assert().isSameAs(ownOom)
    }
}
