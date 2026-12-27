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

import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.tokenInPartitionAsRead

/**
 * Whether the receipt of a command it sent to another context may park an aggregate of this subscription, which reads
 * [source], again: it is a saga of the context's log ([me.ahoo.wow.runtime.node.DerivingPark]). Long after the
 * checkpoint passed them, a rejection then parks the aggregate below entries an operator skipped, so the ledger keeps
 * what was skipped as long as one may come ([ParkWrites.AWAIT_TTL_MS]).
 */
internal fun Subscription.parkedByReceipts(source: EntrySource): Boolean =
    kind == FunctionKind.SAGA && source.topic == null

/**
 * Takes off what [entry], which parks nothing ([ParkedAggregate.parked]), keeps past its use, and the entry with it
 * once nothing else remains:
 *
 * - what an operator skipped, once no restart reads it again: the checkpoint [worker], which reads the entry's
 *   partition, has *stored* is at its end or past it. The watermark would not do: a crash before it is stored reads the
 *   source from the stored one. Nor before the entry's time ended by [now], when it has one: a receipt may park the
 *   aggregate below it until then ([parkedByReceipts]), and a retry from there reads it again, wherever the checkpoint
 *   is. It is left as it is while no worker reads the partition here, and while the worker
 *   still holds the aggregate back by a parking the ledger does not hold ([WorkerParkCoordinator.settleSkipped]). What
 *   was skipped of another incarnation of the topic names no entry of this one;
 * - the receipts awaited, once their time ended by [now].
 *
 * Only as read: one an operator, a park or another owner changed since stays as they left it.
 */
internal suspend fun ParkedAggregates.collectRemains(entry: ParkedAggregate, worker: SubscriptionWorker?, now: Long) {
    val until = entry.nextAttemptAt
    val skippedEnds = entry.skipped == null ||
        ((until == null || until <= now) && worker?.readsNoMoreOf(entry) == true)
    val awaitedEnds = entry.awaited == null || (until != null && until <= now)
    val asRead = entry.tokenInPartitionAsRead
    when {
        skippedEnds && awaitedEnds -> collect(asRead)
        skippedEnds && entry.skipped != null -> clearSkipped(asRead)
        awaitedEnds && entry.awaited != null -> clearAwaited(asRead)
    }
}

/** Whether nothing [entry] skipped is read by this worker's partition again, not after a restart either. */
private suspend fun SubscriptionWorker.readsNoMoreOf(entry: ParkedAggregate): Boolean {
    val range = entry.skipped ?: return true
    val past = partition == entry.partition && (source.ofAnotherIncarnation(entry) || saves.stored >= range.through)
    // A former member's entry says nothing of what this worker holds back ([FormerMemberEntries]).
    return past && (entry.subscription != subscription.id || parkCoordinator.settleSkipped(entry.ref))
}
