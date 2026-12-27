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

package me.ahoo.wow.http.matrix

import me.ahoo.wow.test.matrix.Cell
import me.ahoo.wow.test.matrix.Matrix
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/**
 * An operator's route opens no aggregate its caller could not read or change itself, whatever the authorizer allows the
 * operator: each row a caller and a parked cart, with what the rule of its state reads and its commands says, each
 * column a route on one aggregate. A cart the caller does not reach is answered as one that is not there, before the
 * authorizer hears of it.
 */
class OperatorMatrixTest {
    private val matrix = Matrix<OperatorCase, OperatorColumn, OperatorAnswer>(
        rows = OperatorRows.ALL,
        columns = OperatorColumn.entries,
        known = emptyList(),
        rule = { row, column, answer ->
            val expected = when {
                if (column.changes) row.changes else row.reads -> OperatorAnswer.REACHED
                column.changes && row.reads -> OperatorAnswer.FORBIDDEN
                else -> OperatorAnswer.NOT_THERE
            }
            if (answer != expected) throw AssertionError("$row × $column: expected $expected, was $answer")
        },
        answer = { row, column -> Cell.Answered(operatorAnswerOf(row, column)) },
    )

    @TestFactory
    fun `every operator's route keeps its caller to the aggregates it reaches`(): List<DynamicTest> =
        matrix.cells().map { DynamicTest.dynamicTest(it.name) { it.run() } }

    @Test
    fun `the rows and the columns are each named once`() = matrix.checkKnown()
}
