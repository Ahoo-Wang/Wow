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
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.OrFilter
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
                            "nor-exists $name ${fixture.keys(NorFilter(listOf(ExistsFilter(field))))}",
                            "or $name ${fixture.keys(OrFilter(listOf(NotExistsFilter(field), EqualFilter(ID, "all"))))}",
                            "metric-exists $name ${
                                fixture.aggregate(
                                    AggregationQuery(metrics = listOf(AggregationMetric.Count("c", ExistsFilter(field)))),
                                ).map(::canonical)
                            }",
                            "metric-not-exists $name ${
                                fixture.aggregate(
                                    AggregationQuery(
                                        metrics = listOf(AggregationMetric.Count("c", NotExistsFilter(field))),
                                    ),
                                ).map(::canonical)
                            }",
                        )
                    } + listOf(
                        // The field is checked first: one the model lacks, one inside an event, and an array in a metric filter are refused.
                        "unknown " + outcome(answerOf { fixture.keys(ExistsFilter(QueryField("nosuch"))) }),
                        "in-events " + outcome(
                            answerOf {
                                val owner = ExistsFilter(QueryField(EventStreamFields.OWNER_ID))
                                fixture.keys(ElementMatchFilter(QueryField(EventStreamFields.EVENTS), owner))
                            },
                        ),
                        "metric-events " + outcome(
                            answerOf {
                                val events = ExistsFilter(QueryField(EventStreamFields.EVENTS))
                                fixture.aggregate(
                                    AggregationQuery(metrics = listOf(AggregationMetric.Count("c", events))),
                                ).map(::canonical)
                            },
                        ),
                    )
                }
            }
        }
    }

    @Test
    fun `matrix - ANY, FIRST and LAST answer a tie across tenants by the aggregate id first`() = blocking {
        // Tied on the commit time: stream b of this tenant at versions 1 and 2, stream a of another. The aggregate id
        // orders them first, the version last.
        val fixture = given(
            listOf(
                stream("b", 1, T0, listOf(event("OrderCreated", "{}"))),
                stream("b", 2, T0, listOf(event("OrderPaid", "{}"))),
                stream("a", 1, T0, listOf(event("OrderCreated", "{}")), tenantId = OTHER_TENANT),
            ),
        )
        matrixCell(TIES_ACROSS_TENANTS, matrixColumn, KNOWN, EXPECTED.getValue(TIES_ACROSS_TENANTS.key)) {
            blocking {
                answerOf {
                    val command = QueryField(EventStreamFields.COMMAND_ID)
                    val commitTime = QueryField(EventStreamFields.COMMIT_TIME)
                    fixture.aggregate(
                        AggregationQuery(
                            metrics = listOf(
                                AggregationMetric.Any(command, "any"),
                                AggregationMetric.First(command, "first", orderBy = commitTime),
                                AggregationMetric.Last(command, "last", orderBy = commitTime),
                            ),
                        ),
                    ).map(::canonical)
                }
            }
        }
    }

    internal companion object {
        /** T-F3 (#7587, decided the reference's): every stream's record holds the four, null where it has none. */
        val STREAM_FIELDS = QueryMatrixRow("stream-fields-exists")

        /** #7899 and #7933: a tie across tenants, ordered by the aggregate id before the tenant. */
        val TIES_ACROSS_TENANTS = QueryMatrixRow("ties-across-tenants")

        const val OTHER_TENANT = "tenant2"

        val ROWS = listOf(STREAM_FIELDS, TIES_ACROSS_TENANTS)

        val FIELDS = listOf(
            EventStreamFields.OWNER_ID,
            EventStreamFields.SPACE_ID,
            EventStreamFields.OPERATOR,
            EventStreamFields.ACCESS,
        )

        /** A stream's aggregate id, which the OR cells compare beside a field's presence. */
        val ID = QueryField(EventStreamFields.AGGREGATE_ID)

        /** The cells whose field is refused before its presence is read, as on `main`. */
        val REFUSED_FIELDS = listOf(
            "unknown refused unknown-field",
            "in-events refused unknown-field",
            "metric-events refused metric-filter-array-field",
        )

        /** `exists` true and `not-exists` false of each of the four, over a stream with none and one with all. */
        val EXPECTED: Map<String, QueryAnswer> = mapOf(
            STREAM_FIELDS.key to QueryAnswer.Rows(
                FIELDS.flatMap {
                    listOf(
                        "exists $it [all@1, none@1]",
                        "not-exists $it []",
                        "nor-exists $it []",
                        "or $it [all@1]",
                        "metric-exists $it [{c:2}]",
                        "metric-not-exists $it [{c:0}]",
                    )
                } + REFUSED_FIELDS,
            ),
            // a (the other tenant's) before b: ANY and FIRST answer a's command, LAST b's at its greater version.
            TIES_ACROSS_TENANTS.key to QueryAnswer.Rows(
                listOf("{any:\"a-command-1\",first:\"a-command-1\",last:\"b-command-2\"}"),
            ),
        )

        /** The cells that answer otherwise on `main`, each with its issue and the answer it gives there. */
        val KNOWN: List<KnownDifference<QueryAnswer>> = emptyList()
    }
}
