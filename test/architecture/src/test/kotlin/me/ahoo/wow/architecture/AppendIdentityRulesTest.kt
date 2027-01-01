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

package me.ahoo.wow.architecture

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Every production source that builds a stream, a snapshot or a state event names its append ([AppendIdentityRules]). */
class AppendIdentityRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @Test
    fun `every stream, snapshot and state event a main source builds should name the append of its commit`() {
        AppendIdentityRules.violations(repositoryRoot).assert().isEmpty()
    }

    /** The control: a scan that found nothing to check would pass whatever the sources say. */
    @Test
    fun `the scan should find the places that build them, each store's reads and the streams of no commit among them`() {
        val sites = AppendIdentityRules.sites(repositoryRoot)
        sites.size.assert().describedAs(sites.joinToString("\n") { it.place }).isGreaterThanOrEqualTo(BUILT)
        sites.map { it.record }.toSet().assert()
            .containsExactlyInAnyOrder("EventStreamRecord", "SnapshotRecord", "StateEventRecord")
        sites.map { it.file }.assert().contains(
            "Preparation.kt",
            "EventCodec.kt",
            "EnvelopeCodec.kt",
            "PostgresLogRows.kt",
            "PostgresSnapshotStore.kt",
            "MongoLogDocuments.kt",
            "MongoSnapshotReads.kt",
            "ElasticsearchSnapshotDocuments.kt",
            "StreamConverter.kt",
        )
        sites.filter { it.literal != null }.map { it.file }.toSet().assert()
            .containsExactlyInAnyOrder("MessageEntries.kt", "Undecodable.kt")
    }

    private fun sample(root: File, name: String, text: String): List<String> {
        File(root, "sample/src/main/kotlin/me/ahoo/wow/sample/$name").apply {
            parentFile.mkdirs()
            writeText(text.trimIndent())
        }
        return AppendIdentityRules.violations(root, listOf(WowProject("sample", "sample")))
            .map { it.substringAfterLast("/") }
    }

    @Test
    fun `a call that names no append should be caught, one named only in a comment, a text or an argument's own call too`(
        @TempDir root: File,
    ) {
        sample(
            root,
            "Reads.kt",
            """
            fun named(row: Row) = EventStreamRecord(ref = row.ref, appendId = row.text("append_id"))
            fun last(ref: Ref, appendId: String) = me.ahoo.wow.spi.snapshot.SnapshotRecord(ref, 1, appendId = appendId)
            fun factory(row: Row) = SnapshotRecord.of(ref = row.ref)
            fun unnamed(row: Row) = StateEventRecord(
                ref = row.ref, // appendId = row.appendId
                version = row.int("appendId"),
                events = eventsOf(appendId = row.appendId),
            )
            fun type(record: SnapshotRecord): String = "SnapshotRecord(ref)"
            """,
        ).assert().containsExactly("Reads.kt:4: StateEventRecord names no appendId")
    }

    @Test
    fun `an append's id given by its position, or to another parameter, should not count as naming the append`(
        @TempDir root: File,
    ) {
        sample(
            root,
            "Slots.kt",
            """
            fun position(row: Row) = EventStreamRecord(ref, 1, row.appendId, r, type, 1L, events, scope)
            fun parameter(row: Row) = EventStreamRecord(ref = ref, version = 1, commandId = row.appendId, scope = scope)
            fun alone(ref: Ref, appendId: String) = SnapshotRecord(ref, 1, appendId)
            fun compared(row: Row, appendId: String) = StateEventRecord(ref, 1, appendId == row.appendId)
            fun named(row: Row) = EventStreamRecord(ref, 1, row.commandId, appendId = row.appendId, scope = scope)
            """,
        ).assert().containsExactly(
            "Slots.kt:1: EventStreamRecord names no appendId",
            "Slots.kt:2: EventStreamRecord names no appendId",
            "Slots.kt:3: SnapshotRecord names no appendId",
            "Slots.kt:4: StateEventRecord names no appendId",
        )
    }

    @Test
    fun `an append named by a text should be caught, but for an empty one on a stream of no commit`(
        @TempDir root: File,
    ) {
        val built = """
            fun none(ref: Ref) = EventStreamRecord(ref = ref, appendId = "")
            """
        sample(root, "Undecodable.kt", built).assert().isEmpty()
        sample(root, "Undecodable.kt", built.replace("\"\"", "\"none\"")).assert().containsExactly(
            "Undecodable.kt:1: EventStreamRecord names the appendId \"none\", which every commit would share",
        )
        File(root, "sample").deleteRecursively()
        sample(root, "Rows.kt", built).assert().containsExactly(
            "Rows.kt:1: EventStreamRecord names the appendId \"\", which every commit would share",
        )
    }

    @Test
    fun `an append named by a raw text should be caught as by any other`(@TempDir root: File) {
        listOf("$RAW   $RAW", "$RAW$RAW", "${RAW}none$RAW").forEach { text ->
            sample(root, "Raw.kt", "fun raw(ref: Ref) = EventStreamRecord(ref = ref, version = 1, appendId = $text)")
                .assert().containsExactly(
                    "Raw.kt:1: EventStreamRecord names the appendId $text, which every commit would share",
                )
        }
    }

    @Test
    fun `a text that names the append of a call among the arguments should not count as the outer call's`(
        @TempDir root: File,
    ) {
        sample(
            root,
            "Nested.kt",
            """
            fun before(row: Row) = EventStreamRecord(events = eventsOf(appendId = ""), appendId = row.appendId)
            fun after(value: String) = SnapshotRecord(ref, appendId = value, state = stateOf(1, appendId = " "))
            fun within(row: Row) = StateEventRecord(ref, appendId = row.text(appendId = ""), events = listOf(""))
            """,
        ).assert().isEmpty()
    }

    @Test
    fun `a constructor's reference and another name for the class should be caught`(@TempDir root: File) {
        sample(
            root,
            "Names.kt",
            """
            import me.ahoo.wow.spi.log.EventStreamRecord as Stream
            typealias Stored = me.ahoo.wow.spi.snapshot.SnapshotRecord
            val make = ::StateEventRecord
            val tags = listOf<SnapshotRecord>().map(SnapshotRecord::tag)
            """,
        ).map { it.substringBefore(" hides") }.assert().containsExactlyInAnyOrder(
            "Names.kt:1: import me.ahoo.wow.spi.log.EventStreamRecord as Stream",
            "Names.kt:2: typealias Stored = me.ahoo.wow.spi.snapshot.SnapshotRecord",
            "Names.kt:3: ::StateEventRecord",
        )
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"

        /** What opens and closes a raw text. */
        const val RAW = "\"\"\""

        /** The least such places there are: the records' own copies and factories, the kernel, the runtime, the stores. */
        const val BUILT = 20
    }
}
