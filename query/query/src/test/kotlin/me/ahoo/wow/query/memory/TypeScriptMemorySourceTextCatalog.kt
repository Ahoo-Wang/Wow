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

import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AggregationDatePart
import me.ahoo.wow.api.query.AggregationDateUnit
import me.ahoo.wow.api.query.AggregationGroup
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.GreaterThanOrEqualFilter
import me.ahoo.wow.api.query.LessThanFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.ALL
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.AMOUNT
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.AggregateCase
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.CREATED_AT
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.CaseSpec
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.ListCase
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.NAME
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.PROBE_TEXT
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.QUANTITY
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.STATUS
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.allOf
import me.ahoo.wow.query.memory.TypeScriptMemorySourceCaseCatalog.snapshot
import me.ahoo.wow.query.tck.QueryBackendSpec.Companion.DAY
import me.ahoo.wow.query.tck.QueryBackendSpec.Companion.T0
import me.ahoo.wow.spi.snapshot.SnapshotRecord

/**
 * Text comparison cases from `SnapshotValueComparisonCases` and `memorySource`-specific contract cases
 * (omitted `orderBy` on `FIRST`/`LAST`; non-dense date groups over records with no time) for #10459.
 */
internal object TypeScriptMemorySourceTextCatalog {
    private const val TEXT_SRC = "SnapshotValueComparisonCases"
    private const val CONTRACT_SRC = "MemorySourceContract"
    private const val FULLWIDTH_A = "\uFF21"
    private const val EMOJI = "\uD83D\uDE00"
    private val TEXTS = listOf("ascii" to "z", "private" to "\uE000", "fullwidth" to FULLWIDTH_A, "emoji" to EMOJI)

    fun addAll(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        addCodePointListAndRangeCases(cases, records)
        addProbeTextCases(cases, records)
        addOtherKindAnyEdgeCase(cases, records)
        addFirstLastWithoutOrderByCase(cases, records)
        addDigitTextOrderByCase(cases, records)
        addLongDigitTextCases(cases, records)
        addExactHeldNumberCases(cases, records)
        addNonDenseDateMissingTimeCases(cases, records)
    }

    private fun addCodePointListAndRangeCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val textRecs = records(
            "text-code-points",
            TEXTS.map { (id, text) -> snapshot(id, """{"status":"$text","createdAt":$T0}""") },
        )
        Sort.Direction.entries.forEach { dir ->
            cases += ListCase(
                "text/list-sort-${dir.name.lowercase()}",
                TEXT_SRC,
                "a list sorted by a text orders it by code point",
                textRecs,
                ListQuery(ALL, sort = listOf(Sort(STATUS, dir)), limit = 100),
            )
        }
        val rangeTck = "a range over a text compares it by code point"
        val byId = listOf(Sort(QueryField("aggregateId"), Sort.Direction.ASC))
        cases += ListCase(
            "text/range-gt",
            TEXT_SRC,
            rangeTck,
            textRecs,
            ListQuery(allOf(GreaterThanFilter(STATUS, FULLWIDTH_A)), sort = byId, limit = 100),
        )
        cases += ListCase(
            "text/range-lt",
            TEXT_SRC,
            rangeTck,
            textRecs,
            ListQuery(allOf(LessThanFilter(STATUS, FULLWIDTH_A)), sort = byId, limit = 100),
        )
        cases += ListCase(
            "text/range-between",
            TEXT_SRC,
            rangeTck,
            textRecs,
            ListQuery(allOf(BetweenFilter(STATUS, "\uE000", EMOJI)), sort = listOf(Sort(STATUS, Sort.Direction.ASC)), limit = 100),
        )
        addTopNTextCases(cases, textRecs)
    }

    private fun addTopNTextCases(cases: MutableList<CaseSpec>, textRecs: String) {
        val tck = "a top-N by a FIRST or LAST text picks it by code point"
        val byStatus = listOf(AggregationGroup.Terms(STATUS, "status"))
        listOf(false, true).forEach { last ->
            Sort.Direction.entries.forEach { dir ->
                val edge = if (last) {
                    AggregationMetric.Last(STATUS, "edge", CREATED_AT)
                } else {
                    AggregationMetric.First(STATUS, "edge", CREATED_AT)
                }
                cases += AggregateCase(
                    "text/top-n-${if (last) "last" else "first"}-${dir.name.lowercase()}",
                    TEXT_SRC,
                    tck,
                    textRecs,
                    AggregationQuery(ALL, groupBy = byStatus, metrics = listOf(edge), sort = listOf(Sort(QueryField("edge"), dir)), limit = 1),
                )
            }
        }
    }

    private fun addProbeTextCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val probeTextValues = listOf(
            "t1" to "\"B\"",
            "t2" to "\"a\"",
            "t3" to "\"b\"",
            "t4" to "\"\u00E9\"",
            "t5" to "\"f\"",
            "t6" to "\"10\"",
            "t7" to "\"9\"",
            "t8" to "\"$FULLWIDTH_A\"",
            "t9" to "\"$EMOJI\"",
            "ta" to null,
            "tb" to "null",
        )
        addProbeTextGroups(
            cases,
            records,
            "text-groups",
            "groups ordered by a metric of text come in the order a list gives the text, by code point",
            probeTextValues,
        )
        val otherKindValues = listOf(
            "w1" to "\"b\"",
            "w2" to "42",
            "w3" to "true",
            "w4" to null,
            "w5" to "\"A\"",
            "w6" to "null",
        )
        addProbeTextGroups(
            cases,
            records,
            "other-kind-groups",
            "groups ordered by a metric of a value of another kind come in the order a list gives it",
            otherKindValues,
        )
    }

    private fun addProbeTextGroups(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
        prefix: String,
        tck: String,
        values: List<Pair<String, String?>>,
    ) {
        val key = records(
            prefix,
            values.mapIndexed { index, (id, value) ->
                val text = value?.let { ""","probeText":$it""" }.orEmpty()
                snapshot(id, """{"name":"$id","createdAt":${T0 + index * DAY}$text}""")
            },
        )
        val ids = allOf(AggregateIdsFilter(values.map { it.first }))
        Sort.Direction.entries.forEach { dir ->
            cases += ListCase(
                "text/$prefix-list-${dir.name.lowercase()}",
                TEXT_SRC,
                tck,
                key,
                ListQuery(ids, sort = listOf(Sort(PROBE_TEXT, dir), Sort(QueryField("aggregateId"), Sort.Direction.ASC)), limit = 100),
            )
            addProbeGroupCombinations(cases, prefix, key, ids, dir, values.size, tck)
        }
    }

    private fun addProbeGroupCombinations(
        cases: MutableList<CaseSpec>,
        prefix: String,
        key: String,
        ids: FilterExpression,
        dir: Sort.Direction,
        size: Int,
        tck: String,
    ) {
        val groups = listOf(
            "terms" to AggregationGroup.Terms(NAME, "group"),
            "day" to AggregationGroup.DateHistogram(CREATED_AT, "group", AggregationDateUnit.DAY, dense = true),
        )
        val metrics = listOf(
            "any" to AggregationMetric.AnyValue(PROBE_TEXT, "value"),
            "first" to AggregationMetric.First(PROBE_TEXT, "value", CREATED_AT),
            "last" to AggregationMetric.Last(PROBE_TEXT, "value", CREATED_AT),
        )
        groups.forEach { (gLabel, group) ->
            metrics.forEach { (mLabel, metric) ->
                listOf(size, 3).forEach { limit ->
                    cases += AggregateCase(
                        "text/$prefix-$gLabel-$mLabel-${dir.name.lowercase()}-top$limit",
                        TEXT_SRC,
                        tck,
                        key,
                        AggregationQuery(
                            filter = ids,
                            groupBy = listOf(group),
                            metrics = listOf(metric),
                            sort = listOf(Sort(QueryField("value"), dir), Sort(QueryField("group"), Sort.Direction.ASC)),
                            limit = limit,
                        ),
                    )
                }
            }
        }
    }

    private fun addOtherKindAnyEdgeCase(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val recs = records(
            "other-kind-any-edge",
            listOf("r1" to "g1" to "42", "r2" to "g1" to "\"b\"", "r3" to "g1" to "true", "r4" to "g2" to "42")
                .mapIndexed { index, (rec, value) ->
                    val (id, group) = rec
                    snapshot(id, """{"name":"$group","createdAt":${T0 + index * DAY},"probeText":$value}""")
                },
        )
        cases += AggregateCase(
            "text/other-kind-any-first-last",
            TEXT_SRC,
            "ANY, FIRST and LAST of a field holding a value of another kind read it as the backend's list does",
            recs,
            AggregationQuery(
                filter = allOf(AggregateIdsFilter(listOf("r1", "r2", "r3", "r4"))),
                groupBy = listOf(AggregationGroup.Terms(NAME, "group")),
                metrics = listOf(
                    AggregationMetric.AnyValue(PROBE_TEXT, "any"),
                    AggregationMetric.First(PROBE_TEXT, "first", CREATED_AT),
                    AggregationMetric.Last(PROBE_TEXT, "last", CREATED_AT),
                ),
            ),
        )
    }

    private fun addFirstLastWithoutOrderByCase(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val noOrderBy = records(
            "first-last-without-order-by",
            listOf(
                snapshot("c", """{"status":"PAID","name":"C-mid"}""", lastEventTime = T0 + DAY),
                snapshot("b", """{"status":"PAID","name":"B-early"}""", lastEventTime = T0),
                snapshot("a", """{"status":"PAID","name":"A-early"}""", lastEventTime = T0),
                snapshot("d", """{"status":"PAID","name":"D-late"}""", lastEventTime = T0 + 2 * DAY),
                snapshot("e", """{"status":"PAID","name":"E-late"}""", lastEventTime = T0 + 2 * DAY),
                snapshot("f", """{"status":"PAID","name":null}""", lastEventTime = T0 + 3 * DAY),
            ),
        )
        cases += AggregateCase(
            "contract/first-last-without-order-by",
            CONTRACT_SRC,
            null,
            noOrderBy,
            AggregationQuery(
                filter = ALL,
                groupBy = listOf(AggregationGroup.Terms(STATUS, "status")),
                metrics = listOf(
                    AggregationMetric.First(NAME, "first"),
                    AggregationMetric.Last(NAME, "last"),
                ),
            ),
        )
    }

    private fun addDigitTextOrderByCase(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val digitRecs = records(
            "first-last-digit-text-order-by",
            listOf(
                snapshot("a", """{"status":"10","name":"A"}"""),
                snapshot("b", """{"status":"9","name":"B"}"""),
            ),
        )
        cases += AggregateCase(
            "contract/first-last-digit-text-order-by",
            CONTRACT_SRC,
            null,
            digitRecs,
            AggregationQuery(
                filter = ALL,
                metrics = listOf(
                    AggregationMetric.First(NAME, "first", orderBy = STATUS),
                    AggregationMetric.Last(NAME, "last", orderBy = STATUS),
                ),
            ),
        )
    }

    private fun addLongDigitTextCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val codeRecs = records(
            "long-digit-text-codes",
            listOf(
                snapshot("c1", """{"status":"1001","name":"short"}"""),
                snapshot("c2", """{"status":"A1","name":"alpha"}"""),
                snapshot("c3", """{"status":"202601010000000001","name":"long"}"""),
            ),
        )
        Sort.Direction.entries.forEach { dir ->
            cases += ListCase(
                "contract/long-digit-text-sort-${dir.name.lowercase()}",
                CONTRACT_SRC,
                null,
                codeRecs,
                ListQuery(ALL, sort = listOf(Sort(STATUS, dir)), limit = 100),
            )
        }
        cases += ListCase(
            "contract/long-digit-text-range-gte",
            CONTRACT_SRC,
            null,
            codeRecs,
            ListQuery(allOf(GreaterThanOrEqualFilter(STATUS, "20260101")), sort = listOf(Sort(STATUS, Sort.Direction.ASC)), limit = 100),
        )
        cases += ListCase(
            "contract/long-digit-text-range-between",
            CONTRACT_SRC,
            null,
            codeRecs,
            ListQuery(allOf(BetweenFilter(STATUS, "20260101", "20260102")), sort = listOf(Sort(STATUS, Sort.Direction.ASC)), limit = 100),
        )
        cases += AggregateCase(
            "contract/long-digit-text-first-last-order-by",
            CONTRACT_SRC,
            null,
            codeRecs,
            AggregationQuery(
                filter = ALL,
                metrics = listOf(
                    AggregationMetric.First(NAME, "first", orderBy = STATUS),
                    AggregationMetric.Last(NAME, "last", orderBy = STATUS),
                ),
            ),
        )
    }

    private fun addExactHeldNumberCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val exactRecs = records(
            "exact-held-numbers",
            listOf(
                snapshot("neg", """{"name":"neg","status":"S1","quantity":-9007199254740993,"amount":5}"""),
                snapshot("small", """{"name":"small","status":"S2","quantity":5,"amount":29.9999999999999999}"""),
                snapshot("big0", """{"name":"big0","status":"S0","quantity":9007199254740992,"amount":29}"""),
                snapshot("big1", """{"name":"big1","status":"S3","quantity":9007199254740993,"amount":30}"""),
                snapshot("big2", """{"name":"big2","status":"S4","quantity":10000000000000001,"amount":30.5}"""),
            ),
        )
        Sort.Direction.entries.forEach { dir ->
            cases += ListCase(
                "contract/exact-number-quantity-sort-${dir.name.lowercase()}",
                CONTRACT_SRC,
                null,
                exactRecs,
                ListQuery(ALL, sort = listOf(Sort(QUANTITY, dir)), limit = 100),
            )
            cases += ListCase(
                "contract/exact-number-amount-sort-${dir.name.lowercase()}",
                CONTRACT_SRC,
                null,
                exactRecs,
                ListQuery(ALL, sort = listOf(Sort(AMOUNT, dir)), limit = 100),
            )
        }
        addExactHeldNumberAggregationAndRangeCases(cases, exactRecs)
    }

    private fun addExactHeldNumberAggregationAndRangeCases(cases: MutableList<CaseSpec>, exactRecs: String) {
        cases += AggregateCase(
            "contract/exact-number-terms-sort",
            CONTRACT_SRC,
            null,
            exactRecs,
            AggregationQuery(
                filter = ALL,
                groupBy = listOf(AggregationGroup.Terms(QUANTITY, "q")),
                metrics = listOf(AggregationMetric.Count("n")),
                sort = listOf(Sort(QueryField("q"), Sort.Direction.ASC)),
            ),
        )
        cases += AggregateCase(
            "contract/exact-number-histogram-past-double",
            CONTRACT_SRC,
            null,
            exactRecs,
            AggregationQuery(
                filter = allOf(GreaterThanFilter(QUANTITY, 9_007_199_254_740_991L)),
                groupBy = listOf(AggregationGroup.Histogram(QUANTITY, "bucket", 1.0)),
                metrics = listOf(AggregationMetric.Count("n")),
                sort = listOf(Sort(QueryField("bucket"), Sort.Direction.ASC)),
            ),
        )
        cases += AggregateCase(
            "contract/exact-number-first-top-n",
            CONTRACT_SRC,
            null,
            exactRecs,
            AggregationQuery(
                filter = ALL,
                groupBy = listOf(AggregationGroup.Terms(STATUS, "status")),
                metrics = listOf(AggregationMetric.First(AMOUNT, "a")),
                sort = listOf(Sort(QueryField("a"), Sort.Direction.ASC)),
                limit = 3,
            ),
        )
        addExactHeldNumberRangeCases(cases, exactRecs)
    }

    private fun addExactHeldNumberRangeCases(cases: MutableList<CaseSpec>, exactRecs: String) {
        cases += ListCase(
            "contract/exact-number-range-gt",
            CONTRACT_SRC,
            null,
            exactRecs,
            ListQuery(allOf(GreaterThanFilter(QUANTITY, 5)), sort = listOf(Sort(QUANTITY, Sort.Direction.ASC)), limit = 100),
        )
        cases += ListCase(
            "contract/exact-number-range-between",
            CONTRACT_SRC,
            null,
            exactRecs,
            ListQuery(
                allOf(BetweenFilter(AMOUNT, java.math.BigDecimal("29.9999999999999999"), 30)),
                sort = listOf(Sort(AMOUNT, Sort.Direction.ASC)),
                limit = 100,
            ),
        )
        cases += ListCase(
            "contract/exact-number-range-between-wide-ints",
            CONTRACT_SRC,
            null,
            exactRecs,
            ListQuery(
                allOf(BetweenFilter(QUANTITY, -9_007_199_254_740_993L, 10_000_000_000_000_001L)),
                sort = listOf(Sort(QUANTITY, Sort.Direction.ASC)),
                limit = 100,
            ),
        )
        cases += ListCase(
            "contract/exact-number-range-between-negative-wide-ints",
            CONTRACT_SRC,
            null,
            exactRecs,
            ListQuery(
                allOf(BetweenFilter(QUANTITY, -9_007_199_254_740_995L, -9_007_199_254_740_992L)),
                sort = listOf(Sort(QUANTITY, Sort.Direction.ASC)),
                limit = 100,
            ),
        )
    }

    private fun addNonDenseDateMissingTimeCases(
        cases: MutableList<CaseSpec>,
        records: (String, List<SnapshotRecord>) -> String,
    ) {
        val missingTime = records(
            "date-groups-missing-time",
            listOf(
                snapshot("d1", """{"status":"PAID","createdAt":$T0}"""),
                snapshot("d2", """{"status":"PAID","createdAt":null}"""),
                snapshot("d3", """{"status":"NEW"}"""),
            ),
        )
        val allMissingTime = records(
            "date-groups-all-missing-time",
            listOf(
                snapshot("m1", """{"status":"PAID","createdAt":null}"""),
                snapshot("m2", """{"status":"NEW"}"""),
            ),
        )
        val count = listOf(AggregationMetric.Count("count"))
        val day = AggregationGroup.DateHistogram(CREATED_AT, "day", AggregationDateUnit.DAY)
        val weekday = AggregationGroup.DatePart(CREATED_AT, "weekday", AggregationDatePart.DAY_OF_WEEK)
        cases += AggregateCase("contract/date-histogram-without-dense-missing-time", CONTRACT_SRC, null, missingTime, AggregationQuery(ALL, groupBy = listOf(day), metrics = count))
        cases += AggregateCase("contract/date-histogram-without-dense-all-missing-time", CONTRACT_SRC, null, allMissingTime, AggregationQuery(ALL, groupBy = listOf(day), metrics = count))
        cases += AggregateCase("contract/date-part-without-dense-missing-time", CONTRACT_SRC, null, missingTime, AggregationQuery(ALL, groupBy = listOf(weekday), metrics = count))
        cases += AggregateCase("contract/date-part-without-dense-all-missing-time", CONTRACT_SRC, null, allMissingTime, AggregationQuery(ALL, groupBy = listOf(weekday), metrics = count))
        cases += AggregateCase("contract/date-histogram-with-terms-missing-time", CONTRACT_SRC, null, missingTime, AggregationQuery(ALL, groupBy = listOf(AggregationGroup.Terms(STATUS, "status"), day), metrics = count))
    }
}
