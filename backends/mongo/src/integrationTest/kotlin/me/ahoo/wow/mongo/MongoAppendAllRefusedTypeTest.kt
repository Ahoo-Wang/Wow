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

import com.mongodb.client.MongoClients
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.mongo.MongoNoneFixtures.ORDER
import me.ahoo.wow.mongo.MongoNoneFixtures.collectionExists
import me.ahoo.wow.mongo.MongoNoneFixtures.log
import me.ahoo.wow.mongo.MongoNoneFixtures.newDatabase
import me.ahoo.wow.mongo.MongoNoneFixtures.stream
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * #7622: a group whose one aggregate type's log collection the store refuses (missing under `ddl: none`) answers each
 * stream of that type [AppendOutcome.Unwritable], carrying what its append alone throws, and commits the other
 * types'; a group of refused streams alone is answered so too. MongoDB out of reach still fails the whole call.
 */
class MongoAppendAllRefusedTypeTest {
    @Test
    fun `a group fails the refused type's streams alone and commits the others`(): Unit = runBlocking {
        val database = newDatabase()
        val context = MongoLogFixture.newContext("refused")
        val served = AggregateType(context, ORDER)
        val forgotten = AggregateType(context, REFUND)
        // A migration made order's collection and forgot refund's.
        log(database, context, Ddl.AUTO, listOf(ORDER))
        val log = log(database, context, Ddl.NONE)
        val alone = assertThrows<IllegalStateException> {
            runBlocking { log.append(stream(forgotten.ref("t", "z"))) }
        }

        // Two aggregates of the refused type, one with a later stream: each answered by the refusal, none appended.
        val x = forgotten.ref("t", "x")
        val group = listOf(
            stream(served.ref("t", "a")),
            stream(x),
            stream(served.ref("t", "b")),
            later(x),
            stream(forgotten.ref("t", "y")),
        )
        val outcomes = log.appendAll(group.map { Append.of(it) })

        outcomes.size.assert().isEqualTo(group.size)
        listOf(0, 2).forEach { at ->
            outcomes[at].assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.read(group[at].ref).toList().single().version.assert().isEqualTo(1)
        }
        listOf(1, 3, 4).forEach { at -> outcomes[at].assertRefusedAs(alone) }
        collectionExists(database, MongoNames.of("wow_log", context, REFUND)).assert().isFalse()
    }

    @Test
    fun `a group of refused streams alone, or of one, is answered, not thrown`(): Unit = runBlocking {
        val database = newDatabase()
        val context = MongoLogFixture.newContext("refused")
        val forgotten = AggregateType(context, REFUND)
        val log = log(database, context, Ddl.NONE)
        val alone = assertThrows<IllegalStateException> {
            runBlocking { log.append(stream(forgotten.ref("t", "z"))) }
        }

        val x = forgotten.ref("t", "x")
        log.appendAll(listOf(stream(x), later(x), stream(forgotten.ref("t", "y"))).map { Append.of(it) })
            .forEach { it.assertRefusedAs(alone) }
        log.appendAll(listOf(Append.of(stream(forgotten.ref("t", "w"))))).single().assertRefusedAs(alone)
    }

    @Test
    fun `a refused collection is asked for again on the next call, never answered from a cache`(): Unit = runBlocking {
        val database = newDatabase()
        val context = MongoLogFixture.newContext("refused")
        val forgotten = AggregateType(context, REFUND)
        val log = log(database, context, Ddl.NONE, on = CountedMongo.client)
        val refund = MongoNames.of("wow_log", context, REFUND)

        val calls = listOf("x", "y").map { id ->
            val streams = listOf(id, "$id-2").map { Append.of(stream(forgotten.ref("t", it))) }
            val (outcomes, sent) = CountedMongo.commandsOf { runBlocking { log.appendAll(streams) } }
            outcomes.forEach { it.assert().isInstanceOf(AppendOutcome.Unwritable::class.java) }
            sent.filter { it.name == "listIndexes" && it.collection == refund }
        }

        // Each call is the store's own answer in that call: it lists the collection's indexes again.
        calls.forEach { it.assert().hasSize(1) }
    }

    @Test
    fun `a group on a closed client still fails the whole call as unavailable`(): Unit = runBlocking {
        val context = MongoLogFixture.newContext("refused")
        val closing = MongoClients.create(WowContainers.mongoUrl)
        val log = log(newDatabase(), context, Ddl.NONE, on = closing)
        closing.close()
        val streams = listOf(AggregateType(context, ORDER).ref("t", "a"), AggregateType(context, REFUND).ref("t", "b"))
            .map { Append.of(stream(it)) }
        assertThrows<StorageUnavailableException> { runBlocking { log.appendAll(streams) } }
    }

    private fun AppendOutcome.assertRefusedAs(alone: IllegalStateException) {
        val cause = (this as AppendOutcome.Unwritable).cause
        cause.assert().isInstanceOf(IllegalStateException::class.java)
        cause.message.assert().isEqualTo(alone.message)
    }

    /** [ref]'s second stream, after [stream]'s first. */
    private fun later(ref: AggregateRef): EventStreamRecord = stream(ref).let { first ->
        EventStreamRecord(
            ref,
            2,
            "${first.commandId}-2",
            "${first.requestId}-2",
            first.commandType,
            first.commitTime,
            first.events,
            first.scope,
        )
    }

    private companion object {
        const val REFUND = "refund"
    }
}
