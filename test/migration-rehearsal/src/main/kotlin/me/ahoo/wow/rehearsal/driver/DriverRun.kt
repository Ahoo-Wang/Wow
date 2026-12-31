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

package me.ahoo.wow.rehearsal.driver

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong

/** The most errors, mismatches or differences a command prints. */
internal const val MAX_PRINTED = 20
internal const val NANOS_PER_SECOND = 1_000_000_000L

/** The characters of an error a run counts it by. */
private const val ERROR_KEY = 120

/**
 * Runs [task] for each of [range], at most [limit] at once, and gives back how many threw: each of those is told to
 * [onFailure] and printed, and stops no other.
 */
internal fun parallel(
    range: Iterable<Int>,
    limit: Int,
    onFailure: (Exception) -> Unit = {},
    task: (Int) -> Unit,
): Long {
    val permits = Semaphore(limit)
    val failures = AtomicLong()
    Executors.newVirtualThreadPerTaskExecutor().use { executor ->
        range.forEach { index ->
            permits.acquire()
            executor.submit {
                try {
                    task(index)
                } catch (failure: Exception) {
                    failures.incrementAndGet()
                    onFailure(failure)
                    System.err.println("task $index failed: $failure")
                } finally {
                    permits.release()
                }
            }
        }
    }
    return failures.get()
}

/** The commands a run sent, applied and failed, and how fast. */
internal class Stats {
    val sent = AtomicLong()
    val failed = AtomicLong()

    /** The tags commands applied: one 9.x stream each. */
    val tags = AtomicLong()
    private val errors = ConcurrentHashMap<String, AtomicLong>()
    private val started = System.nanoTime()

    fun count(outcome: Outcome) {
        sent.incrementAndGet()
        if (!outcome.ok) {
            failed.incrementAndGet()
            errors.computeIfAbsent(outcome.error.orEmpty().take(ERROR_KEY)) { AtomicLong() }.incrementAndGet()
        }
    }

    fun countFailure(failure: Exception) {
        sent.incrementAndGet()
        failed.incrementAndGet()
        errors.computeIfAbsent(failure.toString().take(ERROR_KEY)) { AtomicLong() }.incrementAndGet()
    }

    fun json(command: String, extra: String): String {
        val seconds = (System.nanoTime() - started).toDouble() / NANOS_PER_SECOND
        val errorList = errors.entries.sortedByDescending { it.value.get() }.take(MAX_PRINTED)
            .joinToString(",") { (error, count) ->
                val sanitized = error.replace("\\", "\\\\").replace("\"", "'").replace('\n', ' ').replace('\r', ' ')
                "\"$sanitized\":${count.get()}"
            }
        return """{"command":"$command",$extra,"commands":${sent.get()},"failed":${failed.get()},""" +
            """"seconds":${"%.1f".format(Locale.ROOT, seconds)},""" +
            """"perSecond":${"%.0f".format(Locale.ROOT, sent.get() / seconds)},"errors":{$errorList}}"""
    }
}
