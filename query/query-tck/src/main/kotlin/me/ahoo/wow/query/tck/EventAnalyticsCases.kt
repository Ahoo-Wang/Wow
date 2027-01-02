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
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationElement
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationGroupScope
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.tck.EventQueryBackendSpec.Companion.T0
import me.ahoo.wow.query.tck.EventQueryBackendSpec.Companion.TENANT
import me.ahoo.wow.spi.json.query.EventStreamFields
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test

/**
 * The per-event analytics cases of the `events` contract: aggregations that expand the events. They read only
 * [EventQueryFixtures]'s fixtures and hooks; see [EventQueryFixtures] for the chain of families it is part of.
 */
@WowSpi
abstract class EventAnalyticsCases internal constructor() : EventQueryFixtures() {

    // Per-event analytics expand the events

    @Test
    fun `streams grouped and ordered by a metric of text come in the order a list gives the text, by code point`() =
        blocking {
            // One stream a value, a day apart: values a linguistic collation orders otherwise, and a null (#9024).
            val values = listOf(
                "e1" to "B",
                "e2" to "a",
                "e3" to "b",
                "e4" to "\u00E9",
                "e5" to "f",
                "e6" to "10",
                "e7" to "9",
                "e8" to "\uFF21",
                "e9" to "\uD83D\uDE00",
                "ea" to null,
            )
            val fixture = given(
                values.mapIndexed { index, (id, region) ->
                    val events = listOf(event("OrderCreated", "{}"))
                    stream(id, 1, T0 + index * DAY, events, access = access("region" to region))
                },
            )
            // A null first, then the text by code point.
            val codePoint = listOf("ea", "e6", "e7", "e1", "e2", "e3", "e5", "e4", "e8", "e9")
            fixture.listedBy(REGION, Sort.Direction.ASC).assert().containsExactlyElementsOf(codePoint)
            fixture.listedBy(REGION, Sort.Direction.DESC).assert()
                .containsExactlyElementsOf(codePoint.drop(1).reversed() + codePoint.take(1))
            fixture.assertGroupsFollowList(REGION, values.map { it.first })
        }

    @Test
    fun `streams grouped and ordered by a metric of a text column come in the order a list gives it`() = blocking {
        // The command ids `<id>-command-1` of streams a day apart, which a linguistic collation orders otherwise
        // (`a` before `A` before `b`): a column of the stream, where the region above is an access attribute.
        val ids = listOf("A", "B", "Z", "a", "b", "z")
        val fixture = given(
            ids.mapIndexed { index, id -> stream(id, 1, T0 + index * DAY, listOf(event("OrderCreated", "{}"))) },
        )
        val command = QueryField(EventStreamFields.COMMAND_ID)
        Assumptions.assumeTrue(
            fixture.schema.field(command)?.binding(QueryCapability.SORT) != null &&
                fixture.schema.field(command)?.binding(QueryCapability.AGGREGATE_TERMS) != null,
            "The store sorts and groups by no command id.",
        )
        fixture.listedBy(command, Sort.Direction.ASC).assert().containsExactlyElementsOf(ids)
        fixture.assertGroupsFollowList(command, ids)
    }

    /** The ids of the streams sorted by [field] in [direction], ties by id. */
    private suspend fun Fixture.listedBy(field: QueryField<*>, direction: Sort.Direction): List<String> = list(
        ListQuery(
            MatchAllFilter,
            sort = listOf(Sort(field, direction), Sort(QueryField(EventStreamFields.AGGREGATE_ID), Sort.Direction.ASC)),
        ),
    ).map { it.path("aggregateId").stringValue() }

    /**
     * The groups of the streams [ids], one a stream a day apart from [T0], ordered by an ANY, FIRST or LAST of [field]
     * come in the order the list gives them: by the stream's id (the store's own top N) and by a dense day histogram
     * (the core's), ascending and descending, all of them and the top 3.
     */
    private suspend fun Fixture.assertGroupsFollowList(field: QueryField<*>, ids: List<String>) {
        val commitTime = QueryField(EventStreamFields.COMMIT_TIME)
        Sort.Direction.entries.forEach { direction ->
            val listed = listedBy(field, direction)
            listOf(
                AggregationGroup.Terms(QueryField(EventStreamFields.AGGREGATE_ID), "group"),
                AggregationGroup.DateHistogram(commitTime, "group", AggregationDateUnit.DAY, dense = true),
            ).forEach { group ->
                listOf(
                    AggregationMetric.AnyValue(field, "value"),
                    AggregationMetric.First(field, "value", orderBy = commitTime),
                    AggregationMetric.Last(field, "value", orderBy = commitTime),
                ).forEach { metric ->
                    listOf(ids.size, 3).forEach { limit ->
                        val label = "${metric.javaClass.simpleName} by ${group.javaClass.simpleName} $direction"
                        groupsBy(group, metric, direction, limit, ids).assert()
                            .describedAs("$label, top $limit")
                            .isEqualTo(listed.take(limit))
                    }
                }
            }
        }
    }

    /**
     * The ids of the groups of one stream each by [group] (an id, or a day from [T0] that indexes [ids]), sorted by
     * [metric] in [direction], ties by the group, the first [limit].
     */
    private suspend fun Fixture.groupsBy(
        group: AggregationGroup,
        metric: AggregationMetric,
        direction: Sort.Direction,
        limit: Int,
        ids: List<String>,
    ): List<String> = aggregate(
        AggregationQuery(
            groupBy = listOf(group),
            metrics = listOf(metric),
            sort = listOf(Sort(QueryField("value"), direction), Sort(QueryField("group"), Sort.Direction.ASC)),
            limit = limit,
        ),
    ).map { row ->
        val key = row.path("group")
        if (key.isString) key.stringValue() else ids[((key.longValue() - T0) / DAY).toInt()]
    }

    @Test
    fun `an aggregation counts commits at the root`() = blocking {
        val fixture = given()
        val row = fixture.aggregate(
            AggregationQuery(TenantIdFilter(TENANT), metrics = listOf(AggregationMetric.Count("commits")))
        )
            .single()
        row.path("commits").longValue().assert().isEqualTo(6L)
        Unit
    }

    @Test
    fun `an expanded aggregation counts the events, retired ones left out`() = blocking {
        val fixture = given()
        val row = fixture.aggregate(
            AggregationQuery(
                elements = listOf(AggregationElement(EVENTS)),
                metrics = listOf(AggregationMetric.Count("events"))
            ),
        ).single()
        row.path("events").longValue().assert().isEqualTo(7L)
        Unit
    }

    @Test
    fun `an expanded aggregation sums an event field per event, aliases included`() = blocking {
        val fixture = given()
        val row = fixture.aggregate(
            AggregationQuery(
                elements = listOf(AggregationElement(EVENTS, name("ItemAdded"))),
                metrics = listOf(
                    AggregationMetric.Count("items"),
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("body.qty")),
                        "qty"
                    ),
                ),
            ),
        ).single()
        row.path("items").longValue().assert().isEqualTo(3L)
        row.path("qty").doubleValue().assert().isEqualTo(6.0)
        Unit
    }

    @Test
    fun `an expanded aggregation groups by a body path only the events that declare it`() = blocking {
        val fixture = given(undeclaredStreams())
        val rows = fixture.aggregate(
            AggregationQuery(
                elements = listOf(AggregationElement(EVENTS)),
                groupBy = listOf(AggregationGroup.Terms(SKU, "sku")),
                metrics = listOf(AggregationMetric.Count("events")),
            ),
        )
        // Not the events that do not declare it, whatever their bodies hold: no key of theirs, and no null one.
        rows.map { it.path("sku").stringValue() to it.path("events").longValue() }.assert().containsExactly("A" to 1L)
        Unit
    }

    @Test
    fun `an expanded aggregation measures a body path only on the events that declare it`() = blocking {
        val fixture = given(undeclaredStreams())
        val row = fixture.aggregate(
            AggregationQuery(
                elements = listOf(AggregationElement(EVENTS)),
                metrics = listOf(
                    AggregationMetric.Count("events"),
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QTY),
                        "qty",
                    ),
                    AggregationMetric.Count("unknown", EqualFilter(SKU, UNKNOWN_SKU)),
                ),
            ),
        ).single()
        // Every event is counted, as a list shows each; only the one that declares the path is measured by it.
        row.path("events").longValue().assert().isEqualTo(5L)
        row.path("qty").doubleValue().assert().isEqualTo(1.0)
        row.path("unknown").longValue().assert().isEqualTo(0L)
        Unit
    }

    @Test
    fun `an expanded aggregation groups events by a field of their commit`() = blocking {
        val fixture = given()
        assumeSupported(
            fixture.schema.storage.aggregation.rootGroups,
            "storage.aggregation.rootGroups",
            "groups by a root field"
        )
        val rows = fixture.aggregate(
            AggregationQuery(
                elements = listOf(AggregationElement(EVENTS)),
                groupBy = listOf(
                    AggregationGroup.Terms(QueryField("aggregateId"), "aggregate", scope = AggregationGroupScope.ROOT)
                ),
                metrics = listOf(AggregationMetric.Count("events")),
            ),
        )
        rows.map { it.path("aggregate").stringValue() to it.path("events").longValue() }
            .assert().containsExactly("o1" to 4L, "o2" to 2L, "o3" to 1L)
        Unit
    }

    @Test
    fun `a root metric over an event field is rejected`() {
        rejected(QueryErrorCodes.ELEMENT_SCOPE_REQUIRED) {
            given().aggregate(
                AggregationQuery(
                    metrics = listOf(
                        AggregationMetric.Numeric(
                            AggregationFunction.SUM,
                            AggregationExpression.Field(QueryField("events.body.qty")),
                            "qty",
                        ),
                    ),
                ),
            )
        }
    }

    private companion object {
        const val DAY = 86_400_000L
        val REGION = QueryField("access.region")
    }
}
