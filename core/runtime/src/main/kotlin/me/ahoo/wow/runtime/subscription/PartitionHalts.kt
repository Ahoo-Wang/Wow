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

package me.ahoo.wow.runtime.subscription

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.spi.subscription.CheckpointGroup

/** How a [SubscriptionRuntime] stops reading partitions, each drained and its checkpoints saved by [flush]. */
internal class PartitionHalts(
    /** The group its messages name ([SubscriptionRuntime.shown]). */
    private val shown: () -> CheckpointGroup,
    private val options: SubscriptionOptions,
    private val flush: CheckpointFlush,
) {
    /** [part] taken out of [run], its stop under way until [end] is done with it: [Running.stopping] has [ended]. */
    class Halting(val run: Running, val part: PartitionRun, val ended: CompletableDeferred<Unit>)

    /**
     * Takes [partition] out of [run], for [end] to stop; null, and nothing taken, when it is not read, or [which] does
     * not hold for it. Called under the runtime's lifecycle mutex; [end], outside it.
     */
    fun take(run: Running, partition: Int, which: (PartitionRun) -> Boolean = { true }): Halting? {
        val part = run.partitions[partition]?.takeIf(which) ?: return null
        run.partitions.remove(partition)
        val ended = CompletableDeferred<Unit>()
        run.stopping[partition] = ended
        return Halting(run, part, ended)
    }

    /** Stops the partition taken ([halt]), then lets a start of it that waits go on, whatever the stop came to. */
    suspend fun end(halting: Halting) {
        val (run, part) = halting.run to halting.part
        try {
            halt(listOf(part))
        } finally {
            part.workers.forEach { run.workers.remove(it.subscription.name to part.partition) }
            run.stopping.remove(part.partition, halting.ended)
            halting.ended.complete(Unit)
        }
    }

    /**
     * Stops reading [parts], abandons at once the work not started (the entries queued in the lanes, and what a
     * subscription's handlers wait for that has not started, [SubscriptionStops]), waits within the stop timeout for
     * the handlings running, abandons what is left and saves the checkpoints of what is done, in one call of the store a
     * partition, each tried whatever the others' came to, a save that ends with a cancellation of its own wrapped as an
     * [IllegalStateException]; the first failure is thrown, and the caller's cancellation at once (#9778, #10056).
     *
     * Checkpoints whose crash-life ended are not saved, and that is no failure: the partition's next start, here or on
     * another node, begins at the stored ones, which cover what the store kept.
     */
    @Suppress("TooGenericExceptionCaught") // Kept, and thrown once every partition's save was tried.
    suspend fun halt(parts: List<PartitionRun>) {
        parts.forEach { it.readersJob.cancelAndJoin() }
        val workers = parts.flatMap { it.workers }
        val partitions = parts.mapTo(HashSet()) { it.partition }
        val stops = workers.mapNotNullTo(LinkedHashSet()) { it.subscription.stops }
        workers.forEach { it.abandon() }
        stops.forEach { it.stopping(partitions) }
        awaitRunning(workers)
        parts.forEach { it.lanesJob.cancelAndJoin() }
        workers.forEach { it.abandon() }
        stops.forEach { it.stopped(partitions) }
        var failure: Exception? = null
        for (part in parts) {
            try {
                flush.save(part.workers, ::unsaved)
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                val cause = "Saving checkpoints ended with a cancellation of its own: $cancelled"
                failure = failure ?: IllegalStateException(cause, cancelled)
            } catch (failed: Exception) {
                failure = failure ?: failed
            }
        }
        failure?.let { throw it }
    }

    private fun unsaved(workers: List<SubscriptionWorker>) = logger.info {
        "Partition ${workers.first().partition} of group ${shown().display} stopped without saving its checkpoints: the " +
            "store recovered from a crash since the partition started. Its next start begins at the stored ones."
    }

    /** Waits within the stop timeout for the handlings [workers] run; a wait that times out is told, one line a worker. */
    private suspend fun awaitRunning(workers: List<SubscriptionWorker>) {
        if (withTimeoutOrNull(options.stopTimeout) { workers.forEach { it.running.awaitNone() } } != null) {
            return
        }
        workers.filter { it.running.value > 0 }.forEach {
            logger.warn {
                "Subscription ${it.subscription.name} of group ${shown().display} stopped partition ${it.partition} with " +
                    "${it.running.value} handlings still running after ${options.stopTimeout}: they are abandoned, " +
                    "and the next owner handles their entries again from the checkpoint."
            }
        }
    }
}

/** Named after the runtime whose lines these were, so that an operator's filters see no change. */
private val logger = KotlinLogging.logger(SubscriptionRuntime::class.java.name)
