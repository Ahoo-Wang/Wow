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

package me.ahoo.wow.analytics.catalog.domain.source

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.source.ApproveSource
import me.ahoo.wow.analytics.catalog.api.source.DraftSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.MarkSourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.ReviewSourceSensitivity
import me.ahoo.wow.analytics.catalog.api.source.ReviseSource
import me.ahoo.wow.analytics.catalog.api.source.SourceApproved
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourceKind
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentRefused
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.ORDERS_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_ID
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.STATE_TABLE
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.stateRow
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.analytics.catalog.domain.warehouse.TrustedWriters
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

/** A `wow_catalog` row that says an access policy decides its table's rows is honoured whether or not it is trusted. */
class SourceGovernedRowSpec {
    private val catalog = FakeCatalog().apply {
        put(ORDERS_TABLE)
        put(STATE_TABLE)
    }

    private fun spec(id: String, block: AggregateSpec<SourceState>.() -> Unit) = aggregateSpec(
        sourceModel(
            warehouseCatalog = catalog,
            trustedWriters = TrustedWriters.of(mapOf(SourceFixtures.SINK to listOf("shop"))),
            knownAggregates = KnownAggregates { _, _ -> false },
        ),
        id = id,
        tenantId = AnalyticsCatalogContext.TENANT_ID,
        block = block,
    )

    @Test
    fun `a table an untrusted row says a policy governs should be no analyst's to draft`() {
        val claims = mapOf(
            "policy" to listOf(stateRow(writer = "intruder", access = "policy")),
            "says nothing" to listOf(stateRow(writer = "intruder", access = "")),
            "other columns" to listOf(stateRow(access = "policy").copy(columnsHash = "other")),
            "one of two writers" to
                listOf(stateRow(writer = "a", access = "default"), stateRow(writer = "b", access = "policy")),
        )
        claims.forEach { (name, rows) ->
            catalog.rows.clear()
            catalog.rows += rows
            spec(STATE_ID) {
                whenCommand(DraftSource(FakeCatalog.DATABASE, STATE)) {
                    expectRejected(SourceRejections.WOW_SOURCE) {
                        message.assert().describedAs(name).contains("the access policy of shop.order decides the rows")
                    }
                }
            }
        }
        val free = mapOf(
            "default" to listOf(stateRow(writer = "intruder")),
            "a table dropped since" to listOf(stateRow(writer = "intruder", access = "policy", tableUuid = "uuid-old")),
            "a policy no more" to listOf(
                stateRow(writer = "intruder", access = "policy"),
                stateRow(writer = "intruder", writtenAt = "2026-10-20 10:00:00.000"),
            ),
        )
        free.values.forEach { rows ->
            catalog.rows.clear()
            catalog.rows += rows
            spec(STATE_ID) {
                whenCommand(DraftSource(FakeCatalog.DATABASE, STATE)) { expectEventTypes(SourceDrafted::class) }
            }
        }
    }

    @Test
    fun `an analyst's source whose table gets an untrusted policy row should be reviewed and approved no more`() =
        spec(ORDERS_ID) {
            givenCommands(DraftSource(FakeCatalog.DATABASE, ORDERS))
            val all = ORDERS_TABLE.columns.filter { Source.isString(it.type) }.map { FieldSensitivity(it.name) }
            givenCommands(ReviseSource("tenant"), ReviewSourceSensitivity(all), MarkSourceReviewed)
            catalog.rows += stateRow(writer = "intruder", access = "policy", table = ORDERS_TABLE)
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
                expectEventTypes(WowEnrichmentRefused::class)
                expectState {
                    kind.assert().isEqualTo(SourceKind.ANALYST)
                    refusals.single().assert().contains("The wow_catalog row of intruder says the access policy")
                }
            }
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) { expectUnchanged() }
            whenCommand(ApproveSource) { expectRejected(SourceRejections.WOW_SOURCE) }
            givenCommands(ReviseSource("tenant", "owner"))
            whenCommand(MarkSourceReviewed) { expectRejected(SourceRejections.WOW_SOURCE) }
            // The row's writer says the default rule now: an analyst's table again.
            catalog.rows +=
                stateRow(writer = "intruder", table = ORDERS_TABLE, writtenAt = "2026-10-20 10:00:00.000")
            whenCommand(SyncSource(FakeCatalog.DATABASE, ORDERS)) {
                expectEvents(WowEnrichmentRefused(emptyList()))
            }
            whenCommand(MarkSourceReviewed) { expectEvents(SourceReviewed) }
            whenCommand(ApproveSource) { expectEvents(SourceApproved) }
        }
}
