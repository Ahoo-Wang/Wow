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

import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.tck.EventQueryBackendSpec.Companion.T0
import me.ahoo.wow.query.tck.EventQueryBackendSpec.Companion.TENANT
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.test.matrix.KnownDifference
import org.junit.jupiter.api.Test

/**
 * The `events` model's rows of the query backends' matrix (#7612), as [SnapshotMatrixCases] holds the snapshots':
 * each row a test of its own on its own streams, each cell judged against the row's expected answer unless [KNOWN]
 * lists it. The column is the backend's [matrixColumn].
 */
@WowSpi
abstract class EventMatrixCases internal constructor() : EventAnalyticsCases() {
    @Test
    fun `matrix - the known differences name its rows and this column, each an answer the rule refuses`() {
        checkColumnTable(ROWS, matrixColumn, KNOWN) { EXPECTED.getValue(it.key) }
    }

    @Test
    fun `matrix - exists and not-exists of a stream's owner, space, operator and access`() = blocking {
        val fixture = given(
            listOf(
                stream("none", 1, T0, listOf(event("OrderCreated", "{}")), scope = Scope.NONE),
                stream(
                    "all",
                    1,
                    T0,
                    listOf(event("OrderCreated", "{}")),
                    scope = Scope("owner-1", "space-1"),
                    operator = Operator("user-1", TENANT, false),
                    access = access("region" to "east"),
                ),
            ),
        )
        matrixCell(STREAM_FIELDS, matrixColumn, KNOWN, EXPECTED.getValue(STREAM_FIELDS.key)) {
            blocking {
                answerOf {
                    FIELDS.flatMap { name ->
                        val field = QueryField(name)
                        listOf(
                            "exists $name ${fixture.keys(ExistsFilter(field))}",
                            "not-exists $name ${fixture.keys(NotExistsFilter(field))}",
                        )
                    }
                }
            }
        }
    }

    internal companion object {
        /** T-F3 (#7587, decided the reference's): every stream's record holds the four, null where it has none. */
        val STREAM_FIELDS = QueryMatrixRow("stream-fields-exists")

        val ROWS = listOf(STREAM_FIELDS)

        val FIELDS = listOf(
            EventStreamFields.OWNER_ID,
            EventStreamFields.SPACE_ID,
            EventStreamFields.OPERATOR,
            EventStreamFields.ACCESS,
        )

        /** `exists` true and `not-exists` false of each of the four, over a stream with none and one with all. */
        val EXPECTED: Map<String, QueryAnswer> = mapOf(
            STREAM_FIELDS.key to QueryAnswer.Rows(
                FIELDS.flatMap { listOf("exists $it [all@1, none@1]", "not-exists $it []") },
            ),
        )

        /** The cells that answer otherwise on `main`, each with its issue and the answer it gives there. */
        val KNOWN: List<KnownDifference<QueryAnswer>> = listOf(
            // PostgreSQL compares its nullable access column IS NOT NULL.
            KnownDifference(STREAM_FIELDS.key, WowColumns.POSTGRES, 7587, answer(absentAccess = true)),
            // MongoDB's log leaves the four out of a stream that has none, and compiles exists to $exists.
            KnownDifference(
                STREAM_FIELDS.key,
                WowColumns.MONGO,
                7587,
                answer(absentAccess = true, absentScalars = true),
            ),
            // Elasticsearch indexes no value for a null (added to #7587, whose decision covers every backend).
            KnownDifference(
                STREAM_FIELDS.key,
                WowColumns.ELASTICSEARCH,
                7587,
                answer(absentAccess = true, absentScalars = true),
            ),
        )

        /** The answer where [absentScalars] (owner, space, operator) and [absentAccess] do not exist on `none`. */
        private fun answer(absentAccess: Boolean = false, absentScalars: Boolean = false) = QueryAnswer.Rows(
            FIELDS.flatMap { field ->
                val absent = if (field == EventStreamFields.ACCESS) absentAccess else absentScalars
                if (absent) {
                    listOf("exists $field [all@1]", "not-exists $field [none@1]")
                } else {
                    listOf("exists $field [all@1, none@1]", "not-exists $field []")
                }
            },
        )
    }
}
