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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.SubscriptionId

/** A subscription whose entries park, by the checkpoint [group] it runs in and its [name]. */
@InternalWowApi
data class ParkedSubscription(val group: CheckpointGroup, val name: String) : Comparable<ParkedSubscription> {
    override fun compareTo(other: ParkedSubscription): Int =
        GROUP_ORDER.compare(group, other.group).takeIf { it != 0 } ?: name.compareTo(other.name)
}

/** The order of checkpoint groups an operator reads them in: by service, then name, then incarnation. */
internal val GROUP_ORDER: Comparator<CheckpointGroup> =
    compareBy<CheckpointGroup>({ it.group.service }, { it.group.name }, { it.incarnation })

/** Where a listing of parked entries stands: an entry of [subscription] parking [ref]. */
@InternalWowApi
data class ParkedKey(val subscription: SubscriptionId, val ref: AggregateRef)

/** One page of [ParkedOps.list]: its [entries], and the key the [next] page starts after (null at the end). */
@InternalWowApi
data class ParkedPage(val entries: List<ParkedView>, val next: ParkedKey?)

/**
 * A parked [entry] as an operator sees it, with the [spec] it is retried by and the checkpoint [group] it runs in: its
 * service, its name and the incarnation of the topic it reads.
 */
@InternalWowApi
data class ParkedView(val entry: ParkedAggregate, val spec: ParkedRetrySpec, val group: CheckpointGroup) {
    /** The subscription that parked the entry. */
    val id: SubscriptionId get() = entry.subscription

    /** The context the entry's subscription belongs to, whose command topic takes the entry's ledger commands. */
    val context: String get() = entry.subscription.context

    /** When the next automatic retry is due (epoch milliseconds), null when there is none. */
    val nextRetryAt: Long? get() = entry.nextRetryAt(spec)

    val status: Status
        get() = when {
            entry.skipOnly || entry.recoverable == Recoverable.UNRECOVERABLE -> Status.UNRECOVERABLE
            entry.exhausted(spec) -> Status.EXHAUSTED
            else -> Status.SCHEDULED
        }

    /** Whether an entry is retried automatically. */
    @InternalWowApi
    enum class Status {
        /** Retried automatically, at [nextRetryAt]. */
        SCHEDULED,

        /** Its spec's retries are spent (9.x: not retryable): it waits for an operator. */
        EXHAUSTED,

        /**
         * Not retried automatically: an operator marked it so, or it is `skipOnly` (its source no longer holds what it
         * is parked from, or it records failed detached `accepted` commands under `wow.commands.accepted`), so it can
         * only be skipped.
         */
        UNRECOVERABLE,
    }
}
