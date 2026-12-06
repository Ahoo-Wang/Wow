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

import com.mongodb.MongoException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNoneFixtures.ORDER
import me.ahoo.wow.mongo.MongoNoneFixtures.log
import me.ahoo.wow.mongo.MongoNoneFixtures.logName
import me.ahoo.wow.mongo.MongoNoneFixtures.newDatabase
import me.ahoo.wow.mongo.MongoNoneFixtures.stream
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * #8088: a refusal of one aggregate type that is definite, found while the store makes sure of the type, is thrown by
 * an append alone and answered [AppendOutcome.Unwritable] for that type's streams in a group, which commits the other
 * types' streams.
 */
class MongoTypeRefusalTest {
    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a type whose collection would be the counters' is refused by its name and the group goes on`(ddl: Ddl): Unit =
        runBlocking {
            val database = newDatabase()
            val context = MongoLogFixture.newContext("refused")
            log(database, context, Ddl.AUTO, listOf(ORDER))
            val log = log(database, context, ddl)
            val served = AggregateType(context, ORDER)
            val clashing = AggregateType(context, COUNTERS)
            val alone = assertThrows<IllegalStateException> {
                runBlocking { log.append(stream(clashing.ref("t", "z"))) }
            }
            // Under ddl none too: the name, not the counters collection's indexes read as the type's.
            val collection = MongoNames.of("wow_log", context, COUNTERS)
            alone.message.assert().isEqualTo(
                "The log collection $collection of the aggregate partition in $context would be the log's partition " +
                    "counters collection, so the aggregate cannot have one. Rename the aggregate."
            )
            val group = listOf(stream(served.ref("t", "a")), stream(clashing.ref("t", "x")))

            val outcomes = log.appendAll(group.map { Append.of(it) })

            outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.read(group[0].ref).toList().single().version.assert().isEqualTo(1)
            outcomes[1].assertRefusedAs(alone)
        }

    @Test
    fun `a failure of a type's check that is not a missing action still throws the whole call`(): Unit = runBlocking {
        // Refund's collection is a view, its format recorded: its index creation fails with an error of the server's
        // that is not Unauthorized (13), which nothing of the call follows.
        val database = newDatabase()
        val context = MongoLogFixture.newContext("refused")
        val log = log(database, context, Ddl.AUTO, listOf(ORDER))
        val failing = AggregateType(context, REFUND)
        val collection = MongoNames.of("wow_log", context, REFUND)
        val db = MongoLogFixture.client.getDatabase(database)
        db.getCollection(MongoFormat.COLLECTION)
            .insertOne(Document("_id", collection).append("version", MongoEventLog.FORMAT))
        db.createView(collection, logName(context), emptyList())
        val served = AggregateType(context, ORDER)
        val group = listOf(stream(served.ref("t", "a")), stream(failing.ref("t", "x")))

        val thrown = assertThrows<MongoException> { runBlocking { log.appendAll(group.map { Append.of(it) }) } }

        thrown.code.assert().isNotEqualTo(UNAUTHORIZED)
        log.read(group[0].ref).toList().assert().isEmpty()
    }

    private fun AppendOutcome.assertRefusedAs(alone: IllegalStateException) {
        val cause = (this as AppendOutcome.Unwritable).cause
        cause.assert().isInstanceOf(IllegalStateException::class.java)
        cause.message.assert().isEqualTo(alone.message)
    }

    private companion object {
        /** The aggregate whose collection would take the partition counters' name. */
        const val COUNTERS = "partition"

        const val REFUND = "refund"

        /** MongoDB's `Unauthorized`. */
        const val UNAUTHORIZED = 13
    }
}
