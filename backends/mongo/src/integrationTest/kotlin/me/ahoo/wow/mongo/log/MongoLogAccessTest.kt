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

import com.mongodb.MongoBulkWriteException
import com.mongodb.MongoException
import com.mongodb.client.model.Filters
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.access.AccessWalk
import me.ahoo.wow.spi.causesOf
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal

/**
 * The access attributes of the log: the walk of a type, its collection made on its first append, and the stamps MongoDB
 * can never take.
 */
class MongoLogAccessTest : MongoLogFixtures() {
    @Test
    fun `the access walk of a type without history creates no collection, and its first append creates it`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val log = MongoLogFixture.log(2, context)
            val order = AggregateType(context, "order")
            val snapshot = AggregateType(context, "snapshot")
            log.append(stream("o-1", 1, aggregate = order))
            // What a walk's run reads and writes of a type, all of it, before the type's first stream.
            val walk = AccessWalk("", mapOf(0 to (log.head(0) ?: 0L), 1 to (log.head(1) ?: 0L)))
            log.holds(snapshot).assert().isFalse()
            log.walk(snapshot).assert().isNull()
            log.claim(snapshot, walk, expected = null).assert().isFalse()
            log.advance(snapshot, walk, null, walked = 0, completed = true).assert().isFalse()
            log.aggregates(snapshot, null, limit = 10).refs.assert().isEmpty()
            val database = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            val registered = {
                database.getCollection(MongoEventLog.REGISTRY).find(Filters.eq(MongoEventLog.CONTEXT, context))
                    .map { it.getString(MongoEventLog.AGGREGATE) }.toList()
            }
            val name = collection(context, "snapshot")
            database.listCollectionNames().toList().assert().doesNotContain(name)
            // The blocks list the registered collections, and a seal writes into each: the type's is not among them.
            registered().assert().containsExactly("order")

            log.append(stream("s-1", 1, aggregate = snapshot))
                .assert().isInstanceOf(AppendOutcome.Committed::class.java)
            database.getCollection(name).listIndexes().mapNotNull { it.getString("name") }.toList()
                .assert().contains(MongoEventLog.VERSION_KEY, MongoEventLog.REQUEST_KEY)
            registered().assert().containsExactly("order", "snapshot")
            // Another node finds it through the registry, and claims its walk beside it.
            val other = MongoLogFixture.log(2, context)
            other.holds(snapshot).assert().isTrue()
            other.claim(snapshot, walk, expected = null).assert().isTrue()
            log.walk(snapshot).assert().isEqualTo(walk)
            log.aggregates(snapshot, null, limit = 10).refs.assert().containsExactly(snapshot.ref("tenant", "s-1"))
        }

    @Test
    fun `a stamp of a value MongoDB can never take is refused as a value, alone and in a page`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext()
        val log = MongoLogFixture.log(1, context)
        val order = AggregateType(context, "order")
        log.append(stream("a", 1, aggregate = order))
        val ref = order.ref("tenant", "a")
        mapOf(
            // Not BSON: beyond the 34 digits of a Decimal128.
            "a decimal of 35 digits" to access(BigDecimal("1.2345678901234567890123456789012345")),
            // The driver refuses the update before sending it, with an exception that is no MongoException.
            "beyond the document size limit" to access("x".repeat(OVERSIZED_BYTES)),
        ).forEach { (row, access) ->
            assertThrows<StorageRefusedException>(row) { runBlocking { log.stamp(ref, access, 2, 1, 2) } }
            assertThrows<StorageRefusedException>(row) {
                runBlocking { log.stampAll(listOf(AccessStamp(ref, access, 2, 1, 2))) }
            }
        }
        log.read(ref).toList().single().access.assert().isNull()
    }

    @Test
    fun `a stamp that would grow a stored stream past the size limit is refused as a value, alone and in a page`(): Unit =
        runBlocking {
            // The update is small, so the driver sends it, and the server refuses the document it would make: a stream
            // that just fitted when it was appended, whose aggregate's attributes grew since.
            val context = MongoLogFixture.newContext()
            val log = MongoLogFixture.log(1, context)
            val order = AggregateType(context, "order")
            val full = stream("full", 1, aggregate = order).copyWith(
                events = listOf(EventRecord("x.aggregate.Imported", 1, """{"blob":"${"x".repeat(FITTING_BYTES)}"}""")),
            )
            log.append(full).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.append(stream("small", 1, aggregate = order)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            val grown = access("x".repeat(AccessValues.MAX_VALUE_BYTES))

            val alone = assertThrows<StorageRefusedException> { runBlocking { log.stamp(full.ref, grown, 2, 1, 2) } }
            alone.driverFailure().code.assert().isEqualTo(UPDATE_TOO_LARGE)

            val small = order.ref("tenant", "small")
            val paged = assertThrows<StorageRefusedException> {
                runBlocking {
                    log.stampAll(listOf(AccessStamp(full.ref, grown, 2, 1, 2), AccessStamp(small, grown, 2, 1, 2)))
                }
            }
            val refused = (paged.driverFailure() as MongoBulkWriteException).writeErrors
            refused.map { it.code }.assert().containsExactly(UPDATE_TOO_LARGE)
            log.read(full.ref).toList().single().access.assert().isNull()
            // Unordered: the page's other stamp is written.
            log.read(small).toList().single().access.assert().isEqualTo(grown)
        }

    /** The driver's exception this refusal carries, below the copy coroutines make of it to recover its stack trace. */
    private fun StorageRefusedException.driverFailure(): MongoException =
        causesOf(this).filterIsInstance<MongoException>().single()

    private fun access(region: Any): Map<String, Any?> =
        linkedMapOf(AccessValues.OWNER to "owner", AccessValues.SPACE to null, "region" to region)

    private companion object {
        /** Beyond the 16 MiB document limit. */
        const val OVERSIZED_BYTES = 17 * 1024 * 1024

        /** An event that leaves a stream's document under the limit by less than one attribute's value and its key. */
        const val FITTING_BYTES = 16 * 1024 * 1024 - 2_000

        /** The server's code of an update whose document would be beyond the size limit. */
        const val UPDATE_TOO_LARGE = 17419
    }
}
