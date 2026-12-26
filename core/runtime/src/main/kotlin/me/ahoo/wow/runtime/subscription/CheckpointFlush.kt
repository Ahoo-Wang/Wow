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
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.spi.store.CoveringCheckpoints
import me.ahoo.wow.spi.subscription.Checkpoint
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import kotlin.time.Duration

/**
 * How a [SubscriptionRuntime] of [group] stores its workers' checkpoints in [checkpoints]: every [interval], at once
 * when a held lane asks ([Running.saveRequests], [SubscriptionWorker]: an entry waits behind an unrecorded one,
 * #7803), and on a stop. Each save stores, in one call of the store, the watermarks that moved since their last save.
 * After a failed save the next one waits for the next tick, however many lanes ask meanwhile.
 *
 * Where the checkpoints cover snapshots written without waiting for their flush, they are saved through [covering], in
 * one call for each crash-life the workers started under ([SubscriptionWorker.life]): one, but for the moment after a
 * crash. A life that ended is no failed save: the store may have lost snapshots below those watermarks, so none of the
 * workers' checkpoints is saved then or later ([CheckpointSaves.refuse]), and the caller is told whose they are (#10968).
 */
internal class CheckpointFlush(
    private val group: CheckpointGroup,
    /** The group its messages name ([SubscriptionRuntime.shown]). */
    private val shown: () -> CheckpointGroup,
    private val checkpoints: CheckpointStore,
    private val interval: Duration,
    private val covering: CoveringCheckpoints? = null,
) {
    /**
     * Saves the checkpoints of [run]'s workers every tick and when a held lane asks, until the run stops; the workers
     * whose life ended are told to [ended], each once.
     */
    fun launchIn(run: Running, ended: (List<SubscriptionWorker>) -> Unit) {
        var failed = false
        run.scope.launchLoop("checkpoints") {
            if (failed) {
                delay(interval)
            } else {
                withTimeoutOrNull(interval) { run.saveRequests.receive() }
            }
            failed = !flushQuietly(run.workers.values, ended)
        }
    }

    /**
     * Saves the checkpoints of [workers] that moved since their last save, in one call of the store (one
     * round trip a tick, not one per subscription and partition), and whether it did; a failed save is retried on the
     * next tick.
     */
    @Suppress("TooGenericExceptionCaught") // A failed save is retried on the next tick.
    private suspend fun flushQuietly(
        workers: Collection<SubscriptionWorker>,
        ended: (List<SubscriptionWorker>) -> Unit,
    ): Boolean {
        try {
            save(workers, ended)
            return true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // The watermarks stay ahead of the stored checkpoints until a save succeeds.
            logger.warn(failure) {
                "Failed to save the checkpoints of the subscription partitions of group ${shown().display}; retrying on the next tick."
            }
            return false
        }
    }

    /**
     * Saves the checkpoints of [workers] that moved since their last save, in one call of the store for each life they
     * started under. Those of a life that ended are told to [ended] at once, whatever a later call comes to.
     */
    suspend fun save(workers: Collection<SubscriptionWorker>, ended: (List<SubscriptionWorker>) -> Unit) {
        val due = workers.mapNotNull { worker -> worker.saves.unsaved()?.let { worker to it } }
        if (due.isEmpty()) {
            return
        }
        if (covering == null) {
            checkpoints.saveAll(group, due.map { it.second })
            saved(due)
            return
        }
        due.groupBy { (worker, _) -> checkNotNull(worker.life) { "$worker started under no life." } }
            .forEach { (life, ofLife) ->
                if (covering.saveAll(life, group, ofLife.map { it.second })) {
                    saved(ofLife)
                } else {
                    val refused = ofLife.map { it.first }
                    refused.forEach { it.saves.refuse() }
                    ended(refused)
                }
            }
    }

    private suspend fun saved(due: List<Pair<SubscriptionWorker, Checkpoint>>) =
        due.forEach { (worker, checkpoint) -> worker.saves.saved(checkpoint) }
}

/** Named after the runtime whose lines these were, so that an operator's filters see no change. */
private val logger = KotlinLogging.logger(SubscriptionRuntime::class.java.name)
