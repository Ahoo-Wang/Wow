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

import me.ahoo.wow.runtime.matrix.Cell
import me.ahoo.wow.runtime.matrix.KnownDifference
import me.ahoo.wow.runtime.matrix.Matrix
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/**
 * One read through every entry reads in the same tenant and scope and is refused alike (#7610): each row a case with
 * the answer the read side's rule gives it, each column an entry, each cell asserting the row's answer. A cell that
 * answers otherwise on `main` is listed in [KNOWN] with the issue that holds it, and asserts it still does.
 */
class ReadMatrixTest {
    private val matrix = Matrix(
        rows = ReadRows.ALL,
        columns = ReadColumn.entries,
        known = KNOWN,
        rule = { row, column, answer ->
            if (answer != row.expected) throw AssertionError("$row × $column: expected ${row.expected}, was $answer")
        },
        answer = { row, column ->
            row.outside[column]?.let { outside -> Cell.OutOfContract(outside.reason) { outside.holder(row, column) } }
                ?: Cell.Answered(readOf(row, column))
        },
    )

    @TestFactory
    fun `every read entry answers each case as the rule does`(): List<DynamicTest> =
        matrix.cells().map { DynamicTest.dynamicTest(it.name) { it.run() } }

    @Test
    fun `the known differences name existing cells, each once, each a difference`() = matrix.checkKnown()

    private companion object {
        /** Where the rule and every other entry read: in the caller's own tenant, no owner or space restricting it. */
        val ACME = ReadAnswer.Allowed("acme", null, null)

        /** The cells that answer otherwise on `main`, each with the issue that holds it. */
        val KNOWN: List<KnownDifference<ReadAnswer>> = listOf(
            // #7641: a service route admits its call by the read side's rule of no type, and its call.queries runs in
            // process, where a fixed tenant narrows the read to itself instead of refusing the target's other tenant.
            KnownDifference(
                IdentityRows.FIXED_OTHER_TENANT.key,
                ReadColumn.SERVICE_ROUTE_QUERIES.key,
                7641,
                ReadAnswer.Allowed("warehouse", null, null),
            ),
            // #7642: the node's query API takes its caller as given, and nothing on the read side refuses a subject
            // the framework reserves, which the edge and the write side's admission refuse.
            KnownDifference(IdentityRows.RESERVED_SUBJECT.key, ReadColumn.IN_PROCESS.key, 7642, ACME),
            // #7509: the root of a service-mode peer read whose subject takes a reserved prefix is read as a trusted
            // service.
            KnownDifference(IdentityRows.RESERVED_SUBJECT.key, ReadColumn.KOTLIN_CLIENT_SERVICE.key, 7509, ACME),
        )
    }
}
