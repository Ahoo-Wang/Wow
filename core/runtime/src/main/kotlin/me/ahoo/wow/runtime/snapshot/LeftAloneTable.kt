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

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import java.util.TreeSet
import kotlin.time.Duration

/**
 * The snapshot table of [type] in [store] whose rebuild this node leaves to a node of a newer release: it holds
 * [incomplete] snapshots whose events have the [fields] this node's classes do not know, each named
 * `Event:Class.field`, or [MANY] once there were more than [MAX_FIELDS]. This node tries again after [wait], zero
 * while its first scan of the table goes on, and has kept leaving the table alone for [stuckFor] without it settling.
 */
@InternalWowApi
data class LeftAloneTable(
    val store: String,
    val type: AggregateType,
    val incomplete: Int,
    val fields: Set<String>,
    val wait: Duration,
    val stuckFor: Duration,
) {
    @InternalWowApi
    companion object {
        /** The most fields a table names. */
        const val MAX_FIELDS: Int = 128

        /** What stands in place of the fields once there were more than [MAX_FIELDS]. */
        val MANY: Set<String> = setOf("*")
    }
}

/** The event fields the snapshots of one scan lack, sorted, at most [LeftAloneTable.MAX_FIELDS] of them. */
internal class LeftOutFieldCollector {
    private val names = TreeSet<String>()
    private var overflowed = false

    /** Adds [fields]; past the most there may be, or with [LeftAloneTable.MANY] among them, only that is kept. */
    fun add(fields: Set<String>) {
        if (overflowed) return
        names += fields
        if (names.size > LeftAloneTable.MAX_FIELDS || names.containsAll(LeftAloneTable.MANY)) {
            overflowed = true
            names.clear()
        }
    }

    /** The fields added so far, sorted, as a copy later ones do not change. */
    fun snapshot(): Set<String> = if (overflowed) LeftAloneTable.MANY else names.toSet()

    /** Forgets every field. */
    fun clear() {
        names.clear()
        overflowed = false
    }

    companion object {
        /** The left-out fields a repeated log line names at most. */
        const val LOG_FIELDS: Int = 5

        /** [fields] as a line of the log names them, bounded to [LOG_FIELDS] names. */
        fun formatForLog(fields: Set<String>, moreHint: String = ""): String = when {
            fields == LeftAloneTable.MANY -> "more than ${LeftAloneTable.MAX_FIELDS} fields (*)"
            fields.size <= LOG_FIELDS -> fields.sorted().joinToString(", ")
            else -> {
                val shown = fields.sorted().take(LOG_FIELDS).joinToString(", ")
                val rest = fields.size - LOG_FIELDS
                "$shown, and $rest more$moreHint"
            }
        }
    }
}
