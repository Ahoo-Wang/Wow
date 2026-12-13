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

import com.mongodb.client.model.ReplaceOneModel
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import org.bson.Document
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test

/**
 * What an append's write costs the server once a partition holds many streams (#8171): the hinted upsert of a stream
 * or a void reads one key of its index at most, the filter's equalities on the key's fields making the hinted plan a
 * point read, never a scan of the partition. Read from the server's plan (`explain`), not timed.
 */
class MongoLogWritesPlanTest : MongoLogFixtures() {
    private val log = MongoLogFixture.log(PARTITIONS, context, listOf(type.name))

    @Test
    fun `a stream's and a void's writes read one key of their index in a partition of many streams`(): Unit =
        runBlocking {
            log.appendAll(List(STREAMS) { Append.of(stream("plan-$it", 1)) })
                .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }
            val stream = Document(MongoEventLog.ID, MongoEventLog.positionId(0, STREAMS + 1L))
                .append(MongoEventLog.PARTITION, 0).append(MongoEventLog.SEQUENCE, STREAMS + 1L)
                .append(MongoEventLog.TENANT_ID, "tenant").append(MongoEventLog.AGGREGATE_ID, "plan-0")
                .append(MongoEventLog.VERSION, 2)
            val void = Document(MongoEventLog.PARTITION, 0)
                .append(MongoEventLog.TENANT_ID, "tenant").append(MongoEventLog.REQUEST_ID, "plan-void")
            keysExamined(MongoLogWrites.stream(stream)).assert().describedAs("a stream's write").isLessThanOrEqualTo(1)
            keysExamined(
                MongoLogWrites.void(ObjectId(), void)
            ).assert().describedAs("a void's write").isLessThanOrEqualTo(1)
        }

    /** The keys, and the documents, the server's plan of [write] reads, as `explain` reports them: the larger. */
    private fun keysExamined(write: ReplaceOneModel<Document>): Int {
        val update = Document("q", write.filter.toBsonDocument()).append("u", write.replacement)
            .append("upsert", true).append("hint", write.replaceOptions.hintString)
        val explained = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE).runCommand(
            Document(
                "explain",
                Document("update", collection(context, type.name)).append("updates", listOf(update)),
            ).append("verbosity", "executionStats"),
        )
        val stats = explained.get("executionStats", Document::class.java)
        return maxOf(stats.getInteger("totalKeysExamined"), stats.getInteger("totalDocsExamined"))
    }

    private companion object {
        const val PARTITIONS = 1
        const val STREAMS = 200
    }
}
