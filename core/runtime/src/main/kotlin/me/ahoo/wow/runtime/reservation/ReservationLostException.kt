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

package me.ahoo.wow.runtime.reservation

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.runtime.subscription.RuntimePhrase
import me.ahoo.wow.spi.subscription.FailureDescription

/**
 * [owner]'s commit at [version] lost a key it reserved in [namespace]: the hold it names is gone, [owner] neither holds
 * the key by a commit nor released it since, and [holder] has it, null when nobody does. No retry gets it back, so it
 * parks the aggregate at once, for an operator to settle which of the two keeps the value.
 */
internal class ReservationLostException(
    val owner: AggregateRef,
    val version: Int,
    val namespace: String,
    val holder: AggregateRef?,
) : IllegalStateException(
    "$owner@$version reserved a key in the namespace $namespace, which ${holder ?: "nobody"} holds: the committed fact " +
        "lost its key.",
) {
    /**
     * What a parked aggregate's reason says of it: the namespace, both aggregates by their ids, and the ways out, never
     * the key. A namespace or an id a description does not take, being no name, is left out; the log has it.
     */
    fun describe(): FailureDescription = FailureDescription.of(
        *listOfNotNull(
            FailureDescription.phrase(RuntimePhrase.LOST_A_KEY_IT_RESERVED_IN_THE_NAMESPACE),
            nameOf(namespace),
            FailureDescription.phrase(RuntimePhrase.THE_AGGREGATE),
            nameOf(owner.id),
            FailureDescription.phrase(RuntimePhrase.COMMITTED_WITH_IT),
            FailureDescription.phrase(
                if (holder == null) RuntimePhrase.BUT_NO_AGGREGATE_HOLDS_IT else RuntimePhrase.BUT_IT_IS_HELD_BY_THE_AGGREGATE
            ),
            holder?.let { nameOf(it.id) },
            FailureDescription.phrase(RuntimePhrase.RELEASE_IT_FROM_THE_FORMER_THEN_RETRY),
            FailureDescription.phrase(RuntimePhrase.OR_FREE_IT_AND_RESERVE_IT_FOR_THE_FORMER_AGAIN_THEN_SKIP),
        ).toTypedArray(),
    )

    private fun nameOf(name: String): FailureDescription.Part? =
        runCatching { FailureDescription.name(name) }.getOrNull()
}
