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

package me.ahoo.wow.http.matrix.corpus

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.test.matrix.Cell
import me.ahoo.wow.test.matrix.KnownDifference
import me.ahoo.wow.test.matrix.Matrix
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/**
 * Generated declarations of marked properties, taken through all that reads a declaration (#10368): the build describes
 * each or refuses it, and what it accepted, no node answers or publishes against its marks. [CorpusSelection] says
 * which shapes there are, [RefusalCatalog] which the build refuses. The classes are compiled once for the whole class.
 */
class GeneratedCorpusTest {
    /**
     * Each accepted case against each reader of its declaration.
     *
     * One cell (`c33 × schema`) is listed under #8862: `Requiredness.isSuppressed` inspects `WrittenModel` under
     * `StateJson.mapper`, which omits `WRITE_ONLY` properties, so a non-null `KOTLIN_BODY` `WRITE_ONLY` property with
     * `@JsonInclude(NON_EMPTY)` is still emitted in `required` even though `CommandBodyJson` omits empty values.
     */
    @Nested
    inner class Contract {
        private val matrix = Matrix<CorpusCase, CorpusColumn, List<String>>(
            rows = CorpusSelection.selected,
            columns = CorpusColumn.entries,
            known = listOf(
                KnownDifference(
                    row = "corpus.c33 KOTLIN_BODY/NONE/NON_EMPTY/MAP/WRAPPER_OBJECT/WRITE_ONLY/META/LIST/BOTH",
                    column = CorpusColumn.SCHEMA.key,
                    issue = 8862,
                    answer = listOf(
                        "the sparse instance: the schema refuses the command's body: " +
                            "/parts/k0/held: required property 'hiddenValue' not found",
                        "the sparse instance: the schema refuses the command's body: " +
                            "/parts/k0: required property 'other' not found",
                        "the sparse instance: the schema refuses the command's body: " +
                            "/parts/k1/held: required property 'hiddenValue' not found",
                        "the sparse instance: the schema refuses the command's body: " +
                            "/parts/k1: required property 'other' not found",
                    ),
                ),
            ),
            rule = { row, column, problems ->
                if (problems.isNotEmpty()) {
                    throw AssertionError(problems.joinToString("\n", prefix = "${row.key} × ${column.key}:\n"))
                }
            },
            answer = { row, column -> Cell.Answered(problemsOf(CorpusManifest.accepted(row), column)) },
        )

        @TestFactory
        fun `the build marks each property of each case without a warning, and the reads compile`(): List<DynamicTest> =
            CorpusSelection.selected.map { case ->
                dynamicTest(case.key) {
                    val accepted = CorpusManifest.accepted(case)
                    accepted.completion.warnings.assert().isEmpty()
                    accepted.leaves.filter { SchemaMarks.countOf(accepted, it) == 0 }.assert()
                        .describedAs("the marked properties whose mark the schema does not carry")
                        .isEmpty()
                    PayloadMasks(accepted.manifest).requireCompiled()
                }
            }

        @TestFactory
        fun `every reader keeps to the marks of each case`(): List<DynamicTest> =
            matrix.cells().map { dynamicTest(it.name) { it.run() } }

        @Test
        fun `the rows and the columns are each named once`() = matrix.checkKnown()

        /** Counted from what was compiled and accepted, so that no case, property or instance drops out unseen. */
        @Test
        fun `the accepted cases, their marked properties and their instances are counted`() {
            val accepted = CorpusSelection.selected.map(CorpusManifest::accepted)
            accepted.size.assert().isEqualTo(56)
            accepted.sumOf { it.leaves.size }.assert().isEqualTo(111)
            accepted.sumOf { it.instances.size }.assert().isEqualTo(93)
            accepted.count { it.case.isFastPathShaped }.assert().isEqualTo(14)
            accepted.count { it.case.isAnsweredNull }.assert().isEqualTo(9)
            matrix.cells().size.assert().isEqualTo(336)
        }
    }

    /**
     * The proof that a cell of [Contract] can fail, for each mark of each case: a Manifest that carries the mark at the
     * wrong property leaks that property's values, and the oracle names exactly those.
     */
    @Nested
    inner class Falsification {
        @TestFactory
        fun `one mark at the wrong property leaks that property and no other`(): List<DynamicTest> =
            CorpusSelection.selected.flatMap { case ->
                leavesOf(case).map { leaf -> dynamicTest("${case.key} $leaf") { moveOne(case, leaf.name) } }
            }

        @TestFactory
        fun `every mark at the wrong property leaks every marked property`(): List<DynamicTest> =
            CorpusSelection.selected.map { case ->
                dynamicTest(case.key) {
                    val accepted = CorpusManifest.accepted(case)
                    assertLeaks(accepted, SchemaMarks.move(accepted, accepted.leaves), accepted.leaves)
                }
            }

        /**
         * A schema that lost its marks lets the node publish a state's own text, past every mask: the shapes for which
         * it does are told by the text alone.
         */
        @TestFactory
        fun `no mark at all lets a payload past the masks and leaks every marked property`(): List<DynamicTest> =
            CorpusSelection.selected.filter { it.isFastPathShaped }.map { case ->
                dynamicTest(case.key) {
                    val accepted = CorpusManifest.accepted(case)
                    val marked = CaseReads(accepted)
                    marked.payloads.filter { marked.conforms(it, reveals = false) }.assert()
                        .describedAs("the payloads that conform while they are marked")
                        .isEmpty()
                    val erased = SchemaMarks.erase(accepted, accepted.leaves)
                    val unmarked = CaseReads(accepted, erased)
                    unmarked.payloads.filterNot { unmarked.conforms(it, reveals = false) }.assert()
                        .describedAs("the payloads that do not conform once nothing marks them")
                        .isEmpty()
                    assertLeaks(accepted, erased, accepted.leaves)
                }
            }

        @Test
        fun `the marks moved and erased are counted`() {
            val nulled = CorpusSelection.selected.filter { it.isAnsweredNull }
            CorpusSelection.selected.sumOf { leavesOf(it).size }.assert().isEqualTo(111)
            nulled.sumOf { case -> leavesOf(case).count { it.companion } }.assert().isEqualTo(14)
            CorpusSelection.selected.count { it.isFastPathShaped }.assert().isEqualTo(14)
        }

        /**
         * Moves the mark of the property named [name] of [case]. A command answered null whole leaks nothing by a
         * sensitive property beside its write-only one, so there the write-only mark moves too: then both leak.
         */
        private fun moveOne(case: CorpusCase, name: String) {
            val accepted = CorpusManifest.accepted(case)
            val leaf = accepted.leaves.single { it.name == name }
            val nulling = accepted.leaves.filter {
                case.isAnsweredNull && it != leaf && it.protection == Protection.WRITE_ONLY
            }
            if (nulling.isNotEmpty()) {
                assertLeaks(accepted, SchemaMarks.move(accepted, listOf(leaf)), emptyList())
            }
            val moved = nulling + leaf
            assertLeaks(accepted, SchemaMarks.move(accepted, moved), moved)
        }

        /**
         * Of the full instance of [case], drives [Contract]'s own [problemsOf] across `READ`, `READ_REVEALED`,
         * `PUBLISHED`, and `PUBLISHED_REVEALED` under [manifest], asserting every channel reports the exact leaks of
         * [leaked] (and for `*_REVEALED`, only non-`DISPLAY` leaves leak).
         */
        private fun assertLeaks(case: AcceptedCase, manifest: Manifest, leaked: List<Leaf>) {
            val readChannels = if (case.isCommand) listOf("SCHEDULE") else listOf("STATE", "EVENT", "QUERY")
            val hiddenExpected = LeakOracle.every(leaked)
            val revealedExpected = LeakOracle.every(leaked.filterNot { it.protection == Protection.DISPLAY })

            assertColumnLeaks(case, manifest, CorpusColumn.READ, readChannels, hiddenExpected)
            assertColumnLeaks(case, manifest, CorpusColumn.READ_REVEALED, readChannels, revealedExpected)
            assertColumnLeaks(case, manifest, CorpusColumn.PUBLISHED, listOf("the record"), hiddenExpected)
            assertColumnLeaks(case, manifest, CorpusColumn.PUBLISHED_REVEALED, listOf("the record"), revealedExpected)
        }

        private fun assertColumnLeaks(
            case: AcceptedCase,
            manifest: Manifest,
            column: CorpusColumn,
            channels: List<String>,
            expected: Set<Leak>,
        ) {
            val problems = problemsOf(case, column, manifest, listOf(case.full))
            val expectedStrings = expected.map { "leaks $it" }.toSet()
            channels.forEach { channel ->
                val prefix = "the full instance: $channel "
                val reported = problems
                    .filter { it.startsWith("${prefix}leaks ") }
                    .map { it.removePrefix(prefix) }
                    .toSet()
                reported.assert()
                    .describedAs("${case.case} × ${column.key} ($channel) reported leaks")
                    .isEqualTo(expectedStrings)
            }
        }
    }

    /** The shapes no read could mask, which the build refuses, each by the message that says what to write instead. */
    @Nested
    inner class Refusals {
        @TestFactory
        fun `the build refuses each shape and says why`(): List<DynamicTest> = RefusalCatalog.ALL.map { refusal ->
            dynamicTest("${refusal.id} ${refusal.shape}") {
                // A failure to compile is no refusal: it is thrown here.
                CorpusCompilation.loader()
                val refused = runCatching { CorpusManifest.complete(refusal) }.exceptionOrNull()
                generateSequence(refused) { it.cause }.mapNotNull { it.message }.joinToString("\n").assert()
                    .describedAs("what the build refuses ${refusal.id} with")
                    .contains(refusal.phrase)
            }
        }

        @Test
        fun `the refused shapes are counted`() {
            RefusalCatalog.ALL.map { it.id }.assert().isEqualTo((1..19).map { "R%02d".format(it) })
        }
    }
}
