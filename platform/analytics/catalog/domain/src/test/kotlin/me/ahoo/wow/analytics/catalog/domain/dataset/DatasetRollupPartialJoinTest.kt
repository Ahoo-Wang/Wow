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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDrafted
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetNeedsRevision
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublicationRequested
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetPublished
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetScope
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.DraftDataset
import me.ahoo.wow.analytics.catalog.api.dataset.PublishDataset
import me.ahoo.wow.analytics.catalog.api.dataset.RecompileDataset
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.CREDIT_ID
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.INVOICE_ID
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.creditSource
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetTypedJsonTest.Companion.invoiceSource
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.analytics.catalog.domain.warehouse.KnownAggregates
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.days

/**
 * Contract tests for partial `groupBy` rollup joins (#10787): refusal when `identity` does not cover every omitted
 * `groupBy` key, publication approval when `identity` is omitted or finer-grained, and pre-rule recompilation.
 */
class DatasetRollupPartialJoinTest {
    private val paymentsId = DatasetFixtures.id("payments")

    /** Payments of the orders' shape that belong to no owner, so their totals are joined without an exemption. */
    private val payments = DatasetFixtures.analyst(
        "payments",
        DatasetFixtures.ORDERS.columns,
        tenant = "tenant",
        sensitivity = DatasetFixtures.ORDERS.sensitivity,
    )
    private val orderSources = mapOf(DatasetFixtures.ORDERS_ID to DatasetFixtures.ORDERS, paymentsId to payments)
    private val partialKeys = listOf(
        DatasetRollupKey("tenant", "pay.tenant"),
        DatasetRollupKey("member_id", "pay.member_id"),
        DatasetRollupKey("region", "pay.region"),
    )
    private val partialOn = listOf(
        DatasetJoinKey("o.tenant", "pay.tenant"),
        DatasetJoinKey("o.member_id", "pay.member_id"),
    )

    private fun paymentRollupDefinition(
        groupBy: List<DatasetRollupKey> = partialKeys,
        on: List<DatasetJoinKey> = partialOn,
        identity: String?,
        extraJoins: List<DatasetJoin> = emptyList(),
    ): DatasetDefinition = DatasetDefinition(
        sources = listOf(DatasetSource("o", DatasetFixtures.ORDERS_ID)),
        subject = "o",
        rollups = listOf(
            DatasetRollup(
                alias = "pay",
                sourceId = paymentsId,
                groupBy = groupBy,
                metrics = listOf(DatasetRollupMetric("paid", DatasetRollupFunction.SUM, "pay.amount")),
            ),
        ),
        joins = listOf(DatasetJoin("pay", on = on, kind = DatasetJoinKind.LEFT)) + extraJoins,
        columns = listOf(
            DatasetColumn("order_id", from = "o.member_id"),
            DatasetColumn("amount", from = "o.amount"),
            DatasetColumn("paid", from = "pay.paid"),
        ),
        identity = identity,
    )

    @Test
    fun `rollup joined on all groupBy keys compiles cleanly with identity and needs no approval`() {
        val definition = paymentRollupDefinition(
            groupBy = partialKeys.take(2),
            on = partialOn,
            identity = "order_id",
        )
        val compiled = DatasetCompiler.compile(definition, orderSources, "shop", "order_payments", 1)
            as DatasetCompilation.Compiled
        compiled.artifact.approvals.assert().isEmpty()
        compiled.artifact.identity.assert().isEqualTo("order_id")
    }

    @Test
    fun `rollup joined on a subset of groupBy keys with identity is refused and names omitted keys`() {
        val singleOmitted = paymentRollupDefinition(identity = "order_id")
        val invalidSingle = DatasetBinder.bind(singleOmitted, orderSources) as DatasetBinder.Result.Invalid
        invalidSingle.absent.assert().isFalse()
        invalidSingle.problems.assert().containsExactly(
            "The join of pay leaves out the rollup's groupBy keys [region], which repeats the subject's rows and " +
                "breaks unique identity order_id: join on all groupBy keys, include the omitted keys in order_id as " +
                "values that are never null, such as ifNull(toString(pay.region), ''), remove them from groupBy, or drop " +
                "identity if finer rows are intended.",
        )

        val multiOmitted = paymentRollupDefinition(
            groupBy = partialKeys + DatasetRollupKey("owner", "pay.owner"),
            identity = "order_id",
        )
        val invalidMulti = DatasetBinder.bind(multiOmitted, orderSources) as DatasetBinder.Result.Invalid
        invalidMulti.absent.assert().isFalse()
        invalidMulti.problems.single().assert()
            .contains("[region, owner]")
            .contains("unique identity order_id")
    }

    @Test
    fun `rollup joined on a subset of groupBy keys without identity compiles and requires publication approval`() {
        val definition = paymentRollupDefinition(identity = null)
        val expectedReason = DatasetApproval.RollupKeysOmitted("pay", listOf("region"))
        val compiled = DatasetCompiler.compile(definition, orderSources, "shop", "order_region_payments", 1)
            as DatasetCompilation.Compiled
        compiled.artifact.approvals.assert().containsExactly(expectedReason)

        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { orderSources[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
            ),
            id = "shop.order_region_payments",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            givenCommands(DraftDataset("shop", "order_region_payments", definition))
            whenCommand(PublishDataset) {
                expectEvents(DatasetPublicationRequested(definition, listOf(expectedReason)))
            }
            whenCommand(ApproveDatasetPublication, expectedVersion = 2) {
                expectEventTypes(DatasetPublished::class)
            }
        }
    }

    @Test
    fun `duplicate join key entries on a rollup do not bypass missing groupBy key checks`() {
        val duplicateOn = partialOn + DatasetJoinKey("o.member_id", "pay.member_id")
        val withIdentity = paymentRollupDefinition(on = duplicateOn, identity = "order_id")
        val invalid = DatasetBinder.bind(withIdentity, orderSources) as DatasetBinder.Result.Invalid
        invalid.absent.assert().isFalse()
        invalid.problems.single().assert()
            .contains("leaves out the rollup's groupBy keys [region]")
            .contains("breaks unique identity order_id")

        val withoutIdentity = paymentRollupDefinition(on = duplicateOn, identity = null)
        val compiled = DatasetCompiler.compile(withoutIdentity, orderSources, "shop", "dup_rollup_keys", 1)
            as DatasetCompilation.Compiled
        compiled.artifact.approvals.assert().containsExactly(
            DatasetApproval.RollupKeysOmitted("pay", listOf("region")),
        )
    }

    @Test
    fun `finer-grain identity covering every omitted groupBy key compiles with approval while partial coverage is refused`() {
        val expectedReason = DatasetApproval.RollupKeysOmitted("pay", listOf("region"))

        val directIdentity = paymentRollupDefinition(identity = "region_id").let { def ->
            def.copy(columns = def.columns + DatasetColumn("region_id", from = "pay.region"))
        }
        val directCompiled = DatasetCompiler.compile(directIdentity, orderSources, "shop", "direct_finer_id", 1)
            as DatasetCompilation.Compiled
        directCompiled.artifact.identity.assert().isEqualTo("region_id")
        directCompiled.artifact.approvals.assert().containsExactly(expectedReason)

        val exprIdentity = paymentRollupDefinition(identity = "row_id").let { def ->
            def.copy(
                columns = def.columns + DatasetColumn("row_id", expression = "concat(o.member_id, '/', ifNull(pay.region, ''))"),
            )
        }
        val exprCompiled = DatasetCompiler.compile(exprIdentity, orderSources, "shop", "expr_finer_id", 1)
            as DatasetCompilation.Compiled
        exprCompiled.artifact.identity.assert().isEqualTo("row_id")
        exprCompiled.artifact.approvals.assert().containsExactly(expectedReason)

        val twoOmitted = partialKeys + DatasetRollupKey("owner", "pay.owner")
        val partialCoverage = paymentRollupDefinition(groupBy = twoOmitted, identity = "row_id").let { def ->
            def.copy(
                columns = def.columns + DatasetColumn("row_id", expression = "concat(o.member_id, '/', pay.region)"),
            )
        }
        val invalidPartial = DatasetBinder.bind(partialCoverage, orderSources) as DatasetBinder.Result.Invalid
        invalidPartial.absent.assert().isFalse()
        invalidPartial.problems.single().assert()
            .contains("[region, owner]")
            .contains("breaks unique identity row_id")
    }

    @Test
    fun `two rollup groupBy keys over the same ref are covered while distinct unnests of one array are not`() {
        val sameRef = paymentRollupDefinition(
            groupBy = partialKeys.take(2) + DatasetRollupKey("member_copy", "pay.member_id"),
            identity = "order_id",
        )
        val compiledSameRef = DatasetCompiler.compile(sameRef, orderSources, "shop", "same_ref_keys", 1)
            as DatasetCompilation.Compiled
        compiledSameRef.artifact.approvals.assert().isEmpty()

        val creditSources = mapOf(INVOICE_ID to invoiceSource(), CREDIT_ID to creditSource())
        val distinctUnnests = DatasetDefinition(
            sources = listOf(DatasetSource("inv", INVOICE_ID)),
            subject = "inv",
            rollups = listOf(
                DatasetRollup(
                    alias = "cr",
                    sourceId = CREDIT_ID,
                    unnests = listOf(
                        DatasetUnnest("cl1", "cr.state.lines"),
                        DatasetUnnest("cl2", "cr.state.lines"),
                    ),
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "cr.tenant_id"),
                        DatasetRollupKey("k1", "cl1.id"),
                        DatasetRollupKey("k2", "cl2.id"),
                    ),
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                    filters = listOf("cl1.id = cl2.id"),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "cr",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("inv.tenant_id", "cr.tenant_id"),
                        DatasetJoinKey("inv.aggregate_id", "cr.k1"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("id", from = "inv.aggregate_id"), DatasetColumn("cnt", from = "cr.cnt")),
            identity = "id",
        )
        val invalidUnnest = DatasetBinder.bind(distinctUnnests, creditSources) as DatasetBinder.Result.Invalid
        invalidUnnest.absent.assert().isFalse()
        invalidUnnest.problems.single().assert()
            .contains("leaves out the rollup's groupBy keys [k2]")
            .contains("breaks unique identity id")
    }

    @Test
    fun `partial rollup join guards handle absent subject and absent rollup source cleanly`() {
        val unreviewedSubject = DatasetFixtures.analyst(
            "subject_orders",
            DatasetFixtures.ORDERS.columns,
            tenant = "tenant",
            owner = "owner",
            reviewed = false,
        )
        val subjectId = DatasetFixtures.id("subject_orders")
        val subjectSources = mapOf(subjectId to unreviewedSubject, paymentsId to payments)

        val withIdAbsentSubject = paymentRollupDefinition(identity = "order_id")
            .copy(sources = listOf(DatasetSource("o", subjectId)))
        val invalidSubject = DatasetBinder.bind(withIdAbsentSubject, subjectSources) as DatasetBinder.Result.Invalid
        invalidSubject.absent.assert().isFalse()
        invalidSubject.problems.any { "leaves out the rollup's groupBy keys [region]" in it }.assert().isTrue()

        val noIdAbsentSubject = withIdAbsentSubject.copy(identity = null)
        val absentSubject = DatasetBinder.bind(noIdAbsentSubject, subjectSources) as DatasetBinder.Result.Invalid
        absentSubject.absent.assert().isTrue()
        absentSubject.problems.none { "leaves out" in it }.assert().isTrue()

        val absentRollupId = DatasetFixtures.id("absent_payments")
        val rollupSources = mapOf(DatasetFixtures.ORDERS_ID to DatasetFixtures.ORDERS, absentRollupId to null)
        fun rollupDef(identity: String?, extraColumn: DatasetColumn? = null) =
            paymentRollupDefinition(identity = identity).let { base ->
                base.copy(
                    rollups = listOf(base.rollups.single().copy(sourceId = absentRollupId)),
                    columns = base.columns + listOfNotNull(extraColumn),
                )
            }

        val refused = DatasetBinder.bind(rollupDef("order_id"), rollupSources) as DatasetBinder.Result.Invalid
        refused.absent.assert().isFalse()
        refused.problems.any { "leaves out the rollup's groupBy keys [region]" in it }.assert().isTrue()

        val covered = DatasetBinder.bind(
            rollupDef("row_id", DatasetColumn("row_id", expression = "concat(o.member_id, '/', pay.region)")),
            rollupSources,
        ) as DatasetBinder.Result.Invalid
        covered.absent.assert().isTrue()
        covered.problems.none { "leaves out" in it }.assert().isTrue()

        val noIdentity = DatasetBinder.bind(rollupDef(null), rollupSources) as DatasetBinder.Result.Invalid
        noIdentity.absent.assert().isTrue()
        noIdentity.problems.none { "leaves out" in it }.assert().isTrue()
    }

    @Test
    fun `metric join keys, duplicate joins and empty join keys do not emit redundant omission errors`() {
        val metricInvalid = DatasetBinder.bind(
            paymentRollupDefinition(on = partialOn + DatasetJoinKey("o.amount", "pay.paid"), identity = "order_id"),
            orderSources,
        ) as DatasetBinder.Result.Invalid
        metricInvalid.problems.any { "must be a groupBy key" in it }.assert().isTrue()
        metricInvalid.problems.none { "leaves out" in it }.assert().isTrue()

        val dupInvalid = DatasetBinder.bind(
            paymentRollupDefinition(
                identity = "order_id",
                extraJoins = listOf(DatasetJoin("pay", on = partialOn, kind = DatasetJoinKind.LEFT)),
            ),
            orderSources,
        ) as DatasetBinder.Result.Invalid
        dupInvalid.problems.count { "leaves out" in it }.assert().isEqualTo(1)
        dupInvalid.problems.any { "a source is joined once" in it }.assert().isTrue()

        val emptyOnInvalid = DatasetBinder.bind(
            paymentRollupDefinition(on = emptyList(), identity = "order_id"),
            orderSources,
        ) as DatasetBinder.Result.Invalid
        emptyOnInvalid.problems.any { "has no key" in it }.assert().isTrue()
        emptyOnInvalid.problems.none { "leaves out" in it }.assert().isTrue()
    }

    @Test
    fun `malformed identity columns still refuse and malformed absent rollup keys skip omission checks`() {
        listOf(
            paymentRollupDefinition(identity = "missing_col"),
            paymentRollupDefinition(identity = "bad_col").let { def ->
                def.copy(columns = def.columns + DatasetColumn("bad_col", from = "pay.region", expression = "1"))
            },
            paymentRollupDefinition(identity = "parse_col").let { def ->
                def.copy(columns = def.columns + DatasetColumn("parse_col", expression = "pay.region +"))
            },
            paymentRollupDefinition(identity = "sub_col").let { def ->
                def.copy(columns = def.columns + DatasetColumn("sub_col", from = "pay.region.sub"))
            },
        ).forEach { def ->
            val invalid = DatasetBinder.bind(def, orderSources) as DatasetBinder.Result.Invalid
            invalid.problems.any { "leaves out the rollup's groupBy keys [region]" in it }.assert().isTrue()
        }

        val absentRollupId = DatasetFixtures.id("absent_payments")
        val absentSources = mapOf(DatasetFixtures.ORDERS_ID to DatasetFixtures.ORDERS, absentRollupId to null)
        val absentBase = paymentRollupDefinition(identity = "order_id").let { base ->
            base.copy(rollups = listOf(base.rollups.single().copy(sourceId = absentRollupId)))
        }
        fun absentJoin(right: String) =
            absentBase.copy(joins = listOf(DatasetJoin("pay", on = listOf(DatasetJoinKey("o.tenant", right)))))
        val malformedAbsentCases = listOf(
            absentBase.copy(
                rollups = listOf(absentBase.rollups.single().copy(groupBy = listOf(DatasetRollupKey("bad", "pay. +")))),
            ),
            absentJoin("pay.paid"),
            absentJoin("o.tenant"),
            absentJoin("pay.tenant.x"),
            absentJoin("1 + 2"),
        )
        malformedAbsentCases.forEach { def ->
            (DatasetBinder.bind(def, absentSources) as DatasetBinder.Result.Invalid)
                .problems.none { "leaves out" in it }.assert().isTrue()
        }
    }

    @Test
    fun `recompiling a pre-rule published partial rollup join stops serving both with identity and without approval`() {
        val unapprovedDef = paymentRollupDefinition(identity = null)
        val compiledNoId = DatasetCompiler.compile(unapprovedDef, orderSources, "shop", "legacy_partial", 1)
            as DatasetCompilation.Compiled
        val legacyNoIdArtifact = compiledNoId.artifact.copy(approvals = emptyList())
        verifyLegacyStopsServing(unapprovedDef, legacyNoIdArtifact, orderSources)

        val guardedDef = paymentRollupDefinition(identity = "order_id")
        val legacyIdArtifact = DatasetArtifact(
            context = "shop",
            name = "legacy_partial",
            version = 1,
            database = "bi",
            view = legacyNoIdArtifact.view,
            ddl = legacyNoIdArtifact.ddl,
            select = legacyNoIdArtifact.select,
            scope = DatasetScope(tenant = "tenant_id", owner = "owner_id"),
            fields = legacyNoIdArtifact.fields,
            identity = "order_id",
            sources = listOf(DatasetFixtures.ORDERS_ID),
            sourceColumns = legacyNoIdArtifact.sourceColumns,
        )
        verifyLegacyStopsServing(guardedDef, legacyIdArtifact, orderSources)

        val absentRollupId = DatasetFixtures.id("absent_payments")
        val absentDef = guardedDef.copy(rollups = listOf(guardedDef.rollups.single().copy(sourceId = absentRollupId)))
        val absentSources = mapOf(DatasetFixtures.ORDERS_ID to DatasetFixtures.ORDERS, absentRollupId to null)
        verifyLegacyStopsServing(absentDef, legacyIdArtifact, absentSources)
    }

    private fun verifyLegacyStopsServing(
        definition: DatasetDefinition,
        legacyArtifact: DatasetArtifact,
        sources: Map<String, SourceState?>,
    ) {
        aggregateSpec(
            datasetModel(
                datasetSources = DatasetSources { sources[it] },
                knownAggregates = KnownAggregates { _, _ -> false },
                datasetWarehouse = MemoryDatasetWarehouse(),
                datasetPolicy = DatasetPolicy(database = "bi", retention = 7.days),
            ),
            id = "shop.legacy_partial",
            tenantId = AnalyticsCatalogContext.TENANT_ID,
        ) {
            given(
                DatasetDrafted("shop", "legacy_partial", definition, listOf(DatasetFixtures.ORDERS_ID)),
                DatasetPublished(legacyArtifact, definition),
            )
            whenCommand(RecompileDataset) {
                expectEventTypes(DatasetNeedsRevision::class)
                expectState {
                    stillServing.assert().isFalse()
                    serving().assert().isNull()
                }
            }
        }
    }
}
