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

import me.ahoo.wow.runtime.health.RoundFailures

/**
 * One scan of a group's parked entries in the partitions a run reads, which [SubscriptionRuntime] runs every
 * [ParkedRetryOptions.scanInterval]: the entries parked under a shared subscription's former member names are taken
 * over ([FormerMemberEntries]), the entries due are retried ([ParkedRetries]), what others keep past its use is taken
 * off ([collectRemains]), and a parking whose entry was resolved behind its worker is replayed. Each part is isolated
 * through [RoundFailures] so one failing adoption or replay does not hold back the rest of the scan, and any failure is
 * thrown at the end for the loop's report.
 */
internal class ParkedScan(
    private val retries: ParkedRetries,
    private val formerMembers: FormerMemberEntries,
    /** The registered subscriptions by name. */
    private val directory: Map<String, Subscription>,
) {
    /** Runs the parked entries due in the partitions [run] reads ([ParkedRetries]), isolating per-part failures. */
    suspend fun scan(run: Running) {
        // A partition held back reads none yet ([SubscriptionRuntime.startPartition]).
        val reading = run.partitions.filterValues { it.reading }.keys
        val failures = RoundFailures()
        // A node of the release before may still park under a member's name ([FormerMemberEntries]).
        directory.values.forEach { subscription ->
            failures.attempt("take over former members of ${subscription.name}") {
                formerMembers.adopt(subscription, reading) { run.workers[subscription.name to it] }
            }
        }
        // A paused partition's worker as well: it is told what is parked, and retries nothing ([ParkedRetries]).
        failures.attempt("scan parked retries") {
            retries.scan(
                run.scope,
                directory.values.map { it.id }.sorted(),
                reading,
                workerIn = { run.workers[it.subscription.name to it.partition] },
            ) { entries ->
                entries.map { entry -> run.workers[entry.subscription.name to entry.partition] }
            }
        }
        // A parking whose ledger entry was resolved behind its worker is replayed ([SubscriptionWorker]).
        run.workers.values.filter { it.paused == null && it.partition in reading }.forEach { worker ->
            failures.attempt("replay resolved parkings of ${worker.subscription.name} partition ${worker.partition}") {
                worker.replayResolvedElsewhere()
            }
        }
        failures.throwAll()
    }
}
