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

package me.ahoo.wow.query.dataset

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * Tells whether an aggregate type's event log already holds at least one committed stream.
 *
 * A dataset backend whose cold-start Sink table has not been created yet asks this on missing-table reads until a
 * commit exists (empty logs are not cached, while a non-empty log is remembered since logs are append-only): an empty
 * log legitimately answers an exact 0, whereas a log that already holds commits marks the cold-start model as
 * rebuilding and its counts as inexact until the Sink creates the table.
 */
@InternalWowApi
fun interface AggregateLogPresence {
    /** Whether the event log of [type] already holds at least one committed stream. */
    suspend fun hasCommits(type: AggregateType): Boolean

    @InternalWowApi
    companion object {
        /** No log known: reports no commits. */
        @JvmField
        val NONE: AggregateLogPresence = AggregateLogPresence { false }

        /** Defers to the [AggregateLogPresence] returned by [provider], resolved on demand once the node is up. */
        @JvmStatic
        fun deferred(provider: () -> AggregateLogPresence): AggregateLogPresence =
            AggregateLogPresence { type -> provider().hasCommits(type) }
    }
}
