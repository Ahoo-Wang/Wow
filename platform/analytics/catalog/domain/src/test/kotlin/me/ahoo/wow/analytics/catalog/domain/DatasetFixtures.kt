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

package me.ahoo.wow.analytics.catalog.domain

import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceRevised
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.CARD
import me.ahoo.wow.analytics.catalog.domain.SourceFixtures.PHONE
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompilation
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.query.annotation.SensitivityLevel

/**
 * The catalog a dataset is drafted over: an analyst's orders, the Wow state of the shop's members, a shared
 * dimension of regions and a draft.
 */
object DatasetFixtures {
    val ORDERS_ID = id("orders")
    val MEMBERS_ID = id("shop__member__state")
    val REGIONS_ID = id("regions")
    val DRAFT_ID = id("draft")

    val ORDER_PHONE = FieldSensitivity("phone", SensitivityLevel.DISPLAY, keepPrefix = 3)

    /** An analyst's reviewed orders: a tenant, an owner, a phone, a member, a region and an amount. */
    val ORDERS: SourceState = analyst(
        "orders",
        listOf(
            SourceColumn("tenant", "String"),
            SourceColumn("owner", "String"),
            SourceColumn("phone", "String"),
            SourceColumn("member_id", "String"),
            SourceColumn("region", "String"),
            SourceColumn("amount", "Decimal(18, 2)"),
            SourceColumn("placed_at", "DateTime64(3, 'UTC')"),
        ),
        tenant = "tenant",
        owner = "owner",
        sensitivity = listOf(
            FieldSensitivity("tenant"),
            FieldSensitivity("owner"),
            ORDER_PHONE,
            FieldSensitivity("member_id"),
            FieldSensitivity("region")
        ),
    )

    /** [ORDERS] with the phone confidential now, where [ORDER_PHONE] shows a part of it; a draft until [reviewed]. */
    fun confidentialOrders(reviewed: Boolean = true): SourceState = analyst(
        "orders",
        ORDERS.columns,
        tenant = "tenant",
        owner = "owner",
        sensitivity = listOf(
            FieldSensitivity("tenant"),
            FieldSensitivity("owner"),
            FieldSensitivity("phone", SensitivityLevel.CONFIDENTIAL),
            FieldSensitivity("member_id"),
            FieldSensitivity("region"),
        ),
        reviewed = reviewed,
    )

    /** What the Sink writes of the owner and the space of every row of a current state, which the default rule compares. */
    val ACCESS_COLUMNS = listOf(
        SourceColumn("access", "String"),
        SourceColumn("access_owner", "Nullable(String)"),
        SourceColumn("access_space", "Nullable(String)"),
    )

    /** The shop's members as the Sink keeps their state: the customer's phone and card inside `state`. */
    val MEMBERS: SourceState = members()

    /**
     * [MEMBERS], their `wow_catalog` row saying [access] of whether an access policy decides their rows; of a policy it
     * says no more, so the catalog cannot read them by it.
     */
    fun members(access: String = "default"): SourceState = SourceState().apply {
        val columns = listOf(
            SourceColumn("id", "String"),
            SourceColumn("tenant_id", "String"),
            SourceColumn("owner_id", "String"),
            SourceColumn("space_id", "String"),
            SourceColumn("state", "String"),
            SourceColumn("version", "UInt32"),
        ) + ACCESS_COLUMNS
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = "shop__member__state",
                tableUuid = "uuid-members",
                tableEngine = "ReplacingMergeTree",
                columns = columns,
                // Its service says no access policy decides the members' rows: the catalog's datasets read them.
                enrichment = WowEnrichment(
                    "shop-service",
                    "shop",
                    "member",
                    "state",
                    "TENANT",
                    "f",
                    "wow_sink",
                    "t",
                    access = access,
                    accessAttributes = if (access == "default") {
                        listOf(SourceAccessAttribute("owner", "string"), SourceAccessAttribute("space", "string"))
                    } else {
                        emptyList()
                    },
                ),
                tenantColumn = "tenant_id",
                ownerColumn = "owner_id",
                spaceColumn = "space_id",
                sensitivity = listOf(PHONE, CARD, FieldSensitivity("state", SensitivityLevel.CONFIDENTIAL)),
                declaredPaths = listOf(
                    "state.card",
                    "state.card.number",
                    "state.customer",
                    "state.customer.name",
                    "state.customer.phone",
                ),
                describedColumns = columns,
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }

    /** A shared dimension: the regions, with no tenant column, which every tenant's dataset may join. */
    val REGIONS: SourceState = analyst(
        "regions",
        listOf(SourceColumn("code", "String"), SourceColumn("name", "String")),
        sensitivity = listOf(FieldSensitivity("code"), FieldSensitivity("name")),
        tenantless = true,
    )

    val DRAFT: SourceState = SourceState().apply {
        onSourcing(
            SourceDrafted(
                FakeCatalog.CONNECTION,
                "clickhouse",
                FakeCatalog.DATABASE,
                "draft",
                "u",
                "MergeTree",
                emptyList(),
                TableReadMode.DIRECT,
            ),
        )
    }

    val SOURCES: Map<String, SourceState> =
        mapOf(ORDERS_ID to ORDERS, MEMBERS_ID to MEMBERS, REGIONS_ID to REGIONS, DRAFT_ID to DRAFT)

    /** Orders with their member and region: the tenant joined on, the region a shared dimension. */
    val DEFINITION = DatasetDefinition(
        sources = listOf(
            DatasetSource("o", ORDERS_ID),
            DatasetSource("m", MEMBERS_ID),
            DatasetSource("r", REGIONS_ID),
        ),
        subject = "o",
        joins = listOf(
            DatasetJoin(
                "m",
                on = listOf(DatasetJoinKey("o.tenant", "m.tenant_id"), DatasetJoinKey("o.member_id", "m.id")),
                kind = DatasetJoinKind.LEFT,
            ),
            DatasetJoin("r", on = listOf(DatasetJoinKey("o.region", "r.code"))),
        ),
        columns = listOf(
            DatasetColumn("order_id", from = "o.member_id"),
            DatasetColumn("phone", from = "o.phone", title = "Phone"),
            DatasetColumn("member_phone", from = "m.state.customer.phone"),
            DatasetColumn("region", from = "r.name"),
            DatasetColumn("amount", from = "o.amount"),
            DatasetColumn("month", expression = "toStartOfMonth(o.placed_at)"),
        ),
        filters = listOf("o.amount > 0"),
        identity = "order_id",
        eventTime = "month",
    )

    /**
     * [DEFINITION] that drops the row of a member its caller may not read, where [DEFINITION] masks the member's values:
     * a filter and an event time may read those.
     */
    val MEMBERS_RESTRICTED = DEFINITION.copy(
        joins = DEFINITION.joins.map { if (it.alias == "m") it.copy(accessMode = JoinAccessMode.RESTRICT) else it },
    )

    /** The view of [version] of `shop.orders`, published of [definition] over [SOURCES] in the database `bi`. */
    fun ordersView(version: Int, definition: DatasetDefinition = DEFINITION): String {
        val compiled = DatasetCompiler.compile(definition, SOURCES, "shop", "orders", version, "bi")
        return "bi.${(compiled as DatasetCompilation.Compiled).artifact.view}"
    }

    fun id(table: String): String = AnalyticsCatalogContext.sourceIdOf(
        FakeCatalog.CONNECTION,
        FakeCatalog.DATABASE,
        table
    )

    /** An analyst's source of [table], [reviewed] or still a draft. */
    fun analyst(
        table: String,
        columns: List<SourceColumn>,
        tenant: String? = null,
        owner: String? = null,
        sensitivity: List<FieldSensitivity> = emptyList(),
        tenantless: Boolean = false,
        connection: String = FakeCatalog.CONNECTION,
        references: List<me.ahoo.wow.analytics.catalog.api.source.SourceReference> = emptyList(),
        reviewed: Boolean = true,
    ): SourceState = SourceState().apply {
        onSourcing(
            SourceDrafted(
                connection,
                "clickhouse",
                FakeCatalog.DATABASE,
                table,
                "uuid-$table",
                "MergeTree",
                columns,
                TableReadMode.DIRECT,
            )
        )
        onSourcing(SourceRevised(tenant, owner, references = references, tenantless = tenantless))
        if (sensitivity.isNotEmpty()) onSourcing(SourceSensitivityReviewed(sensitivity))
        if (reviewed) onSourcing(SourceReviewed)
    }
}
