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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.RawBsonDocument
import org.junit.jupiter.api.Test

/**
 * A stream whose document is exactly MongoDB's largest (16 MiB) is stored, alone and in a group, and one a byte larger
 * is refused, as `main`'s inserts did (#8171): the write that stands on the version key takes the same documents.
 */
class MongoLogSizeLimitTest : MongoLogFixtures() {
    private val log = MongoLogFixture.log(PARTITIONS, context, listOf(type.name))

    @Test
    fun `a stream at the size limit is stored and one a byte past it is refused, alone`(): Unit = runBlocking {
        val pad = padAtLimit()
        log.append(padded("edge-1", pad)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        storedSize("edge-1").assert().isEqualTo(LIMIT)
        log.append(padded("edge-2", pad + 1)).assert().isInstanceOf(AppendOutcome.Rejected::class.java)
    }

    @Test
    fun `a stream at the size limit is stored and one a byte past it is refused, in a group`(): Unit = runBlocking {
        val pad = padAtLimit()
        log.appendAll(listOf(Append.of(padded("edge-3", pad)))).single()
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        storedSize("edge-3").assert().isEqualTo(LIMIT)
        log.appendAll(listOf(Append.of(padded("edge-4", pad + 1)))).single()
            .assert().isInstanceOf(AppendOutcome.Rejected::class.java)
    }

    @Test
    fun `a stream a byte past the size limit is refused beside another, which commits, in a group`(): Unit =
        runBlocking {
            val pad = padAtLimit()
            val outcomes = log.appendAll(listOf(Append.of(padded("edge-5", pad + 1)), Append.of(padded("edge-6", 1))))
            outcomes[0].assert().isInstanceOf(AppendOutcome.Rejected::class.java)
            outcomes[1].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

    /** The pad that makes a stream of an id of [PROBE]'s length exactly [LIMIT] bytes as stored. */
    private suspend fun padAtLimit(): Int {
        log.append(padded(PROBE, 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        return 1 + LIMIT - storedSize(PROBE)
    }

    /** Ids of one length, so that only the pad sets a stream's size. */
    private fun padded(id: String, pad: Int) = EventStreamRecord(
        ref = type.ref("tenant", id),
        version = 1,
        commandId = "command-$id",
        requestId = "request-$id",
        commandType = "edge.Act",
        commitTime = 1_700_000_000_001L,
        events = listOf(EventRecord("edge.Padded", 1, """{"pad":"${"x".repeat(pad)}"}""")),
        scope = Scope.NONE,
    )

    private fun storedSize(id: String): Int =
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(collection(context, type.name), RawBsonDocument::class.java)
            .find(Filters.eq(MongoEventLog.AGGREGATE_ID, id)).toList().single().byteBuffer.remaining()

    private companion object {
        const val PARTITIONS = 1
        const val PROBE = "edge-0"

        /** MongoDB's largest document, `maxBsonObjectSize`. */
        const val LIMIT = 16 * 1024 * 1024
    }
}
