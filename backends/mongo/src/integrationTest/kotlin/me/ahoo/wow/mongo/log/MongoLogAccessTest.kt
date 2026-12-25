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
import com.mongodb.client.model.Updates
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
            val walk = AccessWalk.first("", mapOf(0 to (log.head(0) ?: 0L), 1 to (log.head(1) ?: 0L)))
            log.accessWalks.holds(snapshot).assert().isFalse()
            log.accessWalks.walk(snapshot).assert().isNull()
            log.accessWalks.replace(snapshot, before = null, after = walk).assert().isFalse()
            log.accessWalks.replace(snapshot, before = walk, after = walk.copy(completed = true)).assert().isFalse()
            log.accessWalks.aggregates(snapshot, null, limit = 10).refs.assert().isEmpty()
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
            other.accessWalks.holds(snapshot).assert().isTrue()
            other.accessWalks.replace(snapshot, before = null, after = walk).assert().isTrue()
            log.accessWalks.walk(snapshot).assert().isEqualTo(walk)
            log.accessWalks.afterClaim(snapshot) { claimed ->
                claimed.walk.assert().isEqualTo(walk)
                val ref = snapshot.ref("tenant", "s-1")
                claimed.aggregates(null, limit = 10).refs.assert().containsExactly(ref)
                claimed.read(ref).toList().map { it.version }.assert().containsExactly(1)
                claimed.positionOf(ref, 1).assert().isNotNull()
            }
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
            assertThrows<StorageRefusedException>(row) {
                runBlocking {
                    log.accessWalks.stamp(
                        AccessStamp(ref, access, asOf = 2, epoch = 1, from = 1, until = 2)
                    )
                }
            }
            assertThrows<StorageRefusedException>(row) {
                runBlocking {
                    log.accessWalks.stampAll(listOf(AccessStamp(ref, access, asOf = 2, epoch = 1, from = 1, until = 2)))
                }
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

            val alone = assertThrows<StorageRefusedException> {
                runBlocking {
                    log.accessWalks.stamp(
                        AccessStamp(full.ref, grown, asOf = 2, epoch = 1, from = 1, until = 2)
                    )
                }
            }
            alone.driverFailure().code.assert().isEqualTo(UPDATE_TOO_LARGE)

            val small = order.ref("tenant", "small")
            val paged = assertThrows<StorageRefusedException> {
                runBlocking {
                    log.accessWalks.stampAll(
                        listOf(
                            AccessStamp(full.ref, grown, asOf = 2, epoch = 1, from = 1, until = 2),
                            AccessStamp(small, grown, asOf = 2, epoch = 1, from = 1, until = 2),
                        ),
                    )
                }
            }
            val refused = (paged.driverFailure() as MongoBulkWriteException).writeErrors
            refused.map { it.code }.assert().containsExactly(UPDATE_TOO_LARGE)
            log.read(full.ref).toList().single().access.assert().isNull()
            // Unordered: the page's other stamp is written.
            log.read(small).toList().single().access.assert().isEqualTo(grown)
        }

    @Test
    fun `lexicographic stamp advances higher version at lower epoch and treats absent access_as_of_epoch as zero`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext("lex")
            val log = MongoLogFixture.log(1, context)
            val order = AggregateType(context, "order")
            val ref = order.ref("tenant", "a")
            for (version in 1..4) {
                log.append(stream("a", version, aggregate = order))
            }
            val east = access("east")
            val west = access("west")

            // (asOf = 3, epoch = 2) followed by (asOf = 4, epoch = 1): higher version wins despite lower epoch.
            log.accessWalks.stamp(
                AccessStamp(ref, east, asOf = 3, epoch = 2, from = 1, until = 5)
            ).assert().isEqualTo(4)
            log.accessWalks.stamp(
                AccessStamp(ref, west, asOf = 4, epoch = 1, from = 1, until = 5)
            ).assert().isEqualTo(4)
            log.read(ref).toList().forEach {
                it.access.assert().isEqualTo(west)
                it.accessVersion.assert().isEqualTo(4)
                it.accessEpoch.assert().isEqualTo(1)
            }

            // Legacy document with access_version = 4 and absent access_as_of_epoch is treated as epoch 0.
            MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
                .getCollection(collection(context, "order"))
                .updateMany(
                    Filters.eq(MongoEventLog.AGGREGATE_ID, "a"),
                    Updates.unset(MongoEventLog.ACCESS_AS_OF_EPOCH),
                )
            log.read(ref).toList().forEach { it.accessEpoch.assert().isEqualTo(0) }
            log.accessWalks.stamp(
                AccessStamp(ref, east, asOf = 4, epoch = 0, from = 1, until = 5)
            ).assert().isEqualTo(4)
            log.read(ref).toList().forEach {
                it.access.assert().isEqualTo(east)
                it.accessEpoch.assert().isEqualTo(0)
            }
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
