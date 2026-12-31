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
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicLong

/** The most errors, mismatches or differences a command prints. */
internal const val MAX_PRINTED = 20
internal const val NANOS_PER_SECOND = 1_000_000_000L

/** The characters of an error a run counts it by. */
private const val ERROR_KEY = 120

/**
 * Runs [task] for each of [range], at most [limit] at once, and gives back how many threw, an exception or an error
 * alike: once all are submitted, each of those is told to [onFailure] and printed, in the order of [range], and stops
 * no other. A task's own thread keeps what it threw in its future, which is read here for each.
 */
internal fun parallel(
    range: Iterable<Int>,
    limit: Int,
    onFailure: (Throwable) -> Unit = {},
    task: (Int) -> Unit,
): Long {
    val permits = Semaphore(limit)
    var failures = 0L
    Executors.newVirtualThreadPerTaskExecutor().use { executor ->
        val running = range.map { index ->
            permits.acquire()
            index to executor.submit {
                try {
                    task(index)
                } finally {
                    permits.release()
                }
            }
        }
        running.forEach { (index, done) ->
            try {
                done.get()
            } catch (failed: ExecutionException) {
                val failure = failed.cause ?: failed
                failures++
                System.err.println("task $index failed: $failure")
                onFailure(failure)
            }
        }
    }
    return failures
}

/**
 * The commands a run sent, applied and failed, and how fast. A run of one worker, which has no other to lose a race to,
 * sets `allowConflicts` to false.
 */
internal class Stats(private val allowConflicts: Boolean = true) {
    val sent = AtomicLong()
    val failed = AtomicLong()

    /** Those of the failed that are no lost race ([Outcome.conflict]) this run allows: the host or the driver is at fault. */
    val unexpected = AtomicLong()

    /** The tags commands applied: one 9.x stream each. */
    val tags = AtomicLong()
    private val errors = ConcurrentHashMap<String, AtomicLong>()
    private val started = System.nanoTime()

    fun count(outcome: Outcome) {
        sent.incrementAndGet()
        if (!outcome.ok) fail(outcome.error.orEmpty(), expected = allowConflicts && outcome.conflict)
    }

    /**
     * Counts [outcome], of a command on an aggregate at version [before], and gives back the version it took it to. An
     * applied one whose answer names none above [before], or names another aggregate than the [target] it was sent to,
     * confirms nothing: it is counted as failed and unexpected.
     */
    fun countVersioned(outcome: Outcome, before: Int, target: String? = null): Int? {
        count(outcome)
        if (outcome.ok && target != null && outcome.namesOther(target)) {
            fail("wrong-id ${outcome.id} for $target", expected = false)
            return null
        }
        val version = outcome.versionAfter(before)
        if (outcome.ok && version == null) fail("unversioned ${outcome.version} after $before", expected = false)
        return version
    }

    /** Counts as unexpected what [count] already counted as failed, for what the run showed of it since: [error]. */
    fun countUnexpected(error: String) {
        unexpected.incrementAndGet()
        countError(error)
    }

    /** Counts [failure], what a worker threw ([parallel]), as failed and unexpected. */
    fun countFailure(failure: Throwable) {
        sent.incrementAndGet()
        fail(failure.toString(), expected = false)
    }

    private fun fail(error: String, expected: Boolean) {
        failed.incrementAndGet()
        if (expected) countError(error) else countUnexpected(error)
    }

    private fun countError(error: String) {
        errors.computeIfAbsent(error.take(ERROR_KEY)) { AtomicLong() }.incrementAndGet()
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
