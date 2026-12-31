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

package me.ahoo.wow.benchmark.load

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * [execute]'s bound holds the whole of a command (#9119). Each row has a short bound of its own, and no row leaves a
 * process it started running: the processes below this JVM are the same after it as before, and a process no longer
 * below it (the orphan's row) the row ends itself, by its pid. Keep it textually parallel with its copy, beside the
 * soak's copy of [execute].
 */
@Suppress("FunctionNaming") // detekt names test functions so only under src/test; its soak copy is under src/soakTest.
class ExecuteTest {
    @TempDir
    lateinit var directory: File

    private lateinit var before: Set<Long>

    @BeforeEach
    fun processesBefore() {
        before = below()
    }

    @AfterEach
    fun noProcessOfTheRowOutlivesIt() {
        settled { below() - before }.assert().isEmpty()
    }

    @Test
    fun `a command that answers within its bound is answered its output`() {
        execute("sh", "-c", "echo ok").assert().isEqualTo("ok\n")
    }

    @Test
    fun `a command that fails, or cannot start, is answered null`() {
        execute("sh", "-c", "echo partial; exit 3").assert().isNull()
        execute("/no/such/command-9119").assert().isNull()
    }

    @Test
    fun `a command that answers after its bound is not taken`() {
        execute("sh", "-c", "sleep 2; echo late", timeoutSeconds = 1).assert().isNull()
    }

    @Test
    fun `a command that sleeps past its bound holding its output is answered null at the bound`() {
        val (output, seconds) = timed { execute("sh", "-c", "sleep 30; echo alive", timeoutSeconds = 1) }
        output.assert().isNull()
        seconds.assert().isLessThan(LATEST_SECONDS)
    }

    @Test
    fun `at the bound the command and every process below it are ended, and so is the reader of its output`() {
        val pids = File(directory, "pids")
        val (output, seconds) = timed {
            execute("sh", "-c", "echo \$\$ > '$pids'; sleep 30 & echo \$! >> '$pids'; wait", timeoutSeconds = 1)
        }
        output.assert().isNull()
        seconds.assert().isLessThan(LATEST_SECONDS)
        val (shell, child) = pids.readLines().map(String::toLong)
        settled { alive(listOf(shell, child)) }.assert().isEmpty()
        settled { Thread.getAllStackTraces().keys.filter { it.name == "execute-$shell" && it.isAlive } }.assert().isEmpty()
    }

    @Test
    fun `a command that does not stop when asked is killed once the grace passed`() {
        val pids = File(directory, "pids")
        val (output, seconds) = timed {
            execute(
                "sh",
                "-c",
                "trap '' TERM; echo \$\$ > '$pids'; sleep 30 & echo \$! >> '$pids'; wait",
                timeoutSeconds = 1,
            )
        }
        output.assert().isNull()
        seconds.assert().isLessThan(LATEST_KILLED_SECONDS)
        settled { alive(pids.readLines().map(String::toLong)) }.assert().isEmpty()
    }

    @Test
    fun `an interrupt in the grace still kills what did not stop, and is kept`() {
        val pids = File(directory, "pids")
        val asked = File(directory, "asked")
        val interrupted = AtomicBoolean()
        val running = thread {
            execute(
                "sh",
                "-c",
                "trap 'echo asked > \"$asked\"' TERM; echo \$\$ > '$pids'; while :; do sleep 0.1; done",
                timeoutSeconds = 1,
            )
            interrupted.set(Thread.currentThread().isInterrupted)
        }
        // The gate: the shell was asked to stop, and stays, so the helper is in its grace.
        settled { listOf(Unit).filterNot { asked.exists() } }.assert().isEmpty()
        running.interrupt()
        running.join(JOIN_MILLIS)
        running.isAlive.assert().isFalse()
        interrupted.get().assert().isTrue()
        settled { alive(pids.readLines().map(String::toLong)) }.assert().isEmpty()
    }

    @Test
    fun `a child that holds the output after the command exited holds nothing past the bound`() {
        val pid = File(directory, "pid")
        try {
            val (output, seconds) = timed {
                execute("sh", "-c", "sleep 30 & echo \$! > '$pid'; echo started", timeoutSeconds = 1)
            }
            // Null at the bound; or, when the JVM read what the shell wrote as it exited and closed the pipe, that answer.
            // Either way the orphan holds nothing past the bound.
            output.assert().isIn(null, "started\n")
            seconds.assert().isLessThan(LATEST_SECONDS)
        } finally {
            // No longer below the command once its shell exited (execute's known limit): the row ends it, by its pid.
            pid.takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull()?.let { orphan ->
                ProcessHandle.of(orphan).ifPresent { it.destroyForcibly() }
            }
        }
    }

    @Test
    fun `a command that writes more than a pipe holds to its output is answered all of it`() {
        val output = execute("sh", "-c", "head -c $FLOOD_BYTES /dev/zero | tr '\\0' x", timeoutSeconds = 5)
        output?.length.assert().isEqualTo(FLOOD_BYTES)
    }

    @Test
    fun `a command that writes more than a pipe holds to its standard error is not held by it`() {
        val output = execute("sh", "-c", "head -c $FLOOD_BYTES /dev/zero >&2; echo done", timeoutSeconds = 5)
        output.assert().isEqualTo("done\n")
    }

    @Test
    fun `executeOutcome distinguishes ok, non-zero exit, start failure, and timeout`() {
        executeOutcome("sh", "-c", "echo ok").assert().isEqualTo(CommandOutcome.Ok("ok\n"))
        executeOutcome("sh", "-c", "exit 3").assert().isEqualTo(CommandOutcome.Failed("exited 3"))
        executeOutcome("/no/such/command-9172").assert().isEqualTo(CommandOutcome.Failed("failed to start"))
        val timedOut = executeOutcome("sh", "-c", "sleep 30", timeoutSeconds = 1)
        timedOut.assert().isEqualTo(CommandOutcome.TimedOut(1))
        (timedOut as CommandOutcome.TimedOut).reason.assert().isEqualTo("did not answer within 1s")
    }

    private fun alive(pids: List<Long>): List<Long> =
        pids.filter { pid -> ProcessHandle.of(pid).map { it.isAlive }.orElse(false) }

    private fun below(): Set<Long> = ProcessHandle.current().descendants().map { it.pid() }.toList().toSet()

    private fun timed(block: () -> String?): Pair<String?, Double> {
        val started = System.nanoTime()
        val output = block()
        return output to (System.nanoTime() - started) / NANOS_PER_SECOND
    }

    /** What [left] gives once it is empty or [SETTLE_MILLIS] passed: a killed process takes a moment to be reaped. */
    private fun <T : Collection<*>> settled(left: () -> T): T {
        val deadline = System.currentTimeMillis() + SETTLE_MILLIS
        var now = left()
        while (now.isNotEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(POLL_MILLIS)
            now = left()
        }
        return now
    }

    companion object {
        // A bound of one second, answered null at it: with the grace, well under the 30 s the command would take.
        private const val LATEST_SECONDS = 2.5

        // ... and of one that stays when asked: the bound, then the grace of a second, then the kill.
        private const val LATEST_KILLED_SECONDS = 3.5
        private const val JOIN_MILLIS = 5_000L
        private const val FLOOD_BYTES = 1_048_576
        private const val SETTLE_MILLIS = 2_000L
        private const val POLL_MILLIS = 20L
        private const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}
