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

package me.ahoo.wow.migrate

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.migrate.example.NineXExample
import org.bson.Document
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * #10394: the reads by commit time, over what a person changed in a 9.x store after the import: a stream whose
 * `createTime` is no number is refused by its name, never passed over, and one of an instance the map excludes is not
 * read, whatever it holds.
 */
class CommitTimeReadsTest {
    private val database = NineXMongoStore.example()
    private val source = MongoNineXEventSource(database)
    private val order = NineXAggregate("example-service", "order")
    private val log = InMemoryEventLog(4)
    private val checkpoints = InMemoryCheckpointRepository()
    private val excluding = NineXExample.planExcluding("changed")
    private val started = System.currentTimeMillis()

    private fun importer(plan: MigrationPlan) = EventStreamImporter(source, plan, { log }, checkpoints)

    private fun insert(id: String, version: Any?, createTime: Any?) {
        NineXMongoStore.insert(database, NineXExample.resource("order-stream-v1.json")) {
            it.append(
                "_id",
                "s-$id"
            ).append("aggregateId", id).append("commandId", "c-$id").append("requestId", "r-$id")
                .append("version", version).append("createTime", createTime)
            if (createTime == ABSENT) it.remove("createTime")
        }
    }

    private suspend fun versionsOf(id: String): List<Int> =
        log.read(NineXExample.orderModel.type.ref("(0)", id)).toList().map { it.version }

    @Test
    fun `the tail refuses a stream whose commit time is no number, wherever it sorts`(): Unit = runBlocking {
        importer(NineXExample.plan).importAll(order)
        mapOf(
            null to "has no createTime.",
            ABSENT to "has no createTime.",
            Double.NaN to "has createTime \"NaN\", not a whole number a Long holds.",
            "2026" to "has createTime \"2026\", not a whole number a Long holds.",
        ).forEach { (createTime, why) ->
            insert("changed", 1, createTime)
            assertThrows<MigrationException> { runBlocking { importer(NineXExample.plan).tailOnce(order) } }.message
                .assert().describedAs("$createTime").isEqualTo("9.x stream s-changed $why")
            database.getCollection("order_event_stream").deleteOne(Document("_id", "s-changed"))
        }
    }

    @Test
    fun `an excluded instance stops neither the tail nor the checks of compare`(): Unit = runBlocking {
        importer(excluding).importAll(order)
        insert("later", 1, started + 1)
        listOf<Pair<Any?, Any?>>(
            1 to null,
            1 to "2026",
            "3" to started + 2,
            2.5 to started + 2
        ).forEach { (version, at) ->
            insert("changed", version, at)
            importer(excluding).tailOnce(order)
            versionsOf("later").assert().containsExactly(1)
            versionsOf("changed").assert().isEmpty()
            ImportCoverage(source, excluding, { log }, checkpoints, CoverageOptions(marginMillis = 0)).check(order)
                .passed.assert().isTrue()
            database.getCollection("order_event_stream").deleteOne(Document("_id", "s-changed"))
        }
    }

    @Test
    fun `a stream that records no aggregate id is of the empty one, and excluded with it`(): Unit = runBlocking {
        val emptyExcluded = NineXExample.planExcluding(RefusedIds.EMPTY)
        importer(emptyExcluded).importAll(order)
        insert("later", 1, started + 1)
        insert("changed", 1, "2026")
        database.getCollection("order_event_stream").updateOne(
            Document("_id", "s-changed"),
            Document("\$unset", Document("aggregateId", "")),
        )
        importer(emptyExcluded).tailOnce(order).imported.assert().isEqualTo(1)
        source.changedSince(order, started, setOf("")).keys.map { it.id }.assert().containsExactly("later")
    }

    private companion object {
        /** The commit time of a stream whose document has none. */
        const val ABSENT = "(absent)"
    }
}
