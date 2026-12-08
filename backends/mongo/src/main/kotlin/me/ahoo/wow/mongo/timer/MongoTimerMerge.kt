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

package me.ahoo.wow.mongo.timer

import me.ahoo.wow.query.backend.compareCodePoints
import me.ahoo.wow.spi.timer.Timer

/**
 * The merge of the due read ([MongoTimerStore.due]), whose unions go in several aggregations (#6743): what they read,
 * as one aggregation of all their unions gives it. That aggregation sorts by the due time, then the timer's id, as
 * MongoDB compares strings without a collation (by code point), and keeps the first timers of each partition.
 */
internal object MongoTimerMerge {
    /**
     * One document of a read of many timers: its place in its partition's due order, and its timer, null when this
     * version cannot read its rule (a later version's), which the read skips.
     */
    class DueRow(val partition: Int, val dueAt: Long, val id: String, val timer: Timer?)

    /** The due read's order in memory: the due time, then the id by code point ([compareCodePoints]). */
    val DUE: Comparator<DueRow> = Comparator { left, right -> compare(left.dueAt, left.id, right.dueAt, right.id) }

    /** [DUE] of the timers themselves: a read's and its read on past skipped rows', merged. */
    val TIMERS: Comparator<Timer> = Comparator { left, right -> compare(left.dueAt, left.id, right.dueAt, right.id) }

    private fun compare(leftDueAt: Long, leftId: String, rightDueAt: Long, rightId: String): Int =
        leftDueAt.compareTo(rightDueAt).takeIf { it != 0 } ?: compareCodePoints(leftId, rightId)

    /**
     * [rows], read by several aggregations, in [DUE] order, and with [perPartition] the first [perPartition] of each
     * partition. Each aggregation kept the first [perPartition] of each partition among the rows its own unions read,
     * so it kept every row of the partition's first [perPartition] overall that it read: cutting the merge keeps the
     * rows one aggregation would. The rows of one aggregation come back as they were.
     */
    fun merged(rows: List<DueRow>, perPartition: Int?): List<DueRow> {
        val ordered = rows.sortedWith(DUE)
        perPartition ?: return ordered
        val taken = HashMap<Int, Int>()
        return ordered.filter { taken.merge(it.partition, 1, Int::plus)!! <= perPartition }
    }
}
