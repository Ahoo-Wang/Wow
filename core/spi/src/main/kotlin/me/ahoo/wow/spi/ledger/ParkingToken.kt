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

package me.ahoo.wow.spi.ledger

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.spi.subscription.SubscriptionId

/**
 * Fences a conditional [ParkedAggregates] mutation to the exact parking [parkingId] of ([subscription], [ref]),
 * optionally requiring it to still stand in [partition] and/or at concurrency token [revision].
 */
@InternalWowApi
@Poko
class ParkingToken(
    val subscription: SubscriptionId,
    val ref: AggregateRef,
    val parkingId: String,
    val partition: Int? = null,
    val revision: Long? = null,
) {
    init {
        require(parkingId.isNotBlank()) { "A parking id is never blank." }
        require(partition == null || partition >= 0) { "A partition is never negative." }
        require(revision == null || revision >= 0) { "A ledger revision is never negative." }
    }

    /** Whether [held] satisfies this token's parking id and any optional [partition] / [revision] fence. */
    fun matches(held: ParkedAggregate): Boolean =
        held.parkingId == parkingId &&
            (partition == null || held.partition == partition) &&
            (revision == null || held.revision == revision)

    /** This token additionally fenced to [partition]. */
    fun inPartition(partition: Int): ParkingToken = ParkingToken(subscription, ref, parkingId, partition, revision)

    /** This token additionally fenced to [revision]. */
    fun atRevision(revision: Long): ParkingToken = ParkingToken(subscription, ref, parkingId, partition, revision)
}

/** A token naming this parking instance regardless of partition or revision. */
@InternalWowApi
val ParkedAggregate.token: ParkingToken
    get() = ParkingToken(subscription, ref, parkingId)

/** A token naming this parking instance in its current partition regardless of revision. */
@InternalWowApi
val ParkedAggregate.tokenInPartition: ParkingToken
    get() = ParkingToken(subscription, ref, parkingId, partition = partition)

/** A token naming this parking instance at its exact read revision. */
@InternalWowApi
val ParkedAggregate.tokenAsRead: ParkingToken
    get() = ParkingToken(subscription, ref, parkingId, revision = revision)

/** A token naming this parking instance in its current partition and at its exact read revision. */
@InternalWowApi
val ParkedAggregate.tokenInPartitionAsRead: ParkingToken
    get() = ParkingToken(subscription, ref, parkingId, partition = partition, revision = revision)
