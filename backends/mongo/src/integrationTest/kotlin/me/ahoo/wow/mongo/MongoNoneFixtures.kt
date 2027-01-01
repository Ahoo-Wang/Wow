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

package me.ahoo.wow.mongo

import com.mongodb.client.MongoClient
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.mongo.ledger.MongoFailureLedger
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoEventLogOptions
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.Partitioner
import me.ahoo.wow.spi.subscription.SubscriptionId
import me.ahoo.wow.spi.timer.Timer

/**
 * What the tests of the stores' first writes under `ddl: none` share (#7545). Each test takes a database of its own:
 * a store under `none` writes the registries and the log's counters without their format records, which a store
 * under `auto` then refuses, so they never share the database of the other tests.
 */
object MongoNoneFixtures {
    const val ORDER = "order"
    const val PARTITIONS = 4

    /** The failure ledger's collection by default. */
    const val LEDGER = "wow_failure_ledger"

    /** A database of its own. */
    fun newDatabase(): String = MongoLogFixture.newContext("none")

    /** [context]'s log in [database] under [ddl], its schema made sure of, and [aggregates]' collections. */
    fun log(
        database: String,
        context: String,
        ddl: Ddl,
        aggregates: Collection<String> = emptyList(),
        on: MongoClient = MongoLogFixture.client,
    ): MongoEventLog = MongoEventLog(on, database, context, 1, options = MongoEventLogOptions(ddl = ddl)).also { log ->
        log.createSchema()
        aggregates.forEach { log.createCollection(it) }
    }

    /** [context]'s timers in [database] under [ddl]. */
    fun timers(
        database: String,
        context: String,
        ddl: Ddl,
        on: MongoClient = MongoLogFixture.client,
    ): MongoTimerStore = MongoTimerStore(on, database, context, PARTITIONS, ddl = ddl).also { it.createSchema() }

    /** The name of [context]'s `order` log collection. */
    fun logName(context: String): String = MongoNames.of("wow_log", context, ORDER)

    /** Creates [collection] in [database] with the `_id` index alone, as a first insert does. */
    fun createByHand(database: String, collection: String) {
        MongoLogFixture.client.getDatabase(database).createCollection(collection)
    }

    fun collectionExists(database: String, collection: String): Boolean =
        collection in MongoLogFixture.client.getDatabase(database).listCollectionNames()

    fun ledger(client: MongoClient, database: String, ddl: Ddl): MongoFailureLedger =
        MongoFailureLedger(client, database, LEDGER, ddl = ddl).also { it.createSchema() }

    fun parked(id: String = "a"): ParkedAggregate = ParkedAggregate.of(
        SubscriptionId("none", "projection"),
        AggregateType("none", ORDER).ref("t", id),
        0,
        3,
        "boom",
        7,
    )

    fun stream(ref: AggregateRef): EventStreamRecord = EventStreamRecord(
        ref,
        1,
        "c-${ref.id}",
        "r-${ref.id}",
        "${ref.type}.Act",
        1,
        listOf(EventRecord("${ref.type}.Acted", 1, "{}")),
        Scope.NONE,
        appendId = "append-${ref.id}",
    )

    fun timer(ref: AggregateRef): Timer = Timer(
        id = "$ref#k@1",
        owner = ref,
        key = "k",
        version = 1,
        partition = Partitioner.partitionOf(ref, PARTITIONS),
        rule = ScheduleRule.At(5),
        dueAt = 5,
        target = ref,
        commandType = "c.order.Cancel",
        body = "{}",
        sourceRequestId = "req-1",
        sourceAppendId = "append-1",
    )
}
