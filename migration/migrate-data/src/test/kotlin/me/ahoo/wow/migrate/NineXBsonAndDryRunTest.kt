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

package me.ahoo.wow.migrate

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.migrate.example.NineXCompensationExample
import me.ahoo.wow.spi.json.WowJson
import org.bson.BsonRegularExpression
import org.bson.BsonTimestamp
import org.bson.Document
import org.bson.types.Binary
import org.bson.types.Code
import org.bson.types.ObjectId
import org.bson.types.Symbol
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Base64
import java.util.Date
import java.util.UUID

/** Regression tests for [NineXBson.toNode] and [CompensationImporter] dry-run schema isolation (#9853). */
class NineXBsonAndDryRunTest {
    @Test
    fun `NineXBson toNode should encode Binary, UUID, Symbol, Date, ObjectId and refuse unsupported BSON (#9853)`() {
        val raw = byteArrayOf(1, 2, 3, 4)
        val uuid = UUID.fromString("550e8400-e29b-41d4-a716-446655440000")
        val oid = ObjectId("507f1f77bcf86cd799439011")
        val doc = Document()
            .append("bin", Binary(raw))
            .append("bytes", raw)
            .append("uuid", uuid)
            .append("sym", Symbol("alpha"))
            .append("date", Date(1_700_000_000_000L))
            .append("oid", oid)

        val node = NineXBson.toNode(doc)
        val expectedBase64 = Base64.getEncoder().encodeToString(raw)
        WowJson.mapper.writeValueAsString(node.get("bin")).assert().isEqualTo("\"$expectedBase64\"")
        WowJson.mapper.writeValueAsString(node.get("bytes")).assert().isEqualTo("\"$expectedBase64\"")
        node.get("uuid").asString().assert().isEqualTo(uuid.toString())
        node.get("sym").asString().assert().isEqualTo("alpha")
        node.get("date").asLong().assert().isEqualTo(1_700_000_000_000L)
        node.get("oid").asString().assert().isEqualTo("507f1f77bcf86cd799439011")

        for (unsupported in listOf(
            BsonTimestamp(1_700_000_000, 1),
            BsonRegularExpression("^abc", "i"),
            Code("function() { return 1; }"),
        )) {
            assertThrows<MigrationException> { NineXBson.toNode(unsupported) }
                .message.assert().contains("Unsupported BSON value").contains(unsupported.javaClass.name)
        }
    }

    @Test
    fun `compensation dry-run should compute partitions without opening the V10 event log (#9853)`() = runTest {
        val source = InMemoryNineXCompensationSource(NineXCompensationExample.executions())
        val checkpoints = InMemoryCheckpointRepository()
        val importer = CompensationImporter(
            source = source,
            plan = NineXCompensationExample.plan,
            logOf = { error("dry-run must not open the V10 event log or create schemas") },
            ledger = { InMemoryFailureLedger() },
            checkpoints = checkpoints,
            options = ImportOptions(dryRun = true),
            partitionsOf = { 4 },
        )
        val result = importer.importAll()
        result.done.assert().isTrue()
        result.imported.assert().isEqualTo(4L)
        result.unresolved.assert().isEqualTo(1L)
    }
}
