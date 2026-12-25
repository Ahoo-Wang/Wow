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

package me.ahoo.wow.query

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.schema.AggregationSupport
import me.ahoo.wow.query.schema.StorageSupport
import me.ahoo.wow.query.schema.SupportMode
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import java.time.Instant

/** Parity normalization in core `QueryBackend.aggregate`: repeated-midnight calendar buckets and `-0.0` floats. */
internal class BackendAggregationParityTest : BackendQueriesFixtures() {
    @Test
    fun `calendar date histograms in region zones re-key repeated midnights before dense fill`() {
        runTest {
            val residualDense = schema.withStorage(
                StorageSupport(aggregation = AggregationSupport(denseFill = SupportMode.RESIDUAL)),
            )
            // Atlantic/Azores 2026-10-25 repeats midnight: 00:00Z (+00:00) then 01:00Z (-01:00).
            val oct24 = Instant.parse("2026-10-24T00:00:00Z").toEpochMilli()
            val oct25Second = Instant.parse("2026-10-25T01:00:00Z").toEpochMilli()
            val oct25First = Instant.parse("2026-10-25T00:00:00Z").toEpochMilli()
            val oct26 = Instant.parse("2026-10-26T01:00:00Z").toEpochMilli()

            val ascBackend = RecordingBackend(
                groups = { flowOf(bucket(oct24, 1), bucket(oct25Second, 2), bucket(oct26, 3)) },
            )
            val ascQuery = AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.DateHistogram(
                        QueryField("createdAt"),
                        "day",
                        AggregationDateUnit.DAY,
                        "Atlantic/Azores",
                        dense = true,
                    ),
                ),
                metrics = listOf(AggregationMetric.Count("count")),
                sort = listOf(Sort(QueryField("day"), Sort.Direction.ASC)),
            )
            ascBackend.aggregate(QueryAdmission.Trusted.aggregate(ascQuery, residualDense)).toList()
                .map { it["day"].longValue() to it["count"].longValue() }
                .assert().containsExactly(oct24 to 1L, oct25First to 2L, oct26 to 3L)

            val descBackend = RecordingBackend(
                groups = { flowOf(bucket(oct26, 3), bucket(oct25Second, 2), bucket(oct24, 1)) },
            )
            val descQuery = ascQuery.copy(sort = listOf(Sort(QueryField("day"), Sort.Direction.DESC)))
            descBackend.aggregate(QueryAdmission.Trusted.aggregate(descQuery, residualDense)).toList()
                .map { it["day"].longValue() to it["count"].longValue() }
                .assert().containsExactly(oct26 to 3L, oct25First to 2L, oct24 to 1L)
        }
    }

    @Test
    fun `calendar bucket re-keying applies to coarser units and leaves sub-day and fixed-offset zones untouched`() {
        runTest {
            val residualDense = schema.withStorage(
                StorageSupport(aggregation = AggregationSupport(denseFill = SupportMode.RESIDUAL)),
            )
            val nov1Second = Instant.parse("2026-11-01T05:00:00Z").toEpochMilli()
            val nov1First = Instant.parse("2026-11-01T04:00:00Z").toEpochMilli()
            // America/Havana 2026-11-01 is a Sunday and the 1st of November: DAY and MONTH begin on it, whereas
            // WEEK (Monday), QUARTER (Oct 1), and YEAR (Jan 1) do not, so only MONTH re-keys on this date.
            val monthBackend = RecordingBackend(groups = { flowOf(bucket(nov1Second, 1)) })
            val monthQuery = AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.DateHistogram(
                        QueryField("createdAt"),
                        "day",
                        AggregationDateUnit.MONTH,
                        "America/Havana",
                    ),
                ),
                metrics = listOf(AggregationMetric.Count("count")),
            )
            monthBackend.aggregate(QueryAdmission.Trusted.aggregate(monthQuery, residualDense)).toList()
                .single()["day"].longValue().assert().isEqualTo(nov1First)

            for (unit in listOf(AggregationDateUnit.WEEK, AggregationDateUnit.QUARTER, AggregationDateUnit.YEAR)) {
                val backend = RecordingBackend(groups = { flowOf(bucket(nov1Second, 1)) })
                val query = AggregationQuery(
                    groupBy = listOf(
                        AggregationGroup.DateHistogram(QueryField("createdAt"), "day", unit, "America/Havana"),
                    ),
                    metrics = listOf(AggregationMetric.Count("count")),
                )
                backend.aggregate(QueryAdmission.Trusted.aggregate(query, residualDense)).toList()
                    .single()["day"].longValue().assert().isEqualTo(nov1Second)
            }
            for (unit in listOf(AggregationDateUnit.HOUR, AggregationDateUnit.MINUTE, AggregationDateUnit.SECOND)) {
                val backend = RecordingBackend(groups = { flowOf(bucket(nov1Second, 1)) })
                val query = AggregationQuery(
                    groupBy = listOf(
                        AggregationGroup.DateHistogram(QueryField("createdAt"), "day", unit, "America/Havana"),
                    ),
                    metrics = listOf(AggregationMetric.Count("count")),
                )
                backend.aggregate(QueryAdmission.Trusted.aggregate(query, residualDense)).toList()
                    .single()["day"].longValue().assert().isEqualTo(nov1Second)
            }
            val utcBackend = RecordingBackend(groups = { flowOf(bucket(nov1First, 1)) })
            val utcQuery = AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.DateHistogram(QueryField("createdAt"), "day", AggregationDateUnit.DAY, "UTC"),
                ),
                metrics = listOf(AggregationMetric.Count("count")),
            )
            utcBackend.aggregate(QueryAdmission.Trusted.aggregate(utcQuery, residualDense)).toList()
                .single()["day"].longValue().assert().isEqualTo(nov1First)
        }
    }

    @Test
    fun `tzdata-skewed keys reading 23_00 local pass through unchanged without colliding with prior periods`() {
        runTest {
            // Simulate a store on older tzdata emitting UTC-01 midnights that read as 23:00 local in JVM tzdata:
            // Africa/Casablanca permanent +00 after 2026-09-20 (Sep = Aug 31 23:00Z, Oct = Sep 30 23:00Z, Nov = Oct 31 23:00Z).
            val sep = Instant.parse("2026-08-31T23:00:00Z").toEpochMilli()
            val oct = Instant.parse("2026-09-30T23:00:00Z").toEpochMilli()
            val nov = Instant.parse("2026-10-31T23:00:00Z").toEpochMilli()
            val backend = RecordingBackend(groups = { flowOf(bucket(sep, 1), bucket(oct, 2), bucket(nov, 3)) })
            val monthQuery = AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.DateHistogram(
                        QueryField("createdAt"),
                        "day",
                        AggregationDateUnit.MONTH,
                        "Africa/Casablanca",
                    ),
                ),
                metrics = listOf(AggregationMetric.Count("count")),
                sort = listOf(Sort(QueryField("day"), Sort.Direction.ASC)),
            )
            backend.aggregate(QueryAdmission.Trusted.aggregate(monthQuery, schema)).toList()
                .map { it["day"].longValue() to it["count"].longValue() }
                .assert().containsExactly(sep to 1L, oct to 2L, nov to 3L)

            val oct10Skewed = Instant.parse("2026-10-09T23:00:00Z").toEpochMilli()
            val dayBackend = RecordingBackend(groups = { flowOf(bucket(oct10Skewed, 1)) })
            val dayQuery = AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.DateHistogram(
                        QueryField("createdAt"),
                        "day",
                        AggregationDateUnit.DAY,
                        "Africa/Casablanca",
                    ),
                ),
                metrics = listOf(AggregationMetric.Count("count")),
            )
            dayBackend.aggregate(QueryAdmission.Trusted.aggregate(dayQuery, schema)).toList()
                .single()["day"].longValue().assert().isEqualTo(oct10Skewed)
        }
    }

    @Test
    fun `aggregation outputs canonicalize negative zero floats to positive zero`() {
        runTest {
            val backend = RecordingBackend(
                groups = {
                    flowOf(
                        WowJson.mapper.createObjectNode()
                            .put("bucket", -0.0)
                            .put("total", -0.0)
                            .put("count", 2L),
                    )
                },
            )
            val query = AggregationQuery(
                groupBy = listOf(
                    AggregationGroup.Terms(
                        alias = "bucket",
                        expression = AggregationExpression.Field(QueryField("amount")),
                    ),
                ),
                metrics = listOf(
                    AggregationMetric.Count("count"),
                    AggregationMetric.Numeric(
                        AggregationFunction.SUM,
                        AggregationExpression.Field(QueryField("amount")),
                        "total",
                    ),
                ),
            )
            val row = backend.aggregate(QueryAdmission.Trusted.aggregate(query, schema)).toList().single()
            java.lang.Double.doubleToRawLongBits(row["bucket"].doubleValue()).assert().isEqualTo(0L)
            java.lang.Double.doubleToRawLongBits(row["total"].doubleValue()).assert().isEqualTo(0L)
            row["count"].longValue().assert().isEqualTo(2L)
        }
    }
}
