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

import com.mongodb.client.MongoClients
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoSharding
import me.ahoo.wow.mongo.log.MongoLogFixture
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.memory.InMemoryQueryStorage
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.tck.containers.WowContainers
import org.bson.Document
import org.bson.types.Decimal128
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Pins the documented MongoDB `$toDecimal` 15-significant-digit rule on raw BSON doubles (#8001):
 * - A document written by external means with a raw BSON `Double` `0.30000000000000004` is converted by `$toDecimal`
 *   to 15 significant digits (`0.300000000000000`), which falls into bucket `0` at interval `0.30000000000000004`
 *   while the in-memory reference (`BigDecimal.valueOf`) places it in bucket `0.30000000000000004`.
 * - A document written through Wow's [ExactBson] stores the value as `Decimal128` and matches the reference exactly.
 */
class MongoHistogramDoubleEdgesTest {
    private val rawDoubleValue = 0.30000000000000004

    private val histogramQuery = AggregationQuery(
        groupBy = listOf(
            AggregationGroup.Histogram(
                field = QueryField("state.amount"),
                alias = "bucket",
                interval = rawDoubleValue,
            ),
        ),
        metrics = listOf(AggregationMetric.Count("count")),
    )

    @Test
    fun `raw BSON double truncates to 15 significant digits while ExactBson Decimal128 matches reference (#8001)`():
        Unit = runBlocking {
        val context = MongoLogFixture.newContext("hist_double")
        val database = MongoLogFixture.DATABASE
        val type = AggregateType(context, "item")
        val declaration = querySchema { field("state.amount") { types(QueryValueType.DECIMAL) } }

        MongoClients.create(WowContainers.mongoUrl).use { client ->
            val store = MongoSnapshotStore(client, database, context, sharding = MongoSharding.NONE)
            val storage = MongoSnapshotQueryStorage(client, database, context)
            val binding = checkNotNull(storage.binding(type))
            val schemaContext = QuerySchemaContext(QueryModelRef.Snapshot(type))
            val schema = DefaultQueryModelSchemaProvider(
                schemaContext,
                listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(schemaContext, declaration)))),
                binding.storage,
            ).schema()
            val admitted = QueryAdmission.Trusted.aggregate(histogramQuery, schema)

            val exactRecord = SnapshotRecord.of(
                ref = type.ref("t1", "exact"),
                version = 1,
                schemaFingerprint = "v1",
                state = """{"amount":$rawDoubleValue}""",
                firstEventTime = 1L,
                lastEventTime = 1L,
                appendId = "append-1",
            )
            store.save(exactRecord).written.assert().isTrue()

            val collection = storage.collectionOf(type)
            collection.find(Document("aggregate_id", "exact")).first()!!
                .get("state", Document::class.java)["amount"].assert().isInstanceOf(Decimal128::class.java)

            val referenceExact = InMemoryQueryStorage().also { it.save(exactRecord) }.binding(type).backend
            binding.backend.aggregate(admitted).toList().single().path("bucket").decimalValue().assert()
                .isEqualByComparingTo(BigDecimal.valueOf(rawDoubleValue))
            referenceExact.aggregate(admitted).toList().single().path("bucket").decimalValue().assert()
                .isEqualByComparingTo(BigDecimal.valueOf(rawDoubleValue))

            // Replace stored amount with a raw BSON Double: `$toDecimal` keeps 15 significant digits -> bucket 0.
            collection.updateOne(
                Document("aggregate_id", "exact"),
                Document("\$set", Document("state.amount", rawDoubleValue)),
            )
            collection.find(Document("aggregate_id", "exact")).first()!!
                .get("state", Document::class.java)["amount"].assert().isInstanceOf(Double::class.javaObjectType)
            binding.backend.aggregate(admitted).toList().single().path("bucket").decimalValue().assert()
                .isEqualByComparingTo(BigDecimal.ZERO)

            ExactBson.document("""{"amount":$rawDoubleValue}""")["amount"].assert()
                .isInstanceOf(Decimal128::class.java)
            WowJson.mapper.readTree("""{"amount":$rawDoubleValue}""").path("amount").decimalValue().assert()
                .isEqualByComparingTo(BigDecimal.valueOf(rawDoubleValue))
        }
    }
}
