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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** A warning that repeats is due at once, then once an interval, with the count held back in between. */
class RepeatedWarningsTest {
    private val time = TestTimeSource()
    private val warnings = RepeatedWarnings(1.minutes, time)

    @Test
    fun `the first warning of a key is due with none held back`() {
        warnings.due("a").assert().isEqualTo(0L)
    }

    @Test
    fun `warnings inside the interval are not due and are counted`() {
        warnings.due("a")
        time += 30.seconds
        warnings.due("a").assert().isNull()
        time += 29.seconds
        warnings.due("a").assert().isNull()
        time += 1.seconds
        warnings.due("a").assert().isEqualTo(2L)
    }

    @Test
    fun `a due warning resets the count and starts the next interval`() {
        warnings.due("a")
        warnings.due("a")
        time += 1.minutes
        warnings.due("a").assert().isEqualTo(1L)
        warnings.due("a").assert().isNull()
        time += 1.minutes
        warnings.due("a").assert().isEqualTo(1L)
        time += 1.minutes
        warnings.due("a").assert().isEqualTo(0L)
    }

    @Test
    fun `keys are independent`() {
        warnings.due("a")
        warnings.due("a").assert().isNull()
        warnings.due("b").assert().isEqualTo(0L)
        time += 1.minutes
        warnings.due("b").assert().isEqualTo(0L)
        warnings.due("a").assert().isEqualTo(1L)
    }

    @Test
    fun `concurrent callers lose no count and get one line an interval`() {
        val callers = 8
        val each = 1_000
        val lines = AtomicLong()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(callers)
        try {
            repeat(callers) {
                pool.execute {
                    start.await()
                    repeat(each) { warnings.due("a")?.let { lines.incrementAndGet() } }
                }
            }
            start.countDown()
            pool.shutdown()
            pool.awaitTermination(1, TimeUnit.MINUTES).assert().isTrue()
        } finally {
            pool.shutdownNow()
        }
        lines.get().assert().isEqualTo(1L)
        time += 1.minutes
        warnings.due("a").assert().isEqualTo((callers * each - 1).toLong())
    }
}
