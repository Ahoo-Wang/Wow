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

import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId

/**
 * What one load of [ParkedAtStart] keeps of the ledger's entries (#10717): of each a copy with only what a worker holds
 * its aggregate back by, puts its parking back by, or passes over what was skipped by ([ParkStates]), never the entry
 * as the ledger's page gave it. The worker keeps that copy for as long as the aggregate is parked. Whoever retries,
 * schedules or skips an entry reads it from the ledger again, so its retry state, its request, its revision, what it
 * awaits and how far it held entries back are left out.
 *
 * What many entries repeat is kept once, though a page gives each its own: the reason, the topic's incarnation, the
 * retry spec, the tenant and the aggregate's type. The first [MAX_SHARED] such values a load meets are shared; one met
 * after them is kept as the page gave it, so a load of entries that repeat nothing stays bounded.
 *
 * Not thread-safe: it is one load's.
 */
internal class ParkedStart {
    private val known = HashMap<Any, Any>()

    /**
     * What is kept of [entry], [subscription]'s, in a partition its worker starts in at [watermark]; null when nothing
     * is. What was skipped at or below [watermark] never arrives again, as [ParkStates.discard] has it: it is left out,
     * and so is an entry that parks nothing and keeps no more than that.
     */
    fun keptOf(subscription: SubscriptionId, entry: ParkedAggregate, watermark: Long): ParkedAggregate? {
        val skipped = entry.skipped?.takeIf { it.through > watermark }
        if (!entry.parked && skipped == null) {
            return null
        }
        // An entry that parks nothing says what was skipped, and nothing of the parking that ended.
        val parking = entry.takeIf { it.parked }
        return entry.copyWith(
            subscription = subscription,
            ref = shared(entry.ref.type).ref(shared(entry.ref.tenantId), entry.ref.id),
            reason = parking?.let { shared(it.reason) }.orEmpty(),
            fromPosition = parking?.fromPosition,
            skipOnly = parking?.skipOnly == true,
            retries = 0,
            lastRetryAt = null,
            retrySpec = parking?.retrySpec?.let { shared(it) },
            recoverable = parking?.recoverable ?: Recoverable.UNKNOWN,
            request = null,
            nextAttemptAt = null,
            revision = 0,
            fromIncarnation = entry.fromIncarnation?.let { shared(it) },
            unknownRequest = null,
            unknownRecoverable = parking?.unknownRecoverable,
            skipped = skipped,
            awaited = null,
            heldThrough = null,
        )
    }

    /** The value equal to [value] this load met first, or [value] itself. */
    @Suppress("UNCHECKED_CAST") // Equal values are of one class: strings, aggregate types and retry specs.
    private fun <T : Any> shared(value: T): T {
        known[value]?.let { return it as T }
        if (known.size < MAX_SHARED) {
            known[value] = value
        }
        return value
    }

    internal companion object {
        /** The most values one load looks up to keep once. */
        const val MAX_SHARED: Int = 1_024
    }
}
