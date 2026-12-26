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

package me.ahoo.wow.mongo.query

import com.mongodb.ReadPreference
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.tck.EventQueryBackendSpec
import me.ahoo.wow.spi.access.AccessStamp
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import org.bson.Document
import org.bson.RawBsonDocument
import org.bson.codecs.DocumentCodec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Base64

/** The events backend contract against MongoDB (decision D235): each test's fresh context is a fresh log. */
class MongoEventQueryBackendTest : EventQueryBackendSpec() {
    override val matrixColumn: String = "mongo"

    override suspend fun store(streams: List<Append>) {
        val log = MongoLogFixture.log(PARTITIONS, type.context, listOf(type.name))
        streams.forEach { entry ->
            val stream = entry.stream
            val transport = entry.transport
            (log.append(stream, transport) is AppendOutcome.Committed).assert().isTrue()
        }
    }

    override fun binding(type: AggregateType): QueryBackendBinding<QueryBackend> =
        checkNotNull(
            MongoEventQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context).binding(type)
        )

    override suspend fun stamp(
        ref: AggregateRef,
        access: Map<String, Any?>,
        asOf: Int,
        from: Int,
        until: Int,
    ): Boolean {
        MongoLogFixture.log(PARTITIONS, type.context, listOf(type.name))
            .accessWalks.stamp(AccessStamp(ref, access, asOf, epoch = 0, from = from, until = until))
        return true
    }

    override suspend fun void(ref: AggregateRef, requestId: String): Boolean {
        MongoLogFixture.log(PARTITIONS, type.context, listOf(type.name)).voidRequest(ref, requestId)
        return true
    }

    @Test
    fun `the reads may go to a secondary`(): Unit = runBlocking {
        val schema = given().schema
        val secondary = checkNotNull(
            MongoEventQueryStorage(
                MongoLogFixture.client,
                MongoLogFixture.DATABASE,
                type.context,
                readPreference = ReadPreference.secondaryPreferred(),
            ).binding(type)
        ).backend
        // The test replica set has one member: the read falls back to the primary.
        secondary.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema)).toList().assert().hasSize(7)
    }

    @Test
    fun `a query reads the streams of the log collection, never its placeholders`(): Unit = runBlocking {
        val schema = given().schema
        // Decision D271: a sequence the log allocated and did not write holds a placeholder, which has no version.
        MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(
                MongoEventQueryStorage(MongoLogFixture.client, MongoLogFixture.DATABASE, type.context)
                    .collection(type.name)
            )
            .insertOne(Document("partition", 0).append("sequence", Long.MAX_VALUE).append("gap", "failed"))
        val backend = binding(type).backend
        backend.list(QueryAdmission.Trusted.list(ListQuery(MatchAllFilter), schema)).toList().assert().hasSize(7)
        backend.count(QueryAdmission.Trusted.count(CountQuery(MatchAllFilter), schema)).assert().isEqualTo(7L)
    }

    @Test
    fun `a cursor with null in the event unique key is rejected as invalid cursor`(): Unit = runBlocking {
        val schema = given().schema
        val backend = binding(type).backend
        val first = backend.cursor(QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, size = 1), schema))
        val bytes = Base64.getUrlDecoder().decode(checkNotNull(first.nextCursor))
        val header = bytes.copyOf(17)
        val codec = DocumentCodec()
        val original = (RawBsonDocument(bytes.copyOfRange(17, bytes.size)).decode(codec)["values"] as List<*>).toList()
        original.indices.forEach { slot ->
            val tampered = original.toMutableList().apply { set(slot, null) }
            val buf = RawBsonDocument(Document("values", tampered), codec).byteBuffer.asNIO()
            val forged = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(header + ByteArray(buf.remaining()).also { buf.get(it) })
            assertThrows<QueryRequestException> {
                backend.cursor(
                    QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, size = 1, cursor = forged), schema),
                )
            }.violation.assert().isEqualTo(QueryViolation.InvalidCursor)
        }
    }

    private companion object {
        const val PARTITIONS = 4
    }
}
