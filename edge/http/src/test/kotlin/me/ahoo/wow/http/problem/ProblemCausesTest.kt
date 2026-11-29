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

package me.ahoo.wow.http.problem

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import org.springframework.core.io.buffer.DataBufferLimitException
import java.time.Duration

/**
 * Building a problem walks the failure's causes, and a chain may loop (`initCause` allows A caused by B caused by A):
 * the walk ends, and the problem is answered (#7316). Each build is held with a timeout on the test's side only, so a
 * walk that does not end fails the test instead of hanging the suite.
 */
class ProblemCausesTest {
    private val bound: Duration = Duration.ofSeconds(10)

    private fun <T> within(build: () -> T): T = assertTimeoutPreemptively(bound, ThrowingSupplier { build() })

    /** [first] caused by [second] caused by [first]. */
    private fun loop(first: Throwable, second: Throwable): Throwable = first.also {
        it.initCause(second)
        second.initCause(it)
    }

    @Test
    fun `a failure whose causes loop with no known one among them should be answered a 500`() {
        val failure = loop(IllegalStateException("a"), IllegalArgumentException("b"))
        val problem = within { Problem.ofFailure(failure) }
        problem.status.assert().isEqualTo(500)
        within { tooLargeProblem(failure) }.assert().isNull()
    }

    @Test
    fun `a known failure inside a loop of causes should still be answered as itself`() {
        val second = IllegalStateException("b")
        val unavailable = StorageUnavailableException("The store is unavailable.", second)
        second.initCause(unavailable)
        val problem = within { Problem.ofFailure(IllegalStateException("a", second)) }
        problem.status.assert().isEqualTo(503)
        problem.code.assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)

        val tooLarge = loop(DataBufferLimitException("Exceeded limit on max bytes to buffer"), IllegalStateException())
        within { Problem.ofFailure(RuntimeException(tooLarge)) }.status.assert()
            .isEqualTo(413)
    }

    @Test
    fun `a chain should be walked each failure once and at most sixteen deep`() {
        val a = IllegalStateException("a")
        val b = IllegalStateException("b")
        val c = IllegalStateException("c")
        a.initCause(b)
        b.initCause(c)
        c.initCause(a)
        causesOf(a).toList().assert().containsExactly(a, b, c)
        val deep = (1..40).fold<Int, Throwable>(IllegalStateException("root")) { cause, n ->
            IllegalStateException("$n", cause)
        }
        causesOf(deep).count().assert().isEqualTo(16)
    }
}
