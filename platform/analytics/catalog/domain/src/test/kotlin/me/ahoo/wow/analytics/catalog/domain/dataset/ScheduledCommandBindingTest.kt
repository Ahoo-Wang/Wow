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

package me.ahoo.wow.analytics.catalog.domain.dataset

import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test

/**
 * The catalog's side of a schedule's command (#7433): the Sink's `wow_catalog` row of an aggregate's `_events` marks a
 * schedule's `body.command` whole, `confidential`, whatever the aggregate's events hold, so a dataset's column of the
 * events' bodies, or of a value under the command, is protected as its lineage says, and one of another event's value
 * is not. Without the mark the row listed nothing for an aggregate whose events hold nothing sensitive, and a column of
 * `body` bound unprotected.
 */
class ScheduledCommandBindingTest {
    private val eventsId = DatasetFixtures.id("shop__order__events")

    /** An aggregate's events as the Sink keeps them, its `wow_catalog` row's marks the schedule's command alone. */
    private val events = SourceState().apply {
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = "shop__order__events",
                tableUuid = "uuid-events",
                tableEngine = "MergeTree",
                columns = COLUMNS.map { SourceColumn(it, "String") },
                // Its service says no access policy decides the order's rows: the catalog's datasets read them.
                enrichment = WowEnrichment(
                    "shop-service",
                    "shop",
                    "order",
                    "events",
                    "TENANT",
                    "f",
                    "wow_sink",
                    "t",
                    access = "default",
                ),
                tenantColumn = "tenant_id",
                ownerColumn = "owner_id",
                spaceColumn = "space_id",
                sensitivity = listOf(
                    FieldSensitivity(
                        "body.command",
                        SensitivityLevel.CONFIDENTIAL,
                        event = "wow.schedule.ScheduleSet",
                        revision = 1,
                    ),
                ),
                declaredPaths = listOf("body.command", "body.sku"),
                describedColumns = COLUMNS.map { SourceColumn(it, "String") },
                tableReadMode = TableReadMode.DIRECT,
            ),
        )
    }

    @Test
    fun `a column of the events' bodies or of a schedule's command is confidential, another event's value is not`() {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("e", eventsId)),
            subject = "e",
            columns = listOf(
                DatasetColumn("event_id", from = "e.id"),
                DatasetColumn("body", from = "e.body"),
                DatasetColumn("command", from = "e.body.command"),
                DatasetColumn("sku", from = "e.body.sku"),
            ),
            identity = "event_id",
        )
        val bound = DatasetBinder.bind(definition, mapOf(eventsId to events)) as DatasetBinder.Result.Bound
        val columns = bound.dataset.columns.associateBy { it.name }
        columns.getValue("body").sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
        columns.getValue("command").sensitivity.assert().isEqualTo(DatasetSensitivity(SensitivityLevel.CONFIDENTIAL))
        columns.getValue("sku").sensitivity.assert().isNull()

        // An undeclared path inside the opaque scheduled command is refused (#7829).
        val undeclared = definition.copy(
            columns = definition.columns + DatasetColumn("card", from = "e.body.command.card"),
        )
        val invalid = DatasetBinder.bind(undeclared, mapOf(eventsId to events)) as DatasetBinder.Result.Invalid
        invalid.problems.single().assert().contains("body.command.card is not declared by the schema of shop.order")
    }

    private companion object {
        /** The columns of an aggregate's `_events` this test reads. */
        val COLUMNS = listOf("id", "tenant_id", "owner_id", "space_id", "name", "body")
    }
}
