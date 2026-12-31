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

package me.ahoo.wow.spi.store

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.store.ServerVersionCheck.Parsed
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A server's version is read for advice: a failed read is told by its class and answers null, never thrown (#11565). */
class ServerVersionCheckTest {
    private val seen = mutableListOf<ObservedEvent>()
    private val observer = object : Observer {
        override fun observed(event: ObservedEvent) {
            seen += event
        }
    }
    private val failures = mutableListOf<Exception>()

    @Test
    fun `parse should read the major and minor numbers a version begins with`() {
        ServerVersionCheck.parse("8.0.4").assert().isEqualTo(Parsed(8, 0))
        ServerVersionCheck.parse(" 25.3.14.14\n").assert().isEqualTo(Parsed(25, 3))
        ServerVersionCheck.parse("9.5.0-SNAPSHOT").assert().isEqualTo(Parsed(9, 5))
        ServerVersionCheck.parse("24.8.1.1-alpine").assert().isEqualTo(Parsed(24, 8))
        ServerVersionCheck.parse("2.7-IV2").assert().isEqualTo(Parsed(2, 7))
        ServerVersionCheck.parse("10.0").assert().isEqualTo(Parsed(10, 0))
    }

    @Test
    fun `parse should not recognize a text without both numbers, nor a number too large`() {
        listOf(null, "", "   ", "unknown", "9", "v9.5", "99999999999999999999.0", "7.99999999999999999999")
            .forEach { raw -> ServerVersionCheck.parse(raw).assert().describedAs("$raw").isNull() }
    }

    @Test
    fun `parse should take the minor number for 0 where the pattern lets it be left out`() {
        val pattern = Regex("^(\\d+)(?:\\.(\\d+))?")
        ServerVersionCheck.parse("15", pattern).assert().isEqualTo(Parsed(15, 0))
        ServerVersionCheck.parse("18beta1", pattern).assert().isEqualTo(Parsed(18, 0))
        ServerVersionCheck.parse("9.6.24", pattern).assert().isEqualTo(Parsed(9, 6))
        ServerVersionCheck.parse("12.99999999999999999999", pattern).assert().isNull()
    }

    @Test
    fun `isSupported should compare the major number, then the minor`() {
        val minimum = Parsed(25, 3)
        listOf(Parsed(25, 3), Parsed(25, 4), Parsed(26, 0)).forEach { version ->
            ServerVersionCheck.isSupported(version, minimum).assert().describedAs("$version").isTrue()
        }
        listOf(Parsed(25, 2), Parsed(24, 12)).forEach { version ->
            ServerVersionCheck.isSupported(version, minimum).assert().describedAs("$version").isFalse()
        }
    }

    @Test
    fun `check should answer the version only when it is below the minimum`() {
        val events = checked {
            check("9.4.2-SNAPSHOT ").assert().isEqualTo("9.4.2-SNAPSHOT")
            check("9.5.0").assert().isNull()
            check("unknown").assert().isNull()
            check(null).assert().isNull()
        }
        events.map { it.level }.toSet().assert().containsExactly(Level.DEBUG)
        events.map { it.formattedMessage }.assert().containsExactly(
            "the server reports supported version 9.5.0.",
            "Unrecognized version [unknown] of the server.",
            "Unrecognized version [] of the server.",
        )
        seen.assert().isEmpty()
    }

    @Test
    fun `check should log a failed read without its message and answer null`() {
        val events = checked { check { throw IOException("secret-host:9200") }.assert().isNull() }
        val event = events.single()
        event.formattedMessage.assert().isEqualTo("Unable to probe the version of the server.")
        event.throwableProxy.message.assert().doesNotContain("secret-host")
        seen.assert().containsExactly(serverVersionFailed("java.io.IOException"))
    }

    @Test
    fun `probe should answer what was read and tell nothing`() {
        blocking { "17.0" }.assert().isEqualTo("17.0")
        // A server that names no version did answer: null says that the read failed.
        blocking { null }.assert().isEqualTo("")
        seen.assert().isEmpty()
        failures.assert().isEmpty()
    }

    @Test
    fun `probe should tell a failed read by its class alone and answer null`() {
        val failure = IOException("secret-host:5432")
        blocking { throw failure }.assert().isNull()
        seen.assert().containsExactly(serverVersionFailed("java.io.IOException"))
        seen.single().toString().assert().doesNotContain("secret-host")
        failures.assert().containsExactly(failure)
    }

    @Test
    fun `probe should let an error fatal to the JVM pass, untold`() {
        val fatal = OutOfMemoryError("no heap")
        assertThrows<OutOfMemoryError> { blocking { throw IOException("read", fatal) } }.assert().isSameAs(fatal)
        seen.assert().isEmpty()
        failures.assert().isEmpty()
    }

    @Test
    fun `probe should tell only its backend when no observer is given`() {
        ServerVersionCheck.probe("main", onFailure = { failures += it }) { throw IOException("read") }.assert().isNull()
        failures.single().assert().isInstanceOf(IOException::class.java)
    }

    @Test
    fun `a suspending probe should answer what was read, with and without a timeout`(): Unit = runBlocking {
        suspending { "9.5.0" }.assert().isEqualTo("9.5.0")
        suspending { withTimeout(10.seconds) { "9.5.0" } }.assert().isEqualTo("9.5.0")
        suspending { null }.assert().isEqualTo("")
        seen.assert().isEmpty()
        failures.assert().isEmpty()
    }

    @Test
    fun `a suspending probe should tell a failed read by its class alone and answer null`(): Unit = runBlocking {
        suspending { throw IOException("secret-host:9200") }.assert().isNull()
        seen.assert().containsExactly(serverVersionFailed("java.io.IOException"))
        failures.single().assert().isInstanceOf(IOException::class.java)
    }

    @Test
    fun `a suspending probe should tell a read that ran out of its time`(): Unit = runBlocking {
        suspending { withTimeout(20.milliseconds) { awaitCancellation() } }.assert().isNull()
        failures.single().assert().isInstanceOf(TimeoutCancellationException::class.java)
        seen.assert().containsExactly(serverVersionFailed(TimeoutCancellationException::class.java.name))
    }

    @Test
    fun `a suspending probe should let a cancellation pass, untold`() {
        assertThrows<CancellationException> {
            runBlocking { suspending { throw CancellationException("shutdown") } }
        }.message.assert().isEqualTo("shutdown")
        seen.assert().isEmpty()
        failures.assert().isEmpty()
    }

    @Test
    fun `a suspending probe should let its caller's own timeout pass, untold`() {
        var answered = false
        assertThrows<TimeoutCancellationException> {
            runBlocking {
                withTimeout(20.milliseconds) {
                    suspending { awaitCancellation() }
                    answered = true
                }
            }
        }
        answered.assert().isFalse()
        seen.assert().isEmpty()
        failures.assert().isEmpty()
    }

    @Test
    fun `a suspending probe should let an error fatal to the JVM pass, untold`() {
        val fatal = OutOfMemoryError("no heap")
        assertThrows<OutOfMemoryError> {
            runBlocking { suspending { throw IOException("read", fatal) } }
        }.message.assert().isEqualTo("no heap")
        seen.assert().isEmpty()
        failures.assert().isEmpty()
    }

    /** The probe as a backend that blocks makes it. */
    private fun blocking(read: () -> String?): String? =
        ServerVersionCheck.probe("main", observer, onFailure = { failures += it }, read = read)

    /** The probe as a backend that suspends makes it. */
    private suspend fun suspending(read: suspend () -> String?): String? = ServerVersionCheck.probe(
        "main",
        observer,
        ensureActive = { currentCoroutineContext().ensureActive() },
        onFailure = { failures += it },
    ) { read() }

    private val logger = LoggerFactory.getLogger("me.ahoo.wow.spi.store.test-backend") as Logger

    private fun check(raw: String?): String? = check { raw }

    private fun check(read: () -> String?): String? = ServerVersionCheck.check(
        "the server",
        "main",
        observer,
        minimum = "9.5",
        debug = { msg, err -> if (err != null) logger.debug(msg, err.redacted()) else logger.debug(msg) },
        read = read,
    )

    /** What [block] logged, whatever the level the tests run at. */
    private fun checked(block: () -> Unit): List<ILoggingEvent> {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.toList()
    }

    private fun serverVersionFailed(error: String): NodeStepFailed =
        NodeStepFailed(NodeStepFailed.Step.SERVER_VERSION, "main", error)
}
