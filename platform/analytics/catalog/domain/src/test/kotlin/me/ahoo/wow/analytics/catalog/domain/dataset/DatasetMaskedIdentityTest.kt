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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetStatus
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.api.dataset.ReviseDataset
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import kotlin.time.Duration.Companion.days

/**
 * Contract tests for masked identity refusal (#11243): LEFT-joined governed sources/rollups under `MASK_COLUMNS`
 * (including unnested and pre-unnested elements), lifecycle rejections, absent-source precedence, pre-rule
 * recompilation, and exact rollup join guard wording for INNER, LEFT, and masked LEFT joins.
 */
class DatasetMaskedIdentityTest {
    private val ordersId = DatasetFixtures.id("shop__order__state")
    private val paymentsId = DatasetFixtures.id("pay__payment__state")
    private val plainPaymentsId = DatasetFixtures.id("pay__plain_payment__state")

    private fun wowSource(table: String, context: String, aggregate: String, governed: Boolean): SourceState {
        val base = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("order_id", "String"),
            SourceColumn("region", "String"),
            SourceColumn("amount", "Int64"),
            SourceColumn("state", "String"),
        )
        val accessCols = if (governed) {
            listOf(SourceColumn("access", "String"), SourceColumn("access_region", "Nullable(String)"))
        } else {
            emptyList()
        }
        val paths = listOf(
            SourcePathType("state.items", SourcePathType.ARRAY, arrayDepth = 0),
            SourcePathType("state.items.code", SourcePathType.SCALAR, "string", arrayDepth = 1),
        )
        return SourceState().apply {
            onSourcing(
                WowEnrichmentAdopted(
                    connection = FakeCatalog.CONNECTION,
                    engine = "clickhouse",
                    database = FakeCatalog.DATABASE,
                    table = table,
                    tableUuid = "uuid-$table",
                    tableEngine = "ReplacingMergeTree",
                    columns = base + accessCols,
                    enrichment = WowEnrichment(
                        service = "$context-service",
                        context = context,
                        aggregate = aggregate,
                        role = "state",
                        ownership = "TENANT",
                        fingerprint = "fp-$table",
                        writer = "wow_sink",
                        writtenAt = "2026-12-15 00:00:00.000",
                        access = if (governed) "policy" else "default",
                        accessAttributes = if (governed) {
                            listOf(SourceAccessAttribute("region", "string"))
                        } else {
                            emptyList()
                        },
                        accessPolicyMode = if (governed) "declarative" else "",
                        accessPolicyDigest = if (governed) "d1" else "",
                        accessPolicyRule = if (governed) """{"kind":"allow"}""" else "",
                    ),
                    tenantColumn = "tenant_id",
                    declaredPaths = paths.map { it.path },
                    describedColumns = base + accessCols,
                    pathTypes = paths,
                    tableReadMode = TableReadMode.FINAL,
                ),
            )
        }
    }

    private fun catalog(): Map<String, SourceState> = mapOf(
        ordersId to wowSource("shop__order__state", "shop", "order", governed = false),
        paymentsId to wowSource("pay__payment__state", "pay", "payment", governed = true),
        // An analyst's table of no owner or space: joined, it is held to no access of its own.
        plainPaymentsId to DatasetFixtures.analyst(
            "pay__plain_payment__state",
            listOf(
                SourceColumn("tenant_id", "String"),
                SourceColumn("order_id", "String"),
                SourceColumn("region", "String"),
                SourceColumn("amount", "Int64"),
            ),
            tenant = "tenant_id",
        ),
    )

    private fun joinDefinition(
        paymentSourceId: String = paymentsId,
        kind: DatasetJoinKind = DatasetJoinKind.LEFT,
        accessMode: JoinAccessMode? = null,
        rollup: Boolean = false,
        preUnnest: Boolean = false,
        postUnnest: Boolean = false,
        identityColumn: DatasetColumn = DatasetColumn("row_id", from = "pay.region"),
    ): DatasetDefinition {
        val sources = buildList {
            add(DatasetSource("o", ordersId))
            if (!rollup) add(DatasetSource("pay", paymentSourceId))
        }
        val rollups = if (rollup) {
            listOf(
                DatasetRollup(
                    alias = "pay",
                    sourceId = paymentSourceId,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "pay.tenant_id"),
                        DatasetRollupKey("order_id", "pay.order_id"),
                        DatasetRollupKey("region", "pay.region"),
                    ),
                    metrics = listOf(DatasetRollupMetric("paid", DatasetRollupFunction.SUM, "pay.amount")),
                ),
            )
        } else {
            emptyList()
        }
        val unnests = if (preUnnest || postUnnest) listOf(DatasetUnnest("pi", "pay.state.items")) else emptyList()
        val joinKeys = buildList {
            add(DatasetJoinKey("o.tenant_id", "pay.tenant_id"))
            add(DatasetJoinKey("o.aggregate_id", if (preUnnest) "pi.code" else "pay.order_id"))
        }
        return DatasetDefinition(
            sources = sources,
            subject = "o",
            rollups = rollups,
            unnests = unnests,
            joins = listOf(DatasetJoin("pay", on = joinKeys, kind = kind, accessMode = accessMode)),
            columns = listOf(DatasetColumn("order_id", from = "o.aggregate_id"), identityColumn),
            identity = identityColumn.name,
        )
    }

    private val expectedMaskedMessage =
        "The identity column row_id reads [pay], whose columns a LEFT join masks from callers its access policy " +
            "denies: masked, the key is null, and pages repeat or miss rows. Join it as INNER, or with accessMode " +
            "RESTRICT and a key that is never null (ifNull), or drop identity."

    private fun refusedMaskedCases(): List<Pair<String, DatasetDefinition>> = listOf(
        "direct pay.region, LEFT default MASK_COLUMNS" to joinDefinition(),
        "direct pay.region, LEFT explicit MASK_COLUMNS" to joinDefinition(accessMode = JoinAccessMode.MASK_COLUMNS),
        "concat with pay.region, LEFT default" to joinDefinition(
            identityColumn = DatasetColumn("row_id", expression = "concat(o.aggregate_id, '/', pay.region)"),
        ),
        "ifNull over pay.region, LEFT default" to joinDefinition(
            identityColumn = DatasetColumn("row_id", expression = "ifNull(pay.region, '')"),
        ),
        "rollup pay.region, LEFT default" to joinDefinition(
            rollup = true,
            identityColumn = DatasetColumn(
                "row_id",
                expression = "concat(o.aggregate_id, '/', ifNull(pay.region, ''))",
            ),
        ),
        "unnested element from masked LEFT source" to joinDefinition(
            postUnnest = true,
            identityColumn = DatasetColumn("row_id", from = "pi.code"),
        ),
        "pre-unnested element from masked LEFT source" to joinDefinition(
            preUnnest = true,
            identityColumn = DatasetColumn("row_id", from = "pi.code"),
        ),
    )

    private fun allowedIdentityCases(): List<Pair<String, DatasetDefinition>> = listOf(
        "LEFT RESTRICT with ifNull (guard)" to joinDefinition(
            accessMode = JoinAccessMode.RESTRICT,
            identityColumn = DatasetColumn("row_id", expression = "ifNull(pay.region, '')"),
        ),
        "LEFT REFERENCE_ONLY (guard)" to joinDefinition(
            accessMode = JoinAccessMode.REFERENCE_ONLY,
            identityColumn = DatasetColumn("row_id", expression = "ifNull(pay.region, '')"),
        ),
        "LEFT ungoverned source (guard)" to joinDefinition(
            paymentSourceId = plainPaymentsId,
            identityColumn = DatasetColumn("row_id", expression = "ifNull(pay.region, '')"),
        ),
        "INNER governed source (guard)" to joinDefinition(
            kind = DatasetJoinKind.INNER,
            identityColumn = DatasetColumn("row_id", from = "pay.region"),
        ),
        "subject-only identity beside masked LEFT join (guard)" to joinDefinition(
            identityColumn = DatasetColumn("row_id", from = "o.region"),
        ),
    )

    @TestFactory
    fun `masked identity matrix refuses masked LEFT joins and allows RESTRICT, REFERENCE_ONLY, ungoverned, INNER, and subject-only`() =
        buildList {
            refusedMaskedCases().forEach { (label, def) -> add(Triple(label, def, false)) }
            allowedIdentityCases().forEach { (label, def) -> add(Triple(label, def, true)) }
        }.map { (label, def, allowed) ->
            dynamicTest(label) {
                val result = DatasetBinder.bind(def, catalog())
                if (allowed) {
                    (result is DatasetBinder.Result.Bound).assert().describedAs(label).isTrue()
                    if (def.joins.single().accessMode == JoinAccessMode.REFERENCE_ONLY) {
                        (result as DatasetBinder.Result.Bound).dataset.approvals
                            .any { it is DatasetApproval.PolicyExempted }
                            .assert().isTrue()
                    }
                } else {
                    val invalid = result as DatasetBinder.Result.Invalid
                    invalid.absent.assert().describedAs(label).isFalse()
                    invalid.problems.assert().describedAs(label).containsExactly(expectedMaskedMessage)
                }
            }
        }

    @Test
    fun `draft, revise, and publish of a masked identity are rejected with DEFINITION_INVALID`() {
        val badDef = joinDefinition()
        val goodDef = joinDefinition(identityColumn = DatasetColumn("row_id", from = "o.region"))
        val sources = catalog()
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { sources[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
            ),
            id = "shop.masked_id",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            whenCommand(DraftDataset("shop", "masked_id", badDef)) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) {
                    message.assert().contains(expectedMaskedMessage)
                }
            }
            givenCommands(DraftDataset("shop", "masked_id", goodDef))
            whenCommand(ReviseDataset(badDef)) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) {
                    message.assert().contains(expectedMaskedMessage)
                }
            }
        }
        // Pre-existing draft with a masked identity is refused on PublishDataset too.
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { sources[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
            ),
            id = "shop.masked_publish",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            given(DatasetDrafted("shop", "masked_publish", badDef, listOf(ordersId, paymentsId)))
            whenCommand(PublishDataset) {
                expectRejected(DatasetRejections.DEFINITION_INVALID) {
                    message.assert().contains(expectedMaskedMessage)
                }
            }
        }
    }

    @Test
    fun `masked identity with subject absent sets absent false while masked source absent sets absent true`() {
        val exprDef = joinDefinition(
            identityColumn = DatasetColumn("row_id", expression = "concat(o.aggregate_id, '/', pay.region)"),
        )
        val subjectAbsent = DatasetBinder.bind(
            exprDef,
            mapOf(ordersId to null, paymentsId to catalog().getValue(paymentsId)),
        ) as DatasetBinder.Result.Invalid
        subjectAbsent.absent.assert().isFalse()
        subjectAbsent.problems.any { expectedMaskedMessage == it }.assert().isTrue()

        val directDef = joinDefinition()
        val directSubjectAbsent = DatasetBinder.bind(
            directDef,
            mapOf(ordersId to null, paymentsId to catalog().getValue(paymentsId)),
        ) as DatasetBinder.Result.Invalid
        directSubjectAbsent.absent.assert().isFalse()
        directSubjectAbsent.problems.any { expectedMaskedMessage == it }.assert().isTrue()

        val maskedAbsent = DatasetBinder.bind(
            exprDef,
            mapOf(ordersId to catalog().getValue(ordersId), paymentsId to null),
        ) as DatasetBinder.Result.Invalid
        maskedAbsent.absent.assert().isTrue()
        maskedAbsent.problems.none { "masks from callers" in it }.assert().isTrue()
    }

    @Test
    fun `recompiling a pre-rule masked identity version stops serving and is idempotent on second recompile`() {
        val badDef = joinDefinition()
        val legacyArtifact = DatasetArtifact(
            context = "shop",
            name = "legacy_masked",
            version = 1,
            database = "bi",
            view = DatasetCompiler.viewOf("shop", "legacy_masked", 1, "SELECT 1"),
            ddl = "CREATE VIEW `bi`.`ds_shop_legacy_masked_v1` AS SELECT 1",
            scope = DatasetScope(tenant = "tenant_id"),
            fields = emptyList(),
            sources = listOf(ordersId, paymentsId),
            identity = "row_id",
            columns = listOf(SourceColumn("tenant_id", "String"), SourceColumn("row_id", "String")),
            sourceColumns = listOf(
                SourceColumn("$ordersId/tenant_id", "String"),
                SourceColumn("$ordersId/aggregate_id", "String"),
                SourceColumn("$paymentsId/tenant_id", "String"),
                SourceColumn("$paymentsId/order_id", "String"),
                SourceColumn("$paymentsId/region", "String"),
            ),
        )
        val sources = catalog()
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { sources[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
            ),
            id = "shop.legacy_masked",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            given(
                DatasetDrafted("shop", "legacy_masked", badDef, listOf(ordersId, paymentsId)),
                DatasetPublished(legacyArtifact, badDef),
            )
            whenCommand(RecompileDataset) {
                expectEvents(DatasetNeedsRevision(listOf(expectedMaskedMessage), serving = false))
                expectState {
                    status.assert().isEqualTo(DatasetStatus.NEEDS_REVISION)
                    stillServing.assert().isFalse()
                    serving().assert().isNull()
                }
            }
            whenCommand(RecompileDataset) { expectUnchanged() }
        }
    }

    @Test
    fun `rollup partial join guard emits exact clause for INNER, LEFT, and masked LEFT joins`() {
        fun partialRollupDef(
            sourceId: String,
            kind: DatasetJoinKind,
            accessMode: JoinAccessMode? = null,
        ) = DatasetDefinition(
            sources = listOf(DatasetSource("o", ordersId)),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "pay",
                    sourceId = sourceId,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "pay.tenant_id"),
                        DatasetRollupKey("order_id", "pay.order_id"),
                        DatasetRollupKey("region", "pay.region"),
                    ),
                    metrics = listOf(DatasetRollupMetric("paid", DatasetRollupFunction.SUM, "pay.amount")),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "pay",
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "pay.tenant_id"),
                        DatasetJoinKey("o.aggregate_id", "pay.order_id"),
                    ),
                    kind = kind,
                    accessMode = accessMode,
                ),
            ),
            columns = listOf(
                DatasetColumn("row_id", from = "o.aggregate_id"),
                DatasetColumn("paid", from = "pay.paid"),
            ),
            identity = "row_id",
        )

        val inner = DatasetBinder.bind(partialRollupDef(paymentsId, DatasetJoinKind.INNER), catalog())
            as DatasetBinder.Result.Invalid
        inner.problems.assert().containsExactly(
            "The join of pay leaves out the rollup's groupBy keys [region], which repeats the subject's rows and " +
                "breaks unique identity row_id: join on all groupBy keys, include the omitted keys in row_id, " +
                "remove them from groupBy, or drop identity if finer rows are intended.",
        )

        val leftPlain = DatasetBinder.bind(partialRollupDef(plainPaymentsId, DatasetJoinKind.LEFT), catalog())
            as DatasetBinder.Result.Invalid
        leftPlain.problems.assert().containsExactly(
            "The join of pay leaves out the rollup's groupBy keys [region], which repeats the subject's rows and " +
                "breaks unique identity row_id: join on all groupBy keys, include the omitted keys in row_id as " +
                "values that are never null, such as ifNull(toString(pay.region), ''), remove them from groupBy, or drop " +
                "identity if finer rows are intended.",
        )

        val leftRestrict = DatasetBinder.bind(
            partialRollupDef(paymentsId, DatasetJoinKind.LEFT, JoinAccessMode.RESTRICT),
            catalog(),
        ) as DatasetBinder.Result.Invalid
        leftRestrict.problems.assert().containsExactly(
            "The join of pay leaves out the rollup's groupBy keys [region], which repeats the subject's rows and " +
                "breaks unique identity row_id: join on all groupBy keys, include the omitted keys in row_id as " +
                "values that are never null, such as ifNull(toString(pay.region), ''), remove them from groupBy, or drop " +
                "identity if finer rows are intended.",
        )

        val leftMasked = DatasetBinder.bind(partialRollupDef(paymentsId, DatasetJoinKind.LEFT), catalog())
            as DatasetBinder.Result.Invalid
        leftMasked.problems.assert().containsExactly(
            "The join of pay leaves out the rollup's groupBy keys [region], which repeats the subject's rows and " +
                "breaks unique identity row_id: join on all groupBy keys, join it as INNER and include the omitted " +
                "keys in row_id, remove them from groupBy, or drop identity if finer rows are intended.",
        )
    }
}
