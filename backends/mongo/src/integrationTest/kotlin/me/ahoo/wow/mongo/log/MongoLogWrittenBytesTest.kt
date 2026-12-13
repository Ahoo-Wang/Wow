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
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import org.bson.RawBsonDocument
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import java.util.HexFormat

/**
 * What an append stores, byte for byte (#8171): a stream alone, a void and a group's streams, read back as raw BSON and
 * held to the bytes `main`'s inserts stored for the same appends (`written-documents.hex`, recorded from `main` at
 * 8cbf475767). A void's `_id` is an `ObjectId` drawn for it, so its twelve bytes are compared as zeros.
 */
class MongoLogWrittenBytesTest : MongoLogFixtures() {
    private val log = MongoLogFixture.log(PARTITIONS, context, listOf(type.name))

    @Test
    fun `a stream, a void and a group's streams are stored as main's inserts stored them`(): Unit = runBlocking {
        log.append(golden("golden-a", "golden-r1"), byteArrayOf(1, 2, 3))
            .assert().isInstanceOf(AppendOutcome.Committed::class.java)
        log.voidRequest(type.ref(TENANT, "golden-v"), "golden-void")
        log.appendAll(listOf(Append.of(golden("golden-b", "golden-r2")), Append.of(golden("golden-c", "golden-r3"))))
            .forEach { it.assert().isInstanceOf(AppendOutcome.Committed::class.java) }

        val written = linkedMapOf(
            "stream" to raw(Filters.eq(MongoEventLog.REQUEST_ID, "golden-r1")),
            "void" to raw(Filters.eq(MongoEventLog.REQUEST_ID, "golden-void")).also { it.fill(0, ID_VALUE, ID_END) },
            "group-first" to raw(Filters.eq(MongoEventLog.REQUEST_ID, "golden-r2")),
            "group-second" to raw(Filters.eq(MongoEventLog.REQUEST_ID, "golden-r3")),
        ).mapValues { (_, bytes) -> HexFormat.of().formatHex(bytes) }
        written.forEach { (name, hex) -> println("GOLDEN $name=$hex") }

        written.assert().isEqualTo(recorded())
    }

    @Test
    fun `a stream whose events hold dollar-prefixed and dotted keys is stored and read back as written`(): Unit =
        runBlocking {
            // A `$ref` beside an `$id` is read back as a DBRef, which a read refuses as on main: see #9194.
            val body = """{"ref":{"${'$'}ref":"x"},"${'$'}op":1,"a.b":{"c.d":2}}"""
            val stream = golden("keys-a", "keys-r1").let {
                EventStreamRecord(
                    it.ref,
                    it.version,
                    it.commandId,
                    it.requestId,
                    it.commandType,
                    it.commitTime,
                    listOf(EventRecord("golden.Keyed", 1, body)),
                    it.scope,
                )
            }
            log.append(stream).assert().isInstanceOf(AppendOutcome.Committed::class.java)
            log.read(stream.ref).toList().single().events.single().body.assert().isEqualTo(body)
        }

    private fun golden(id: String, requestId: String) = EventStreamRecord(
        ref = type.ref(TENANT, id),
        version = 1,
        commandId = "command-$requestId",
        requestId = requestId,
        commandType = "golden.Act",
        commitTime = 1_700_000_000_001L,
        events = listOf(
            EventRecord("golden.Happened", 1, """{"amount":12.50,"text":"ü \" é","n":7}"""),
            EventRecord("golden.Noted", 2, """{"note":"second","list":[1,"two",null]}"""),
        ),
        scope = Scope("owner", "space"),
        causation = Causation("correlation", "causation"),
        headers = mapOf("h" to "v"),
    )

    /** The one document [filter] finds, as MongoDB stores it. */
    private fun raw(filter: Bson): ByteArray {
        val document = MongoLogFixture.client.getDatabase(MongoLogFixture.DATABASE)
            .getCollection(collection(context, type.name), RawBsonDocument::class.java)
            .find(filter).toList().single()
        val buffer = document.byteBuffer
        return ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    private fun recorded(): Map<String, String> =
        checkNotNull(javaClass.getResourceAsStream("written-documents.hex")) { "written-documents.hex is missing." }
            .bufferedReader().readLines().filter { it.isNotBlank() }
            .associate { it.substringBefore('=') to it.substringAfter('=') }

    private companion object {
        const val PARTITIONS = 1
        const val TENANT = "tenant"

        /** Where the first element's value, the `_id`'s, lies: after the size (4), its type (1) and `_id\0` (4). */
        const val ID_VALUE = 9
        const val ID_END = ID_VALUE + 12
    }
}
