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

package me.ahoo.wow.runtime.matrix

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.boundedTest
import me.ahoo.wow.test.matrix.Cell
import me.ahoo.wow.test.matrix.KnownDifference
import me.ahoo.wow.test.matrix.Matrix
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/**
 * A node running against its own context's log and snapshot store across adjacent versions loses no commit (#7611,
 * third family): each row a change between version N and N+1, each column a command execution (cold cache or stale
 * cache from a partition moving N -> N+1 -> N), own-context subscription, or cross-version snapshot load, each cell
 * run end to end ([SelfLogCell]).
 *
 * - Every command loads and decides with every committed value, or fails visibly (answering `CommandResult.Status.FAILED`
 *   to the caller, naming the unreadable event, and committing nothing).
 * - A node of N holding a cached state from before a partition moved (N -> N+1 -> N) reloads the log before deciding,
 *   for both mutating commands (version conflict) and unchanged commands (next-slot check).
 * - Every own-context subscription delivers every committed event (upgraded / aliased on N+1) or parks visibly on N,
 *   including a handler of another event.
 * - Cross-version snapshots whose state schema or state revision differs are rejected by `EventCodec.fitting` and
 *   replayed from the log; fitting snapshots preserve every committed value.
 * - A snapshot N wrote of N+1's commit without a property of its event names the property, and N+1 replays the log
 *   instead (#10399).
 * - Explicitly retired events on N+1 and new defaulted event fields read by an older node of N answer
 *   [SelfLogAnswer.ValueSkipped], and ONLY those permitted cells may use that answer (Art. 10).
 */
class SelfLogMatrixTest {
    private val matrix = Matrix(
        rows = SelfLogRow.entries,
        columns = SelfLogColumn.entries,
        known = KNOWN,
        rule = { row, column, answer ->
            val expected = expected(row, column)
            if (answer != expected) {
                throw AssertionError("${row.key} × ${column.key}: expected $expected, was $answer")
            }
        },
        answer = { row, column -> Cell.Answered(run(row, column)) },
    )

    @TestFactory
    fun `every self-log command, subscription and snapshot preserves commits or fails visibly`(): List<DynamicTest> =
        matrix.cells().map { boundedTest(it.name) { it.run() } }

    @Test
    fun `the known differences name existing cells, each once, each a difference`() = matrix.checkKnown()

    @Test
    fun `only retired events and new defaulted event fields on an older node may answer ValueSkipped`() {
        val skipping = SelfLogRow.entries.flatMap { row ->
            SelfLogColumn.entries
                .filter { expected(row, it) is SelfLogAnswer.ValueSkipped }
                .map { row to it }
        }
        skipping.assert().containsExactlyInAnyOrder(
            SelfLogRow.OPTIONAL_PROPERTY to SelfLogColumn.N_DECIDES_ON_N1,
            SelfLogRow.OPTIONAL_PROPERTY to SelfLogColumn.N_CACHED_ON_N1,
            SelfLogRow.OPTIONAL_PROPERTY to SelfLogColumn.N_HANDLES_N1,
            SelfLogRow.OPTIONAL_PROPERTY_SOURCED to SelfLogColumn.N_DECIDES_ON_N1,
            SelfLogRow.OPTIONAL_PROPERTY_SOURCED to SelfLogColumn.N_CACHED_ON_N1,
            SelfLogRow.OPTIONAL_PROPERTY_SOURCED to SelfLogColumn.N_HANDLES_N1,
            SelfLogRow.RETIRED to SelfLogColumn.N1_DECIDES_ON_N,
            SelfLogRow.RETIRED to SelfLogColumn.N1_HANDLES_N,
        )
    }

    companion object {
        /** The cells that answer otherwise on `main`, each with the issue that holds it: none. */
        val KNOWN: List<KnownDifference<SelfLogAnswer>> = emptyList()

        private fun run(row: SelfLogRow, column: SelfLogColumn): SelfLogAnswer =
            runBlocking { SelfLogCell(row, column).answer() }

        private fun expected(row: SelfLogRow, column: SelfLogColumn): SelfLogAnswer = when (column) {
            SelfLogColumn.N_DECIDES_ON_N1, SelfLogColumn.N_CACHED_ON_N1 -> expectedOnN(row, "n")
            SelfLogColumn.N_HANDLES_N1 -> expectedOnN(row, "n subscription")
            SelfLogColumn.N1_DECIDES_ON_N ->
                if (row == SelfLogRow.RETIRED) {
                    SelfLogAnswer.ValueSkipped("n1 skipped retired ${SelfLogVersions.ITEM_ADDED}@1")
                } else {
                    SelfLogAnswer.Delivered
                }

            SelfLogColumn.N1_HANDLES_N ->
                if (row == SelfLogRow.RETIRED) {
                    SelfLogAnswer.ValueSkipped("n1 subscription skipped retired ${SelfLogVersions.ITEM_ADDED}@1")
                } else {
                    SelfLogAnswer.Delivered
                }

            else -> SelfLogAnswer.Delivered
        }

        private fun expectedOnN(row: SelfLogRow, who: String): SelfLogAnswer = when {
            row.unreadByN -> SelfLogAnswer.FailedVisibly
            row.leftOutByN -> SelfLogAnswer.ValueSkipped("$who skipped field note of ${SelfLogVersions.ITEM_ADDED}@1")
            else -> SelfLogAnswer.Delivered
        }
    }
}
