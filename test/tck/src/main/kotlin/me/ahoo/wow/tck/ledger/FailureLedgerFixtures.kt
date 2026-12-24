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

import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.ledger.ParkedRetrySpec

/** [this] entry as stored at [revision]. */
internal fun ParkedAggregate.at(revision: Long) = copyWith(revision = revision)

/** One of each amendment an operator makes, and a worker's hold, applied whatever the entry's revision. */
internal fun operatorAmendments(spec: ParkedRetrySpec): List<ParkedAmendment> = listOf(
    ParkedAmendment.MarkRecoverable(Recoverable.RECOVERABLE),
    ParkedAmendment.ApplyRetrySpec(spec),
    ParkedAmendment.Request(LedgerRequest.RETRY),
    ParkedAmendment.Hold,
)

/** One of each amendment that acts on what its caller read, read at [revision]. */
internal fun conditionalAmendments(
    revision: Long,
    failedAt: Long,
    spec: ParkedRetrySpec,
): List<ParkedAmendment> = listOf(
    ParkedAmendment.ClaimRetry(revision, failedAt + 1),
    ParkedAmendment.Schedule(revision, failedAt + 2),
    ParkedAmendment.TakeRequest(revision),
    ParkedAmendment.ClaimRequest(revision, failedAt + 3),
    restateAmendment(revision, failedAt, spec),
)

/** A restate read at [revision]: another reason and time, and a retry state that differs in every field. */
internal fun restateAmendment(revision: Long, failedAt: Long, spec: ParkedRetrySpec) = ParkedAmendment.Restate(
    revision = revision,
    reason = "restated",
    failedAt = failedAt + 30,
    retries = 3,
    lastRetryAt = failedAt + 20,
    retrySpec = spec,
    recoverable = Recoverable.UNRECOVERABLE,
)

/** Whether [amendment] applies only at the revision its caller read: over the sealed type, so none is forgotten. */
internal fun classified(amendment: ParkedAmendment): Boolean = when (amendment) {
    is ParkedAmendment.ClaimRetry, is ParkedAmendment.Schedule, is ParkedAmendment.TakeRequest,
    is ParkedAmendment.ClaimRequest, is ParkedAmendment.Restate,
    -> true

    is ParkedAmendment.MarkRecoverable, is ParkedAmendment.ApplyRetrySpec, is ParkedAmendment.Request,
    ParkedAmendment.Hold,
    -> false
}
