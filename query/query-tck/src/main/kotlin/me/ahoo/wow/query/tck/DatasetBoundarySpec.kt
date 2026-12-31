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
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.tck.DatasetQueryBackendSpec.Companion.ID
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.math.BigDecimal
import java.time.OffsetDateTime

/**
 * The boundaries of [QueryBoundaries] a dataset query backend answers as every other. A backend's test extends it beside
 * its [DatasetQueryBackendSpec], with the same [createDatasetBindings] and [createTable]; a boundary it is known to
 * diverge on goes into its [semanticDivergences] by its id, and fails there once the backend meets it.
 */
@WowSpi
abstract class DatasetBoundarySpec : DatasetQueryFixtures() {
    /** Whether a decimal column keeps [amount] as it is; a boundary over one it does not is skipped. */
    protected open fun stores(amount: BigDecimal): Boolean = true

    /**
     * What a row of [createTable] holds in a date column for the date [text], ISO-8601 with an offset: its instant. A
     * storage that keeps a date as text answers [text], since only there can one instant be stored in two texts.
     */
    protected open fun dateValue(text: String): Any = OffsetDateTime.parse(text).toInstant()

    @TestFactory
    fun `a dataset backend answers each query boundary as every other`(): List<DynamicTest> {
        val boundaries = QueryBoundaries.of(QueryModel.DATASET)
        // Two records of one identity break every order of a table, so they are in one of their own.
        val loaded = blocking {
            target(
                DatasetTable(
                    name = "boundaries",
                    columns = COLUMNS,
                    rows = boundaries.filter { isStored(it) && it.field != BoundaryField.DATE }.flatMap(::rowsOf),
                ),
            )
        }
        return boundaries.map { boundary ->
            DynamicTest.dynamicTest(boundary.id) {
                Assumptions.assumeTrue(isStored(boundary)) { "Skipped: the storage does not keep ${boundary.values}." }
                standard(boundary.id, semanticDivergences, BOUNDARY_RULE) {
                    if (boundary.id == QueryBoundaries.DATE_EQUAL_INSTANTS) {
                        equalInstants(boundary)
                    } else {
                        BoundaryTarget(
                            boundary,
                            loaded.schema,
                            QueryField(columnOf(boundary)),
                            group = GROUP,
                            aggregate = { loaded.aggregate(it) },
                        ).check(key = QueryField(ID), nothing = IdsFilter(listOf("none")), count = loaded::count)
                    }
                }
            }
        }
    }

    /** A cursor over records of one identity whose dates, written apart, are one instant fails and skips none of them. */
    private suspend fun equalInstants(boundary: QueryBoundary) {
        val repeated = target(
            DatasetTable(
                name = "boundary_instants",
                columns = listOf(
                    DatasetColumn(ID, DatasetColumn.Type.STRING),
                    DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
                    DatasetColumn(CREATED_AT.path, DatasetColumn.Type.DATE),
                ),
                rows = boundary.values.filterNotNull().map { text ->
                    mapOf(
                        ID to "repeated",
                        TENANT_COLUMN.path to "t1",
                        CREATED_AT.path to dateValue(text.removeSurrounding("\"")),
                    )
                },
            ),
        )
        assumeSupported(repeated.schema.storage.paging.keyset, "storage.paging.keyset", "cursors")
        val sort = listOf(Sort(CREATED_AT, Sort.Direction.ASC))
        val query = QueryAdmission.Trusted.cursor(CursorQuery(MatchAllFilter, sort = sort, size = 1), repeated.schema)
        val failure = catchQueryError { repeated.backend.cursor(query) }
        failure.assert().describedAs(boundary.id).isInstanceOf(QueryExecutionException::class.java)
        failure?.message.assert().describedAs(boundary.id).contains("share one cursor position")
    }

    private fun isStored(boundary: QueryBoundary): Boolean =
        boundary.field != BoundaryField.DECIMAL || boundary.numbers.all(::stores)

    private fun rowsOf(boundary: QueryBoundary): List<Map<String, Any?>> = boundary.values.mapIndexed { index, value ->
        val row = mapOf(
            ID to boundary.recordId(index),
            TENANT_COLUMN.path to "t1",
            GROUP.path to boundary.id,
        )
        if (value == null) row else row + (columnOf(boundary) to valueOf(boundary, value))
    }

    /** [json], the text of one of [boundary]'s values, as a row holds it; `null` for a JSON null. */
    private fun valueOf(boundary: QueryBoundary, json: String): Any? = when {
        json == "null" -> null
        boundary.field == BoundaryField.DECIMAL -> BigDecimal(json)
        boundary.field == BoundaryField.INTEGER -> json.toLong()
        else -> json.removeSurrounding("\"")
    }

    private fun columnOf(boundary: QueryBoundary): String = when (boundary.field) {
        BoundaryField.DECIMAL -> AMOUNT.path
        BoundaryField.INTEGER -> "quantity"
        BoundaryField.STRING -> "name"
        BoundaryField.DATE -> CREATED_AT.path
    }

    private companion object {
        /** The column that holds a row's boundary. */
        val GROUP = QueryField("boundary")

        val COLUMNS = listOf(
            DatasetColumn(ID, DatasetColumn.Type.STRING),
            DatasetColumn(TENANT_COLUMN.path, DatasetColumn.Type.STRING),
            DatasetColumn(GROUP.path, DatasetColumn.Type.STRING),
            DatasetColumn(AMOUNT.path, DatasetColumn.Type.DECIMAL, nullable = true),
            DatasetColumn("quantity", DatasetColumn.Type.INTEGER, nullable = true),
            DatasetColumn("name", DatasetColumn.Type.STRING, nullable = true),
        )
    }
}
