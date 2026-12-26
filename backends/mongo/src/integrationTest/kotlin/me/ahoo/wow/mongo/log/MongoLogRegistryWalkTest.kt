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

package me.ahoo.wow.mongo.log

import com.mongodb.client.model.Filters
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.log.AppendOutcome
import org.junit.jupiter.api.Test

/**
 * Only a genuinely newly created log collection records a completed [AccessWalk.created] (#8765): re-recording a lost
 * `wow_log_aggregate` document for an already-existing log collection leaves `access_walk` null under every `ddl`, so
 * the access walk claims and stamps any unstamped history.
 */
class MongoLogRegistryWalkTest : MongoLogFixtures() {
    @Test
    fun `a newly created log collection under auto records AccessWalk created`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("walk-new")
        val order = AggregateType(context, ORDER)
        val log = MongoEventLog(MongoLogFixture.client, MongoLogFixture.DATABASE, context, 1)
        log.accessWalks.serve(mapOf(order to SCHEMA))
        log.createSchema()

        log.append(stream("o-1", 1, aggregate = order))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)

        log.accessWalks.walk(order).assert().isEqualTo(AccessWalk.created(SCHEMA))
    }

    @Test
    fun `re-recording a lost registry doc for an existing collection under auto leaves access_walk null`(): Unit =
        reRecordLeavesWalkNull(Ddl.AUTO)

    @Test
    fun `re-recording a lost registry doc for an existing collection under validate leaves access_walk null`(): Unit =
        reRecordLeavesWalkNull(Ddl.VALIDATE)

    @Test
    fun `re-recording a lost registry doc for an existing collection under none leaves access_walk null`(): Unit =
        reRecordLeavesWalkNull(Ddl.NONE)

    @Test
    fun `re-recording a lost registry doc for an existing empty collection under auto leaves access_walk null`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("walk-empty")
            val order = AggregateType(context, ORDER)
            MongoLogFixture.log(1, context, listOf(ORDER))
            deleteRegistryDoc(context, ORDER)

            val restarted = MongoEventLog(
                MongoLogFixture.client,
                MongoLogFixture.DATABASE,
                context,
                1,
                options = MongoEventLogOptions(ddl = Ddl.AUTO),
            )
            restarted.accessWalks.serve(mapOf(order to SCHEMA))
            restarted.createSchema()
            restarted.createCollection(ORDER)

            restarted.accessWalks.walk(order).assert().isNull()
        }

    private fun reRecordLeavesWalkNull(ddl: Ddl): Unit = runBlocking {
        val context = MongoLogFixture.newContext("walk-loss")
        val order = AggregateType(context, ORDER)
        val initial = MongoLogFixture.log(1, context)
        initial.append(stream("o-1", 1, aggregate = order))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        deleteRegistryDoc(context, ORDER)

        val restarted = MongoEventLog(
            MongoLogFixture.client,
            MongoLogFixture.DATABASE,
            context,
            1,
            options = MongoEventLogOptions(ddl = ddl),
        )
        restarted.accessWalks.serve(mapOf(order to SCHEMA))
        restarted.createSchema()
        restarted.append(stream("o-2", 1, aggregate = order))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)

        restarted.accessWalks.walk(order).assert().isNull()
        val claimed = AccessWalk.first(SCHEMA, mapOf(0 to (restarted.head(0) ?: 0L)))
        restarted.accessWalks.replace(order, before = null, after = claimed).assert().isTrue()
        restarted.accessWalks.walk(order).assert().isEqualTo(claimed)
    }

    private fun deleteRegistryDoc(context: String, aggregate: String) {
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(MongoEventLog.REGISTRY)
            .deleteOne(Filters.eq(MongoEventLog.ID, collection(context, aggregate)))
            .deletedCount.assert().isEqualTo(1L)
    }

    private companion object {
        const val ORDER = "order"
        const val SCHEMA = "region:string"
    }
}
