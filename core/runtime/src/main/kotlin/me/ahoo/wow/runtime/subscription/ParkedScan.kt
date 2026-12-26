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
import me.ahoo.wow.spi.subscription.CheckpointGroup

/**
 * One scan of a group's parked entries in the partitions a run reads, which [SubscriptionRuntime] runs every
 * [ParkedRetryOptions.scanInterval]: the entries parked under a shared subscription's former member names are taken
 * over ([FormerMemberEntries]), the entries due are retried ([ParkedRetries]), and a parking whose entry was resolved
 * behind its worker is replayed.
 */
internal class ParkedScan(
    /** The group its messages name ([SubscriptionRuntime.shown]). */
    private val shown: () -> CheckpointGroup,
    private val source: EntrySource,
    private val retries: ParkedRetries,
    private val formerMembers: FormerMemberEntries,
    /** The registered subscriptions by name. */
    private val directory: Map<String, Subscription>,
) {
    /** Runs the parked entries due in the partitions [run] reads ([ParkedRetries]); a failed scan waits for the next. */
    @Suppress("TooGenericExceptionCaught") // A failed read of the ledger is retried on the next scan.
    suspend fun scanQuietly(run: Running) {
        try {
            // A partition held back reads none yet ([SubscriptionRuntime.startPartition]).
            val reading = run.partitions.filterValues { it.reading }.keys
            // A node of the release before may still park under a member's name ([FormerMemberEntries]).
            directory.values.forEach { subscription ->
                formerMembers.adoptQuietly(subscription, reading) { run.workers[subscription.name to it] }
            }
            // A paused partition's worker as well: it is told what is parked, and retries nothing ([ParkedRetries]).
            retries.scan(run.scope, directory.values.map { it.id }.sorted(), reading) { entries ->
                entries.zip(source.partitionsOf(entries)) { entry, partition ->
                    run.workers[entry.subscription.name to partition]
                }
            }
            // A parking whose ledger entry was resolved behind its worker is replayed ([SubscriptionWorker]).
            run.workers.values.filter { it.paused == null && it.partition in reading }
                .forEach { it.replayResolvedElsewhere() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) {
                "Failed to scan the parked entries of group ${shown().display}; retrying on the next scan."
            }
        }
    }
}

/** Under the runtime's name, as before the scan moved here. */
private val logger = KotlinLogging.logger(SubscriptionRuntime::class.java.name)
