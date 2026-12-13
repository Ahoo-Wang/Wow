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
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test

/**
 * A log collection dropped under a running log (#8171): MongoDB creates it again on the next write, and an append into
 * it must still stand on the version key and the request key, alone or in a group. Each row appends once, drops the
 * collection, then appends twice at one version (two requests) or one request twice, and holds the log's invariants:
 * one document a version, one a request. The control keeps the collection standing.
 */
class MongoDroppedLogCollectionTest : MongoLogFixtures() {
    private val log = MongoLogFixture.log(PARTITIONS, context, listOf(type.name))

    @Test
    fun `two appends of one version after a drop store one stream`(): Unit = runBlocking {
        holdsOneVersion(dropped = true) { log.append(it) }
    }

    @Test
    fun `one request appended twice after a drop is stored once`(): Unit = runBlocking {
        holdsOneRequest(dropped = true) { log.append(it) }
    }

    @Test
    fun `two grouped appends of one version after a drop store one stream`(): Unit = runBlocking {
        holdsOneVersion(dropped = true) { log.appendAll(listOf(Append.of(it))).single() }
    }

    @Test
    fun `one request appended twice in groups after a drop is stored once`(): Unit = runBlocking {
        holdsOneRequest(dropped = true) { log.appendAll(listOf(Append.of(it))).single() }
    }

    @Test
    fun `a request voided after a drop is voided once`(): Unit = runBlocking {
        dropAfterFirstAppend(dropped = true)
        val ref = type.ref("tenant", "voided-${System.nanoTime()}")
        repeat(VOIDS) { runCatching { log.voidRequest(ref, "voided") } }
        documents(Filters.eq(MongoEventLog.REQUEST_ID, "voided")).assert().describedAs("voids of the request")
            .isEqualTo(1L)
    }

    @Test
    fun `control - with the collection standing one version and one request are stored once`(): Unit = runBlocking {
        holdsOneVersion(dropped = false) { log.append(it) }
        holdsOneRequest(dropped = false) { log.append(it) }
    }

    private suspend fun holdsOneVersion(dropped: Boolean, append: suspend (EventStreamRecord) -> AppendOutcome) {
        val id = "version-$dropped-${System.nanoTime()}"
        dropAfterFirstAppend(dropped)
        append(stream(id, 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        append(stream(id, 1)).assert().isNotInstanceOf(AppendOutcome.Committed::class.java)
        documents(Filters.eq(MongoEventLog.AGGREGATE_ID, id)).assert().describedAs("streams of $id at version 1")
            .isEqualTo(1L)
    }

    private suspend fun holdsOneRequest(dropped: Boolean, append: suspend (EventStreamRecord) -> AppendOutcome) {
        val id = "request-$dropped-${System.nanoTime()}"
        dropAfterFirstAppend(dropped)
        val stream = stream(id, 1)
        append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        append(stream).assert().isNotInstanceOf(AppendOutcome.Committed::class.java)
        documents(Filters.eq(MongoEventLog.REQUEST_ID, stream.requestId)).assert()
            .describedAs("streams of request ${stream.requestId}").isEqualTo(1L)
    }

    /** One append makes sure of the collection in this log; [dropped] then drops it, as an operator would. */
    private suspend fun dropAfterFirstAppend(dropped: Boolean) {
        log.append(stream("before-${System.nanoTime()}", 1)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
        if (dropped) logCollection().drop()
    }

    private fun documents(filter: Bson): Long = logCollection().countDocuments(filter)

    private fun logCollection() =
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).getCollection(collection(context, type.name))

    private companion object {
        const val PARTITIONS = 1
        const val VOIDS = 3
    }
}
