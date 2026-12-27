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

package me.ahoo.wow.runtime.access

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.subscription.FailureDescription

/** The words of the descriptions of what keeps a history from being stamped. */
private enum class AccessPhrase {
    THE_ACCESS_ATTRIBUTES_OF_THE_HISTORY_WAIT_FOR_A_NODE_THAT_KNOWS_EVERY_FIELD_OF_ITS_EVENTS,
    THIS_NODE_LEAVES_OUT_FIELDS,
    FINISH_THE_UPGRADE_THEN_RETRY,
    OR_NAME_A_FIELD_NO_RELEASE_READS_IN_JSONIGNOREPROPERTIES,
    THE_ACCESS_ATTRIBUTES_OF_THE_HISTORY_WAIT_FOR_THE_SINK,
    TO_CHECKPOINT_PAST_POSITION,
    OF_PARTITION,
    CHECK_THAT_THE_SINK_RUNS_THEN_RETRY,
}

/**
 * The history of [ref] cannot be stamped on this node, which computes its state without the fields [leftOut] of its
 * events ([me.ahoo.wow.kernel.CachedState.whole]): a node that knows them may derive other access attributes. Its
 * aggregate's own failure, so `wow.access` tries the entry again, then parks the aggregate in the failure ledger rather
 * than checkpointing past a history that still grants what the entry took away; a retry on a node that computes the
 * whole state stamps it.
 */
internal class PartialStateAccessException(val ref: AggregateRef, val leftOut: Set<String>) :
    IllegalStateException(
        "The history of $ref is not stamped with its access attributes: this node computes its state without " +
            "${leftOut.size} fields of its events. A node that knows them stamps it.",
    ),
    AggregateOwnFailure {
    /** What an operator reads of it: how many fields, never which nor what they hold. */
    fun describe(): FailureDescription = FailureDescription.of(
        FailureDescription.phrase(
            AccessPhrase.THE_ACCESS_ATTRIBUTES_OF_THE_HISTORY_WAIT_FOR_A_NODE_THAT_KNOWS_EVERY_FIELD_OF_ITS_EVENTS,
        ),
        FailureDescription.phrase(AccessPhrase.THIS_NODE_LEAVES_OUT_FIELDS),
        FailureDescription.code(leftOut.size.toLong()),
        FailureDescription.phrase(AccessPhrase.FINISH_THE_UPGRADE_THEN_RETRY),
        FailureDescription.phrase(AccessPhrase.OR_NAME_A_FIELD_NO_RELEASE_READS_IN_JSONIGNOREPROPERTIES),
    )
}

/**
 * The history of [ref] is not stamped yet: the store [subscription], a Sink's, writes may miss streams up to [position]
 * that the Sink read with their former access attributes, and would keep them ([AccessRestamps]). Nothing is stamped
 * then, neither that store nor the log. Its aggregate's own failure, so `wow.access` tries the entry again until the
 * Sink's checkpoint passed [position], its own checkpoint held before the entry, and parks the aggregate in the failure
 * ledger once its budget is spent: what the store is owed outlives the node either way.
 */
internal class TargetCatchUpPendingException(
    val ref: AggregateRef,
    val subscription: String,
    val position: LogPosition,
) : IllegalStateException(
    "The history of $ref waits to be stamped with its access attributes until $subscription checkpoints past " +
        "${position.sequence} in partition ${position.partition}.",
),
    AggregateOwnFailure {
    /** What an operator reads of it: the Sink's subscription and the position it is to pass. */
    fun describe(): FailureDescription {
        val parts = listOfNotNull(
            FailureDescription.phrase(AccessPhrase.THE_ACCESS_ATTRIBUTES_OF_THE_HISTORY_WAIT_FOR_THE_SINK),
            runCatching { FailureDescription.name(subscription) }.getOrNull(),
            FailureDescription.phrase(AccessPhrase.TO_CHECKPOINT_PAST_POSITION),
            FailureDescription.code(position.sequence),
            FailureDescription.phrase(AccessPhrase.OF_PARTITION),
            FailureDescription.code(position.partition.toLong()),
            FailureDescription.phrase(AccessPhrase.CHECK_THAT_THE_SINK_RUNS_THEN_RETRY),
        )
        return FailureDescription.of(*parts.toTypedArray())
    }
}
