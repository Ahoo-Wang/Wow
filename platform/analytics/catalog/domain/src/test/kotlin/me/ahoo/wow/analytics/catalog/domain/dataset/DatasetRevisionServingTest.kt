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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetChannelPromoted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetMetricKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRevisionCleared
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitivity
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode.REFERENCE_ONLY
import me.ahoo.wow.analytics.catalog.api.dataset.PromoteDatasetChannel
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RollbackDataset
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceTableChanged
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentLost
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
 * that version protects no less than its definition would today and its source columns have the types they had: what a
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
        val now: Map<String, SourceState?>,
    )

    private fun orders(
        amount: SensitivityLevel? = null,
        member: SensitivityLevel? = null,
        tenant: String = "tenant",
        reviewed: Boolean = true,
        document: SensitivityLevel? = null,
        amounts: String = "Decimal(18, 2)",
        columns: (String) -> Boolean = { true },
    ): SourceState = DatasetFixtures.analyst(
        "orders",
        (ORDERS.columns + SourceColumn("document", "String")).filter { columns(it.name) }
            .map { if (it.name == "amount") it.copy(type = amounts) else it },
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
        onSourcing(SourceTableChanged(tableUuid, tableEngine, native, tableReadMode = tableReadMode))
    }

    /** The members, their schema declaring no value inside their state any more. */
    private fun undeclaredMembers(): SourceState =
        DatasetFixtures.members().apply { onSourcing(WowEnrichmentLost(emptyList())) }

    private val exact = mapOf(ORDERS_ID to orders(amounts = WIDE))
    private val floating = mapOf(ORDERS_ID to orders(amounts = "Float64"))
    private val nullable = mapOf(ORDERS_ID to orders(amounts = "Nullable(Decimal(18, 2))"))
    private val labelled = DEFINITION.copy(
        columns = DEFINITION.columns + DatasetColumn("label", expression = "upper(r.name)"),
    )
    private val measured = DEFINITION.copy(
        metrics = listOf(DatasetMetric("total", DatasetMetricKind.SUM, field = "amount")),
    )

    private val nested = DEFINITION.copy(
        unnests = listOf(DatasetUnnest("line", "o.document.lines"), DatasetUnnest("tag", "line.tags")),
        identity = null,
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
        identity = null,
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
        identity = null,
    )

    /** Sums a conditional expression inside a REFERENCE_ONLY rollup while one input vanishes and another is marked. */
    private val rollupExpr = DEFINITION.copy(
        rollups = listOf(
            DatasetRollup(
                "w",
                ORDERS_ID,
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
        joins = DEFINITION.joins + DatasetJoin(
            "w",
            on = listOf(DatasetJoinKey("o.tenant", "w.tenant")),
            accessMode = REFERENCE_ONLY,
        ),
    )

    /** Filters inside a REFERENCE_ONLY rollup while one input vanishes and another is marked. */
    private val rollupFiltered = DEFINITION.copy(
        rollups = listOf(
            DatasetRollup(
                "w",
                ORDERS_ID,
                groupBy = listOf(DatasetRollupKey("tenant", "w.tenant")),
                metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                filters = listOf("w.amount > 0 AND w.document = 'a'"),
            ),
        ),
        joins = DEFINITION.joins + DatasetJoin(
            "w",
            on = listOf(DatasetJoinKey("o.tenant", "w.tenant")),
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
            "an exempt rollup's metric expression input marked while another input is gone",
            false,
            rollupExpr,
            before = mapOf(ORDERS_ID to orders()),
            now = mapOf(ORDERS_ID to orders(document = DISPLAY) { it != "amount" }),
        ),
        Row(
            "an exempt rollup's filter input marked while another input is gone",
            false,
            rollupFiltered,
            before = mapOf(ORDERS_ID to orders()),
            now = mapOf(ORDERS_ID to orders(document = DISPLAY) { it != "amount" }),
        ),
        Row(
            "an exempt rollup's summed column marked while turning non-numeric",
            false,
            documented,
            before = mapOf(ORDERS_ID to orders()),
            now = mapOf(ORDERS_ID to orders(amount = DISPLAY, amounts = "String")),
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
        Row("a column of another type, marked as before", false, now = mapOf(MEMBERS_ID to nativeMembers())),
        Row("a filtered number of another type", false, filtered, mapOf(ORDERS_ID to orders()), now = floating),
        Row("a number that may be null now", false, now = nullable),
        Row(
            "a number of another type, another source under review",
            false,
            before = floating,
            now = exact + (REGIONS_ID to regions(reviewed = false)),
        ),
        Row(
            "a number of another type, a value its source no longer declares beside it",
            false,
            before = exact,
            now = floating + (MEMBERS_ID to undeclaredMembers()),
        ),
        Row("a value its source no longer declares", true, now = mapOf(MEMBERS_ID to undeclaredMembers())),
        Row(
            "a shown value unmarked since",
            true,
            before = mapOf(ORDERS_ID to orders(CONFIDENTIAL)),
            retyped = true,
            now = mapOf(ORDERS_ID to orders()),
        ),
    )

    @TestFactory
    fun `recompiling after a sensitivity lowering covered by prior approval should publish a new version`() =
        listOf(
            "a value shown in clear, marked lower since" to shown,
            "a computed value marked lower since" to labelled,
        ).map { (name, definition) ->
            dynamicTest(name) {
                val catalog = (SOURCES + (REGIONS_ID to regions(CONFIDENTIAL))).toMutableMap<String, SourceState?>()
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
                    givenCommands(DraftDataset("shop", "orders", definition), PublishDataset)
                    whenCommand(ApproveDatasetPublication, expectedVersion = 2) {
                        expectEventTypes(DatasetPublished::class)
                    }
                    catalog[REGIONS_ID] = regions(DISPLAY)
                    whenCommand(RecompileDataset) {
                        expectEventTypes(DatasetPublished::class)
                        expectState { serving()!!.version.assert().isEqualTo(2) }
                    }
                }
            }
        }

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
            givenCommands(DraftDataset("shop", "orders", row.definition), PublishDataset)
            if (warehouse.created.isEmpty()) {
                whenCommand(ApproveDatasetPublication, expectedVersion = 2) {
                    expectEventTypes(DatasetPublished::class)
                }
            }
            catalog += row.now
            if (row.retyped) warehouse.described = emptyList()
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    stillServing.assert().describedAs("$problems").isEqualTo(row.serves)
                    (serving() != null).assert().isEqualTo(row.serves)
                }
            }
        }
    }

    /** Which of them the former view reads wrong is not guessed: ClickHouse casts most without an error (#10400). */
    @TestFactory
    fun `a source column of another type should end the serving until its type is back or the dataset is published`() =
        listOf("Float64" to WIDE, WIDE to "Float64", "Int64" to "Nullable(Int64)", "Decimal(9, 2)" to "Decimal(9, 4)")
            .map { (was, now) -> dynamicTest("$was to $now") { retyped(was, now) } }

    private fun retyped(was: String, now: String) {
        val catalog = SOURCES.toMutableMap<String, SourceState?>()
        fun becomes(type: String) = catalog.put(ORDERS_ID, orders(amounts = type))
        val problem = "The source column $ORDERS_ID/amount was $was when version 1 was published and is $now now."
        becomes(was)
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { catalog[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
            ),
            id = "shop.orders",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(DraftDataset("shop", "orders", DEFINITION), PublishDataset)
            whenCommand(PublishDataset) { expectUnchanged() }
            becomes(now)
            // The view's own columns are the same: only what it reads is of another type.
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    problems.first().assert().isEqualTo("$problem $PUBLISH_AGAIN")
                    serving().assert().isNull()
                }
            }
            whenCommand(RecompileDataset) { expectUnchanged() }
            becomes(was)
            whenCommand(RecompileDataset) {
                expectEvents(DatasetRevisionCleared(1))
                expectState { serving()!!.version.assert().isEqualTo(1) }
            }
            becomes(now)
            whenCommand(PublishDataset) {
                expectEventTypes(DatasetPublished::class)
                expectState { serving()!!.version.assert().isEqualTo(2) }
            }
            whenCommand(RecompileDataset) { expectUnchanged() }
            // Published again already, and the first version is refused all the same: what it says to do is what works.
            whenCommand(PromoteDatasetChannel("canary", 1)) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) {
                    message.assert().contains("$problem Switch the dataset back to it").doesNotContain(PUBLISH_AGAIN)
                }
            }
            whenCommand(RollbackDataset(1)) {
                expectEventTypes(DatasetPublished::class)
                expectState { serving()!!.version.assert().isEqualTo(3) }
            }
            whenCommand(PromoteDatasetChannel("canary", 3)) {
                expectEventTypes(DatasetChannelPromoted::class, DatasetChannelPromoted::class)
            }
        }
    }

    private companion object {
        const val WIDE = "Decimal(76, 38)"
    }
}
