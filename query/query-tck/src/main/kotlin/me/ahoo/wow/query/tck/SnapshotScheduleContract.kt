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

import kotlinx.coroutines.flow.toList
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.dsl.FilterDsl
import me.ahoo.wow.api.query.dsl.SortDsl
import me.ahoo.wow.api.query.dsl.filter
import me.ahoo.wow.api.query.dsl.sort
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.cursor
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.SupportMode
import tools.jackson.databind.node.ObjectNode

/**
 * What every store answers of a snapshot's schedules, however it holds them: a key names one schedule, a part one value
 * of its rule. A record without the key, or whose rule lacks the part, holds no value there: no comparison matches it,
 * every negation does, and it sorts first ascending and last descending.
 *
 * [SCHEDULES] are the records it reads, by their aggregate ids; others may be stored beside them.
 */
internal class SnapshotScheduleContract(private val backend: QueryBackend, private val schema: QueryModelSchema) {
    suspend fun verify() {
        comparisons()
        presence()
        twoKeys()
        sorts()
        if (schema.storage.paging.keyset != SupportMode.NONE) cursors()
    }

    private suspend fun comparisons() {
        matches("c2", "c3") { PAY_MILLIS eq 1_000 }
        matches("c1", "c2", "c3") { PAY_MILLIS isIn listOf(1_000, 50_000) }
        matches("c1") { PAY_MILLIS gt 1_000 }
        matches("c1", "c2", "c3") { PAY_MILLIS gte 1_000 }
        matches("c2", "c3") { PAY_MILLIS lt 50_000 }
        matches("c1", "c2", "c3") { PAY_MILLIS lte 50_000 }
        matches("c2", "c3") { PAY_MILLIS between 1..2_000 }
        matches("c5") { "schedules.ship.timeZone".containsText("Tok") }
        matches("c5") { "schedules.ship.timeZone".startsWithText("Asia") }
        // A part is its own key's: c5 holds a cron rule, under another key.
        matches { "schedules.pay.type" eq "cron" }
        matches("c5") { "schedules.ship.type" eq "cron" }

        matches("c1", "c4", "c5", "c6") { PAY_MILLIS ne 1_000 }
        matches("c1", "c4", "c5", "c6") { PAY_MILLIS notIn listOf(1_000, 2_000) }
        matches("c1", "c4", "c5", "c6") { not { PAY_MILLIS eq 1_000 } }
    }

    private suspend fun presence() {
        matches("c1", "c2", "c3") { PAY_MILLIS.exists() }
        matches("c1", "c2", "c3") { PAY_MILLIS.isNotNull() }
        matches("c4", "c5", "c6") { PAY_MILLIS.notExists() }
        matches("c4", "c5", "c6") { PAY_MILLIS.isNull() }

        matches("c1", "c2", "c3", "c4") { "schedules.pay".exists() }
        matches("c1", "c2", "c3", "c4") { "schedules.pay".isNotNull() }
        matches("c5", "c6") { "schedules.pay".notExists() }
        matches("c5", "c6") { "schedules.pay".isNull() }

        matches("c1", "c2", "c3", "c4", "c5", "c6") { "schedules".exists() }
        matches { "schedules".notExists() }
        // Asked of records that schedule something: whether an empty map is a value is each store's own.
        val scheduled = SCHEDULES.filterValues { it.isNotEmpty() }.keys
        matches("c1", "c2", "c3", "c4", "c5", among = scheduled) { "schedules".isNotNull() }
        matches(among = scheduled) { "schedules".isNull() }
    }

    private suspend fun twoKeys() {
        // Each condition is met by the schedule of its own key: no one schedule meets both.
        matches("c2") {
            PAY_MILLIS eq 1_000
            SHIP_TIME eq 4_000
        }
        matches("c1", "c2") {
            PAY_MILLIS gte 1_000
            SHIP_TIME gt 3_000
        }
        matches("c4", "c6") {
            PAY_MILLIS.isNull()
            "schedules.ship".notExists()
        }
    }

    private suspend fun sorts() {
        sorted("c4", "c5", "c6", "c2", "c3", "c1") {
            PAY_MILLIS.asc()
            AGGREGATE_ID.asc()
        }
        sorted("c1", "c2", "c3", "c4", "c5", "c6") {
            PAY_MILLIS.desc()
            AGGREGATE_ID.asc()
        }
        // Two keys are two fields, though a store may hold their parts in one.
        sorted("c4", "c5", "c6", "c3", "c2", "c1") {
            PAY_MILLIS.asc()
            SHIP_TIME.asc()
            AGGREGATE_ID.asc()
        }
        sorted("c1", "c3", "c2", "c4", "c5", "c6") {
            PAY_MILLIS.desc()
            SHIP_TIME.asc()
            AGGREGATE_ID.asc()
        }
    }

    /** Pages that end among the records without the key, and pass from them to those with it. */
    private suspend fun cursors() {
        pages(PAY_MILLIS to Sort.Direction.ASC, SHIP_TIME to Sort.Direction.ASC).assert()
            .containsExactly(listOf("c4", "c5"), listOf("c6", "c3"), listOf("c2", "c1"))
        // Tied records follow the sort's last direction.
        pages(PAY_MILLIS to Sort.Direction.ASC, SHIP_TIME to Sort.Direction.DESC).assert()
            .containsExactly(listOf("c6", "c5"), listOf("c4", "c2"), listOf("c3", "c1"))
        pages(PAY_MILLIS to Sort.Direction.DESC, SHIP_TIME to Sort.Direction.ASC).assert()
            .containsExactly(listOf("c1", "c3"), listOf("c2", "c4"), listOf("c5", "c6"))
    }

    private suspend fun matches(
        vararg ids: String,
        among: Collection<String> = SCHEDULES.keys,
        block: FilterDsl.() -> Unit,
    ) {
        val filter = filter(block)
        val query = ListQuery(of(filter, among), limit = SCHEDULES.size)
        list(query).assert().describedAs("$filter").containsExactlyInAnyOrder(*ids)
    }

    private suspend fun sorted(vararg ids: String, block: SortDsl.() -> Unit) {
        val by = sort(block)
        list(ListQuery(of(null, SCHEDULES.keys), sort = by, limit = SCHEDULES.size)).assert()
            .describedAs("$by").containsExactly(*ids)
    }

    private suspend fun list(query: ListQuery): List<String> =
        backend.list(QueryAdmission.Trusted.list(query, schema)).toList().map { it.aggregateId() }

    private suspend fun pages(vararg sort: Pair<String, Sort.Direction>): List<List<String>> {
        val by = sort.map { (field, direction) -> Sort(QueryField(field), direction) }
        val pages = mutableListOf<List<String>>()
        var cursor: String? = null
        do {
            val query = CursorQuery(of(null, SCHEDULES.keys), sort = by, size = 2, cursor = cursor)
            val page = backend.cursor(QueryAdmission.Trusted.cursor(query, schema))
            pages += page.list.map { it.aggregateId() }
            cursor = page.nextCursor
        } while (cursor != null && pages.size < SCHEDULES.size)
        return pages
    }

    /** [filter] of the records [ids] alone. */
    private fun of(filter: FilterExpression?, ids: Collection<String>): FilterExpression =
        AggregateIdsFilter(ids.toList()).let { named ->
            if (filter == null) named else AndFilter(listOf(named, filter))
        }

    private fun ObjectNode.aggregateId(): String = path(AGGREGATE_ID).stringValue()

    companion object {
        private const val AGGREGATE_ID = "aggregateId"
        private const val PAY_MILLIS = "schedules.pay.millis"
        private const val SHIP_TIME = "schedules.ship.epochMillis"

        /** The schedules of each record, by its aggregate id: some lack a key, some a part under a key they hold. */
        val SCHEDULES: Map<String, Map<String, ScheduleRule>> = linkedMapOf(
            "c1" to mapOf("pay" to ScheduleRule.After.of(50_000), "ship" to ScheduleRule.At.of(5_000)),
            "c2" to mapOf("pay" to ScheduleRule.After.of(1_000), "ship" to ScheduleRule.At.of(4_000)),
            "c3" to mapOf("ship" to ScheduleRule.At.of(2_000), "pay" to ScheduleRule.After.of(1_000)),
            "c4" to mapOf("pay" to ScheduleRule.At.of(9_000)),
            "c5" to mapOf("ship" to ScheduleRule.Cron.of("0 0 3 * * *", "Asia/Tokyo")),
            "c6" to emptyMap(),
        )
    }
}
