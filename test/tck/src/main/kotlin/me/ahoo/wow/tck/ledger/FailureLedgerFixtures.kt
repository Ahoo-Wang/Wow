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

import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAmendment

/** [this] entry as stored at [revision]. */
internal fun ParkedAggregate.at(revision: Long) = copyWith(revision = revision)

/** Whether [amendment] applies only at the revision its caller read: over the sealed type, so none is forgotten. */
internal fun classified(amendment: ParkedAmendment): Boolean = when (amendment) {
    is ParkedAmendment.ClaimRetry, is ParkedAmendment.Schedule, is ParkedAmendment.TakeRequest,
    is ParkedAmendment.ClaimRequest, is ParkedAmendment.Restate,
    -> true

    is ParkedAmendment.MarkRecoverable, is ParkedAmendment.ApplyRetrySpec, is ParkedAmendment.Request,
    ParkedAmendment.Hold,
    -> false
}
