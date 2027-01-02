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

import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import me.ahoo.wow.mongo.MongoIndexDefinition
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.DUE_AT
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.DUE_INDEX
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.DUE_STATUSES
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.KEY
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.OWNER_AGGREGATE_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.OWNER_TENANT_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.PARKED_INDEX
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.PARKED_STATUSES
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.PARTITION
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.STATUS
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.TARGET_AGGREGATE
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.TARGET_CONTEXT
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.TARGET_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.TARGET_TENANT_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.TIMER_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.TIMER_KEY

/**
 * The indexes of a timer collection ([MongoTimerStore]), each declared once: what `ddl: auto` creates, what
 * `ddl: validate` checks, and, of them, the unique key `ddl: none` looks for before the collection's first use
 * ([me.ahoo.wow.mongo.MongoUniqueKeys]).
 */
internal object MongoTimerIndexes {
    /** One timer an owner and key. It leads with the partition, so it stays unique on a collection sharded by it. */
    private val KEY_INDEX = MongoIndexDefinition(
        Indexes.ascending(PARTITION, OWNER_TENANT_ID, OWNER_AGGREGATE_ID, KEY),
        IndexOptions().unique(true).name(TIMER_KEY),
    )

    /** The due read's: the PENDING, FIRING and PARKING (claimed) timers of a partition, by due time. */
    private val DUE = MongoIndexDefinition(
        Indexes.ascending(PARTITION, DUE_AT, TIMER_ID),
        IndexOptions().name(DUE_INDEX).partialFilterExpression(Filters.`in`(STATUS, DUE_STATUSES)),
    )

    /** A retry's or skip's read of a target's PARKING and PARKED timers. */
    private val PARKED = MongoIndexDefinition(
        Indexes.ascending(TARGET_CONTEXT, TARGET_AGGREGATE, TARGET_TENANT_ID, TARGET_ID),
        IndexOptions().name(PARKED_INDEX).partialFilterExpression(Filters.`in`(STATUS, PARKED_STATUSES)),
    )

    /** Every index of a timer collection, the key first. */
    val ALL: List<MongoIndexDefinition> = listOf(KEY_INDEX, DUE, PARKED)
}
