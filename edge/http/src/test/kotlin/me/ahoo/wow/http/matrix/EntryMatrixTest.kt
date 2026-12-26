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
 * One request through every entry records the same operator, lands in the same place and is refused alike (#7610):
 * each row a case with the answer the rule gives it, each column an entry, each cell asserting the row's answer. A
 * cell that answers otherwise on `main` is listed in [KnownDifferences] with the issue that holds it, and asserts it
 * still does.
 */
class EntryMatrixTest {
    private val matrix = Matrix(
        rows = TargetRows.ALL + ReservedRows.ALL + PlatformRows.ALL + IdentityRows.ALL + TenantTypeRows.ALL +
            OwnerlessRows.ALL,
        columns = EntryColumn.entries,
        known = KnownDifferences.ALL,
        rule = { row, column, answer ->
            if (answer != row.expected) throw AssertionError("$row × $column: expected ${row.expected}, was $answer")
        },
        answer = { row, column ->
            row.outside[column]?.let { outside ->
                Cell.OutOfContract(outside.reason) { outside.holder(row, column) }
            } ?: Cell.Answered(answer(row, column))
        },
    )

    @TestFactory
    fun `every entry answers each case as the rule does`(): List<DynamicTest> =
        matrix.cells().map { DynamicTest.dynamicTest(it.name) { it.run() } }

    @Test
    fun `the known differences name existing cells, each once, each a difference`() = matrix.checkKnown()
}
