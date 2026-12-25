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

package me.ahoo.wow.tck.ledger

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.ledger.Parking
import me.ahoo.wow.spi.subscription.SubscriptionId

/** [this] entry as stored at [revision]. */
internal fun ParkedAggregate.at(revision: Long) = copyWith(revision = revision)

/** A named change operation applied to a parked entry via [ParkedAggregates]. */
internal class LedgerOp(
    val name: String,
    val run: suspend (ParkedAggregates, SubscriptionId, AggregateRef) -> Parking,
) {
    override fun toString(): String = name
}

/** One of each operator change that applies whatever the entry's revision. */
internal fun operatorChanges(spec: ParkedRetrySpec): List<LedgerOp> = listOf(
    LedgerOp("MarkRecoverable") { e, sub, ref -> e.markRecoverable(sub, ref, Recoverable.RECOVERABLE) },
    LedgerOp("ApplyRetrySpec") { e, sub, ref -> e.applyRetrySpec(sub, ref, spec) },
    LedgerOp("Request") { e, sub, ref -> e.request(sub, ref, LedgerRequest.RETRY) },
)

/** One of each revision-conditional change decided at [revision]. */
internal fun conditionalChanges(
    revision: Long,
    failedAt: Long,
    spec: ParkedRetrySpec,
): List<LedgerOp> = listOf(
    LedgerOp("ClaimRetry($revision)") { e, sub, ref -> e.claimRetry(sub, ref, revision, failedAt + 1) },
    LedgerOp("Schedule($revision)") { e, sub, ref -> e.schedule(sub, ref, revision, failedAt + 2) },
    LedgerOp("TakeRequest($revision)") { e, sub, ref -> e.takeRequest(sub, ref, revision) },
    LedgerOp("ClaimRequest($revision)") { e, sub, ref -> e.claimRequest(sub, ref, revision, failedAt + 3) },
    LedgerOp("Restate($revision)") { e, sub, ref ->
        e.restate(sub, ref, revision, "restated", failedAt + 30, 3, failedAt + 20, spec, Recoverable.UNRECOVERABLE)
    },
)
