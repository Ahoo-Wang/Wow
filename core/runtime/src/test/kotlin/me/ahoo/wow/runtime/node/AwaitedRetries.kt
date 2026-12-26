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

package me.ahoo.wow.runtime.node

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.spi.ledger.FailureLedger
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.ledger.token
import me.ahoo.wow.spi.subscription.SubscriptionId

/**
 * What a retry of [ref]'s parking writes to this ledger as it sends [commands] to other contexts and ends, [retries]
 * automatic retries made by then: the commands are awaited, and the parking is handed over. Returns what remains of it.
 */
internal suspend fun FailureLedger.retriedOn(
    subscription: SubscriptionId,
    ref: AggregateRef,
    retries: Int,
    automatic: Boolean = true,
    commands: Set<String> = setOf("c-1"),
): ParkedAggregate {
    val entries = ParkedAggregates(this)
    val parked = checkNotNull(parked(subscription, ref)) { "$ref is not parked." }
    entries.awaitCommands(parked.token, parked.fromVersion, retries, automatic, commands).changed.assert().isTrue()
    return checkNotNull(entries.handOver(parked.token, expiresAt = Long.MAX_VALUE).afterOrNull)
}
