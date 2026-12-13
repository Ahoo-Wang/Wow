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

package me.ahoo.wow.test.matrix

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows

/** The frame every matrix runs on: what a cell asserts by its rule, its listing or its holder, and the table's keys. */
class MatrixTest {
    private enum class Row(override val key: String) : MatrixKey { ONE("one"), TWO("two") }

    private enum class Column(override val key: String) : MatrixKey { LEFT("left"), RIGHT("right") }

    /** The rule of these matrices: a cell answers its row's number. */
    private val rule: (Row, Column, Int) -> Unit = { row, _, answer ->
        if (answer != row.ordinal + 1) throw AssertionError("expected ${row.ordinal + 1}, was $answer")
    }

    private fun matrix(known: List<KnownDifference<Int>> = emptyList(), answer: (Row, Column) -> Cell<Int>) =
        Matrix(Row.entries, Column.entries, known, rule, answer)

    private fun Matrix<Row, Column, Int>.cell(name: String) = cells().single { it.name == name }

    @Test
    fun `a cell not listed should pass by the rule alone, and be named row by column`() {
        val matrix = matrix { row, column -> Cell.Answered(if (column == Column.RIGHT) 9 else row.ordinal + 1) }
        matrix.cells().map { it.name }.assert()
            .containsExactly("one × left", "one × right", "two × left", "two × right")
        assertDoesNotThrow { matrix.cell("two × left").run() }
        assertThrows<AssertionError> { matrix.cell("two × right").run() }
            .message.assert().isEqualTo("expected 2, was 9")
    }

    @Test
    fun `a listed cell should pass while it answers as listed, and fail naming its issue once it does not`() {
        val listed = listOf(KnownDifference("one", "right", 7564, 9))
        assertDoesNotThrow { matrix(listed) { _, _ -> Cell.Answered(9) }.cell("one × right").run() }
        assertThrows<AssertionError> { matrix(listed) { _, _ -> Cell.Answered(1) }.cell("one × right").run() }
            .message.assert().contains("now answers 1, not 9 as listed under #7564")
    }

    @Test
    fun `a cell out of contract should assert its holder, and not be listed`() {
        var held = 0
        matrix { _, _ -> Cell.OutOfContract("held elsewhere") { held++ } }.cell("one × left").run()
        held.assert().isEqualTo(1)
        assertDoesNotThrow { matrix { _, _ -> Cell.OutOfContract("a rule of the pages") }.cell("one × left").run() }
        assertThrows<AssertionError> {
            matrix { _, _ -> Cell.OutOfContract("held elsewhere") { throw AssertionError("the gate is gone") } }
                .cell("one × left").run()
        }.message.assert().isEqualTo("the gate is gone")
        assertThrows<AssertionError> {
            matrix(listOf(KnownDifference("one", "left", 7509, 9))) { _, _ -> Cell.OutOfContract("held elsewhere") }
                .cell("one × left").run()
        }.message.assert().contains("out of contract (held elsewhere), yet listed under #7509")
    }

    @Test
    fun `the table should name existing keys, list a cell once, and list only an answer the rule refuses`() {
        val answered: (Row, Column) -> Cell<Int> = { row, _ -> Cell.Answered(row.ordinal + 1) }
        assertDoesNotThrow { matrix(listOf(KnownDifference("one", "left", 1, 9)), answered).checkKnown() }
        assertThrows<AssertionError> { matrix(listOf(KnownDifference("three", "left", 1, 9)), answered).checkKnown() }
            .message.assert().contains("three × left")
        assertThrows<AssertionError> { matrix(listOf(KnownDifference("one", "middle", 1, 9)), answered).checkKnown() }
            .message.assert().contains("one × middle")
        assertThrows<AssertionError> {
            matrix(listOf(KnownDifference("one", "left", 1, 9), KnownDifference("one", "left", 2, 8)), answered)
                .checkKnown()
        }.message.assert().contains("Each listed cell is named once: [one × left]")
        assertThrows<AssertionError> { matrix(listOf(KnownDifference("one", "left", 1, 1)), answered).checkKnown() }
            .message.assert().contains("an answer the rule passes")
        val twice = Matrix(listOf(Row.ONE, Row.ONE), Column.entries, emptyList(), rule, answered)
        assertThrows<AssertionError> { twice.checkKnown() }.message.assert().isEqualTo("Each row is named once: [one]")
    }

    @Test
    fun `a matrix should refuse empty rows or empty columns`() {
        val answered: (Row, Column) -> Cell<Int> = { row, _ -> Cell.Answered(row.ordinal + 1) }
        assertThrows<IllegalArgumentException> {
            Matrix(emptyList(), Column.entries, emptyList(), rule, answered)
        }.message.assert().contains("rows")
        assertThrows<IllegalArgumentException> {
            Matrix(Row.entries, emptyList(), emptyList(), rule, answered)
        }.message.assert().contains("columns")
    }
}
