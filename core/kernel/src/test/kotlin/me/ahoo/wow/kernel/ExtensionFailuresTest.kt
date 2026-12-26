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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CancellationException
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.RepeatedWarnings
import me.ahoo.wow.spi.subscription.FailureClassifier
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

/** An extension that throws gives no opinion, and its warning names classes alone, at most once a minute (#7537). */
class ExtensionFailuresTest {
    private val time = TestTimeSource()
    private val extensions = ExtensionFailures("failure classifier", RepeatedWarnings(1.minutes, time))
    private val throwing = FailureClassifier { throw NotImplementedError("secret-value") }

    @Test
    fun `an extension that throws answers null`() {
        lines { extensions.consulted(throwing) { it.classify(RuntimeException()) }.assert().isNull() }
    }

    @Test
    fun `a fatal error in what an extension throws is thrown, a stack overflow in it or a cancelling one is not`() {
        fun consulted(failure: Throwable) =
            extensions.consulted(FailureClassifier { throw failure }) { it.classify(RuntimeException()) }
        val fatal = OutOfMemoryError("heap")
        listOf(
            RuntimeException("wrapped", fatal),
            RuntimeException("outer").apply { addSuppressed(fatal) },
        ).forEach { failure ->
            assertThrows<OutOfMemoryError> { consulted(failure) }.assert().isSameAs(fatal)
        }
        listOf(
            RuntimeException("wrapped", StackOverflowError("nested")),
            CancellationException("stopped").apply { initCause(fatal) },
        ).forEach { failure ->
            consulted(failure).assert().describedAs("$failure").isNull()
        }
    }

    @Test
    fun `the first failure is warned with the classes and the frame that threw, never the message`() {
        val lines = lines { extensions.consulted(throwing) { it.classify(RuntimeException()) } }
        lines.assert().hasSize(1)
        val line = lines.single()
        line.assert().contains(
            "The failure classifier ${throwing.javaClass.name} failed with kotlin.NotImplementedError at "
        )
        line.assert().doesNotContain("secret-value").doesNotContain("more since")
    }

    @Test
    fun `failures within the minute are held back and counted on the next warning`() {
        val lines = lines {
            repeat(3) { extensions.consulted(throwing) { it.classify(RuntimeException()) } }
            time += 1.minutes
            extensions.consulted(throwing) { it.classify(RuntimeException()) }
        }
        lines.assert().hasSize(2)
        lines[1].assert().contains("(2 more since the last warning)")
    }

    @Test
    fun `a failure with no stack trace is warned without a frame`() {
        val bare = NotImplementedError().apply { stackTrace = emptyArray() }
        val lines = lines { extensions.consulted(FailureClassifier { throw bare }) { it.classify(RuntimeException()) } }
        lines.single().assert().contains("failed with kotlin.NotImplementedError; it gives no opinion")
    }

    @Test
    fun `each failure is logged at debug with its redacted stack trace, never the message, held back or not`() {
        val debug = events {
            repeat(3) { extensions.consulted(throwing) { it.classify(RuntimeException()) } }
        }.filter { it.level == Level.DEBUG }
        debug.assert().hasSize(3)
        debug.forEach {
            it.formattedMessage.assert()
                .contains(throwing.javaClass.name, "kotlin.NotImplementedError")
                .doesNotContain("secret-value")
            it.throwableProxy.message.assert().isEqualTo("kotlin.NotImplementedError")
            it.throwableProxy.stackTraceElementProxyArray.assert().isNotEmpty()
        }
    }

    private fun lines(block: () -> Unit): List<String> =
        events(block).filter { it.level == Level.WARN }.map { it.formattedMessage }

    private fun events(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger("me.ahoo.wow.kernel") as Logger
        val level = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
            return appender.list.filter { it.formattedMessage.startsWith("The failure classifier ") }
        } finally {
            logger.detachAppender(appender)
            logger.level = level
        }
    }
}
