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

package me.ahoo.wow.example.eshop.e2e.soak

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

/** How long a command's processes have to stop once asked at its bound, before they are killed. */
private const val END_GRACE_MILLIS = 1_000L

/**
 * Runs [command] and gives back its standard output, or null when it fails or does not answer within
 * [timeoutSeconds] (#9119). The bound is taken before the command starts and holds the whole of it: its output read to
 * the end, and its exit. A command that has not answered by then is ended, and so is the reader of its output. Ended
 * means the process and every process below it at that moment, each by its handle and never by name: first asked to
 * stop (`docker run`'s client passes that on to its container), then killed [END_GRACE_MILLIS] later if still there.
 * A process whose parent had already exited is no longer below the command, so it is not ended, though the answer still
 * comes by the bound. Its standard error is discarded, so it never fills a pipe and holds the command.
 *
 * Keep it textually parallel with its copies (#9119): the load generator's (`test/benchmarks/load`), the benchmark
 * server's (`test/benchmarks/server`, `raw`) and the soak's (`examples/eshop/e2e`, `soakTest`), each in `Execute.kt`.
 * No module is shared by the three without a new dependency.
 */
fun execute(vararg command: String, timeoutSeconds: Long = 30): String? {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
    val process = try {
        ProcessBuilder(*command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    } catch (_: IOException) {
        return null
    }
    val output = CompletableFuture<String>()
    return try {
        // Read from the start, so a command that writes more than a pipe holds is never held by its own output.
        thread(name = "execute-${process.pid()}", isDaemon = true) {
            try {
                output.complete(process.inputStream.readAllBytes().decodeToString())
            } catch (failure: IOException) {
                output.completeExceptionally(failure)
            }
        }
        val exited = process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        // A child of the command can hold its output after the command exited: the output's end is bounded too.
        val text = if (exited) {
            output.get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        } else {
            null
        }
        text?.takeIf { process.exitValue() == 0 }
    } catch (_: TimeoutException) {
        null
    } catch (_: ExecutionException) {
        null
    } finally {
        if (process.isAlive || !output.isDone) end(process)
    }
}

/** Ends [process] and every process below it now: asked to stop, then killed [END_GRACE_MILLIS] later if still there. */
private fun end(process: Process) {
    // Taken before any of them stops: a child whose parent exited is no longer below the command.
    val tree = process.descendants().toList() + process.toHandle()
    tree.forEach { it.destroy() }
    val grace = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(END_GRACE_MILLIS)
    tree.forEach { handle ->
        try {
            handle.onExit().get((grace - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            handle.destroyForcibly()
        } catch (_: InterruptedException) {
            // Interrupted in the grace: what is left is killed now, and the interrupt kept for the caller.
            Thread.currentThread().interrupt()
            handle.destroyForcibly()
        }
    }
}
