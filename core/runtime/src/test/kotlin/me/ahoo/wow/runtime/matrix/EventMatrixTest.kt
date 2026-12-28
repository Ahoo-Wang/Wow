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
import me.ahoo.wow.manifest.tools.ManifestCompatibility
import me.ahoo.wow.runtime.boundedTest
import me.ahoo.wow.test.matrix.Cell
import me.ahoo.wow.test.matrix.KnownDifference
import me.ahoo.wow.test.matrix.Matrix
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/**
 * A producer and a consumer on adjacent versions of a contract lose no event (#7611, the event half): each row a
 * change between version N and N+1, each column who runs which version, each cell run end to end ([EventCell]) and
 * asserting the answer the contract promises it ([expected]). Every committed event reaches the typed handler once,
 * or the subscription fails visibly, never a silent skip.
 *
 * - A renamed event reaches a consumer on N+1 under its former name (#7567), and is delivered.
 * - A raised revision, a `@Sensitive` value's among them, parks a consumer on an earlier revision (#7604): producer
 *   first, it is delivered once the consumer holds the new contract and the entry is retried. Consumer first, or a
 *   history read from the topic's start, it is delivered: the consumer's contract holds the event's class, and the
 *   class carries its upgrade from the earlier revision, which the consumer's handler binds (#7644).
 * - A rename seen by a consumer on N, and a retired event a node of N commits while one of N+1 publishes, cannot fail
 *   visibly by construction: the cells are out of contract, each asserting what holds it instead.
 *
 * A cell that answers otherwise on `main` is listed in [KNOWN] with the issue that holds it, and asserts it still
 * does, so the fix of that issue removes its entry.
 */
class EventMatrixTest {
    private val matrix = Matrix(
        rows = EventRow.entries,
        columns = EventColumn.entries,
        known = KNOWN,
        rule = { row, column, answer ->
            val expected = expected(row, column)
                ?: throw AssertionError("${row.key} × ${column.key} is out of contract: it answers nothing")
            if (answer != expected) {
                throw AssertionError("${row.key} × ${column.key}: expected $expected, was $answer")
            }
        },
        answer = { row, column -> outOfContract(row, column) ?: Cell.Answered(run(row, column)) },
    )

    @TestFactory
    fun `every committed event reaches the typed handler once, or fails visibly`(): List<DynamicTest> =
        matrix.cells().map { boundedTest(it.name) { it.run() } }

    @Test
    fun `the known differences name existing cells, each once, each a difference`() = matrix.checkKnown()

    @Test
    fun `only retired events and new defaulted event fields on an older consumer may answer ValueSkipped`() {
        val skipping = EventRow.entries.flatMap { row ->
            EventColumn.entries
                .filter { expected(row, it) is EventAnswer.ValueSkipped }
                .map { row to it }
        }
        skipping.assert().containsExactlyInAnyOrder(
            EventRow.OPTIONAL_PROPERTY to EventColumn.PRODUCER_FIRST,
            EventRow.OPTIONAL_PROPERTY to EventColumn.ROLLING_CONSUMER_N,
            EventRow.RETIRED to EventColumn.CONSUMER_FIRST,
            EventRow.RETIRED to EventColumn.ROLLING_CONSUMER_N1,
            EventRow.RETIRED to EventColumn.FROM_BEGINNING,
        )
    }

    companion object {
        private val DELIVERED = EventAnswer.Delivered
        private val AFTER_RETRY = EventAnswer.FailedVisibly(Retried.DELIVERED)

        /** The cells that answer otherwise on `main`, each with the issue that holds it. */
        val KNOWN: List<KnownDifference<EventAnswer>> = emptyList()

        private fun run(row: EventRow, column: EventColumn): EventAnswer {
            val cell = EventCell(row, column)
            return runBlocking { cell.answer() }
        }

        /**
         * The answer the contract promises a cell; null for one out of contract. A raised revision parks a consumer
         * whose contract declares an earlier one (#7604): after a retry on N+1 it is delivered (producer first, a
         * consumer on N mid-upgrade). A record older than the consumer's contract is delivered, through the upgrade its
         * event class carries (#7644). Explicitly retired events and new defaulted event fields on an older consumer on
         * N answer [EventAnswer.ValueSkipped] (Art. 10).
         */
        private fun expected(row: EventRow, column: EventColumn): EventAnswer? = when {
            outOfContract(row, column) != null -> null
            column == EventColumn.SAME_N || column == EventColumn.SAME_N1 -> DELIVERED
            row in REVISION_ROWS -> expectedRevision(column)
            row == EventRow.OPTIONAL_PROPERTY -> expectedOptionalProperty(column)
            row == EventRow.RETIRED -> expectedRetired(column)
            else -> DELIVERED
        }

        private val REVISION_ROWS = setOf(
            EventRow.REVISION,
            EventRow.RENAME_AND_REVISION,
            EventRow.SENSITIVE_ADDED,
        )

        private fun expectedRevision(column: EventColumn): EventAnswer = when (column) {
            EventColumn.PRODUCER_FIRST, EventColumn.ROLLING_CONSUMER_N -> AFTER_RETRY
            else -> DELIVERED
        }

        private fun expectedOptionalProperty(column: EventColumn): EventAnswer = when (column) {
            EventColumn.PRODUCER_FIRST -> EventAnswer.ValueSkipped(listOf("n1→n1: field note"))
            EventColumn.ROLLING_CONSUMER_N ->
                EventAnswer.ValueSkipped(listOf("n1→n: field note", "n1→n1: field note"))

            else -> DELIVERED
        }

        private fun expectedRetired(column: EventColumn): EventAnswer = when (column) {
            EventColumn.CONSUMER_FIRST, EventColumn.FROM_BEGINNING ->
                EventAnswer.ValueSkipped(listOf("n→n: retired ${EventVersions.ITEM_ADDED}"))

            EventColumn.ROLLING_CONSUMER_N1 -> EventAnswer.ValueSkipped(
                listOf(
                    "n→n: retired ${EventVersions.ITEM_ADDED}",
                    "n→n1: retired ${EventVersions.ITEM_ADDED}",
                ),
            )

            else -> DELIVERED
        }

        /**
         * The cells the runtime cannot make fail visibly, each with what holds it:
         * - a rename seen by a consumer on N: to its contract the new name is an event it has no handler for, as an
         *   added event, which it must pass over; the compatibility check refuses the rename within the line (#7521), so
         *   the cell asserts that it reports the rename breaking for that pair of contracts;
         * - a retired event a node of N commits while a node of N+1, which retired it, publishes the stream: nothing can
         *   refuse it at build time, since the Manifest does not say which commands produce an event; the guide's rule
         *   is that an event is retired a release after its last producer (#7616), and the cell asserts that the runtime
         *   still answers what that rule accounts for.
         */
        private fun outOfContract(row: EventRow, column: EventColumn): Cell.OutOfContract? = when {
            row.renames && (column == EventColumn.PRODUCER_FIRST || column == EventColumn.ROLLING_CONSUMER_N) ->
                Cell.OutOfContract("the compatibility check refuses this within the line: #7521") { renameBreaks(row) }

            row == EventRow.RETIRED && column == EventColumn.ROLLING_CONSUMER_N ->
                Cell.OutOfContract("an event is retired a release after its last producer: #7616") {
                    val answer = run(row, column)
                    if (answer != RETIRED_MID_UPGRADE) {
                        throw AssertionError(
                            "${row.key} × ${column.key} answers $answer, not $RETIRED_MID_UPGRADE, which the rule " +
                                "of #7616 accounts for: see whether the rule still holds",
                        )
                    }
                }

            else -> null
        }

        /** What a consumer on N misses while the producer retires its event mid-upgrade: N's commit N+1 published. */
        private val RETIRED_MID_UPGRADE = EventAnswer.Lost(listOf("n→n1: nothing"))

        private fun renameBreaks(row: EventRow) {
            val report = ManifestCompatibility.compare(
                EventVersions.contractOf(row, Version.N),
                EventVersions.contractOf(row, Version.N1),
            )
            val renamed = report.breaking.filter {
                it.path == "contexts[shop].aggregates[cart].events[ItemAdded]" &&
                    it.description.startsWith("event renamed to ItemPut, which keeps ItemAdded as an alias")
            }
            if (renamed.isEmpty()) {
                val changes = report.render()
                throw AssertionError("${row.key}: the compatibility check no longer refuses the rename: $changes")
            }
        }
    }
}
