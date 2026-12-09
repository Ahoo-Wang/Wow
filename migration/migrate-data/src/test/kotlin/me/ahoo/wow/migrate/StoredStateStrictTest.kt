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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

/**
 * The tool's own state is read strictly and carries its format (#8548): an older tool refuses what a newer one wrote
 * instead of rewriting it without it, and no read accepts a pre-release shape.
 */
class StoredStateStrictTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `a checkpoint file holding a section this version does not know refuses an update, and is left as it was`() {
        val path = directory.resolve("checkpoint.json")
        val written = """{"format":1,"aggregates":{},"replays":{"example-service.order":{"after":"o-9"}}}"""
        Files.writeString(path, written)
        val refused = assertThrows<MigrationException> {
            runBlocking { FileCheckpointRepository(path).update { it } }
        }
        refused.message!!.assert()
            .contains("The checkpoint file $path holds \"replays\"", "a newer version wrote it", "Run that version")
        Files.readString(path).assert().isEqualTo(written)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            // The tags a removed backfill wrote.
            """{"format":1,"tags":{}}""",
            // The single position the walk had before its ranges.
            """{"format":1,"aggregates":{"a.b":{"startedAt":1,"after":{"id":"o-1","tenantId":"t"}}}}""",
            // A comparison that recorded no inputs to compare again from.
            """{"format":1,"compared":{"example-service.order":{"completed":true}}}""",
            // A snapshot walk that recorded no position of the log.
            """{"format":1,"snapshots":{"example-service.order":{"completed":true,"heads":null}}}""",
        ],
    )
    fun `a checkpoint of a pre-release shape is not read`(written: String) {
        val path = directory.resolve("checkpoint.json")
        Files.writeString(path, written)
        assertThrows<MigrationException> { runBlocking { FileCheckpointRepository(path).load() } }
            .message!!.assert().startsWith("The checkpoint file $path ")
    }

    @ParameterizedTest
    @ValueSource(strings = ["{}", """{"aggregates":{}}"""])
    fun `a checkpoint file that names no format is not read, as its sibling files are not`(written: String) {
        val path = directory.resolve("checkpoint.json")
        Files.writeString(path, written)
        assertThrows<MigrationException> { runBlocking { FileCheckpointRepository(path).load() } }
            .message!!.assert().startsWith("The checkpoint file $path does not read").contains("format")
        Files.writeString(path, """{"format":1,"aggregates":{}}""")
        runBlocking { FileCheckpointRepository(path).load() }.assert().isEqualTo(ImportCheckpoints.EMPTY)
    }

    @Test
    fun `the imported keys file starts with its format mark, and one without it is not read`(): Unit = runBlocking {
        val owner = AggregateType("example", "order").ref("(0)", "o-1")
        val key = ImportedKey.of("order_no", "NO-1", ReservationScope.of(owner.type, "t", "order.no"), owner)
        val path = directory.resolve("checkpoint.json.reservations.jsonl")
        FileImportedKeys(path).add(listOf(key))
        Files.readAllLines(path).first().assert().isEqualTo("""{"format":1}""")

        val unmarked = directory.resolve("unmarked.jsonl")
        Files.writeString(unmarked, Files.readAllLines(path)[1] + "\n")
        assertThrows<MigrationException> { runBlocking { FileImportedKeys(unmarked).forEach("order_no") {} } }
            .message!!.assert().contains("does not start with the format mark {\"format\":1}")

        val newer = directory.resolve("newer.jsonl")
        Files.writeString(newer, """{"format":2}""" + "\n")
        assertThrows<MigrationException> { runBlocking { FileImportedKeys(newer).forEach("order_no") {} } }
            .message!!.assert().contains("it is of format 2, a newer version's")

        val extended = directory.resolve("extended.jsonl")
        val withOrigin = Files.readAllLines(path)[1].dropLast(1) + ",\"origin\":\"x\"}"
        Files.writeString(extended, """{"format":1}""" + "\n" + withOrigin + "\n")
        assertThrows<MigrationException> { runBlocking { FileImportedKeys(extended).forEach("order_no") {} } }
            .message!!.assert().contains("Line 2 of $extended holds \"origin\"", "a newer version wrote it")
    }
}
