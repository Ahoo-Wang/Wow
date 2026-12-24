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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoFormat
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventLog
import org.bson.Document
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * A log collection another node registers once this log has read the registry, of a type this node does not serve: the
 * reads of a partition go through it too, so each checks its format before it reads it, under every `ddl` (#10880).
 */
class MongoRegisteredLogFormatsTest : MongoLogFixtures() {
    private val formats =
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(MongoFormat.COLLECTION)
    private val served = AggregateType(context, "served")
    private val order = AggregateType(context, "order")
    private val registered = collection(context, order.name)

    /** Every read of a partition; the tail reads up to the stream of [order]. */
    private val reads: Map<String, suspend (EventLog) -> Any?> = mapOf(
        "head" to { log -> log.head(0) },
        "heads" to { log -> log.heads(listOf(0)) },
        "frontier" to { log -> log.frontier(0) },
        "tail" to { log -> withTimeout(TAIL_MS) { log.tail(0).first { it.stream.ref.type == order } } },
    )

    @ParameterizedTest
    @EnumSource(Ddl::class)
    fun `a log collection registered in another format since the start is refused by every read of a partition`(
        ddl: Ddl,
    ): Unit = runBlocking {
        val log = startedBeforeOrder(ddl)
        listOf(1, -1).forEach { by ->
            MongoLogFixture.bumpFormat(registered, by)
            reads.forEach { (name, read) -> assertRefused(name, log, read).hasMessageContaining(registered) }
            MongoLogFixture.bumpFormat(registered, -by)
        }
        // The same log reads it once it is in the format it knows: nothing of a refusal stays behind.
        assertReads(log)
    }

    @ParameterizedTest
    @EnumSource(Ddl::class, names = ["AUTO", "VALIDATE"])
    fun `a log collection registered without a format record since the start is refused under a ddl that checks`(
        ddl: Ddl,
    ): Unit = runBlocking {
        val log = startedBeforeOrder(ddl)
        withoutRecord {
            reads.forEach { (name, read) ->
                assertRefused(name, log, read).hasMessageContaining(registered).hasMessageContaining("format")
            }
        }
        assertReads(log)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a log collection without a format record is read under ddl none, which checks no structure`(
        recordedLater: Boolean,
    ): Unit = runBlocking {
        val log = startedBeforeOrder(Ddl.NONE)
        withoutRecord { if (!recordedLater) assertReads(log) }
        assertReads(log)
    }

    /** A log of [ddl] that has read partition 0, and then a stream of [order], whose collection another node made. */
    private suspend fun startedBeforeOrder(ddl: Ddl): EventLog {
        val writer = MongoLogFixture.log(1, context)
        writer.append(stream("a", 1, aggregate = served)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        val log = MongoEventLog(
            MongoLogFixture.client,
            MongoLogFixture.DATABASE,
            context,
            1,
            options = MongoEventLogOptions(ddl = ddl),
        )
        log.createSchema()
        log.head(0).assert().isEqualTo(1L)
        log.frontier(0).assert().isEqualTo(1L)
        writer.append(stream("b", 1, aggregate = order)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        return log
    }

    private suspend fun assertReads(log: EventLog) {
        reads.getValue("tail")(log)
        log.head(0).assert().isNotNull().isGreaterThan(1L)
        log.heads(listOf(0))[0].assert().isEqualTo(log.head(0))
    }

    private suspend fun assertRefused(name: String, log: EventLog, read: suspend (EventLog) -> Any?) =
        runCatching { read(log) }.exceptionOrNull().assert().describedAs("$name of $registered")
            .isInstanceOf(IllegalStateException::class.java)

    /** Runs [block] while the format record of [order]'s collection is gone. */
    private suspend fun withoutRecord(block: suspend () -> Unit) {
        val record: Document = checkNotNull(formats.findOneAndDelete(Filters.eq("_id", registered)))
        block()
        formats.insertOne(record)
    }

    private companion object {
        const val TAIL_MS = 30_000L
    }
}
