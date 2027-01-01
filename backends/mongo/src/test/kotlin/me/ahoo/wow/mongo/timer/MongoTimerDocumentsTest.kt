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

package me.ahoo.wow.mongo.timer

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerStatus
import org.bson.BsonDocumentReader
import org.bson.Document
import org.bson.codecs.DecoderContext
import org.bson.codecs.DocumentCodec
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The commit that set a timer ([Timer.sourceRequestId], [Timer.sourceAppendId]) as its document keeps it. */
class MongoTimerDocumentsTest {
    private val documents = MongoTimerDocuments("shop")
    private val ref = AggregateType("shop", "order").ref("t", "o-1")
    private val rule = ScheduleRule.At(5)
    private val timer = Timer(
        id = "t-1",
        owner = ref,
        key = "pay",
        version = 1,
        partition = 0,
        rule = rule,
        dueAt = 5,
        target = ref,
        commandType = "shop.order.Cancel",
        body = "{}",
        sourceRequestId = "req-1",
        sourceAppendId = "append-1",
    )

    /** What a put sets, and what its filter's upsert adds: the whole document. */
    private fun stored(): Document {
        val update = documents.putOf(timer).toBsonDocument()
        // Decoded, not parsed from its JSON, which writes a long as it writes an int.
        return DocumentCodec()
            .decode(BsonDocumentReader(update.getDocument("\$set")), DecoderContext.builder().build())
            .append("aggregate", Document("tenant_id", "t").append("id", "o-1"))
            .append("key", "pay")
            .append("partition", 0)
    }

    private fun timerOf(document: Document): Timer = documents.timerOf(document, "order", rule, TimerStatus.PENDING)

    @Test
    fun `a timer is read back with the commit that set it`() {
        val document = stored()
        document.getString("source_request_id").assert().isEqualTo("req-1")
        document.getString("source_append_id").assert().isEqualTo("append-1")
        timerOf(document).assert().isEqualTo(timer)
    }

    @Test
    fun `a document without the request or the append of that commit is refused, naming the field and the timer`() {
        listOf("source_request_id", "source_append_id").forEach { field ->
            val without = Document(stored()).apply { remove(field) }
            val refused = listOf(
                null,
                "",
                " ",
                5,
                Document("id", "append-1")
            ).map { Document(stored()).append(field, it) }
            (refused + without).forEach { document ->
                assertThrows<IllegalArgumentException> { timerOf(document) }
                    .message.assert().describedAs("$field: ${document[field]}").contains(field, "t-1", "shop.order")
            }
        }
    }
}
