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

/**
 * A row or a column of a [Matrix], named by a stable [key]: a short kebab string that a cell's name and the table of
 * known differences use, never a line number.
 */
interface MatrixKey {
    val key: String
}

/**
 * What one cell of a [Matrix] gives: an answer the matrix's rule judges, or a cell out of contract.
 *
 * No case is added within 10.x, so a `when` over it may name every case.
 */
sealed interface Cell<out A> {
    /** The cell's [answer]. */
    class Answered<out A>(val answer: A) : Cell<A>

    /**
     * A cell the matrix does not judge: the entry cannot express its row, or the contract leaves it to another holder.
     * [reason] names what holds it; [holder], when a machine can check that holder, asserts it (throws an
     * [AssertionError] once it no longer holds), so the cell fails when the defence it relies on goes.
     */
    class OutOfContract(val reason: String, val holder: (() -> Unit)? = null) : Cell<Nothing>
}

/**
 * A cell known to answer otherwise than the matrix's rule passes, held by [issue] and keyed by the [row] and [column]
 * keys: the cell asserts that it still answers [answer], so the fix of the issue fails it until the entry goes.
 */
class KnownDifference<out A>(val row: String, val column: String, val issue: Int, val answer: A)

/** A cell of a [Matrix] to run as a test: its [name], `row × column`, and what it asserts, [run]. */
class MatrixCell(val name: String, val run: () -> Unit)

/**
 * The cases a class of implementations must answer alike: [rows] by [columns], each cell's answer given by [answer]
 * and judged by [rule], which throws an [AssertionError] saying what passes when an answer does not. A cell [known]
 * lists is asserted to answer as listed instead, compared by value (`==`): an answer type [A] is a data class or
 * another type of value equality, so that a listed answer equals the one the cell gives.
 *
 * A suite turns [cells] into one test a cell (a JUnit `DynamicTest` each, named as the cell) and runs [checkKnown] as a
 * test of its own. The frame holds no knowledge of what a cell does: the rows, the columns, the answer type and the
 * rule are the suite's.
 */
class Matrix<R : MatrixKey, C : MatrixKey, A>(
    val rows: List<R>,
    val columns: List<C>,
    private val known: List<KnownDifference<A>>,
    private val rule: (row: R, column: C, answer: A) -> Unit,
    private val answer: (row: R, column: C) -> Cell<A>,
) {
    init {
        require(rows.isNotEmpty()) { "Matrix rows must not be empty." }
        require(columns.isNotEmpty()) { "Matrix columns must not be empty." }
    }

    private val listed: Map<Pair<String, String>, KnownDifference<A>> = known.associateBy { it.row to it.column }

    /** Every cell, row by row, each named `row × column`. */
    fun cells(): List<MatrixCell> = rows.flatMap { row ->
        columns.map { column -> MatrixCell(nameOf(row, column)) { run(row, column) } }
    }

    private fun run(row: R, column: C) {
        val difference = listed[row.key to column.key]
        when (val cell = answer(row, column)) {
            is Cell.OutOfContract -> {
                if (difference != null) {
                    throw AssertionError(
                        "${nameOf(row, column)} is out of contract (${cell.reason}), yet listed under " +
                            "#${difference.issue}: remove its entry",
                    )
                }
                cell.holder?.invoke()
            }

            is Cell.Answered -> if (difference == null) {
                rule(row, column, cell.answer)
            } else if (cell.answer != difference.answer) {
                throw AssertionError(
                    "${nameOf(row, column)} now answers ${cell.answer}, not ${difference.answer} as listed under " +
                        "#${difference.issue}: if #${difference.issue} is fixed, remove its entry",
                )
            }
        }
    }

    /**
     * The table of known differences itself: the row and column keys are distinct, each entry names an existing row
     * and column, no cell is listed twice, and each listed answer is one the rule refuses (a listed cell differs).
     */
    fun checkKnown() {
        val rowKeys = rows.map { it.key }
        val columnKeys = columns.map { it.key }
        distinct("row", rowKeys)
        distinct("column", columnKeys)
        val unknown = known.filter { it.row !in rowKeys || it.column !in columnKeys }
        if (unknown.isNotEmpty()) {
            val names = unknown.map { "${it.row} × ${it.column}" }
            throw AssertionError("Known differences of no row or column: $names")
        }
        distinct("listed cell", known.map { "${it.row} × ${it.column}" })
        known.forEach { difference ->
            val row = rows.single { it.key == difference.row }
            val column = columns.single { it.key == difference.column }
            val passes = try {
                rule(row, column, difference.answer)
                true
            } catch (_: AssertionError) {
                false
            }
            if (passes) {
                throw AssertionError(
                    "${nameOf(row, column)} is listed under #${difference.issue} with ${difference.answer}, " +
                        "an answer the rule passes: no difference to list",
                )
            }
        }
    }

    private fun distinct(what: String, keys: List<String>) {
        val twice = keys.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        if (twice.isNotEmpty()) throw AssertionError("Each $what is named once: $twice")
    }

    private fun nameOf(row: R, column: C) = "${row.key} × ${column.key}"
}
