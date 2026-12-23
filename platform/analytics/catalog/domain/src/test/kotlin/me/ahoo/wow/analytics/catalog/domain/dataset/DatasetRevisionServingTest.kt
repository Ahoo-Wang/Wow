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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetricKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRolledBack
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode.REFERENCE_ONLY
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RollbackDataset
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.DEFINITION
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.MEMBERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.ORDERS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.REGIONS_ID
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures.SOURCES
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.query.annotation.SensitivityLevel.CONFIDENTIAL
import me.ahoo.wow.api.query.annotation.SensitivityLevel.DISPLAY
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.time.Duration.Companion.days

/**
 * A dataset that needs revision goes on serving its published version, whose view holds in every row here, only while
 * that version protects no less than its definition would today and gives the numbers and times its sources hold: what a
 * source protects more now, or reads or scopes otherwise, or holds in another type, ends it at once, and a source gone or
 * under review, or a value protected less, does not.
 */
class DatasetRevisionServingTest {
    private class Row(
        val name: String,
        val serves: Boolean,
        val definition: DatasetDefinition = DEFINITION,
        val before: Map<String, SourceState?> = emptyMap(),
        /** Whether the recompiled view would give other columns. */
        val retyped: Boolean = false,
        /** The type the published view has for the amount, shown or computed, when the row is about it. */
        val given: String? = null,
        /** The type the published view's own text gives the amount today. */
        val gives: String? = given,
        /** Whether the warehouse refuses the published view's text today. */
        val refused: Boolean = false,
        /** What the problems say among others. */
        val says: String = "",
        val now: Map<String, SourceState?> = emptyMap(),
    )

    private fun orders(
        amount: SensitivityLevel? = null,
        member: SensitivityLevel? = null,
        tenant: String = "tenant",
        reviewed: Boolean = true,
        document: SensitivityLevel? = null,
        amountType: String = "Decimal(18, 2)",
        columns: (String) -> Boolean = { true },
    ): SourceState = DatasetFixtures.analyst(
        "orders",
        (ORDERS.columns + HELD).filter { columns(it.name) }
            .map { if (it.name == "amount") it.copy(type = amountType) else it },
        tenant = tenant,
        owner = "owner",
        sensitivity = listOf(
            FieldSensitivity("tenant"),
            FieldSensitivity("owner"),
            DatasetFixtures.ORDER_PHONE,
            FieldSensitivity("member_id", member),
            FieldSensitivity("region"),
            FieldSensitivity("amount", amount),
            FieldSensitivity("document", document),
        ),
        reviewed = reviewed,
    )

    private fun regions(
        name: SensitivityLevel? = null,
        code: SensitivityLevel? = null,
        tenant: String? = null,
        reviewed: Boolean = true,
    ) =
        DatasetFixtures.analyst(
            "regions",
            REGIONS.columns,
            tenant = tenant,
            sensitivity = listOf(FieldSensitivity("code", code), FieldSensitivity("name", name)),
            tenantless = tenant == null,
            reviewed = reviewed,
        )

    /** The members, their state a native JSON column now: its values are read by another expression, marked as before. */
    private fun nativeMembers(): SourceState = DatasetFixtures.members().apply {
        val native = columns.map { if (it.name == "state") it.copy(type = "JSON") else it }
        onSourcing(SourceTableChanged(tableUuid, tableEngine, native))
    }

    private val labelled = DEFINITION.copy(
        columns = DEFINITION.columns + DatasetColumn("label", expression = "upper(r.name)"),
    )

    /** Reads the amount in its columns alone: the one that shows it, and those [computed] from it. */
    private fun amounts(vararg computed: String, shown: Boolean = false) = DEFINITION.copy(
        columns = DEFINITION.columns.filter { shown || it.name != "amount" } +
            computed.map { DatasetColumn("computed", expression = it) },
        filters = emptyList(),
    )
    private val doubles = mapOf(ORDERS_ID to orders(amountType = "Float64"))
    private val decimals = mapOf(ORDERS_ID to orders(amountType = WIDE))
    private val unreviewed = mapOf(REGIONS_ID to regions(reviewed = false))
    private val measured = DEFINITION.copy(
        metrics = listOf(DatasetMetric("total", DatasetMetricKind.SUM, field = "amount")),
    )

    private val nested = DEFINITION.copy(
        unnests = listOf(DatasetUnnest("line", "o.document.lines"), DatasetUnnest("tag", "line.tags")),
    )

    /** Reads the amount in a filter alone, beside a value whose name holds the text of an approved one. */
    private val filtered = DEFINITION.copy(
        columns = DEFINITION.columns.filter { it.name != "amount" },
        filters = listOf("o.document.`x (DISPLAY), o.amount` = '1' or o.amount > 1"),
    )
    private val shown = DEFINITION.copy(
        columns = DEFINITION.columns.map {
            if (it.name == "region") {
                it.copy(
                    sensitivity = DatasetSensitivity()
                )
            } else {
                it
            }
        },
    )

    private fun grouped(mode: JoinAccessMode?) = DEFINITION.copy(
        rollups = listOf(
            DatasetRollup(
                "w",
                REGIONS_ID,
                groupBy = listOf(DatasetRollupKey("code", "w.code"), DatasetRollupKey("name", "w.name")),
                metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
            ),
        ),
        joins = DEFINITION.joins +
            DatasetJoin("w", on = listOf(DatasetJoinKey("o.region", "w.code")), accessMode = mode),
        columns = DEFINITION.columns.filter { it.name != "region" },
    )

    /** Reads the regions without the policy of their rows, and shows one of their values. */
    private val exempt = DEFINITION.copy(
        joins = DEFINITION.joins.map { if (it.alias == "r") it.copy(accessMode = REFERENCE_ONLY) else it },
    )

    /** Sums the amounts by a document, and by a member under the name of another column, the phone, which is marked. */
    private val documented = DEFINITION.copy(
        rollups = listOf(
            DatasetRollup(
                "w",
                ORDERS_ID,
                groupBy = listOf(
                    DatasetRollupKey("tenant", "w.tenant"),
                    DatasetRollupKey("phone", "w.member_id"),
                    DatasetRollupKey("document", "w.document"),
                ),
                metrics = listOf(DatasetRollupMetric("total", DatasetRollupFunction.SUM, "w.amount")),
            ),
        ),
        joins = DEFINITION.joins + DatasetJoin(
            "w",
            on = listOf(DatasetJoinKey("o.tenant", "w.tenant"), DatasetJoinKey("o.member_id", "w.phone")),
            accessMode = REFERENCE_ONLY,
        ),
    )
    private val mixed = DatasetColumn("mixed", expression = "concat(o.region, r.name)")
    private val marked = mapOf(ORDERS_ID to orders(reviewed = false), REGIONS_ID to regions(DISPLAY))

    private val rows = listOf(
        Row("a rollup's group key marked since", false, grouped(null), now = mapOf(REGIONS_ID to regions(DISPLAY))),
        Row(
            "an exempt rollup's group key marked, the subject under review",
            false,
            grouped(REFERENCE_ONLY),
            now = marked
        ),
        Row("an exempt source's shown value marked, the subject under review", false, exempt, now = marked),
        Row(
            "an exempt source's value marked, computed with the subject's under review",
            false,
            exempt.copy(columns = DEFINITION.columns.filter { it.name != "region" } + mixed),
            now = marked,
        ),
        Row(
            "an exempt source's value marked, filtered beside the subject's under review",
            false,
            exempt.copy(
                columns = DEFINITION.columns.filter { it.name != "region" },
                filters = listOf("o.region != r.name"),
            ),
            now = marked,
        ),
        Row(
            "an exempt source's join key marked, the subject under review",
            false,
            exempt,
            now = marked + (REGIONS_ID to regions(code = DISPLAY)),
        ),
        Row(
            "an exempt rollup's group key marked, the value it sums gone",
            false,
            documented,
            before = mapOf(ORDERS_ID to orders()),
            now = mapOf(ORDERS_ID to orders(document = DISPLAY) { it != "amount" }),
        ),
        Row(
            "the value an exempt rollup sums gone, its join key named as a marked column",
            true,
            documented,
            before = mapOf(ORDERS_ID to orders()),
            now = mapOf(ORDERS_ID to orders { it != "amount" }),
        ),
        Row(
            "an exempt source's values as before, the subject under review",
            true,
            exempt,
            now = mapOf(ORDERS_ID to orders(reviewed = false)),
        ),
        Row(
            "a value named by another one's name, marked since",
            false,
            filtered,
            before = mapOf(ORDERS_ID to orders(document = DISPLAY)),
            now = mapOf(ORDERS_ID to orders(document = DISPLAY, amount = DISPLAY)),
        ),
        Row(
            "a shared dimension a tenant's now, the subject under review",
            false,
            now = mapOf(ORDERS_ID to orders(reviewed = false), REGIONS_ID to regions(tenant = "name")),
        ),
        Row(
            "the source of a nested unnest gone",
            true,
            nested,
            mapOf(ORDERS_ID to orders()),
            now = mapOf(ORDERS_ID to null)
        ),
        Row(
            "the document of a nested unnest gone",
            true,
            nested,
            before = mapOf(ORDERS_ID to orders()),
            now = mapOf(ORDERS_ID to orders { it != "document" }),
        ),
        Row(
            "a value shown in clear, marked lower since",
            true,
            shown,
            before = mapOf(REGIONS_ID to regions(CONFIDENTIAL)),
            now = mapOf(REGIONS_ID to regions(DISPLAY)),
        ),
        Row("a shown value marked since", false, retyped = true, now = mapOf(ORDERS_ID to orders(CONFIDENTIAL))),
        Row("a computed value marked since", false, labelled, now = mapOf(REGIONS_ID to regions(DISPLAY))),
        Row(
            "a computed value marked higher since",
            false,
            labelled,
            before = mapOf(REGIONS_ID to regions(DISPLAY)),
            now = mapOf(REGIONS_ID to regions(CONFIDENTIAL)),
        ),
        Row("the identity marked since", false, now = mapOf(ORDERS_ID to orders(member = DISPLAY))),
        Row("a measured value marked since", false, measured, now = mapOf(ORDERS_ID to orders(CONFIDENTIAL))),
        Row("a shared dimension a tenant's now", false, now = mapOf(REGIONS_ID to regions(tenant = "code"))),
        Row("rows of another tenant column", false, retyped = true, now = mapOf(ORDERS_ID to orders(tenant = "owner"))),
        Row(
            "the identity marked while another source is gone",
            false,
            now = mapOf(ORDERS_ID to orders(member = DISPLAY), REGIONS_ID to null),
        ),
        Row("a source gone", true, labelled, now = mapOf(REGIONS_ID to null)),
        Row("a source under review", true, labelled, now = mapOf(REGIONS_ID to regions(DISPLAY, reviewed = false))),
        Row("the measured source gone", true, measured, now = mapOf(ORDERS_ID to null)),
        Row(
            "a measured value its source no longer has",
            true,
            measured.copy(filters = emptyList()),
            now = mapOf(ORDERS_ID to orders { it != "amount" }),
        ),
        Row(
            "a value read another way, marked as before",
            true,
            retyped = true,
            now = mapOf(MEMBERS_ID to nativeMembers()),
        ),
        Row(
            "a number multiplied, in more digits now",
            false,
            amounts("o.amount * 2"),
            doubles,
            given = "Float64",
            gives = WIDE,
            now = decimals,
        ),
        Row(
            "a number multiplied, in more digits now, another source under review",
            false,
            amounts("o.amount * 2"),
            doubles,
            given = "Float64",
            gives = WIDE,
            now = decimals + unreviewed,
        ),
        Row(
            "a number compared, in more digits now",
            false,
            amounts("o.amount = 0.1"),
            doubles,
            true,
            given = "UInt8",
            now = decimals,
        ),
        Row(
            "a number compared, in more digits now, another source under review",
            false,
            amounts("o.amount = 0.1"),
            doubles,
            given = "UInt8",
            says = "It computes with `o`.`amount`, a decimal of more than 38 digits now.",
            now = decimals + unreviewed,
        ),
        Row(
            "a number compared, in as many digits as before, another source under review",
            true,
            amounts("o.amount = 0.1"),
            decimals,
            given = "UInt8",
            now = decimals + unreviewed,
        ),
        Row(
            "a number chosen on a condition as another one was, in more digits now",
            false,
            amounts("if(o.rate > 1, o.paid, 0) * 2 > 5 or if(o.rate > 1, o.amount, 0) * 2 > 5"),
            doubles,
            true,
            given = "UInt8",
            says = "It computes with if((`o`.`rate` > 1), `o`.`amount`, 0), a decimal of more than 38 digits now.",
            now = decimals,
        ),
        Row(
            "a number chosen, in more digits now",
            false,
            amounts("ifNull(o.amount, 0)"),
            doubles,
            given = "Float64",
            gives = WIDE,
            now = decimals,
        ),
        Row(
            "a number shown, in more digits now",
            false,
            amounts(shown = true),
            doubles,
            given = "Float64",
            gives = WIDE,
            now = decimals,
        ),
        Row("a whole number shown, past 64 bits now", false, given = "Int64", gives = "Nullable(Int256)"),
        Row("a whole number raised, past 64 bits", false, amounts("o.amount + 1"), given = "Int64", gives = "Int256"),
        Row(
            "a whole number shown, a fraction now",
            false,
            given = "Int64",
            gives = "Float64",
            says = "The field amount is Float64 now, and the view gives it as Int64.",
        ),
        Row("a number shown, of more fraction digits now", false, given = "Decimal(18, 2)", gives = "Decimal(18, 4)"),
        Row("a number shown, of fewer fraction digits now", false, given = WIDE, gives = "Decimal(76, 2)"),
        Row("numbers in an array, fractions now", false, given = "Array(Int64)", gives = "Array(Float64)"),
        Row("a time shown, to the millisecond now", false, given = "DateTime('UTC')", gives = "DateTime64(3, 'UTC')"),
        Row(
            "a time shown, of another zone now",
            true,
            given = "DateTime('UTC')",
            gives = "DateTime('Asia/Tokyo')",
            now = mapOf(MEMBERS_ID to nativeMembers()),
        ),
        Row(
            "a number shown, that may be null now",
            true,
            given = "Float64",
            gives = "Nullable(Float64)",
            now = mapOf(MEMBERS_ID to nativeMembers()),
        ),
        Row(
            "a number read as text, in more digits now",
            true,
            amounts("toString(o.amount)"),
            doubles,
            true,
            given = "String",
            now = decimals + (MEMBERS_ID to nativeMembers()),
        ),
        Row(
            "a number in as many digits as before, computed with and shown",
            true,
            amounts("o.amount * 2", shown = true),
            decimals,
            true,
            given = WIDE,
            now = decimals + (MEMBERS_ID to nativeMembers()),
        ),
        Row(
            "a whole number a call gives in place of a decimal",
            true,
            amounts("ifNull(0, o.amount)"),
            decimals,
            true,
            given = "UInt8",
            now = decimals + (MEMBERS_ID to nativeMembers()),
        ),
        Row("a text the warehouse refuses now", false, refused = true, says = "The warehouse cannot describe"),
        Row(
            "a shown value unmarked since",
            true,
            before = mapOf(ORDERS_ID to orders(CONFIDENTIAL)),
            retyped = true,
            now = mapOf(ORDERS_ID to orders()),
        ),
        Row(
            "a computed value marked lower since",
            true,
            labelled,
            before = mapOf(REGIONS_ID to regions(CONFIDENTIAL)),
            now = mapOf(REGIONS_ID to regions(DISPLAY)),
        ),
    )

    @TestFactory
    fun `a dataset that needs revision should serve what protects no less than its definition would today`() =
        rows.map { row -> dynamicTest(row.name) { verify(row) } }

    private fun verify(row: Row) {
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
            row.given?.let { warehouse.columns = typed(it) }
            givenCommands(DraftDataset("shop", "orders", row.definition), PublishDataset)
            if (warehouse.created.isEmpty()) givenCommands(ApproveDatasetPublication)
            catalog += row.now
            val other = if (row.retyped) listOf(SourceColumn("other", "String")) else emptyList()
            warehouse.described = if (row.refused) null else row.gives?.let(::typed) ?: warehouse.columns
            warehouse.described = warehouse.described?.plus(other)
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    stillServing.assert().describedAs("$problems").isEqualTo(row.serves)
                    (serving() != null).assert().isEqualTo(row.serves)
                    problems.joinToString(" ").assert().contains(row.says)
                }
            }
        }
    }

    /** The amount's columns, shown and computed, of [type]. */
    private fun typed(type: String) = listOf("amount", "computed").map { SourceColumn(it, type) }

    /** ClickHouse casts what the view's text gives to the type the view has, 2.75 to 2, without an error (#10400). */
    @TestFactory
    fun `a number the view gives in another type than today should be published again, by a rollback too`() = listOf(
        Row("in more digits", false, amounts(shown = true), doubles, given = "Float64", gives = WIDE, now = decimals),
        Row("past 64 bits", false, amounts("o.amount + 1"), given = "Int64", gives = "Int256"),
        Row("a fraction", false, given = "Int64", gives = "Float64"),
    ).map { row -> dynamicTest(row.name) { republished(row) } }

    private fun republished(row: Row) {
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
            warehouse.columns = typed(row.given!!)
            givenCommands(DraftDataset("shop", "orders", row.definition), PublishDataset)
            // The definition compiles to the same text: only what the text gives is another now.
            catalog += row.now
            warehouse.columns = typed(row.gives!!)
            warehouse.described = warehouse.columns
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublished::class)
                expectState { current.assert().isEqualTo(2) }
            }
            whenCommand(PublishDataset) { expectUnchanged() }
            whenCommand(RollbackDataset(1)) {
                expectEventTypes(DatasetPublished::class)
                expectState { current.assert().isEqualTo(3) }
            }
            whenCommand(RollbackDataset(2)) { expectEventTypes(DatasetRolledBack::class) }
        }
    }

    private companion object {
        const val WIDE = "Decimal(76, 38)"

        /** What [orders] holds beside the columns of [ORDERS]. */
        val HELD =
            listOf(SourceColumn("document", "String"), SourceColumn("rate", WIDE), SourceColumn("paid", WIDE))
    }
}
