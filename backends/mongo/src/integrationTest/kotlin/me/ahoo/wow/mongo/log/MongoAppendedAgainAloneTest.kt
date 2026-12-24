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

import com.mongodb.MongoException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.unwritten
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.Document
import org.junit.jupiter.api.Test

/**
 * The streams of a group that are appended again, each alone, since a document beyond the size limit kept the group's
 * insert from them: what one that fails leaves of the others (EventLog.appendAll).
 */
class MongoAppendedAgainAloneTest : MongoLogFixtures() {
    @Test
    fun `a stream appended alone that the server refuses is unwritable alone, the streams around it commit`(): Unit =
        runBlocking {
            val refused = wroteNothing()
            val outcomes = refusedBetween(refused)
            outcomes[2].unwritten<MongoException>().assert().isSameAs(refused)
            outcomes[3].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        }

    @Test
    fun `a stream appended alone that finds the store out of reach is unwritable, and the one after it not tried`(): Unit =
        runBlocking {
            val outcomes = refusedBetween(IllegalStateException(CLIENT_CLOSED))
            outcomes[2].unwritten<StorageUnavailableException>()
            outcomes[3].assert().isEqualTo(outcomes[2])
        }

    /**
     * The outcomes of a group of `before`, one beyond the size limit, `after` and `last`, where [refused] fails the
     * insert of `after`. The driver refuses the oversized document as it reaches it, so the streams around it are
     * appended again, each alone: the insert of `after` fails once `before` committed.
     */
    private suspend fun refusedBetween(refused: RuntimeException): List<AppendOutcome> {
        val context = MongoLogFixture.newContext()
        val client = faulty { document: Document, insert: () -> Unit ->
            if (!document.containsKey(MongoEventLog.GAP) && document.toJson().contains("after")) throw refused
            insert()
        }
        val log = MongoEventLog(client, MongoLogFixture.DATABASE, context, 1).also { it.createSchema() }
        val type = AggregateType(context, "order")
        val big = oversized(stream(type.ref("tenant", "big")))
        val outcomes = log.appendAll(
            listOf(
                Append.of(stream(type.ref("tenant", "before"))),
                Append.of(big),
                Append.of(stream(type.ref("tenant", "after"))),
                Append.of(stream(type.ref("tenant", "last"))),
            ),
        )
        outcomes[0].assert().isInstanceOf(AppendOutcome.Committed::class.java)
        outcomes[1].assert().isInstanceOf(AppendOutcome.Rejected::class.java)
        MongoLogFixture.log(1, context).read(type.ref("tenant", "last")).toList().size.assert()
            .isEqualTo(if (outcomes[3] is AppendOutcome.Committed) 1 else 0)
        return outcomes
    }

    @Test
    fun `a stream appended alone that the server refuses while nothing of the group committed is unwritable`(): Unit =
        runBlocking {
            val context = MongoLogFixture.newContext()
            val refused = wroteNothing()
            val client = faulty { document: Document, insert: () -> Unit ->
                if (!document.containsKey(MongoEventLog.GAP) && document.toJson().contains("after")) throw refused
                insert()
            }
            val log = MongoEventLog(client, MongoLogFixture.DATABASE, context, 1).also { it.createSchema() }
            val type = AggregateType(context, "order")
            // The oversized stream is refused before anything is written, and the stream after it fails alone.
            val big = oversized(stream(type.ref("tenant", "big")))
            val streams = listOf(Append.of(big), Append.of(stream(type.ref("tenant", "after"))))
            val outcomes = log.appendAll(streams)
            outcomes[0].assert().isInstanceOf(AppendOutcome.Rejected::class.java)
            outcomes[1].unwritten<MongoException>().assert().isSameAs(refused)
        }

    private fun oversized(stream: EventStreamRecord): EventStreamRecord = stream.copyWith(
        events = listOf(EventRecord("x.aggregate.Imported", 1, """{"blob":"${"x".repeat(OVERSIZED_BYTES)}"}""")),
    )

    private companion object {
        /** An event beyond the 16 MiB document limit. */
        const val OVERSIZED_BYTES = 17 * 1024 * 1024

        /** The driver's message on a call to a closed client. */
        const val CLIENT_CLOSED = "state should be: open"
    }
}
