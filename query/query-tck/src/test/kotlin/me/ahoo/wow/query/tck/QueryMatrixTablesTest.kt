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

package me.ahoo.wow.query.tck

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/**
 * The tables of known differences of the backend matrix (#7612): each backend checks only its own column, so an entry
 * under a column no backend runs would never be checked; every entry names one of Wow's columns ([WowColumns]).
 */
class QueryMatrixTablesTest {
    @Test
    fun `every known difference should name one of Wow's columns`() {
        val entries = SnapshotMatrixKnown.ENTRIES + EventMatrixCases.KNOWN + DatasetMatrixCases.KNOWN
        entries.forEach { entry ->
            entry.column.assert().describedAs("${entry.row} × ${entry.column} (#${entry.issue})").isIn(WowColumns.ALL)
        }
    }

    @Test
    fun `the converged backend matrix should have no open known differences`() {
        val entries = SnapshotMatrixKnown.ENTRIES + EventMatrixCases.KNOWN + DatasetMatrixCases.KNOWN
        entries.assert().isEmpty()
    }
}
