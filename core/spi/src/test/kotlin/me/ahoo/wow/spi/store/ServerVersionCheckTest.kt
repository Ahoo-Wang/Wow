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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
    fun `probe should answer what was read and tell nothing`() {
        ServerVersionCheck.probe("main", observer, failures::add) { "17.0" }.assert().isEqualTo("17.0")
        // A server that names no version did answer: null says that the read failed.
        ServerVersionCheck.probe("main", observer, failures::add) { null }.assert().isEqualTo("")
        seen.assert().isEmpty()
        failures.assert().isEmpty()
    }

    @Test
    fun `probe should tell a failed read by its class alone and answer null`() {
        val failure = IOException("secret-host:5432")
        ServerVersionCheck.probe("main", observer, failures::add) { throw failure }.assert().isNull()
        seen.assert().containsExactly(serverVersionFailed("java.io.IOException"))
        seen.single().toString().assert().doesNotContain("secret-host")
        failures.assert().containsExactly(failure)
    }

    @Test
    fun `probe should let an error fatal to the JVM pass, untold`() {
        val fatal = OutOfMemoryError("no heap")
        assertThrows<OutOfMemoryError> {
            ServerVersionCheck.probe("main", observer, failures::add) { throw IOException("read", fatal) }
        }.assert().isSameAs(fatal)
        seen.assert().isEmpty()
        failures.assert().isEmpty()
    }

    @Test
    fun `the probes should tell only their backend when no observer is given`(): Unit = runBlocking {
        ServerVersionCheck.probe("main", onFailure = failures::add) { throw IOException("read") }.assert().isNull()
        ServerVersionCheck.probeSuspend("main", onFailure = failures::add) { throw IOException("read") }
            .assert().isNull()
        failures.map { it.javaClass.name }.assert().containsExactly("java.io.IOException", "java.io.IOException")
    }

    @Test
    fun `probeSuspend should answer what was read, with and without a timeout`(): Unit = runBlocking {
        suspending { "9.5.0" }.assert().isEqualTo("9.5.0")
        ServerVersionCheck.probeSuspend("main", observer, timeout = 10.seconds, onFailure = failures::add) { "9.5.0" }
            .assert().isEqualTo("9.5.0")
        suspending { null }.assert().isEqualTo("")
        seen.assert().isEmpty()
        failures.assert().isEmpty()
    }

    @Test
    fun `probeSuspend should tell a failed read by its class alone and answer null`(): Unit = runBlocking {
        suspending { throw IOException("secret-host:9200") }.assert().isNull()
        seen.assert().containsExactly(serverVersionFailed("java.io.IOException"))
        failures.single().assert().isInstanceOf(IOException::class.java)
    }

    @Test
    fun `probeSuspend should tell a read that ran out of its time to onTimeout, and to onFailure without one`(): Unit =
        runBlocking {
            val timeouts = mutableListOf<TimeoutCancellationException>()
            ServerVersionCheck.probeSuspend(
                "main",
                observer,
                timeout = 20.milliseconds,
                onFailure = failures::add,
                onTimeout = timeouts::add,
            ) { awaitCancellation() }.assert().isNull()
            timeouts.size.assert().isEqualTo(1)
            failures.assert().isEmpty()

            ServerVersionCheck.probeSuspend(
                "main",
                observer,
                timeout = 20.milliseconds,
                onFailure = failures::add,
            ) { awaitCancellation() }.assert().isNull()
            failures.single().assert().isInstanceOf(TimeoutCancellationException::class.java)

            val timedOut = serverVersionFailed(TimeoutCancellationException::class.java.name)
            seen.assert().containsExactly(timedOut, timedOut)
        }

    @Test
    fun `probeSuspend should let a cancellation pass, untold`() {
        assertThrows<CancellationException> {
            runBlocking { suspending { throw CancellationException("shutdown") } }
        }.message.assert().isEqualTo("shutdown")
        seen.assert().isEmpty()
        failures.assert().isEmpty()
    }

    @Test
    fun `probeSuspend should let its caller's own timeout pass, untold`() {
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
    fun `probeSuspend should let an error fatal to the JVM pass, untold`() {
        val fatal = OutOfMemoryError("no heap")
        assertThrows<OutOfMemoryError> {
            runBlocking { suspending { throw IOException("read", fatal) } }
        }.message.assert().isEqualTo("no heap")
        seen.assert().isEmpty()
        failures.assert().isEmpty()
    }

    private suspend fun suspending(read: suspend () -> String?): String? =
        ServerVersionCheck.probeSuspend("main", observer, onFailure = failures::add, read = read)

    private fun serverVersionFailed(error: String): NodeStepFailed =
        NodeStepFailed(NodeStepFailed.Step.SERVER_VERSION, "main", error)
}
