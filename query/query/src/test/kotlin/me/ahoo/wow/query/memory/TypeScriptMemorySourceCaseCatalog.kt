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

package me.ahoo.wow.query.memory

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.DerivedExpression
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.tck.QueryBackendSpec.Companion.DAY
import me.ahoo.wow.query.tck.QueryBackendSpec.Companion.OTHER_TENANT
import me.ahoo.wow.query.tck.QueryBackendSpec.Companion.T0
import me.ahoo.wow.query.tck.QueryBackendSpec.Companion.TENANT
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import java.time.Instant

/**
 * Shared types, fixtures, and date-bucket cases for the `memorySource` conformance fixture (#10459).
 */
internal object TypeScriptMemorySourceCaseCatalog {
    val TYPE = AggregateType("tck_memory_source", "order")

    val ALL: FilterExpression = DeletionFilter(DeletionState.ALL)
    val ACTIVE: FilterExpression = DeletionFilter(DeletionState.ACTIVE)
    val AMOUNT = QueryField("state.amount")
    val QUANTITY = QueryField("state.quantity")
    val STATUS = QueryField("state.status")
    val NAME = QueryField("state.name")
    val CREATED_AT = QueryField("state.createdAt")
    val KEYWORDS = QueryField("state.keywords")
    val PROBE_TAGS = QueryField("state.probeTags")
    val PROBE_MIXED = QueryField("state.probeMixed")
    val PROBE_TEXT = QueryField("state.probeText")

    internal sealed interface CaseSpec {
        val id: String
        val source: String
        val tckTest: String?
        val recordsKey: String
    }

    internal data class AggregateCase(
        override val id: String,
        override val source: String,
        override val tckTest: String?,
        override val recordsKey: String,
        val query: AggregationQuery,
    ) : CaseSpec

    internal data class ListCase(
        override val id: String,
        override val source: String,
        override val tckTest: String?,
        override val recordsKey: String,
        val query: ListQuery,
    ) : CaseSpec

    internal data class Catalog(
        val recordSets: Map<String, List<SnapshotRecord>>,
        val cases: List<CaseSpec>,
    )

    fun build(): Catalog {
        val recordSets = LinkedHashMap<String, List<SnapshotRecord>>()
        val cases = mutableListOf<CaseSpec>()
        fun records(key: String, list: List<SnapshotRecord>): String {
            recordSets[key] = list
            return key
        }
        TypeScriptMemorySourceAggregationCatalog.addAll(cases, ::records)
        addDateBucketCases(cases, ::records)
        TypeScriptMemorySourceMatrixCatalog.addAll(cases, ::records)
        TypeScriptMemorySourceTextCatalog.addAll(cases, ::records)
        return Catalog(recordSets, cases)
    }

    fun snapshot(
        id: String,
        state: String,
        tenantId: String = TENANT,
        scope: Scope = Scope("owner-1"),
        deleted: Boolean = false,
        version: Int = 1,
        lastEventTime: Long = T0,
        access: Map<String, Any?> = emptyMap(),
    ) = SnapshotRecord(
        ref = TYPE.ref(tenantId, id),
        version = version,
        schemaFingerprint = "tck",
        state = state,
        scope = scope,
        deleted = deleted,
        firstEventTime = T0 - DAY,
        lastEventTime = lastEventTime,
        access = access,
    )

    fun numeric(function: AggregationFunction, alias: String, field: QueryField<*> = AMOUNT) =
        AggregationMetric.Numeric(function, AggregationExpression.Field(field), alias)

    fun allOf(filter: FilterExpression): FilterExpression = AndFilter(listOf(ALL, filter))

    fun orders(): List<SnapshotRecord> = listOf(
        snapshot(
            "o1",
            """{"name":"Alpha","status":"PAID","amount":10.5,"quantity":1,"createdAt":$T0,"keywords":["a","b"],""" +
                """"lines":[{"sku":"A","price":5.0,"quantity":1},{"sku":"B","price":5.5,"quantity":2}]}""",
        ),
        snapshot(
            "o2",
            """{"name":"Beta","status":"PAID","amount":20,"quantity":2,"createdAt":${T0 + DAY},"keywords":["b"],""" +
                """"lines":[{"sku":"A","price":20,"quantity":1}]}""",
            scope = Scope("owner-2"),
            version = 2,
            lastEventTime = T0 + DAY,
        ),
        snapshot(
            "o3",
            """{"name":"Gamma","status":"NEW","amount":30,"quantity":2,"createdAt":${T0 + 2 * DAY},"keywords":[],""" +
                """"lines":[]}""",
            tenantId = OTHER_TENANT,
            scope = Scope("owner-1", "space-1"),
            version = 3,
            lastEventTime = T0 + 2 * DAY,
        ),
        snapshot(
            "o4",
            """{"name":"Delta","status":"NEW","amount":40,"quantity":3,"createdAt":${T0 + 3 * DAY},""" +
                """"lines":[{"sku":"C","price":40,"quantity":4}]}""",
            deleted = true,
            version = 4,
            lastEventTime = T0 + 3 * DAY,
        ),
        snapshot(
            "o5",
            """{"name":"Epsilon","status":"CANCELLED","amount":50,"quantity":3,"createdAt":${T0 + 4 * DAY},""" +
                """"lines":[{"sku":"B","price":10,"quantity":5}]}""",
            scope = Scope.NONE,
            version = 5,
            lastEventTime = T0 + 4 * DAY,
            access = mapOf("region" to "east", "teams" to listOf("a", "b")),
        ),
    )

    fun keywordOrders(): List<SnapshotRecord> = orders() + snapshot(
        "o6",
        """{"name":"Zeta","status":"NEW","amount":1,"quantity":1,"createdAt":$T0,"keywords":["c","a","c"],""" +
            """"lines":[]}""",
    )

    fun tenthAndFifth(): List<SnapshotRecord> =
        listOf(snapshot("tenth", """{"amount":0.1}"""), snapshot("fifth", """{"amount":0.2}"""))

    private data class DateBucketCaseSpec(
        val id: String,
        val tckTest: String,
        val instants: List<String>,
        val unit: AggregationDateUnit,
        val zone: String,
        val dense: Boolean = false,
    )

    private fun addDateBucketCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val src = "SnapshotDateBucketCases"
        dateBucketSpecs().forEach { spec ->
            val key = records(
                "date-${spec.id}",
                spec.instants.mapIndexed { i, at ->
                    snapshot("z$i", """{"createdAt":${Instant.parse(at).toEpochMilli()}}""")
                },
            )
            val group = AggregationGroup.DateHistogram(CREATED_AT, "bucket", spec.unit, spec.zone, dense = spec.dense)
            cases += AggregateCase(
                "date-bucket/${spec.id}",
                src,
                spec.tckTest,
                key,
                AggregationQuery(
                    filter = ALL,
                    groupBy = listOf(group),
                    metrics = listOf(AggregationMetric.Count("count")),
                    sort = listOf(Sort(QueryField("bucket"), Sort.Direction.ASC)),
                ),
            )
        }
        addRepeatedMidnightCases(cases, records, src)
    }

    private fun dateBucketSpecs(): List<DateBucketCaseSpec> = dstBucketSpecs() + gapBucketSpecs()

    private fun dstBucketSpecs(): List<DateBucketCaseSpec> = listOf(
        DateBucketCaseSpec(
            "new-york-dst-hour",
            "an hourly bucket in a region starts where its local hour does, a repeated hour twice",
            listOf("2025-11-02T05:30:00Z", "2025-11-02T06:30:00Z", "2025-03-09T06:30:00Z", "2025-03-09T07:30:00Z"),
            AggregationDateUnit.HOUR,
            "America/New_York",
        ),
        DateBucketCaseSpec(
            "kolkata-half-hour",
            "an hourly bucket in a half-hour zone starts at its local hour",
            listOf("2026-01-01T00:20:00Z", "2026-01-01T00:40:00Z"),
            AggregationDateUnit.HOUR,
            "Asia/Kolkata",
        ),
        DateBucketCaseSpec(
            "new-york-dst-hour-dense",
            "a dense hourly histogram fills the buckets between, a repeated hour twice",
            listOf("2025-11-02T04:30:00Z", "2025-11-02T06:30:00Z"),
            AggregationDateUnit.HOUR,
            "America/New_York",
            dense = true,
        ),
        DateBucketCaseSpec(
            "lord-howe-90m-hour-dense",
            "a dense hourly histogram fills an hour a half-hour fall-back makes 90 minutes long",
            listOf("2026-04-04T13:30:00Z", "2026-04-04T16:00:00Z"),
            AggregationDateUnit.HOUR,
            "Australia/Lord_Howe",
            dense = true,
        ),
        DateBucketCaseSpec(
            "lord-howe-90m-hour",
            "an hourly bucket keeps whole the hour a half-hour fall-back makes 90 minutes long",
            listOf("2026-04-04T13:30:00Z", "2026-04-04T15:15:00Z", "2026-04-04T16:00:00Z"),
            AggregationDateUnit.HOUR,
            "Australia/Lord_Howe",
        ),
    )

    private fun gapBucketSpecs(): List<DateBucketCaseSpec> = listOf(
        DateBucketCaseSpec(
            "monrovia-gap-start-hour",
            "an hour whose local start a change skipped begins at the transition",
            listOf("1972-01-07T00:14:30Z", "1972-01-07T00:50:00Z"),
            AggregationDateUnit.HOUR,
            "Africa/Monrovia",
        ),
        DateBucketCaseSpec(
            "monrovia-gap-mid-minute",
            "a minute whose local start a change skipped begins at the transition, not after its records",
            listOf("1972-01-07T00:43:50Z", "1972-01-07T00:44:45Z"),
            AggregationDateUnit.MINUTE,
            "Africa/Monrovia",
        ),
        DateBucketCaseSpec(
            "chatham-gap-mid-hour",
            "an hour whose local start falls inside an off-hour spring-forward gap never starts after its records",
            listOf("2026-09-26T14:05:00Z", "2026-09-26T14:20:00Z"),
            AggregationDateUnit.HOUR,
            "Pacific/Chatham",
        ),
        DateBucketCaseSpec(
            "havana-skipped-midnight-day-dense",
            "a daily bucket whose local midnight a spring-forward skipped begins at the transition",
            listOf("2020-03-07T12:00:00Z", "2020-03-08T05:30:00Z", "2020-03-09T12:00:00Z"),
            AggregationDateUnit.DAY,
            "America/Havana",
            dense = true,
        ),
    )

    private fun addRepeatedMidnightCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
        src: String,
    ) {
        addRepeatedMidnight(
            cases,
            records,
            src,
            "azores-repeated-midnight",
            "a daily bucket across Azores repeated midnight starts at its first instant, dense-fills and joins PREVIOUS",
            "Atlantic/Azores",
            listOf(
                "2020-10-24T12:00:00Z" to 10,
                "2020-10-25T00:30:00Z" to 20,
                "2020-10-25T01:30:00Z" to 25,
                "2020-10-26T12:00:00Z" to 30,
            ),
            withMonth = false,
        )
        addRepeatedMidnight(
            cases,
            records,
            src,
            "havana-repeated-midnight",
            "daily and monthly buckets across Havana repeated midnight start at their first instant and join PREVIOUS",
            "America/Havana",
            listOf(
                "2020-10-31T12:00:00Z" to 10,
                "2020-11-01T04:30:00Z" to 20,
                "2020-11-01T05:30:00Z" to 25,
                "2020-11-02T12:00:00Z" to 30,
            ),
            withMonth = true,
        )
    }

    private fun addRepeatedMidnight(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
        src: String,
        prefix: String,
        tckTest: String,
        zone: String,
        entries: List<Pair<String, Int>>,
        withMonth: Boolean,
    ) {
        val key = records(
            "date-$prefix",
            entries.mapIndexed { i, (at, amount) ->
                snapshot("m$i", """{"createdAt":${Instant.parse(at).toEpochMilli()},"amount":$amount}""")
            },
        )
        val dayGroup = AggregationGroup.DateHistogram(CREATED_AT, "bucket", AggregationDateUnit.DAY, zone, true)
        val byBucket = listOf(Sort(QueryField("bucket"), Sort.Direction.ASC))
        cases += AggregateCase(
            "date-bucket/$prefix-day",
            src,
            tckTest,
            key,
            AggregationQuery(ALL, groupBy = listOf(dayGroup), metrics = listOf(AggregationMetric.Count("count")), sort = byBucket),
        )
        if (withMonth) {
            val monthGroup = AggregationGroup.DateHistogram(CREATED_AT, "bucket", AggregationDateUnit.MONTH, zone, true)
            cases += AggregateCase(
                "date-bucket/$prefix-month",
                src,
                tckTest,
                key,
                AggregationQuery(ALL, groupBy = listOf(monthGroup), metrics = listOf(AggregationMetric.Count("count")), sort = byBucket),
            )
        }
        cases += AggregateCase(
            "date-bucket/$prefix-previous",
            src,
            tckTest,
            key,
            AggregationQuery(
                filter = ALL,
                groupBy = listOf(dayGroup),
                metrics = listOf(
                    numeric(AggregationFunction.SUM, "total"),
                    AggregationMetric.Derived("prev", DerivedExpression.Previous("total", "bucket")),
                ),
                sort = byBucket,
            ),
        )
    }
}
