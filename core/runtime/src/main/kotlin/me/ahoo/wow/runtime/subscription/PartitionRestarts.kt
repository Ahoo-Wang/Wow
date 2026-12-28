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
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.runtime.health.launchWorker
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.redacted
import me.ahoo.wow.spi.subscription.CheckpointGroup
import java.util.TreeSet

/**
 * Starts the partitions of a [SubscriptionRuntime] again, each from its stored checkpoints, once the store
 * refused to save past them ([CheckpointFlush]): the crash-life they started under ended, and with it perhaps snapshots
 * their watermarks are past. Read again from the stored checkpoints, those are written again, with no command and no
 * restart of the node (#10968).
 *
 * The node goes on owning the partition, and takes its commands: only its subscriptions stop and start. Each partition
 * restarts on its own, off the checkpoint loop, so the others' checkpoints are saved meanwhile. The start is [start]ed
 * again until it succeeds, the store perhaps still recovering, and counts as failing meanwhile
 * ([SubscriptionProgress.failing]).
 *
 * A stop of the partition ([SubscriptionRuntime.stopPartition]) or of the runtime ends a restart: it takes the partition
 * off [Running.restarting], asked under [lifecycle] before a start opens anything.
 */
internal class PartitionRestarts(
    /** The group its messages name ([SubscriptionRuntime.shown]). */
    private val shown: () -> CheckpointGroup,
    private val options: SubscriptionOptions,
    private val lifecycle: Mutex,
    private val halts: PartitionHalts,
    /** Starts a partition, its reads held back by the job given, as long as the predicate holds. */
    private val start: suspend (partition: Int, reads: Job?, wanted: (Running) -> Boolean) -> Unit,
    /** Told each partition whose stop before its restart failed to save its checkpoints. */
    private val observer: Observer = Observer.NONE,
) {
    /**
     * Restarts the partitions of [run] that [refused] are of, each once, and tells them in one line. One no longer read,
     * stopped since the refusal, or read again by workers of the life after it, is left to who did that, and not told.
     */
    fun restart(run: Running, refused: List<SubscriptionWorker>) {
        val partitions = refused.mapTo(TreeSet()) { it.partition }
        run.scope.launchWorker("restart of partitions $partitions") {
            lifecycle.withLock {
                val taken = partitions.mapNotNull { partition ->
                    halts.take(run, partition) { part -> part.workers.any { it.saves.refused } }
                }
                if (taken.isNotEmpty()) {
                    tell(taken.map { it.part.partition })
                    taken.forEach { run.restarting[it.part.partition] = restart(it) }
                }
            }
            false
        }
    }

    private fun tell(partitions: List<Int>) = logger.warn {
        "The store recovered from a crash since partitions $partitions of group ${shown().display} started: snapshots " +
            "written since may be lost. Their checkpoints past the stored ones are not saved, and the partitions start " +
            "again from those."
    }

    /** Ends [halting], then starts its partition again, both off the lifecycle mutex the caller holds. */
    private fun restart(halting: PartitionHalts.Halting): PartitionRestart {
        val reader = halting.run.outages.reader(halting.part.partition, "restart")
        val job = halting.run.scope.launchWorker("restart of partition ${halting.part.partition}") {
            try {
                haltBeforeRestart(halting)
                startAgain(halting.part, reader)
            } finally {
                reader.close()
            }
            false
        }
        return PartitionRestart(job, reader.failures)
    }

    private suspend fun startAgain(part: PartitionRun, reader: ReadOutages.Reader) {
        val partition = part.partition
        val job = currentCoroutineContext().job
        val action = { "start partition $partition of group ${shown().display} again from its stored checkpoints" }
        retryForever(options.readRetry, action, log = reader) {
            start(partition, part.reads) { it.restarting[partition]?.job === job }
        }
        reader.succeeded()
    }

    @Suppress("TooGenericExceptionCaught") // The partition starts from what is stored, whatever its stop saved.
    private suspend fun haltBeforeRestart(halting: PartitionHalts.Halting) {
        try {
            halts.end(halting)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Fatals.fatalIn(failure)?.let { throw it }
            observer.observed(NodeStepFailed.of(NodeStepFailed.Step.PARTITION_HALT, shown().display, failure))
            logger.warn(failure.redacted()) {
                "Failed to save the checkpoints of partition ${halting.part.partition} of group ${shown().display} as it " +
                    "stopped to start again: it starts from the stored ones."
            }
        }
    }
}

/** Named after the runtime whose partitions these are, as every line of its starts and stops. */
private val logger = KotlinLogging.logger(SubscriptionRuntime::class.java.name)
