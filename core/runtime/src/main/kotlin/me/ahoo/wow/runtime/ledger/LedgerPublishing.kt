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

package me.ahoo.wow.runtime.ledger

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.LedgerAggregate
import me.ahoo.wow.api.ledger.LedgerEntry
import me.ahoo.wow.api.ledger.LedgerRetrySpec
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.runtime.node.ParkedView
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Where and how often a service publishes its failure ledger: to the `parked` aggregate of [context],
 * through its command topic, scanning the ledger every [interval]. [automatic] publishes only while that command topic
 * exists on the broker: the ops service creates it, so it exists once ops is deployed.
 */
@InternalWowApi
@Poko
class LedgerPublishing @InternalWowApi constructor(
    val context: String = Ledger.OPS_CONTEXT,
    val interval: Duration = DEFAULT_INTERVAL,
    val automatic: Boolean = false,
) {
    init {
        require(context.isNotBlank()) { "The ledger is published to a context." }
        require(interval.isPositive()) { "The ledger is scanned at a positive interval." }
    }

    @InternalWowApi
    companion object {
        val DEFAULT_INTERVAL: Duration = 30.seconds
    }
}

/** This view's entry, as [service] publishes it at [now]. */
internal fun ParkedView.toLedgerEntry(service: String, now: Long): LedgerEntry = LedgerEntry(
    service = service,
    context = context,
    subscription = entry.subscription.name,
    aggregate = LedgerAggregate.of(entry.ref),
    fromVersion = entry.fromVersion,
    fromPosition = entry.fromPosition,
    skipOnly = entry.skipOnly,
    reason = entry.reason,
    failedAt = entry.failedAt,
    retries = entry.retries,
    lastRetryAt = entry.lastRetryAt,
    retrySpec = LedgerRetrySpec(
        maxRetries = spec.maxRetries,
        initialBackoff = spec.initialBackoff.toIsoString(),
        claimTtl = spec.claimTtl.toIsoString(),
        applied = entry.retrySpec != null,
    ),
    recoverable = WireNames.of(entry.recoverable),
    request = entry.request?.let(WireNames::of) ?: entry.unknownRequest,
    status = WireNames.of(status),
    nextRetryAt = nextRetryAt,
    recordedAt = now,
    parkingId = entry.parkingId,
)
