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
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.ApproveDatasetPublication
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReadUse
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitiveValue
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentLost
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentRefused
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.MEMBERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.INVOICE_ID
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.INVOICE_PATH_TYPES
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.invoiceSource
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.query.annotation.SensitivityLevel.CONFIDENTIAL
import me.ahoo.wow.api.query.annotation.SensitivityLevel.DISPLAY
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import kotlin.time.Duration.Companion.days

internal class PartialServingRow(
    val name: String,
    val serves: Boolean,
    val definition: DatasetDefinition = DEFINITION,
    val before: Map<String, SourceState?> = emptyMap(),
    val now: Map<String, SourceState?>,
)

internal fun verifyPartialServingRow(row: PartialServingRow) {
    val catalog = (SOURCES + row.before).toMutableMap<String, SourceState?>()
    val warehouse = MemoryDatasetWarehouse()
    aggregateSpec(
        datasetModel(
            datasetSources = DatasetSources { catalog[it] },
            knownAggregates = KnownAggregates { _, _ -> false },
            datasetWarehouse = warehouse,
            datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
        ),
        id = "shop.orders",
        tenantId = AnalyticsCatalogContext.TENANT_ID,
    ) {
        givenCommands(DraftDataset("shop", "orders", row.definition), PublishDataset)
        if (warehouse.created.isEmpty()) {
            whenCommand(ApproveDatasetPublication, expectedVersion = 2) { expectEventTypes(DatasetPublished::class) }
        }
        catalog += row.now
        whenCommand(RecompileDataset) {
            expectEventTypes(DatasetNeedsRevision::class)
            expectState {
                stillServing.assert().describedAs("$problems").isEqualTo(row.serves)
                (serving() != null).assert().isEqualTo(row.serves)
            }
        }
    }
}

private typealias Row = PartialServingRow

/**
 * Partial-bind protection and typed-read comparisons during recompilation: while one source is absent or under
 * review, every bound source is still compared for raised sensitivity, policy changes, scope changes, `FINAL`
 * read-mode changes, and newly typed JSON paths across select, filter, join key, rollup, and `length(array)`.
 */
class DatasetPartialRevisionServingTest {

    @Suppress("LongParameterList")
    private fun orders(
        amount: SensitivityLevel? = null,
        owner: SensitivityLevel? = null,
        region: SensitivityLevel? = null,
        tenant: String = "tenant",
        ownerCol: String? = "owner",
        tenantless: Boolean = false,
        reviewed: Boolean = true,
        document: SensitivityLevel? = null,
        tableEngine: String = "MergeTree",
        columns: (String) -> Boolean = { true },
    ): SourceState = DatasetFixtures.analyst(
        "orders",
        (ORDERS.columns + SourceColumn("document", "String")).filter { columns(it.name) },
        tenant = if (tenantless) null else tenant,
        owner = ownerCol,
        sensitivity = listOf(
            FieldSensitivity("tenant"),
            FieldSensitivity("owner", owner),
            DatasetFixtures.ORDER_PHONE,
            FieldSensitivity("member_id"),
            FieldSensitivity("region", region),
            FieldSensitivity("amount", amount),
            FieldSensitivity("document", document),
        ),
        tenantless = tenantless,
        reviewed = reviewed,
    ).apply {
        if (tableEngine != this.tableEngine) {
            onSourcing(
                SourceTableChanged(
                    tableUuid,
                    tableEngine,
                    this.columns,
                    tableReadMode = if (tableEngine.contains("Replacing", ignoreCase = true)) {
                        TableReadMode.FINAL
                    } else {
                        TableReadMode.DIRECT
                    },
                ),
            )
        }
    }

    private fun regions(
        name: SensitivityLevel? = null,
        code: SensitivityLevel? = null,
        reviewed: Boolean = true,
    ): SourceState = DatasetFixtures.analyst(
        "regions",
        REGIONS.columns,
        tenant = null,
        sensitivity = listOf(FieldSensitivity("code", code), FieldSensitivity("name", name)),
        tenantless = true,
        reviewed = reviewed,
    )

    private fun governedMembers(
        governed: Boolean = true,
        policyRule: String = """{"kind":"allow"}""",
        policyDigest: String = "d1",
    ): SourceState {
        val baseState = DatasetFixtures.members()
        val cols = if (governed) {
            baseState.columns + SourceColumn("access_region", "Nullable(String)")
        } else {
            baseState.columns
        }
        return SourceState().apply {
            onSourcing(
                WowEnrichmentAdopted(
                    connection = FakeCatalog.CONNECTION,
                    engine = "clickhouse",
                    database = FakeCatalog.DATABASE,
                    table = "members",
                    tableUuid = baseState.tableUuid,
                    tableEngine = baseState.tableEngine,
                    columns = cols,
                    enrichment = baseState.enrichment!!.copy(
                        access = if (governed) "policy" else "default",
                        accessAttributes = if (governed) {
                            listOf(SourceAccessAttribute("region", "string"))
                        } else {
                            emptyList()
                        },
                        accessPolicyMode = if (governed) "declarative" else "",
                        accessPolicyDigest = if (governed) policyDigest else "",
                        accessPolicyRule = if (governed) policyRule else "",
                    ),
                    tenantColumn = baseState.tenantColumn!!,
                    sensitivity = baseState.sensitivity,
                    claimed = baseState.claimed,
                    declaredPaths = baseState.declaredPaths,
                    describedColumns = cols,
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }
    }

    private val regionsUnderReview = mapOf(REGIONS_ID to regions(reviewed = false))
    private val subjectUnderReviewRegionMarked = mapOf(
        ORDERS_ID to orders(reviewed = false),
        REGIONS_ID to regions(DISPLAY),
    )

    private val filtered = DEFINITION.copy(
        columns = DEFINITION.columns.filter { it.name != "amount" },
        filters = listOf("o.amount > 1"),
    )
    private val nested = DEFINITION.copy(
        unnests = listOf(DatasetUnnest("line", "o.document.lines"), DatasetUnnest("tag", "line.tags")),
        identity = null,
    )
    private val grouped = DEFINITION.copy(
        rollups = listOf(
            DatasetRollup(
                "w",
                REGIONS_ID,
                groupBy = listOf(DatasetRollupKey("code", "w.code"), DatasetRollupKey("name", "w.name")),
                metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
            ),
        ),
        joins = DEFINITION.joins + DatasetJoin("w", on = listOf(DatasetJoinKey("o.region", "w.code"))),
        columns = DEFINITION.columns.filter { it.name != "region" },
        identity = null,
    )

    /** A table of the orders' shape that belongs to no owner, so it is joined without an exemption. */
    private val linesId = DatasetFixtures.id("order_lines")
    private val rollupExpr = DEFINITION.copy(
        rollups = listOf(
            DatasetRollup(
                "w",
                linesId,
                groupBy = listOf(DatasetRollupKey("tenant", "w.tenant")),
                metrics = listOf(
                    DatasetRollupMetric(
                        "total",
                        DatasetRollupFunction.SUM,
                        expression = "if(w.document = 'a', w.amount, 0)",
                    ),
                ),
            ),
        ),
        joins = DEFINITION.joins + DatasetJoin("w", on = listOf(DatasetJoinKey("o.tenant", "w.tenant"))),
    )
    private val rollupFiltered = DEFINITION.copy(
        rollups = listOf(
            DatasetRollup(
                "w",
                linesId,
                groupBy = listOf(DatasetRollupKey("tenant", "w.tenant")),
                metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                filters = listOf("w.amount > 0 AND w.document = 'a'"),
            ),
        ),
        joins = DEFINITION.joins + DatasetJoin("w", on = listOf(DatasetJoinKey("o.tenant", "w.tenant"))),
    )
    private val rollupJoinedSensitive = DEFINITION.copy(
        rollups = listOf(
            DatasetRollup(
                "w",
                REGIONS_ID,
                groupBy = listOf(DatasetRollupKey("code", "w.code")),
                metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
            ),
        ),
        joins = DEFINITION.joins + DatasetJoin("w", on = listOf(DatasetJoinKey("o.region", "w.code"))),
    )

    private fun typedDef(
        columns: List<DatasetColumn> = listOf(
            DatasetColumn("id", from = "inv.aggregate_id"),
            DatasetColumn("region", from = "r.name"),
        ),
        filters: List<String> = emptyList(),
        joins: List<DatasetJoin> = listOf(
            DatasetJoin("r", on = listOf(DatasetJoinKey("inv.state.status", "r.code"))),
        ),
        rollups: List<DatasetRollup> = emptyList(),
    ) = DatasetDefinition(
        sources = listOf(DatasetSource("inv", INVOICE_ID), DatasetSource("r", REGIONS_ID)),
        subject = "inv",
        rollups = rollups,
        joins = joins,
        columns = columns,
        filters = filters,
        identity = "id",
    )

    private fun sensitivityRows(): List<Row> = listOf(
        Row(
            "shown column sensitivity raised while another source is under review",
            false,
            now = regionsUnderReview + (ORDERS_ID to orders(amount = CONFIDENTIAL)),
        ),
        Row(
            "computed column alone sensitivity raised while another source is under review",
            false,
            DEFINITION.copy(columns = DEFINITION.columns + DatasetColumn("reg_up", expression = "upper(o.region)")),
            now = regionsUnderReview + (ORDERS_ID to orders(region = DISPLAY)),
        ),
        Row(
            "computed column beside absent subject sensitivity raised",
            false,
            DEFINITION.copy(
                columns = DEFINITION.columns.filter { it.name != "region" } +
                    DatasetColumn("mixed", expression = "concat(o.region, r.name)"),
            ),
            now = subjectUnderReviewRegionMarked,
        ),
        Row(
            "filter alone sensitivity raised while another source is under review",
            false,
            filtered,
            before = mapOf(ORDERS_ID to orders()),
            now = regionsUnderReview + (ORDERS_ID to orders(amount = DISPLAY)),
        ),
        Row(
            "filter beside absent subject sensitivity raised",
            false,
            DEFINITION.copy(
                columns = DEFINITION.columns.filter { it.name != "region" },
                filters = listOf("o.region != r.name"),
            ),
            now = subjectUnderReviewRegionMarked,
        ),
        Row(
            "left join key sensitivity raised while right source is under review",
            false,
            now = regionsUnderReview + (ORDERS_ID to orders(region = DISPLAY)),
        ),
        Row(
            "right join key sensitivity raised while subject is under review",
            false,
            now = mapOf(ORDERS_ID to orders(reviewed = false), REGIONS_ID to regions(code = DISPLAY)),
        ),
    )

    private fun rollupAndUnnestSensitivityRows(): List<Row> = listOf(
        Row(
            "non-exempt rollup group key sensitivity raised while subject is under review",
            false,
            grouped,
            now = subjectUnderReviewRegionMarked,
        ),
        Row(
            "non-exempt rollup metric expression input sensitivity raised while another input is gone",
            false,
            rollupExpr,
            before = mapOf(linesId to orders(ownerCol = null)),
            now = mapOf(linesId to orders(ownerCol = null, document = DISPLAY) { it != "amount" }),
        ),
        Row(
            "non-exempt rollup filter input sensitivity raised while another input is gone",
            false,
            rollupFiltered,
            before = mapOf(linesId to orders(ownerCol = null)),
            now = mapOf(linesId to orders(ownerCol = null, document = DISPLAY) { it != "amount" }),
        ),
        Row(
            "unnested array sensitivity raised while another source is under review",
            false,
            nested,
            before = mapOf(ORDERS_ID to orders()),
            now = regionsUnderReview + (ORDERS_ID to orders(document = DISPLAY)),
        ),
        Row(
            "scope column sensitivity raised while another source is under review",
            false,
            now = regionsUnderReview + (ORDERS_ID to orders(owner = DISPLAY)),
        ),
    )

    private fun policyScopeAndReadRows(): List<Row> = listOf(
        Row(
            "policy added with usable columns on bound join while another source is under review",
            false,
            before = mapOf(MEMBERS_ID to governedMembers(governed = false)),
            now = regionsUnderReview + (MEMBERS_ID to governedMembers(governed = true)),
        ),
        Row(
            "policy rule changed on bound join while another source is under review",
            false,
            before = mapOf(MEMBERS_ID to governedMembers(governed = true, policyRule = """{"kind":"allow"}""")),
            now = regionsUnderReview + (
                MEMBERS_ID to governedMembers(governed = true, policyRule = """{"kind":"deny"}""")
                ),
        ),
        Row(
            "policy removed on bound join while another source is under review",
            false,
            before = mapOf(MEMBERS_ID to governedMembers(governed = true)),
            now = regionsUnderReview + (MEMBERS_ID to governedMembers(governed = false)),
        ),
        Row(
            "subject tenant column changed while another source is under review",
            false,
            now = regionsUnderReview + (ORDERS_ID to orders(tenant = "owner")),
        ),
        Row(
            "subject owner column removed while another source is under review",
            false,
            now = regionsUnderReview + (ORDERS_ID to orders(ownerCol = null)),
        ),
        Row(
            "subject tenantless flipped while another source is under review",
            false,
            DEFINITION.copy(
                sources = DEFINITION.sources.filter { it.alias != "m" },
                joins = DEFINITION.joins.filter { it.alias != "m" },
                columns = DEFINITION.columns.filter { it.name != "member_phone" },
            ),
            now = regionsUnderReview + (ORDERS_ID to orders(tenantless = true)),
        ),
        Row(
            "bound source read mode becomes FINAL while another source is under review",
            false,
            now = regionsUnderReview + (ORDERS_ID to orders(tableEngine = "ReplacingMergeTree")),
        ),
        Row(
            "bound source read mode leaves FINAL while another source is under review",
            false,
            before = mapOf(ORDERS_ID to orders(tableEngine = "ReplacingMergeTree")),
            now = regionsUnderReview + (ORDERS_ID to orders(tableEngine = "MergeTree")),
        ),
    )

    private fun typedJsonAndGuardRows(): List<Row> = listOf(
        Row(
            "JSON path newly typed in filter while another source is under review",
            false,
            typedDef(filters = listOf("inv.state.seqNo != '0'")),
            before = mapOf(INVOICE_ID to invoiceSource(pathTypes = emptyList())),
            now = regionsUnderReview + (INVOICE_ID to invoiceSource(pathTypes = INVOICE_PATH_TYPES)),
        ),
        Row(
            "JSON path newly typed in join key while another source is under review",
            false,
            typedDef(joins = listOf(DatasetJoin("r", on = listOf(DatasetJoinKey("inv.state.seqNo", "r.code"))))),
            before = mapOf(INVOICE_ID to invoiceSource(pathTypes = emptyList())),
            now = regionsUnderReview + (INVOICE_ID to invoiceSource(pathTypes = INVOICE_PATH_TYPES)),
        ),
        Row(
            "JSON path newly typed in unshown rollup input while another source is under review",
            false,
            typedDef(
                rollups = listOf(
                    DatasetRollup(
                        "ir",
                        INVOICE_ID,
                        groupBy = listOf(
                            DatasetRollupKey("tenant_id", "ir.tenant_id"),
                            DatasetRollupKey("seq", "ir.state.seqNo"),
                        ),
                        metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                    ),
                ),
                joins = listOf(
                    DatasetJoin("r", on = listOf(DatasetJoinKey("inv.state.status", "r.code"))),
                    DatasetJoin(
                        "ir",
                        on = listOf(
                            DatasetJoinKey("inv.tenant_id", "ir.tenant_id"),
                            DatasetJoinKey("inv.state.seqNo", "ir.seq"),
                        ),
                    ),
                ),
            ),
            before = mapOf(INVOICE_ID to invoiceSource(pathTypes = emptyList())),
            now = regionsUnderReview + (INVOICE_ID to invoiceSource(pathTypes = INVOICE_PATH_TYPES)),
        ),
        Row(
            "JSON array length path newly typed while another source is under review",
            false,
            typedDef(
                columns = listOf(
                    DatasetColumn("id", from = "inv.aggregate_id"),
                    DatasetColumn("region", from = "r.name"),
                    DatasetColumn("items_len", expression = "length(inv.state.items)"),
                ),
            ),
            before = mapOf(INVOICE_ID to invoiceSource(pathTypes = emptyList())),
            now = regionsUnderReview + (INVOICE_ID to invoiceSource(pathTypes = INVOICE_PATH_TYPES)),
        ),
    )

    private fun serveGuardRows(): List<Row> = listOf(
        Row(
            "plain read of JSON array path when path_types added while another source is under review",
            true,
            typedDef(
                columns = listOf(
                    DatasetColumn("id", from = "inv.aggregate_id"),
                    DatasetColumn("region", from = "r.name"),
                    DatasetColumn("raw_items", from = "inv.state.items"),
                ),
            ),
            before = mapOf(INVOICE_ID to invoiceSource(pathTypes = emptyList())),
            now = regionsUnderReview + (INVOICE_ID to invoiceSource(pathTypes = INVOICE_PATH_TYPES)),
        ),
        Row(
            "sensitivity lowered on bound source while another source is under review",
            true,
            before = mapOf(ORDERS_ID to orders(amount = CONFIDENTIAL)),
            now = regionsUnderReview + (ORDERS_ID to orders(amount = DISPLAY)),
        ),
        Row(
            "sensitivity raised on unread column while another source is under review",
            true,
            before = mapOf(ORDERS_ID to orders()),
            now = regionsUnderReview + (ORDERS_ID to orders(document = CONFIDENTIAL)),
        ),
        Row(
            "governed bound join unchanged while another source is under review",
            true,
            before = mapOf(MEMBERS_ID to governedMembers(governed = true)),
            now = regionsUnderReview + (MEMBERS_ID to governedMembers(governed = true)),
        ),
        Row(
            "rollup with sensitive joined groupBy key unchanged while subject is under review",
            true,
            rollupJoinedSensitive,
            before = mapOf(REGIONS_ID to regions(code = DISPLAY)),
            now = mapOf(ORDERS_ID to orders(reviewed = false), REGIONS_ID to regions(code = DISPLAY)),
        ),
    )

    @TestFactory
    fun `partial recompilation compares every bound source while unrelated sources are absent or under review`() =
        (
            sensitivityRows() +
                rollupAndUnnestSensitivityRows() +
                policyScopeAndReadRows() +
                typedJsonAndGuardRows() +
                serveGuardRows()
            ).map { row ->
            dynamicTest(row.name) { verifyPartialServingRow(row) }
        }
}

/**
 * Partial-bind lineage checks for undeclared JSON sub-paths (direct, filter, unnest, rollup `from`),
 * incomplete rollup join keys (right and chained left), and half-bound left-side tenant checks.
 */
class DatasetPartialLineageServingTest {
    private fun orders(reviewed: Boolean = true): SourceState = DatasetFixtures.analyst(
        "orders",
        ORDERS.columns,
        tenant = "tenant",
        owner = "owner",
        sensitivity = ORDERS.sensitivity,
        reviewed = reviewed,
    )

    private fun regions(): SourceState = DatasetFixtures.analyst(
        "regions",
        REGIONS.columns,
        tenant = null,
        sensitivity = listOf(FieldSensitivity("code"), FieldSensitivity("name")),
        tenantless = true,
        reviewed = true,
    )

    private fun undeclaredTightenedMembers(viaRefused: Boolean): SourceState = DatasetFixtures.members().apply {
        onSourcing(WowEnrichmentLost(emptyList()))
        val mark = FieldSensitivity("state.customer.phone", CONFIDENTIAL)
        if (viaRefused) {
            onSourcing(WowEnrichmentRefused(reasons = listOf("untrusted"), tightened = listOf(mark)))
        } else {
            onSourcing(SourceSensitivityReviewed(fields = listOf(mark)))
        }
    }

    private fun incompleteRollupMembers(markCustomer: Boolean): SourceState =
        DatasetTypedJsonTest.typedSource(
            table = "shop__member__state",
            aggregate = "member",
            declaredPaths = if (markCustomer) emptyList() else listOf("state.amount"),
            pathTypes = if (markCustomer) {
                emptyList()
            } else {
                listOf(
                    SourcePathType(
                        "state.amount",
                        SourcePathType.SCALAR,
                        "number",
                        "decimal",
                        arrayDepth = 0,
                    ),
                )
            },
            sensitive = if (markCustomer) listOf(FieldSensitivity("customer_id", CONFIDENTIAL)) else emptyList(),
            extraCols = listOf(SourceColumn("customer_id", "String")),
        )

    private fun undeclaredPathRows(): List<Row> {
        val memberFilterDef = DatasetFixtures.MEMBERS_RESTRICTED.copy(
            columns = DEFINITION.columns.filter { it.name != "member_phone" },
            filters = listOf("m.state.customer.phone != ''"),
        )
        return listOf(
            Row(
                "undeclared JSON path tightened via ReviewSourceSensitivity on projected column",
                false,
                now = mapOf(MEMBERS_ID to undeclaredTightenedMembers(viaRefused = false)),
            ),
            Row(
                "undeclared JSON path tightened via WowEnrichmentRefused on projected column",
                false,
                now = mapOf(MEMBERS_ID to undeclaredTightenedMembers(viaRefused = true)),
            ),
            Row(
                "undeclared JSON path tightened via ReviewSourceSensitivity on filter",
                false,
                memberFilterDef,
                now = mapOf(MEMBERS_ID to undeclaredTightenedMembers(viaRefused = false)),
            ),
            Row(
                "undeclared JSON path tightened via WowEnrichmentRefused on filter",
                false,
                memberFilterDef,
                now = mapOf(MEMBERS_ID to undeclaredTightenedMembers(viaRefused = true)),
            ),
        )
    }

    private fun incompleteRollupRows(): List<Row> {
        val incompleteRightKeyDef = DatasetDefinition(
            sources = listOf(DatasetSource("o", ORDERS_ID)),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    "w",
                    MEMBERS_ID,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "w.tenant_id"),
                        DatasetRollupKey("customer_id", "w.customer_id"),
                    ),
                    metrics = listOf(DatasetRollupMetric("total", DatasetRollupFunction.SUM, "w.state.amount")),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    "w",
                    on = listOf(
                        DatasetJoinKey("o.tenant", "w.tenant_id"),
                        DatasetJoinKey("o.member_id", "w.customer_id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.member_id"),
                DatasetColumn("total", from = "w.total"),
            ),
        )
        val incompleteChainedLeftKeyDef = incompleteRightKeyDef.copy(
            sources = listOf(DatasetSource("o", ORDERS_ID), DatasetSource("r", REGIONS_ID)),
            joins = incompleteRightKeyDef.joins + DatasetJoin(
                "r",
                on = listOf(DatasetJoinKey("w.customer_id", "r.code")),
            ),
        )
        return listOf(
            Row(
                "incomplete rollup join right key sensitivity raised when metric path is undeclared",
                false,
                incompleteRightKeyDef,
                before = mapOf(MEMBERS_ID to incompleteRollupMembers(markCustomer = false)),
                now = mapOf(MEMBERS_ID to incompleteRollupMembers(markCustomer = true)),
            ),
            Row(
                "incomplete rollup output used as chained left join key has sensitivity raised",
                false,
                incompleteChainedLeftKeyDef,
                before = mapOf(MEMBERS_ID to incompleteRollupMembers(markCustomer = false)),
                now = mapOf(MEMBERS_ID to incompleteRollupMembers(markCustomer = true)),
            ),
        )
    }

    private fun tenantLeftRows(): List<Row> {
        val tenantLeftDef = DatasetDefinition(
            sources = listOf(
                DatasetSource("o", ORDERS_ID),
                DatasetSource("i", REGIONS_ID),
                DatasetSource("c", MEMBERS_ID),
            ),
            subject = "o",
            joins = listOf(
                DatasetJoin("i", on = listOf(DatasetJoinKey("o.tenant", "i.code"))),
                DatasetJoin(
                    "c",
                    on = listOf(
                        DatasetJoinKey("i.code", "c.tenant_id"),
                        DatasetJoinKey("o.member_id", "c.id"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("order_id", from = "o.member_id"), DatasetColumn("cid", from = "c.id")),
        )
        val tenantRegions = DatasetFixtures.analyst(
            "regions",
            REGIONS.columns,
            tenant = "code",
            sensitivity = listOf(FieldSensitivity("code"), FieldSensitivity("name")),
            tenantless = false,
            reviewed = true,
        )
        return listOf(
            Row(
                "bound left source turns tenantless while subject is under review",
                false,
                tenantLeftDef,
                before = mapOf(REGIONS_ID to tenantRegions),
                now = mapOf(ORDERS_ID to orders(reviewed = false), REGIONS_ID to regions()),
            ),
        )
    }

    private fun undeclaredUnnestMembers(tightenElement: Boolean): SourceState =
        DatasetTypedJsonTest.typedSource(
            table = "shop__member__state",
            aggregate = "member",
            declaredPaths = listOf("state.items", "state.items.name"),
            pathTypes = listOf(
                SourcePathType("state.items", SourcePathType.ARRAY, arrayDepth = 0),
                SourcePathType("state.items.name", SourcePathType.SCALAR, "string", arrayDepth = 1),
            ),
            extraCols = listOf(SourceColumn("id", "String")),
        ).apply {
            if (tightenElement) {
                onSourcing(WowEnrichmentLost(emptyList()))
                onSourcing(
                    WowEnrichmentRefused(
                        reasons = listOf("untrusted"),
                        tightened = listOf(FieldSensitivity("state.items.name", CONFIDENTIAL)),
                    ),
                )
            }
        }

    private fun undeclaredUnnestRows(): List<Row> {
        val unnestDef = DEFINITION.copy(
            unnests = listOf(DatasetUnnest("item", "m.state.items")),
            columns = DEFINITION.columns.filter { it.name != "member_phone" } +
                DatasetColumn("item_name", from = "item.name"),
            identity = null,
        )
        val unchangedLostUnnest = undeclaredUnnestMembers(tightenElement = false).apply {
            onSourcing(WowEnrichmentLost(emptyList()))
        }
        return listOf(
            Row(
                "undeclared unnest element path tightened after WowEnrichmentLost",
                false,
                unnestDef,
                before = mapOf(MEMBERS_ID to undeclaredUnnestMembers(tightenElement = false)),
                now = mapOf(MEMBERS_ID to undeclaredUnnestMembers(tightenElement = true)),
            ),
            Row(
                "undeclared unnest element path with unchanged marks keeps serving",
                true,
                unnestDef,
                before = mapOf(MEMBERS_ID to undeclaredUnnestMembers(tightenElement = false)),
                now = mapOf(MEMBERS_ID to unchangedLostUnnest),
            ),
        )
    }

    private val rollupMetricFromDef = DatasetDefinition(
        sources = listOf(DatasetSource("o", ORDERS_ID)),
        subject = "o",
        rollups = listOf(
            DatasetRollup(
                "w",
                MEMBERS_ID,
                groupBy = listOf(
                    DatasetRollupKey("tenant_id", "w.tenant_id"),
                    DatasetRollupKey("id", "w.id"),
                ),
                metrics = listOf(
                    DatasetRollupMetric("last_phone", DatasetRollupFunction.MAX, from = "w.state.customer.phone"),
                ),
            ),
        ),
        joins = listOf(
            DatasetJoin(
                "w",
                on = listOf(
                    DatasetJoinKey("o.tenant", "w.tenant_id"),
                    DatasetJoinKey("o.member_id", "w.id"),
                ),
            ),
        ),
        columns = listOf(
            DatasetColumn("order_id", from = "o.member_id"),
            DatasetColumn("last_phone", from = "w.last_phone"),
        ),
    )

    private fun undeclaredRollupFromRows(): List<Row> {
        val rollupGroupByFromDef = rollupMetricFromDef.copy(
            rollups = listOf(
                DatasetRollup(
                    "w",
                    MEMBERS_ID,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "w.tenant_id"),
                        DatasetRollupKey("id", "w.id"),
                        DatasetRollupKey("phone_key", "w.state.customer.phone"),
                    ),
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                ),
            ),
            columns = listOf(DatasetColumn("order_id", from = "o.member_id"), DatasetColumn("cnt", from = "w.cnt")),
            identity = null,
        )
        val unchangedLostMembers = DatasetFixtures.members().apply { onSourcing(WowEnrichmentLost(emptyList())) }
        return listOf(
            Row(
                "undeclared rollup metric from path tightened after WowEnrichmentLost",
                false,
                rollupMetricFromDef,
                now = mapOf(MEMBERS_ID to undeclaredTightenedMembers(viaRefused = true)),
            ),
            Row(
                "undeclared rollup groupBy from path tightened after WowEnrichmentLost",
                false,
                rollupGroupByFromDef,
                now = mapOf(MEMBERS_ID to undeclaredTightenedMembers(viaRefused = true)),
            ),
            Row(
                "undeclared rollup metric from path with unchanged marks keeps serving",
                true,
                rollupMetricFromDef,
                now = mapOf(MEMBERS_ID to unchangedLostMembers),
            ),
        )
    }

    @Test
    fun `incomplete rollup output used as chained left join key records the chained join approval`() {
        val def = DatasetDefinition(
            sources = listOf(DatasetSource("o", ORDERS_ID), DatasetSource("r", REGIONS_ID)),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    "w",
                    MEMBERS_ID,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "w.tenant_id"),
                        DatasetRollupKey("customer_id", "w.customer_id"),
                    ),
                    metrics = listOf(DatasetRollupMetric("total", DatasetRollupFunction.SUM, "w.state.amount")),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    "w",
                    on = listOf(
                        DatasetJoinKey("o.tenant", "w.tenant_id"),
                        DatasetJoinKey("o.member_id", "w.customer_id"),
                    ),
                ),
                DatasetJoin("r", on = listOf(DatasetJoinKey("w.customer_id", "r.code"))),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.member_id"),
                DatasetColumn("total", from = "w.total"),
            ),
        )
        val compiled = DatasetCompiler.compile(
            def,
            SOURCES + (MEMBERS_ID to incompleteRollupMembers(markCustomer = true)),
            "shop",
            "orders",
            1,
        ) as DatasetCompilation.Invalid
        compiled.protection.approvals.assert().contains(
            DatasetApproval.SensitiveRead(
                DatasetReadUse.JOIN_KEY,
                "r",
                values = listOf(DatasetSensitiveValue("w.customer_id", SensitivityLevel.CONFIDENTIAL)),
            ),
        )
    }

    @TestFactory
    fun `partial recompilation tracks undeclared paths, incomplete rollups, and bound left tenant scope`() =
        (
            undeclaredPathRows() +
                undeclaredUnnestRows() +
                undeclaredRollupFromRows() +
                incompleteRollupRows() +
                tenantLeftRows()
            ).map { row ->
            dynamicTest(row.name) { verifyPartialServingRow(row) }
        }
}
