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

import com.mongodb.MongoCommandException
import com.mongodb.MongoExecutionTimeoutException
import com.mongodb.ServerAddress
import com.mongodb.client.model.Filters
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.mongo.MongoOperators
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.CursorKey
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.QueryPathSegment
import me.ahoo.wow.query.schema.QueryPathTemplate
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.log.Partitioner
import org.bson.BsonDocument
import org.bson.BsonString
import org.bson.Document
import org.bson.types.Decimal128
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration

class MongoQueryPartsTest {
    private val schema = MongoQueryTestSchemas.SCHEMA

    private fun admitted(projection: Projection) =
        QueryAdmission.Trusted.list(ListQuery(MatchAllFilter, projection = projection), schema)

    private fun cursorKey(type: QueryValueType, mayHoldNull: Boolean = true): CursorKey =
        CursorKey(setOf(type), null, mayHoldNull)

    @Test
    fun `a position keeps each BSON scalar exactly`() {
        val keys = listOf(
            cursorKey(QueryValueType.STRING, mayHoldNull = true),
            cursorKey(QueryValueType.STRING, mayHoldNull = false),
            cursorKey(QueryValueType.BOOLEAN, mayHoldNull = false),
            cursorKey(QueryValueType.INTEGER, mayHoldNull = false),
            cursorKey(QueryValueType.INTEGER, mayHoldNull = false),
            cursorKey(QueryValueType.DECIMAL, mayHoldNull = false),
            cursorKey(QueryValueType.DECIMAL, mayHoldNull = false),
        )
        val position = CursorPosition(listOf(null, "a", true, 1, 2L, 1.5, Decimal128(BigDecimal("0.10"))))
        val encoded = MongoCursorCodec.encode(position)
        MongoCursorCodec.decode(encoded, keys).assert().isEqualTo(position)
        assertThrownBy<IllegalArgumentException> { MongoCursorCodec.encode(CursorPosition(listOf(Document()))) }
        assertThrownBy<IllegalArgumentException> { MongoCursorCodec.decode(encoded, keys.take(2)) }
        assertThrownBy<IllegalArgumentException> { MongoCursorCodec.decode(encoded, emptyList()) }
        assertThrownBy<IllegalArgumentException> {
            MongoCursorCodec.encode(CursorPosition(List(Sort.MAX_FIELDS + 1) { 1 }))
        }
        val intKeys = listOf(cursorKey(QueryValueType.INTEGER))
        val scalar = org.bson.RawBsonDocument(
            BsonDocument.parse("""{"values": 1}"""),
            org.bson.codecs.BsonDocumentCodec(),
        ).byteBuffer.asNIO()
        assertThrownBy<IllegalArgumentException> {
            MongoCursorCodec.decode(ByteArray(scalar.remaining()).also { scalar.get(it) }, intKeys)
        }
        val other = BsonDocument.parse("""{"other": [1]}""")
        val bytes = org.bson.RawBsonDocument(other, org.bson.codecs.BsonDocumentCodec()).byteBuffer.asNIO()
        assertThrownBy<IllegalArgumentException> {
            MongoCursorCodec.decode(ByteArray(bytes.remaining()).also { bytes.get(it) }, intKeys)
        }
        // A later minor version may attach optional metadata keys alongside "values".
        val extended = BsonDocument.parse("""{"values": ["a", 1], "format": 1, "hint": "v10.1"}""")
        val extendedBytes = org.bson.RawBsonDocument(extended, org.bson.codecs.BsonDocumentCodec()).byteBuffer.asNIO()
        MongoCursorCodec.decode(
            ByteArray(extendedBytes.remaining()).also { extendedBytes.get(it) },
            listOf(cursorKey(QueryValueType.STRING), cursorKey(QueryValueType.INTEGER)),
        ).assert().isEqualTo(CursorPosition(listOf("a", 1)))
        // Decimal128 negative zero (-0 and -0.00) round-trips intact without tripping BigDecimal conversion.
        val negZeros = CursorPosition(listOf(Decimal128.NEGATIVE_ZERO, Decimal128.parse("-0.00")))
        val decKeys = listOf(cursorKey(QueryValueType.DECIMAL), cursorKey(QueryValueType.DECIMAL))
        MongoCursorCodec.decode(MongoCursorCodec.encode(negZeros), decKeys).assert().isEqualTo(negZeros)
    }

    @Test
    fun `MongoCursorCodec rejects non-finite numbers on encode and mismatched or non-finite values on decode`() {
        listOf(Double.NaN, Double.POSITIVE_INFINITY, Decimal128.NaN, Decimal128.POSITIVE_INFINITY).forEach { bad ->
            assertThrownBy<IllegalArgumentException> { MongoCursorCodec.encode(CursorPosition(listOf(bad))) }
        }
        listOf(
            Document("values", listOf(Decimal128.NaN)) to listOf(cursorKey(QueryValueType.DECIMAL)),
            Document("values", listOf(Decimal128.NEGATIVE_INFINITY)) to listOf(cursorKey(QueryValueType.DECIMAL)),
            Document("values", listOf(Double.NaN)) to listOf(cursorKey(QueryValueType.DECIMAL)),
            Document("values", listOf("text")) to listOf(cursorKey(QueryValueType.INTEGER)),
            Document("values", listOf(null)) to listOf(cursorKey(QueryValueType.STRING, mayHoldNull = false)),
        ).forEach { (doc, targetKeys) ->
            val buf = org.bson.RawBsonDocument(doc, org.bson.codecs.DocumentCodec()).byteBuffer.asNIO()
            assertThrownBy<IllegalArgumentException> {
                MongoCursorCodec.decode(ByteArray(buf.remaining()).also { buf.get(it) }, targetKeys)
            }
        }
    }

    @Test
    fun `the rows after a position honor each direction and its nulls`() {
        val sort =
            listOf(
                Sort(QueryField("state.name"), Sort.Direction.ASC),
                Sort(QueryField("aggregate_id"), Sort.Direction.DESC)
            )
        MongoKeyset.after(sort, listOf("n", "a")).toBsonDocument().toJson().assert().isEqualTo(
            """{"${'$'}or": [{"state.name": {"${'$'}gt": "n"}}, {"${'$'}and": [{"state.name": "n"}, """ +
                """{"${'$'}or": [{"aggregate_id": {"${'$'}lt": "a"}}, {"aggregate_id": null}]}]}]}""",
        )
        MongoKeyset.after(sort, listOf(null, null)).toBsonDocument().toJson().assert().isEqualTo(
            """{"state.name": {"${'$'}ne": null}}""",
        )
        val allDesc = listOf(
            Sort(QueryField("state.name"), Sort.Direction.DESC),
            Sort(QueryField("aggregate_id"), Sort.Direction.DESC),
        )
        MongoKeyset.after(allDesc, listOf(null, null)).toBsonDocument().toJson().assert().isEqualTo(
            """{"_id": {"${'$'}in": []}}""",
        )
        assertThrownBy<IllegalArgumentException> { MongoKeyset.after(sort, listOf("n")) }
        assertThrownBy<IllegalArgumentException> { MongoKeyset.checked(sort, listOf("n")) }
        assertThrownBy<IllegalArgumentException> { MongoKeyset.checked(sort, listOf("n", Document())) }
        MongoKeyset.checked(sort, listOf("n", "a")).assert().containsExactly("n", "a")
        MongoKeyset.sort(emptyList()).assert().isNull()
        MongoKeyset.valueAt(Document("state", Document("name", "n")), "state.name").assert().isEqualTo("n")
        MongoKeyset.valueAt(Document("state", "text"), "state.name").assert().isNull()
    }

    private fun sort(vararg fields: Pair<String, Sort.Direction>): List<Sort> =
        fields.map { (path, direction) -> Sort(QueryField(path), direction) }

    private fun key(tenantId: String, aggregateId: String): BsonDocument =
        BsonDocument("t", BsonString(tenantId)).append("a", BsonString(aggregateId))

    private fun assertInvalidCursor(keyed: MongoKeyedSort, position: List<Any?>) {
        val refused = runCatching { keyed.values(position) }.exceptionOrNull()
        (refused as QueryRequestException).violation.assert().isEqualTo(QueryViolation.InvalidCursor)
    }

    @Test
    fun `a cursor sort ending with the tenant and the aggregate ID reads the snapshot key`() {
        val asc = Sort.Direction.ASC
        val desc = Sort.Direction.DESC
        val keyed = MongoSnapshotDocuments.keyed(sort("state.name" to desc, "tenant_id" to asc, "aggregate_id" to asc))
        keyed.sort.assert().isEqualTo(sort("state.name" to desc, "_id" to asc))
        keyed.values(listOf("n", "t", "a")).assert()
            .containsExactly("n", BsonDocument("t", BsonString("t")).append("a", BsonString("a")))
        // A position whose tenant or aggregate value is not a string is another query's or a damaged token.
        listOf(listOf("n", 1, "a"), listOf("n", "t", 2L), listOf("n", null, "a"))
            .forEach { assertInvalidCursor(keyed, it) }
        MongoSnapshotDocuments.keyed(sort("tenant_id" to desc, "aggregate_id" to desc)).sort
            .assert().isEqualTo(sort("_id" to desc))
        // Anything else is sorted as it is.
        listOf(
            sort("tenant_id" to asc, "aggregate_id" to desc),
            sort("aggregate_id" to asc, "tenant_id" to asc),
            sort("aggregate_id" to asc),
            sort(),
        ).forEach { other ->
            val unkeyed = MongoSnapshotDocuments.keyed(other)
            unkeyed.sort.assert().isEqualTo(other)
            unkeyed.values(other.map { "v" }).assert().isEqualTo(other.map { "v" })
        }
        MongoEventDocuments.keyed(sort("tenant_id" to asc, "aggregate_id" to asc)).sort
            .assert().isEqualTo(sort("tenant_id" to asc, "aggregate_id" to asc))
    }

    @Test
    fun `within a pinned tenant an aggregate ID that leads a sort reads the snapshot key`() {
        val asc = Sort.Direction.ASC
        val desc = Sort.Direction.DESC
        // The tenant leaves the sort, and the aggregate ID keeps its direction as the key.
        listOf(
            Triple(sort("aggregate_id" to asc, "tenant_id" to desc), sort("_id" to asc), listOf("a", "t")),
            Triple(sort("tenant_id" to asc, "aggregate_id" to desc), sort("_id" to desc), listOf("t", "a")),
            Triple(sort("aggregate_id" to desc), sort("_id" to desc), listOf("a")),
        ).forEach { (own, expected, values) ->
            val keyed = MongoSnapshotDocuments.keyed(own, pinnedTenant = "t")
            keyed.sort.assert().isEqualTo(expected)
            keyed.values(values).assert().isEqualTo(listOf(key("t", "a")))
        }
        val own = sort("tenant_id" to desc, "aggregate_id" to asc, "version" to desc)
        val keyed = MongoSnapshotDocuments.keyed(own, pinnedTenant = "t")
        // Output sort stops at unique `_id`; keyset `afterSort` keeps trailing fields so predicates stay exact.
        keyed.sort.assert().isEqualTo(sort("_id" to asc))
        keyed.afterSort.assert().isEqualTo(sort("_id" to asc, "version" to desc))
        // Another field's null is a position like any other.
        keyed.values(listOf("t", "a", 1)).assert().isEqualTo(listOf(key("t", "a"), 1))
        keyed.values(listOf("t", "a", null)).assert().isEqualTo(listOf(key("t", "a"), null))
        // Another tenant's position has no key within this one when sort does not end in (tenant_id, aggregate_id).
        keyed.values(listOf("u", "a", 1)).assert().isNull()
        // A tenant or an aggregate value that is not a string is an invalid cursor, whichever tenant it names.
        listOf(listOf(1, "a", 1), listOf(null, "a", 1), listOf("t", 2L, 1), listOf("u", null, 1))
            .forEach { assertInvalidCursor(keyed, it) }
    }

    @Test
    fun `within a pinned tenant an aggregate ID behind another field also reads _id and drops trailing fields from sort`() {
        val asc = Sort.Direction.ASC
        val desc = Sort.Direction.DESC
        val own = sort("tenant_id" to desc, "state.name" to desc, "aggregate_id" to asc, "version" to desc)
        val keyed = MongoSnapshotDocuments.keyed(own, pinnedTenant = "t")
        keyed.sort.assert().isEqualTo(sort("state.name" to desc, "_id" to asc))
        keyed.afterSort.assert().isEqualTo(sort("state.name" to desc, "_id" to asc, "version" to desc))
        keyed.values(listOf("t", null, "a", 1)).assert().isEqualTo(listOf(null, key("t", "a"), 1))
        // Another tenant's position is compared by the cursor's own sort, which still names the tenant.
        keyed.values(listOf("u", "n", "a", 1)).assert().isNull()
        listOf(listOf(1, "n", "a", 1), listOf(null, "n", "a", 1), listOf("t", "n", 2L, 1), listOf("u", "n", null, 1))
            .forEach { assertInvalidCursor(keyed, it) }
        // View-engine / compound cursor sorts `[field, aggregateId]` rewrite to `[field, _id]` in either direction.
        listOf(asc, desc).forEach { direction ->
            val explicit = sort("state.name" to asc, "aggregate_id" to direction, "tenant_id" to direction)
            MongoSnapshotDocuments.keyed(explicit, pinnedTenant = "t").sort.assert()
                .isEqualTo(sort("state.name" to asc, "_id" to direction))
        }
    }

    @Test
    fun `within a pinned tenant a sort ending with the tenant and the aggregate ID reads the snapshot key`() {
        val asc = Sort.Direction.ASC
        val desc = Sort.Direction.DESC
        val keyed = MongoSnapshotDocuments.keyed(
            sort("state.name" to desc, "tenant_id" to desc, "aggregate_id" to desc),
            pinnedTenant = "t",
        )
        val expected = sort("state.name" to desc, "_id" to desc)
        keyed.sort.assert().isEqualTo(expected)
        keyed.afterSort.assert().isEqualTo(expected)
        keyed.values(listOf("n", "t", "a")).assert().isEqualTo(listOf("n", key("t", "a")))
        // A foreign position keeps its `_id` key, so MongoDB intersects the pinned tenant's `_id` range directly (zero
        // docs scanned when out of range).
        keyed.values(listOf("n", "u", "a")).assert().isEqualTo(listOf("n", key("u", "a")))
        val defaultSort = sort("tenant_id" to asc, "aggregate_id" to asc)
        MongoSnapshotDocuments.keyed(defaultSort, pinnedTenant = "t").values(listOf("u", "a")).assert()
            .isEqualTo(listOf(key("u", "a")))
        listOf(listOf("n", 1, "a"), listOf("n", "t", null), listOf("n", "u", 2L))
            .forEach { assertInvalidCursor(keyed, it) }
    }

    @Test
    fun `a pinned tenant changes neither a sort without the identity nor a stream's`() {
        val asc = Sort.Direction.ASC
        val unnamed = sort("state.name" to asc)
        MongoSnapshotDocuments.keyed(unnamed, pinnedTenant = "t").sort.assert().isEqualTo(unnamed)
        // A stream's `_id` is not the tenant and the aggregate ID.
        val stream = MongoEventDocuments.keyed(sort("aggregate_id" to asc, "tenant_id" to asc), pinnedTenant = "t")
        stream.sort.assert().isEqualTo(sort("aggregate_id" to asc, "tenant_id" to asc))
        stream.values(listOf("a", "t")).assert().isEqualTo(listOf("a", "t"))
    }

    @Test
    fun `the rows after a descending key are one range, with no branch for a null key`() {
        val key = BsonDocument("t", BsonString("t")).append("a", BsonString("a"))
        val byKey = Sort(QueryField("_id"), Sort.Direction.DESC)
        MongoKeyset.after(listOf(byKey), listOf(key)).toBsonDocument().toJson().assert()
            .isEqualTo("""{"_id": {"${'$'}lt": {"t": "t", "a": "a"}}}""")
        val byName = Sort(QueryField("state.name"), Sort.Direction.DESC)
        MongoKeyset.after(listOf(byName, byKey), listOf(null, key)).toBsonDocument().toJson().assert()
            .isEqualTo("""{"${'$'}and": [{"state.name": null}, {"_id": {"${'$'}lt": {"t": "t", "a": "a"}}}]}""")
    }

    @Test
    fun `a stream query leaves out the log's own fields and is given the partitions of the aggregates it pins`() {
        val unread = MongoEventDocuments.unread
        MongoProjections.native(admitted(Projection.ALL), unread = unread).toBsonDocument().toJson().assert().isEqualTo(
            """{"partition": 0, "sequence": 0, "append_id": 0, "source_append_id": 0, "causation": 0, "headers": 0, "key_changes": 0, "access_version": 0, "access_as_of_epoch": 0, "access_key": 0, "transport": 0, "_id": 0}""",
        )
        MongoProjections.native(admitted(Projection(include = listOf(QueryField("tenantId")))), unread = unread)
            .toBsonDocument().toJson().assert().isEqualTo("""{"tenant_id": 1, "_id": 0}""")
        val type = AggregateType("ctx", "order")
        val partitions = listOf("a", "b", "c").map { Partitioner.partitionOf(type.ref("t", it), 4) }.distinct()
        MongoEventStreams(type) { 4 }.keysOf("t", listOf("a", "b", "c"))!!.toBsonDocument().toJson().assert()
            .isEqualTo(Filters.`in`("partition", partitions).toBsonDocument().toJson())
        // A node without the context's log open has no partition count: the query is not given partitions.
        MongoEventStreams(type) { null }.keysOf("t", listOf("a")).assert().isNull()
        MongoSnapshotDocuments.keysOf("t", listOf("a"))!!.toBsonDocument().toJson().assert()
            .isEqualTo("""{"_id": {"t": "t", "a": "a"}}""")
        MongoSnapshotDocuments.keysOf("t", listOf("a", "b", "a"))!!.toBsonDocument().toJson().assert()
            .isEqualTo("""{"_id": {"${'$'}in": [{"t": "t", "a": "a"}, {"t": "t", "a": "b"}]}}""")
        MongoSnapshotDocuments.keysOf("t", emptyList()).assert().isNull()
        MongoSnapshotDocuments.unread.assert().isEmpty()
    }

    @Test
    fun `MongoDB returns a superset of the projection, two segments deep at most`() {
        fun native(projection: Projection, sort: List<String> = emptyList()): String =
            MongoProjections.native(admitted(projection), sort).toBsonDocument().toJson()
        native(Projection.ALL).assert().isEqualTo("""{"_id": 0}""")
        native(
            Projection(include = listOf(QueryField("tenantId"), QueryField("state.lines.sku"), QueryField("state")))
        ).assert()
            .isEqualTo("""{"tenant_id": 1, "state": 1, "_id": 0}""")
        native(Projection(include = listOf(QueryField("aggregateId"))), listOf("state.amount", "aggregate_id")).assert()
            .isEqualTo("""{"aggregate_id": 1, "state.amount": 1, "_id": 0}""")
        native(
            Projection(exclude = listOf(QueryField("state.lines.sku"), QueryField("access"), QueryField("deleted")))
        ).assert()
            .isEqualTo("""{"access": 0, "deleted": 0, "_id": 0}""")
        native(
            Projection(exclude = listOf(QueryField("state"), QueryField("state.name"))),
            listOf("state.amount")
        ).assert()
            .isEqualTo("""{"state.name": 0, "_id": 0}""")
        native(
            Projection(include = listOf(QueryField("state")), exclude = listOf(QueryField("state.keywords")))
        ).assert()
            .isEqualTo("""{"state": 1, "_id": 0}""")
    }

    @Test
    fun `a record has the snapshot record's shape and exact decimals`() {
        val document = Document("_id", 1)
            .append("state", Document("amount", Decimal128(BigDecimal("0.10"))))
            .append("last_event_time", 2L)
            .append("tenant_id", "t")
            .append("owner_id", null)
            .append("operator", Document("id", "u").append("tenant_id", "ot").append("acted_elsewhere", true))
            .append("first_operator", Document("tenant_id", "ot"))
            .append("access", Document("region", listOf("east")))
        MongoSnapshotDocuments.record(document).toString().assert().isEqualTo(
            """{"tenantId":"t","ownerId":null,"access":{"region":["east"]},"lastEventTime":2,""" +
                """"operator":{"id":"u","tenantId":"ot","actedElsewhere":true},""" +
                """"firstOperator":{"tenantId":"ot"},"state":{"amount":0.10}}""",
        )
        val projected = MongoProjections.project(
            admitted(
                Projection(
                    include = listOf(QueryField("state.lines.sku")),
                    exclude = listOf(QueryField("state.lines.price"))
                )
            ),
            MongoSnapshotDocuments.record(
                Document(
                    "state",
                    Document("lines", listOf(7, Document("sku", "A").append("price", 1), Document("price", 2))),
                ),
            ),
        )
        projected.toString().assert().isEqualTo("""{"state":{"lines":[{},{"sku":"A"},{}]}}""")
    }

    @Test
    fun `an events record reads absent operator and access attributes as null and restores built-in access nulls`() {
        // A stream without an operator, access attributes, owner or space leaves them out: the record shows them as null.
        val document = Document("tenant_id", "t")
        val record = MongoEventDocuments.record(document)
        record.get("operator").isNull.assert().isTrue()
        record.get("access").isNull.assert().isTrue()
        record.get("ownerId").isNull.assert().isTrue()
        record.get("spaceId").isNull.assert().isTrue()
        val held = Document("tenant_id", "t")
            .append("operator", Document("id", "u").append("tenant_id", "t").append("acted_elsewhere", false))
            .append("access", Document("region", "east"))
        MongoEventDocuments.record(held).toString().assert().isEqualTo(
            """{"tenantId":"t","ownerId":null,"spaceId":null,""" +
                """"operator":{"id":"u","tenantId":"t","actedElsewhere":false},""" +
                """"access":{"owner":null,"space":null,"region":"east"}}""",
        )

        val op = Operator.of("u-1", "t-1", actedElsewhere = true)
        val doc = checkNotNull(MongoOperators.document(op))
        doc.keys.assert().containsExactlyInAnyOrder("id", "tenant_id", "acted_elsewhere")
        MongoOperators.document(null).assert().isNull()
        MongoOperators.of(doc).assert().isEqualTo(op)
        MongoOperators.of(null).assert().isNull()
        MongoOperators.record(null).isNull.assert().isTrue()

        fun path(vararg parts: String) = QueryPathTemplate(parts.map(QueryPathSegment::Property))
        MongoEventDocuments.physical(path("operator", "tenantId")).assert().isEqualTo(path("operator", "tenant_id"))
        MongoEventDocuments.logical(path("operator", "tenant_id")).assert().isEqualTo(path("operator", "tenantId"))
        MongoEventDocuments.physical(path("operator", "actedElsewhere"))
            .assert().isEqualTo(path("operator", "acted_elsewhere"))
        MongoEventDocuments.logical(path("operator", "acted_elsewhere"))
            .assert().isEqualTo(path("operator", "actedElsewhere"))
    }

    @Test
    fun `a timeout is whole milliseconds, at least one, and MongoDB's expiry is the query timeout`() {
        MongoSnapshotQueryBackend.maxTimeMillis(Duration.ofNanos(1)).assert().isEqualTo(1L)
        MongoSnapshotQueryBackend.maxTimeMillis(Duration.ofMillis(5)).assert().isEqualTo(5L)
        MongoSnapshotQueryBackend.maxTimeMillis(Duration.ofNanos(5_000_001)).assert().isEqualTo(6L)
        val timeout = Duration.ofMillis(5)
        val server = ServerAddress()
        fun command(code: Int) = MongoCommandException(
            BsonDocument.parse("""{"ok": 0, "code": $code, "errmsg": "e"}"""),
            server
        )
        fun failure(timeout: Duration?, error: RuntimeException): Throwable? =
            runCatching { MongoSnapshotQueryBackend.timed(timeout) { throw error } }.exceptionOrNull()
        (failure(timeout, MongoExecutionTimeoutException(50, "expired")) as StorageTimeoutException).timeout
            .assert().isEqualTo(timeout)
        (failure(timeout, command(50)) is StorageTimeoutException).assert().isTrue()
        (failure(timeout, command(2)) is MongoCommandException).assert().isTrue()
        (
            failure(
                null,
                MongoExecutionTimeoutException(50, "expired")
            ) is MongoExecutionTimeoutException
            ).assert().isTrue()
        (failure(null, command(50)) is MongoCommandException).assert().isTrue()
        MongoSnapshotQueryBackend.timed(timeout) { 1 }.assert().isEqualTo(1)
    }
}
