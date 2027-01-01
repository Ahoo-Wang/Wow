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

package me.ahoo.wow.spi.sink

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.log.LogPosition

/**
 * A [Sink] whose destination names, for each partition of the log, the last commit that was written there, so that a
 * destination that outlives a restore of the log can be told from one that agrees with it (#10449).
 *
 * The runtime's sink subscription owns the order: it [mark]s a commit before it hands its record to [write], so the
 * destination never holds what came of a commit past its mark. A node looks each mark's commit up in its log before
 * it starts, and refuses to start when the log does not hold it.
 *
 * Such a sink takes one record a call ([maxBatch] 1).
 */
@InternalWowApi
interface MarkingSink : Sink {
    /** What the operator does once the log no longer holds a marked commit. Shown by the health, so it names no data. */
    val remedy: String

    /**
     * Keeps [mark] as the last commit of its partition, durable on return, for as long as anything written from it or
     * from an earlier commit may be read. A mark at a later position stays: an old owner of the partition, a replay
     * and a second lane never take it back.
     */
    suspend fun mark(mark: CommitMark)

    /**
     * The mark of [partition], null when it holds none.
     *
     * @throws me.ahoo.wow.spi.StorageUnavailableException when the destination cannot tell now: never null then.
     */
    suspend fun markIn(partition: Int): CommitMark?
}

/**
 * The commit a [MarkingSink]'s destination names: the stream of [ref] at [version], written by the append [appendId]
 * ([me.ahoo.wow.spi.log.EventStreamRecord.appendId]) at [position] in the log. The log holds the commit when its stream
 * at that version names the same append; [commandId] is what an operator is told of one it does not hold.
 */
@InternalWowApi
data class CommitMark(
    val ref: AggregateRef,
    val version: Int,
    val appendId: String,
    val position: LogPosition,
    val commandId: String,
) {
    init {
        require(appendId.isNotBlank()) { "A commit mark names its append: its appendId is blank." }
    }
}
