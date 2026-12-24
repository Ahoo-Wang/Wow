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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.log.MongoLogCollections
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.spi.Ddl
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * The collections a store reads because its registry lists them, of types this node does not serve or that another node
 * registered after this one started (#10880): each one's format is checked before it is read, under every `ddl`. The log
 * reads them for a partition, the timer store for the due and the parked timers.
 */
class MongoRegisteredFormatsTest {
    /** A store over [collections] under [ddl], by how it reads what its registry lists. */
    private class Reader(val collections: RegisteredCollections, val nameOf: (String) -> String, val read: () -> Unit) {
        fun register(aggregate: String, version: Int?) = collections.register(nameOf(aggregate), aggregate, version)

        fun refusal(): String? = assertThrows<IllegalStateException> { read() }.message
    }

    private fun readers(ddl: Ddl): Map<String, Reader> {
        val logged = RegisteredCollections(MongoEventLog.REGISTRY, CONTEXT)
        val log = MongoLogCollections(
            client = logged.client,
            database = logged.database,
            registry = logged.database.getCollection(MongoEventLog.REGISTRY),
            context = CONTEXT,
            partitions = 2,
            countersName = "counters",
            ddl = ddl,
            sharded = false,
            appendMillis = 5_000L,
        )
        return mapOf("the log" to Reader(logged, log::logNameOf) { log.register() }) +
            listOf<Pair<String, suspend (MongoTimerStore) -> Unit>>(
                "the due timers" to { it.due(setOf(0, 1), 0L, 10) },
                "the parked timers" to { it.parked(AggregateType(CONTEXT, "order").ref("t", "o-1")) },
            ).associate { (call, read) ->
                val timed = RegisteredCollections(MongoTimerStore.REGISTRY, CONTEXT)
                val store = MongoTimerStore(
                    timed.client,
                    "wow",
                    CONTEXT,
                    2,
                    Dispatchers.Unconfined,
                    ddl,
                    MongoSharding.NONE,
                )
                call to Reader(timed, store::collectionName) { runBlocking { read(store) } }
            }
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a registered collection of a later format is refused, at the first read and once others were read`(ddl: Ddl) {
        readers(ddl).forEach { (name, store) ->
            store.register("order", LATER)
            store.refusal().assert().describedAs(name)
                .contains("${store.nameOf("order")} is stored in format $LATER; this version of Wow reads format 1.")
            // Refused, it is not taken as known: the next read refuses it again, until its format is one it reads.
            store.refusal().assert().describedAs(name).contains(store.nameOf("order"))
            store.register("order", 1)
            store.read()

            store.register("refund", LATER)
            repeat(2) { store.refusal().assert().describedAs(name).contains(store.nameOf("refund")) }
        }
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a registered collection that exists without a record is refused by a ddl that checks alone`(ddl: Ddl) {
        readers(ddl).forEach { (name, store) ->
            store.register("order", 1)
            store.read()
            store.register("refund", null)
            if (ddl.checks) {
                store.refusal().assert().describedAs(name)
                    .startsWith("${store.nameOf("refund")} exists without a format record")
            } else {
                store.read()
                // Made by hand, it gets no record later: it is not asked for at each read.
                val reads = store.collections.formatReads
                repeat(2) { store.read() }
                store.collections.formatReads.assert().describedAs(name).isEqualTo(reads)
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a registered collection that did not exist at a read is checked once it does, however known it is`(ddl: Ddl) {
        readers(ddl).forEach { (name, store) ->
            // A node under `none` records a type at its first use, before anybody made its collection.
            store.register("order", null)
            store.collections.existing.clear()
            repeat(2) { store.read() }

            store.register("order", LATER)
            repeat(2) { store.refusal().assert().describedAs(name).contains(store.nameOf("order")) }

            store.register("order", 1)
            store.read()
            val reads = store.collections.formatReads
            repeat(2) { store.read() }
            store.collections.formatReads.assert().describedAs("$name, once it was found readable").isEqualTo(reads)
        }
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a registered collection's format is read once, not at each read`(ddl: Ddl) {
        readers(ddl).forEach { (name, store) ->
            store.register("order", 1)
            repeat(3) { store.read() }
            store.collections.formatReads.assert().describedAs(name).isEqualTo(1)
        }
    }

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `validateRegistered answers the names whose record matches, and no collection that does not exist`(ddl: Ddl) {
        val collections = RegisteredCollections(MongoEventLog.REGISTRY, CONTEXT)
        collections.register("a", "a", 1)
        val asked = listOf("a" to 1, "missing" to 1)
        MongoFormat.validateRegistered(collections.database, ddl, asked).assert().containsExactly("a")
        val reads = collections.formatReads
        MongoFormat.validateRegistered(collections.database, ddl, emptyList()).assert().isEmpty()
        collections.formatReads.assert().isEqualTo(reads)
    }

    @ParameterizedTest
    @EnumSource(Ddl::class, names = ["AUTO", "VALIDATE"])
    fun `a collection another node makes between the two reads is taken with its record, not refused`(ddl: Ddl) {
        val collections = RegisteredCollections(MongoEventLog.REGISTRY, CONTEXT)
        collections.register("a", "a", null)
        collections.onListing = { collections.records["a"] = 1 }
        MongoFormat.validateRegistered(collections.database, ddl, listOf("a" to 1)).assert().containsExactly("a")

        collections.records.clear()
        collections.onListing = { collections.records["a"] = LATER }
        assertThrows<IllegalStateException> {
            MongoFormat.validateRegistered(collections.database, ddl, listOf("a" to 1))
        }.message.assert().contains("a is stored in format $LATER")
    }

    private companion object {
        const val CONTEXT = "shop"

        /** A format this version of Wow does not read. */
        const val LATER = 2
    }
}
