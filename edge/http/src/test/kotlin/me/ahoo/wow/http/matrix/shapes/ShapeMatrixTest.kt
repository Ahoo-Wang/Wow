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

package me.ahoo.wow.http.matrix.shapes

import me.ahoo.wow.test.matrix.Cell
import me.ahoo.wow.test.matrix.Matrix
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/**
 * What the build accepts, the start and every read accept (#7613): each row a shape today's fixes pinned one at a time,
 * each column a reader of the declaration, each cell asserting the rule's answer. A shape is refused where it is first
 * declared, with a message that says what to write, or every later column reads it as the first described it; no later
 * column refuses, or reads otherwise, what an earlier one accepted. A cell that answers otherwise on `main` is listed in
 * [ShapeKnownDifferences] with the issue that holds it, and asserts it still does.
 */
class ShapeMatrixTest {
    private val matrix = Matrix(
        rows = ShapeRows.ALL,
        columns = ShapeColumn.entries,
        known = ShapeKnownDifferences.ALL,
        rule = { row, column, answer ->
            val expected = row.expected.getValue(column)
            // A refusal the rule names no wording of yet passes as any refusal.
            val any = expected == ShapeAnswer.Refused(ShapePhrases.ANY)
            if (if (any) answer !is ShapeAnswer.Refused else answer != expected) {
                throw AssertionError("$row × $column: expected $expected, was $answer")
            }
        },
        answer = { row, column -> Cell.Answered(answerOf(row, column)) },
    )

    @TestFactory
    fun `every reader takes each shape as the rule does`(): List<DynamicTest> =
        matrix.cells().map { DynamicTest.dynamicTest(it.name) { it.run() } }

    @Test
    fun `the known differences name existing cells, each once, each a difference`() = matrix.checkKnown()

    @Test
    fun `the TypeScript shape-matrix fixture holds every started row and no extra entries`() {
        val file = ShapeTypeScriptFixture.PATH.toFile()
        if (ShapeTypeScriptFixture.UPDATE) {
            file.parentFile.mkdirs()
            file.writeText(ShapeTypeScriptFixture.expectedText(ShapeRows.ALL))
        } else {
            val expected = ShapeTypeScriptFixture.expectedTree(ShapeRows.ALL)
            val existing = ShapeTypeScriptFixture.existingTree()
            if (existing != expected) {
                throw AssertionError(
                    "run ./gradlew :http:test --tests ${javaClass.name} -Dwow-test.snapshot.update=true " +
                        "and pnpm exec prettier --write typescript/wow-generator/test/fixtures/shape-matrix.json " +
                        "to rewrite ${ShapeTypeScriptFixture.PATH}",
                )
            }
        }
    }
}
