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

import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.mongo.MongoNoneFixtures.ORDER
import me.ahoo.wow.mongo.MongoNoneFixtures.createByHand
import me.ahoo.wow.mongo.MongoNoneFixtures.log
import me.ahoo.wow.mongo.MongoNoneFixtures.logName
import me.ahoo.wow.mongo.MongoNoneFixtures.newDatabase
import me.ahoo.wow.mongo.MongoNoneFixtures.stream
import me.ahoo.wow.mongo.MongoNoneFixtures.timer
import me.ahoo.wow.mongo.MongoNoneFixtures.timers
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.reservation.MongoReservationStore
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.time.Duration.Companion.hours

/**
 * A node under `ddl: none` uses a type whose collection nobody made yet, which another node then makes in a format this
 * version does not read (#10880): the node, which goes on running, refuses it at its next use, a write or a read. It
 * asks for the format no more once it found it readable, or the collection made without a record.
 */
class MongoNoneLaterFormatTest {
    private val database = newDatabase()
    private val context = MongoLogFixture.newContext("none")
    private val type = AggregateType(context, ORDER)
    private val ref = type.ref("t", "a")
    private val counted = CountedMongo.client

    /**
     * A port's collection of [type], how `ddl: auto` makes it with a first write, and the port's [uses] of it: its
     * [reads], and one write, which a missing collection would be made by.
     */
    private class Port(
        val name: String,
        val collection: String,
        val make: suspend () -> Unit,
        val reads: Map<String, suspend () -> Any?>,
        write: Pair<String, suspend () -> Any?>,
    ) {
        val uses = reads + write
    }

    private fun ports(): List<Port> = listOf(logPort(), timerPort(), reservationPort(), snapshotPort())

    private fun logPort(): Port {
        // The context's registry and counters, made as a node under `auto` starts; the type's collection is not.
        log(database, context, Ddl.AUTO)
        val log = log(database, context, Ddl.NONE, on = counted)
        return Port(
            "the log",
            logName(context),
            { log(database, context, Ddl.AUTO).append(stream(ref)) },
            mapOf("read" to { log.read(ref).toList() }, "head" to { log.head(0) }),
            "append" to {
                val outcome = log.append(stream(type.ref("t", "b")))
                if (outcome is AppendOutcome.Unwritable) throw outcome.cause
            },
        )
    }

    private fun timerPort(): Port {
        timers(database, context, Ddl.AUTO)
        val timers = timers(database, context, Ddl.NONE, on = counted)
        return Port(
            "the timers",
            timers.collectionName(ORDER),
            { timers(database, context, Ddl.AUTO).put(timer(ref)) },
            mapOf(
                "find" to { timers.find(ref, "k") },
                "due" to { timers.due((0 until MongoNoneFixtures.PARTITIONS).toSet(), 10, 10) },
            ),
            "put" to { timers.put(timer(ref)) },
        )
    }

    private fun reservationPort(): Port {
        fun store(ddl: Ddl) = MongoReservationStore(
            if (ddl == Ddl.NONE) counted else MongoLogFixture.client,
            database,
            ddl = ddl,
        )
        val scope = ReservationScope.of(type, "t", "name")
        val digest = scope.digestOf("ahoo")
        suspend fun reserve(on: MongoReservationStore) =
            on.reserve(scope, digest, ref, ReservationAttempt.of("attempt", "request", 1), 1.hours)
        val none = store(Ddl.NONE)
        return Port(
            "the reservations",
            MongoNames.of("wow_reservation", context, ORDER),
            { reserve(store(Ddl.AUTO)) },
            mapOf("find" to { none.find(scope, digest) }),
            "reserve" to { reserve(none) },
        )
    }

    private fun snapshotPort(): Port {
        fun store(ddl: Ddl) = MongoSnapshotStore(
            if (ddl == Ddl.NONE) counted else MongoLogFixture.client,
            database,
            context,
            ddl = ddl,
        )
        val snapshot = SnapshotRecord.of(
            ref,
            1,
            "fingerprint",
            """{"id":"a"}""",
            Scope.NONE,
            firstEventTime = 1L,
            lastEventTime = 1L,
        )
        val none = store(Ddl.NONE)
        return Port(
            "the snapshots",
            MongoNames.of("wow_snapshot", context, ORDER),
            { store(Ddl.AUTO).save(snapshot) },
            mapOf("load" to { none.load(ref) }),
            "save" to { none.save(snapshot) },
        )
    }

    private fun record(collection: String, version: Int) {
        MongoLogFixture.client.getDatabase(database).getCollection(MongoFormat.COLLECTION)
            .updateOne(Filters.eq("_id", collection), Updates.set("version", version))
            .matchedCount.assert().describedAs("$collection's record").isEqualTo(1)
    }

    /** The commands that ask for a format while [use] runs, by hand or by a store's other reads. */
    private suspend fun formatReads(use: suspend () -> Any?): List<CountedMongo.Sent> {
        val mark = CountedMongo.begin()
        use()
        return CountedMongo.since(mark).filter { it.collection == MongoFormat.COLLECTION || it.name == LISTING }
    }

    @TestFactory
    fun `a collection made in a later format after a none store used the type is refused at its next use`():
        List<DynamicTest> = ports().map { port ->
        dynamicTest(port.name) {
            runBlocking {
                // Whatever a read of a collection that does not exist answers.
                port.reads.values.forEach { runCatching { it() } }
                port.make()
                record(port.collection, LATER)
                port.uses.forEach { (use, call) ->
                    repeat(2) {
                        runCatching { call() }.exceptionOrNull().assert().describedAs(use)
                            .isInstanceOf(IllegalStateException::class.java)
                            .hasMessageContaining("${port.collection} is stored in format $LATER")
                    }
                }
                record(port.collection, 1)
                port.uses.forEach { (use, call) ->
                    call()
                    formatReads(call).assert().describedAs("$use, once the format was found readable").isEmpty()
                }
            }
        }
    }

    @TestFactory
    fun `a collection made by hand after a none store used the type is asked for its format once`(): List<DynamicTest> =
        ports().map { port ->
            dynamicTest(port.name) {
                runBlocking {
                    val (read, call) = port.uses.entries.first()
                    formatReads(call).assert().describedAs("$read of no collection").isNotEmpty()
                    createByHand(database, port.collection)
                    formatReads(call).assert().describedAs("$read, the collection just made").isNotEmpty()
                    formatReads(call).assert().describedAs("$read of a collection without a record").isEmpty()
                }
            }
        }

    private companion object {
        /** A format this version of Wow does not read. */
        const val LATER = 2
        const val LISTING = "listCollections"
    }
}
