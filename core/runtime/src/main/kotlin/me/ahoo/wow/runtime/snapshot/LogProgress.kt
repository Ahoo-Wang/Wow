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

package me.ahoo.wow.runtime.snapshot

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.CheckpointStore
import me.ahoo.wow.spi.subscription.LeaseGroup

/**
 * Where the subscriptions of one log group of a context keep their checkpoints, the lease [group]'s over [log], and
 * park their aggregates ([ledger]).
 */
@InternalWowApi
class LogProgress(
    val group: LeaseGroup,
    val log: EventLog,
    val checkpoints: CheckpointStore,
    val ledger: FailureLedger
) {
    /** The group the checkpoints are kept in: [group]'s, of no incarnation, a log's. */
    val checkpointGroup: CheckpointGroup get() = CheckpointGroup.of(group)
}
