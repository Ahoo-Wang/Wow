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

/** One place compares a command's source commit, and every stream of the log keeps it ([SourceCommitRules]). */
class SourceCommitRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    /** The one place is the control too: a scan that found nothing to check would pass whatever the sources say. */
    @Test
    fun `a command's source commit should be compared in SourceCommits alone`() {
        SourceCommitRules.comparisons(repositoryRoot).map { it.substringAfterLast('/').substringBefore(':') }.assert()
            .containsExactly("SourceCommits.kt")
    }

    @Test
    fun `every stream the kernel makes, and each store reads back, should name its command's source`() {
        listOf("Preparation.kt", "PostgresLogRows.kt", "MongoLogDocuments.kt").forEach { file ->
            SourceCommitRules.streamsOf(repositoryRoot, file).assert().describedAs(file).isNotEmpty().containsOnly(true)
        }
    }

    private fun linesOf(root: File, text: String): List<Int> {
        File(root, "sample/src/main/kotlin/me/ahoo/wow/sample/Sample.kt").apply {
            parentFile.mkdirs()
            writeText(text.trimIndent())
        }
        return SourceCommitRules.comparisons(root, listOf(WowProject("sample", "sample")))
            .map { it.substringAfterLast(':').toInt() }
    }

    @Test
    fun `a comparison should be caught whichever side names the id, and however it is written`(@TempDir root: File) {
        linesOf(
            root,
            """
            fun left(a: Command, b: String?) = a.sourceAppendId == b
            fun right(a: Command, b: String?) = b != a.sourceAppendId
            fun both(a: Command, b: Stream) = a.sourceAppendId!! === b.head()?.sourceAppendId
            fun called(a: Command, b: String) = a.sourceAppendId?.equals(b) == true
            fun given(a: Command, b: String) = b.equals(a.sourceAppendId)
            """,
        ).distinct().sorted().assert().containsExactly(1, 2, 3, 4, 5)
    }

    @Test
    fun `carrying the id on, or asking whether one is given, should not count as a comparison`(@TempDir root: File) {
        linesOf(
            root,
            """
            fun carried(a: Command) = a.copyWith(sourceAppendId = a.sourceAppendId)
            fun given(a: Command) = a.sourceAppendId == null || a.sourceAppendId != null && a.sourceAppendId.isNotBlank()
            fun blank(a: Command) = a.sourceAppendId?.isBlank() != true
            fun lengths(a: Command) = 5 == a.sourceAppendId?.length
            fun stripped(a: Wire) = a.sourceAppendId.takeIf { a.caller == null && !a.relayed }
            // a.sourceAppendId == b
            fun text() = "a.sourceAppendId == b"
            fun another(a: Command, b: Command) = a.appendId == b.appendId
            """,
        ).assert().isEmpty()
    }

    @Test
    fun `a stream that leaves its source out should be seen`(@TempDir root: File) {
        File(root, "sample/src/main/kotlin/me/ahoo/wow/sample/Rows.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                fun named(row: Row) = EventStreamRecord(ref = row.ref, sourceAppendId = sourceOf(row))
                fun unnamed(row: Row) = EventStreamRecord(ref = row.ref) // sourceAppendId = row.source
                """.trimIndent(),
            )
        }
        SourceCommitRules.streamsOf(root, "Rows.kt", listOf(WowProject("sample", "sample"))).assert()
            .containsExactly(true, false)
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
