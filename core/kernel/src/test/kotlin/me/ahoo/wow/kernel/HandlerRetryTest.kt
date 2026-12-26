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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.spi.subscription.FailureClass
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A handler's own in-process retry budget, from its `@Retry` and its processor's. */
class HandlerRetryTest {
    @Test
    fun `an annotation that gives nothing is no budget`() {
        HandlerRetry.of().assert().isNull()
        HandlerRetry.of(maxAttempts = 0, timeout = " ").assert().isNull()
        HandlerRetry.NONE.isEmpty.assert().isTrue()
        HandlerRetry(maxAttempts = 1).isEmpty.assert().isFalse()
        HandlerRetry.of(multiplier = 1.5).assert().isEqualTo(HandlerRetry(multiplier = 1.5))
    }

    @Test
    fun `a timeout of zero asks for none, as the configuration's 0 does`() {
        listOf("0", "0s", "0ms", " 0 ", "PT0S").forEach { zero ->
            HandlerRetry.of(timeout = zero)!!.timeout.assert().describedAs(zero).isEqualTo(Duration.INFINITE)
        }
        HandlerRetry.of(timeout = "Infinity")!!.timeout.assert().isEqualTo(Duration.INFINITE)
        HandlerRetry.of(timeout = "10s")!!.timeout.assert().isEqualTo(10.seconds)
        // None given is no setting at all: the timeout of the budget below holds.
        HandlerRetry.of(timeout = "").assert().isNull()
        HandlerRetry.of(timeout = "0")!!.over(HandlerRetry(timeout = 1.seconds)).timeout.assert()
            .isEqualTo(Duration.INFINITE)
    }

    @Test
    fun `the settings not given come from the budget below`() {
        val base = HandlerRetry(maxAttempts = 4, multiplier = 3.0, timeout = 1.seconds, maxInPlace = 10.seconds)
        HandlerRetry(timeout = 5.seconds).over(base).assert()
            .isEqualTo(HandlerRetry(maxAttempts = 4, multiplier = 3.0, timeout = 5.seconds, maxInPlace = 10.seconds))
        HandlerRetry(maxInPlace = 20.seconds).over(base).assert()
            .isEqualTo(HandlerRetry(maxAttempts = 4, multiplier = 3.0, timeout = 1.seconds, maxInPlace = 20.seconds))
        HandlerRetry(timeout = 5.seconds).over(null).assert().isEqualTo(HandlerRetry(timeout = 5.seconds))
    }

    @Test
    fun `an invalid setting is refused`() {
        assertThrows<IllegalArgumentException> { HandlerRetry.of(timeout = "soon") }
            .message.assert().contains("timeout").contains("soon")
        assertThrownBy<IllegalArgumentException> { HandlerRetry.of(maxAttempts = -1) }
        assertThrownBy<IllegalArgumentException> { HandlerRetry.of(multiplier = 0.5) }
            .hasMessageContaining("@Retry(multiplier)")
        assertThrownBy<IllegalArgumentException> { HandlerRetry(maxAttempts = 0) }
        assertThrownBy<IllegalArgumentException> { HandlerRetry(initialBackoff = (-1).seconds) }
        assertThrownBy<IllegalArgumentException> { HandlerRetry(maxBackoff = (-1).seconds) }
        assertThrownBy<IllegalArgumentException> { HandlerRetry(multiplier = 0.5) }
        assertThrownBy<IllegalArgumentException> { HandlerRetry(timeout = 0.seconds) }
        assertThrownBy<IllegalArgumentException> { HandlerRetry(maxInPlace = 0.seconds) }
        assertThrownBy<IllegalArgumentException> { HandlerRetry(maxInPlace = (-1).seconds) }
        HandlerRetry(maxInPlace = Duration.INFINITE).isEmpty.assert().isFalse()
    }

    @Test
    fun `a binding carries its handler's budget`() {
        val retry = HandlerRetry(maxAttempts = 2)
        ProcessorBinding.project<Any>("View", "onEvent", null, retry = retry) { _, _ -> }.retry.assert()
            .isEqualTo(retry)
        ProcessorBinding.react<Any>("Mail", "send", null, retry = retry) { _, _ -> }.retry.assert().isEqualTo(retry)
        ProcessorBinding.saga<Any>("Saga", "derive", null, retry = retry) { _, _ -> emptyList() }.retry.assert()
            .isEqualTo(retry)
        ProcessorBinding.project<Any>("View", "other", null) { _, _ -> }.retry.assert().isNull()
    }

    // A processor's `@Retry(unrecoverable = [IllegalArgumentException], recoverable = [NumberFormatException])`, and a
    // handler's own `@Retry(recoverable = [IllegalStateException])`, as the generated binding gives them.
    private val processor = checkNotNull(
        HandlerRetry.of(
            0,
            "",
            "",
            "",
            listOf(NumberFormatException::class.java),
            listOf(IllegalArgumentException::class.java),
        ),
    )
    private val own = checkNotNull(
        HandlerRetry.of(0, "", "", "", listOf(IllegalStateException::class.java), emptyList())
    )

    private fun classifying(name: String): HandlerRetry = if (name == "own") own.over(processor) else processor

    @Test
    fun `the exception classes a handler classifies replace its processor's, list by list`() {
        classifying("inherited").assert().isEqualTo(
            HandlerRetry(
                recoverable = listOf(NumberFormatException::class.java),
                unrecoverable = listOf(IllegalArgumentException::class.java),
            ),
        )
        classifying("own").assert().isEqualTo(
            HandlerRetry(
                recoverable = listOf(IllegalStateException::class.java),
                unrecoverable = listOf(IllegalArgumentException::class.java),
            ),
        )
        HandlerRetry.of(0, "", "", "", emptyList(), emptyList()).assert().isNull()
        assertThrows<IllegalArgumentException> { HandlerRetry(recoverable = emptyList()) }
        assertThrows<IllegalArgumentException> { HandlerRetry(unrecoverable = emptyList()) }
    }

    @Test
    fun `the nearer listed class decides, the recoverable one on a tie`() {
        val retry = classifying("inherited")
        // NumberFormatException extends IllegalArgumentException: its own class is nearer.
        retry.classify(NumberFormatException("x")).assert().isEqualTo(FailureClass.RECOVERABLE)
        retry.classify(IllegalArgumentException("x")).assert().isEqualTo(FailureClass.UNRECOVERABLE)
        retry.classify(IllegalStateException("x")).assert().isNull()
        HandlerRetry(
            recoverable = listOf(RuntimeException::class.java),
            unrecoverable = listOf(RuntimeException::class.java),
        ).classify(IllegalStateException("x")).assert().isEqualTo(FailureClass.RECOVERABLE)
        HandlerRetry(maxAttempts = 2).classify(IllegalStateException("x")).assert().isNull()
    }

    @Test
    fun `a systemic class should pause the partition, the nearer list deciding, then recoverable, then systemic`() {
        val retry = HandlerRetry(
            recoverable = listOf(IllegalStateException::class.java),
            unrecoverable = listOf(IllegalArgumentException::class.java),
            systemic = listOf(java.io.UncheckedIOException::class.java, NumberFormatException::class.java),
        )
        retry.classify(
            java.io.UncheckedIOException(java.io.IOException("down"))
        ).assert().isEqualTo(FailureClass.SYSTEMIC)
        // NumberFormatException extends IllegalArgumentException: its own class, systemic, is nearer.
        retry.classify(NumberFormatException("x")).assert().isEqualTo(FailureClass.SYSTEMIC)
        retry.classify(IllegalArgumentException("x")).assert().isEqualTo(FailureClass.UNRECOVERABLE)
        // On a tie, recoverable before systemic, systemic before unrecoverable.
        HandlerRetry(
            recoverable = listOf(RuntimeException::class.java),
            systemic = listOf(RuntimeException::class.java),
        ).classify(IllegalStateException("x")).assert().isEqualTo(FailureClass.RECOVERABLE)
        HandlerRetry(
            systemic = listOf(RuntimeException::class.java),
            unrecoverable = listOf(RuntimeException::class.java),
        ).classify(IllegalStateException("x")).assert().isEqualTo(FailureClass.SYSTEMIC)
        // A handler's own list replaces its processor's.
        HandlerRetry(systemic = listOf(IllegalStateException::class.java))
            .over(HandlerRetry(systemic = listOf(IllegalArgumentException::class.java))).systemic
            .assert().containsExactly(IllegalStateException::class.java)
        assertThrows<IllegalArgumentException> { HandlerRetry(systemic = emptyList()) }
        HandlerRetry.of(0, "", "", "", emptyList(), emptyList(), systemic = listOf(IllegalStateException::class.java))
            .assert().isEqualTo(HandlerRetry(systemic = listOf(IllegalStateException::class.java)))
    }
}
