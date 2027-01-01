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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.CountedMongo
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test

/**
 * A void is answered by what a failover cannot roll back: a taker gives a key away on the answer, so a stream, or
 * another taker's void, that only the primary holds yet is waited for until a majority has it, never answered before.
 *
 * A test container is a single-node replica set, whose majority is the primary: what only the primary holds is stood in
 * for by a fault that hides it from the log's majority reads, as [MongoVersionKeyHolderTest] does, and that the answer
 * waits is told by the read concern sent. `MongoFailoverTest` holds the wait itself, on a replica set of three.
 */
class MongoVoidHolderTest : MongoLogFixtures() {
    private val logContext = MongoLogFixture.newContext()
    private val order = AggregateType(logContext, "order")

    /** Another node's log, whose reads the fault does not reach. */
    private val other = MongoLogFixture.log(1, logContext, listOf("order"))

    /** A log whose majority reads miss what holds [requestId]'s key. */
    private fun hidingLog(requestId: String): MongoEventLog {
        val hidden = Filters.ne(MongoEventLog.REQUEST_ID, requestId)
        val client = faulty(majority = { Filters.and(it, hidden) }, real = CountedMongo.client)
        return MongoEventLog(client, MongoLogFixture.DATABASE, logContext, 1).also { it.createSchema() }
    }

    /** What [requestId]'s void on [hidingLog] answers, and the reads of the `order` collection it sent. */
    private fun voided(requestId: String): Pair<RequestLookup, List<CountedMongo.Sent>> {
        val log = hidingLog(requestId)
        // The collection made sure of first, so what is counted is the void's alone.
        runBlocking { log.voidRequest(order.ref("tenant", "warm"), "warm", null) }
        val (answer, sent) = CountedMongo.commandsOf {
            runBlocking { log.voidRequest(order.ref("tenant", "a"), requestId, null) }
        }
        return answer to sent.filter { it.name == "find" && it.collection == collection(logContext, "order") }
    }

    @Test
    fun `what only the primary holds is answered once a majority has it, a stream and another's void alike`(): Unit =
        runBlocking {
            val stream = stream("a", 1, requestId = "committed", aggregate = order)
            other.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            other.voidRequest(stream.ref, "voided", null).assert().isEqualTo(RequestLookup.Voided.of(null))

            val (committed, committedReads) = voided("committed")
            (committed as EventStreamRecord).ref.assert().isEqualTo(stream.ref)
            val (void, voidReads) = voided("voided")
            void.assert().isEqualTo(RequestLookup.Voided.of(null))
            listOf(committedReads, voidReads).forEach { reads ->
                // Not as the primary stands (`local`): that may be rolled back once the key has another owner.
                reads.map { it.readConcern }.assert().containsExactly("majority", "linearizable")
                reads.last().maxTimeMS.assert().isNotNull()
            }
        }

    @Test
    fun `a holder that a failover rolled back since it refused the void leaves the void to be tried again`(): Unit =
        runBlocking {
            other.append(stream("a", 1, requestId = "gone", aggregate = order))
            // No read finds it any more, neither the majority's nor the one that waits for a majority.
            val hidden = Filters.ne(MongoEventLog.REQUEST_ID, "gone")
            val client = faulty(slowed = { Filters.and(it, hidden) })
            val log = MongoEventLog(client, MongoLogFixture.DATABASE, logContext, 1)
            assertThrownBy<StorageBusyException> {
                runBlocking { log.voidRequest(order.ref("tenant", "a"), "gone", null) }
            }.hasMessageContaining("retry later")
        }
}
