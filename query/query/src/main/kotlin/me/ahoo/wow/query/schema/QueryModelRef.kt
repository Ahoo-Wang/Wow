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

package me.ahoo.wow.query.schema

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.read.DatasetName

/**
 * What a query, state read, trace, or descriptor reads: an aggregate's [Snapshot] or [Events] model, or a declared
 * [Dataset].
 *
 * Each case compares by value, and its [toString] is `context.name`.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
sealed interface QueryModelRef {
    /** The read model (`snapshot`, `events`, or `dataset`). */
    val model: QueryModel

    /** The aggregate type read, or `null` for a [Dataset]. */
    val aggregate: AggregateType?
        get() = null

    /** The dataset name read, or `null` for an aggregate model. */
    val dataset: DatasetName?
        get() = null

    /** The bounded context of the aggregate or dataset read. */
    val context: String

    /** The snapshots of [type]. */
    @Poko
    class Snapshot(val type: AggregateType) : QueryModelRef {
        override val model: QueryModel
            get() = QueryModel.SNAPSHOT

        override val aggregate: AggregateType
            get() = type

        override val context: String
            get() = type.context

        override fun toString(): String = type.toString()
    }

    /** The event streams of [type]. */
    @Poko
    class Events(val type: AggregateType) : QueryModelRef {
        override val model: QueryModel
            get() = QueryModel.EVENTS

        override val aggregate: AggregateType
            get() = type

        override val context: String
            get() = type.context

        override fun toString(): String = type.toString()
    }

    /** The declared dataset [name]. */
    @Poko
    class Dataset(val name: DatasetName) : QueryModelRef {
        override val model: QueryModel
            get() = QueryModel.DATASET

        override val dataset: DatasetName
            get() = name

        override val context: String
            get() = name.context

        override fun toString(): String = name.toString()
    }
}
