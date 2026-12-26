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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetApproval
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetColumn
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetDefinition
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoin
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetJoinKind
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

/** Shared fixtures for transitive `MASK_COLUMNS` lineage and row-dropping guard tests. */
internal object MaskLineageFixtures {
    val ordersId = DatasetFixtures.id("shop__order__state")
    val invoicesId = DatasetFixtures.id("bill__invoice__state")
    val plainInvoicesId = DatasetFixtures.id("bill__plain_invoice__state")
    val shipmentsId = DatasetFixtures.id("ship__shipment__state")
    val costsId = DatasetFixtures.id("cost__cost__state")
    val governedCostsId = DatasetFixtures.id("cost__governed_cost__state")
    val ledgerId = DatasetFixtures.id("acct__ledger__state")
    val notesId = DatasetFixtures.id("note__note__state")
    val absentId = DatasetFixtures.id("ext__absent__state")

    private fun wowSource(table: String, context: String, aggregate: String, governed: Boolean): SourceState {
        val base = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("ref_id", "String"),
            SourceColumn("code", "String"),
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
            SourcePathType("state.items.tags", SourcePathType.ARRAY, arrayDepth = 1),
            SourcePathType("state.items.tags.label", SourcePathType.SCALAR, "string", arrayDepth = 2),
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
                    tableReadMode = TableReadMode.FINAL,
                    pathTypes = paths,
                ),
            )
        }
    }

    fun catalog(withAbsent: Boolean = false): Map<String, SourceState?> = buildMap {
        put(ordersId, wowSource("shop__order__state", "shop", "order", governed = false))
        put(invoicesId, wowSource("bill__invoice__state", "bill", "invoice", governed = true))
        put(plainInvoicesId, wowSource("bill__plain_invoice__state", "bill", "plain_invoice", governed = false))
        put(shipmentsId, wowSource("ship__shipment__state", "ship", "shipment", governed = true))
        put(costsId, wowSource("cost__cost__state", "cost", "cost", governed = false))
        put(governedCostsId, wowSource("cost__governed_cost__state", "cost", "governed_cost", governed = true))
        put(ledgerId, wowSource("acct__ledger__state", "acct", "ledger", governed = false))
        put(notesId, wowSource("note__note__state", "note", "note", governed = false))
        if (withAbsent) put(absentId, null)
    }

    fun join(
        alias: String,
        leftKey: String,
        rightKey: String = "$alias.ref_id",
        tenantLeft: String = "o.tenant_id",
        kind: DatasetJoinKind = DatasetJoinKind.LEFT,
        mode: JoinAccessMode? = null,
        extraOn: List<DatasetJoinKey> = emptyList(),
    ) = DatasetJoin(
        alias = alias,
        kind = kind,
        accessMode = mode,
        on = listOf(
            DatasetJoinKey(tenantLeft, "$alias.tenant_id"),
            DatasetJoinKey(leftKey, rightKey),
        ) + extraOn,
    )

    @Suppress("LongParameterList")
    fun chainDef(
        invoiceSourceId: String = invoicesId,
        invoiceKind: DatasetJoinKind = DatasetJoinKind.LEFT,
        invoiceMode: JoinAccessMode? = null,
        costSourceId: String = costsId,
        costKind: DatasetJoinKind = DatasetJoinKind.LEFT,
        costMode: JoinAccessMode? = null,
        filters: List<String> = emptyList(),
        identity: String? = "order_id",
        withAbsentSource: Boolean = false,
    ): DatasetDefinition {
        val sources = buildList {
            add(DatasetSource("o", ordersId))
            add(DatasetSource("i", invoiceSourceId))
            add(DatasetSource("c", costSourceId))
            if (withAbsentSource) add(DatasetSource("u", absentId))
        }
        val joins = buildList {
            add(join("i", "o.aggregate_id", kind = invoiceKind, mode = invoiceMode))
            add(join("c", "i.aggregate_id", kind = costKind, mode = costMode))
            if (withAbsentSource) add(join("u", "o.aggregate_id"))
        }
        return DatasetDefinition(
            sources = sources,
            subject = "o",
            joins = joins,
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("inv_code", from = "i.code"),
                DatasetColumn("cost_code", from = "c.code"),
                DatasetColumn("mixed_cost", expression = "concat(o.code, '/', ifNull(c.code, ''))"),
            ),
            filters = filters,
            identity = identity,
        )
    }

    fun compile(def: DatasetDefinition, sources: Map<String, SourceState?> = catalog()): DatasetCompilation =
        DatasetCompiler.compile(def, sources, "shop", "lineage", 1)

    fun depsOf(def: DatasetDefinition, alias: String): List<String> =
        (compile(def) as DatasetCompilation.Compiled).artifact.accessSources
            .first { it.alias == alias }
            .dependentColumns
}

/** Contract tests for transitive `MASK_COLUMNS` `dependentColumns` propagation across join shapes. */
class DatasetMaskLineageTest {
    @Test
    fun `2-hop and 3-hop chains propagate dependentColumns and both-governed joins attach both guards`() {
        val twoHop = MaskLineageFixtures.chainDef()
        MaskLineageFixtures.depsOf(twoHop, "i").assert().containsExactly("inv_code", "cost_code", "mixed_cost")

        val threeHop = twoHop.copy(
            sources = twoHop.sources + listOf(
                DatasetSource("l", MaskLineageFixtures.ledgerId),
                DatasetSource("n", MaskLineageFixtures.notesId),
            ),
            joins = twoHop.joins + listOf(
                MaskLineageFixtures.join("l", "c.aggregate_id"),
                MaskLineageFixtures.join("n", "l.aggregate_id"),
            ),
            columns = twoHop.columns + listOf(
                DatasetColumn("ledger_code", from = "l.code"),
                DatasetColumn("note_code", from = "n.code"),
            ),
        )
        MaskLineageFixtures.depsOf(threeHop, "i").assert()
            .containsExactly("inv_code", "cost_code", "mixed_cost", "ledger_code", "note_code")

        val compiledBoth = MaskLineageFixtures.compile(
            MaskLineageFixtures.chainDef(costSourceId = MaskLineageFixtures.governedCostsId),
        ) as DatasetCompilation.Compiled
        compiledBoth.artifact.accessSources.first { it.alias == "i" }.dependentColumns
            .assert().containsExactly("inv_code", "cost_code", "mixed_cost")
        compiledBoth.artifact.accessSources.first { it.alias == "c" }.dependentColumns
            .assert().containsExactly("cost_code", "mixed_cost")
    }

    @Test
    fun `unnests, nested unnests, and pre-unnests propagate mask lineage`() {
        val unnestChain = DatasetDefinition(
            sources = listOf(
                DatasetSource("o", MaskLineageFixtures.ordersId),
                DatasetSource("i", MaskLineageFixtures.invoicesId),
                DatasetSource("c", MaskLineageFixtures.costsId),
            ),
            subject = "o",
            unnests = listOf(
                DatasetUnnest("ii", "i.state.items"),
                DatasetUnnest("it", "ii.tags"),
                DatasetUnnest("ci", "c.state.items"),
            ),
            joins = listOf(
                MaskLineageFixtures.join("i", "o.aggregate_id"),
                MaskLineageFixtures.join("c", "it.label"),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("cost_item", from = "ci.code"),
            ),
        )
        MaskLineageFixtures.depsOf(unnestChain, "i").assert().containsExactly("cost_item")

        val preUnnestB = DatasetDefinition(
            sources = unnestChain.sources,
            subject = "o",
            unnests = listOf(DatasetUnnest("ci", "c.state.items")),
            joins = listOf(
                MaskLineageFixtures.join("i", "o.aggregate_id"),
                MaskLineageFixtures.join("c", "i.code", rightKey = "ci.code"),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("cost_code", from = "c.code"),
                DatasetColumn("cost_item", from = "ci.code"),
            ),
        )
        MaskLineageFixtures.depsOf(preUnnestB, "i").assert().containsExactly("cost_code", "cost_item")
    }

    @Test
    fun `rollup as A propagates mask lineage and keeps inner rollup filters allowed`() {
        val rollupA = DatasetDefinition(
            sources = listOf(
                DatasetSource("o", MaskLineageFixtures.ordersId),
                DatasetSource("c", MaskLineageFixtures.costsId),
            ),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "i",
                    sourceId = MaskLineageFixtures.invoicesId,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "i.tenant_id"),
                        DatasetRollupKey("ref_id", "i.ref_id"),
                    ),
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                    filters = listOf("i.amount > 0"),
                ),
            ),
            joins = listOf(
                MaskLineageFixtures.join("i", "o.aggregate_id"),
                MaskLineageFixtures.join("c", "i.ref_id"),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("inv_cnt", from = "i.cnt"),
                DatasetColumn("cost_code", from = "c.code"),
            ),
            identity = "order_id",
        )
        MaskLineageFixtures.depsOf(rollupA, "i").assert().containsExactly("inv_cnt", "cost_code")
    }

    @Test
    fun `rollup as B propagates mask lineage including COUNT and keeps inner rollup filters allowed`() {
        val rollupB = DatasetDefinition(
            sources = listOf(
                DatasetSource("o", MaskLineageFixtures.ordersId),
                DatasetSource("i", MaskLineageFixtures.invoicesId),
            ),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "c",
                    sourceId = MaskLineageFixtures.costsId,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "c.tenant_id"),
                        DatasetRollupKey("ref_id", "c.ref_id"),
                    ),
                    metrics = listOf(
                        DatasetRollupMetric("total", DatasetRollupFunction.SUM, "c.amount"),
                        DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT),
                    ),
                    filters = listOf("c.amount > 0"),
                ),
            ),
            joins = listOf(
                MaskLineageFixtures.join("i", "o.aggregate_id"),
                MaskLineageFixtures.join("c", "i.aggregate_id"),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("cost_total", from = "c.total"),
                DatasetColumn("cost_cnt", from = "c.cnt"),
            ),
            identity = "order_id",
        )
        MaskLineageFixtures.depsOf(rollupB, "i").assert().containsExactly("cost_total", "cost_cnt")
    }

    @Test
    fun `diamond joins and tenant-key-only joins propagate mask lineage`() {
        val diamond = DatasetDefinition(
            sources = listOf(
                DatasetSource("o", MaskLineageFixtures.ordersId),
                DatasetSource("i", MaskLineageFixtures.invoicesId),
                DatasetSource("s", MaskLineageFixtures.shipmentsId),
                DatasetSource("c", MaskLineageFixtures.costsId),
            ),
            subject = "o",
            joins = listOf(
                MaskLineageFixtures.join("i", "o.aggregate_id"),
                MaskLineageFixtures.join("s", "o.aggregate_id"),
                MaskLineageFixtures.join("c", "i.aggregate_id", extraOn = listOf(DatasetJoinKey("s.code", "c.code"))),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("cost_code", from = "c.code"),
            ),
        )
        MaskLineageFixtures.depsOf(diamond, "i").assert().containsExactly("cost_code")
        MaskLineageFixtures.depsOf(diamond, "s").assert().containsExactly("cost_code")

        val tenantKeyOnly = DatasetDefinition(
            sources = listOf(
                DatasetSource("o", MaskLineageFixtures.ordersId),
                DatasetSource("i", MaskLineageFixtures.invoicesId),
                DatasetSource("c", MaskLineageFixtures.costsId),
            ),
            subject = "o",
            joins = listOf(
                MaskLineageFixtures.join("i", "o.aggregate_id"),
                MaskLineageFixtures.join("c", "o.aggregate_id", tenantLeft = "i.tenant_id"),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("cost_code", from = "c.code"),
            ),
        )
        MaskLineageFixtures.depsOf(tenantKeyOnly, "i").assert().containsExactly("cost_code")
    }

    @Test
    fun `unmasked joins, subject-keyed joins, and ungoverned LEFT modes keep exact dependentColumns`() {
        val plain = MaskLineageFixtures.compile(
            MaskLineageFixtures.chainDef(invoiceSourceId = MaskLineageFixtures.plainInvoicesId),
        ) as DatasetCompilation.Compiled
        plain.artifact.accessSources.assert().isEmpty()

        listOf(
            DatasetJoinKind.LEFT to JoinAccessMode.RESTRICT,
            DatasetJoinKind.LEFT to JoinAccessMode.REFERENCE_ONLY,
            DatasetJoinKind.INNER to JoinAccessMode.RESTRICT,
        ).forEach { (kind, mode) ->
            val compiled = MaskLineageFixtures.compile(
                MaskLineageFixtures.chainDef(invoiceKind = kind, invoiceMode = mode),
            ) as DatasetCompilation.Compiled
            compiled.artifact.accessSources.single().dependentColumns.assert()
                .describedAs("$kind/$mode")
                .containsExactly("inv_code")
        }

        val subjectKeyed = DatasetDefinition(
            sources = listOf(
                DatasetSource("o", MaskLineageFixtures.ordersId),
                DatasetSource("i", MaskLineageFixtures.invoicesId),
                DatasetSource("c", MaskLineageFixtures.costsId),
            ),
            subject = "o",
            joins = listOf(
                MaskLineageFixtures.join("i", "o.aggregate_id"),
                MaskLineageFixtures.join("c", "o.aggregate_id", kind = DatasetJoinKind.INNER),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("inv_code", from = "i.code"),
                DatasetColumn("cost_code", from = "c.code"),
            ),
            filters = listOf("o.amount > 0"),
            eventTime = "cost_code",
        )
        MaskLineageFixtures.depsOf(subjectKeyed, "i").assert().containsExactly("inv_code")

        MaskLineageFixtures.depsOf(MaskLineageFixtures.chainDef(costMode = JoinAccessMode.RESTRICT), "i")
            .assert().containsExactly("inv_code", "cost_code", "mixed_cost")
        val refOnlyB = MaskLineageFixtures.compile(
            MaskLineageFixtures.chainDef(costMode = JoinAccessMode.REFERENCE_ONLY),
        ) as DatasetCompilation.Compiled
        refOnlyB.artifact.accessSources.single().dependentColumns
            .assert().containsExactly("inv_code", "cost_code", "mixed_cost")
        refOnlyB.artifact.approvals.any { it is DatasetApproval.PolicyExempted }.assert().isTrue()
    }
}

/** Contract tests for row-dropping filter/join refusals, transitive masked identity, and inherited rollup advice. */
class DatasetMaskLineageRefusalTest {
    private val filterMsg =
        "The filter 1 reads [i], whose columns a LEFT join masks from callers its access policy denies, and " +
            "drops rows: MASK_COLUMNS keeps every row of the subject. Join i with accessMode RESTRICT or as INNER, " +
            "or filter in the query."
    private val innerMsg =
        "The join of c keys on [i], whose columns a LEFT join masks from callers its access policy denies, and " +
            "drops the rows it does not match: MASK_COLUMNS keeps every row of the subject. Join i with accessMode " +
            "RESTRICT or as INNER, or join c as LEFT."
    private val restrictMsg =
        "The join of c keys on [i], whose columns a LEFT join masks from callers its access policy denies, and " +
            "drops the rows it does not match: MASK_COLUMNS keeps every row of the subject. Join i with accessMode " +
            "RESTRICT or as INNER, or join c with accessMode MASK_COLUMNS."

    @TestFactory
    fun `row-dropping filters, INNER joins, and governed LEFT RESTRICT joins reading masked relations are refused`() =
        listOf(
            "filter on masked A" to { absent: Boolean ->
                MaskLineageFixtures.chainDef(filters = listOf("i.code = 'x'"), withAbsentSource = absent) to filterMsg
            },
            "filter on chained B" to { absent: Boolean ->
                MaskLineageFixtures.chainDef(filters = listOf("c.code = 'x'"), withAbsentSource = absent) to filterMsg
            },
            "mixed filter on subject and chained B" to { absent: Boolean ->
                MaskLineageFixtures.chainDef(
                    filters = listOf("o.amount > 0 AND c.code = 'x'"),
                    withAbsentSource = absent,
                ) to filterMsg
            },
            "INNER RESTRICT join on masked A" to { absent: Boolean ->
                MaskLineageFixtures.chainDef(
                    costKind = DatasetJoinKind.INNER,
                    costMode = JoinAccessMode.RESTRICT,
                    withAbsentSource = absent,
                ) to innerMsg
            },
            "INNER REFERENCE_ONLY join on masked A" to { absent: Boolean ->
                MaskLineageFixtures.chainDef(
                    costKind = DatasetJoinKind.INNER,
                    costMode = JoinAccessMode.REFERENCE_ONLY,
                    withAbsentSource = absent,
                ) to innerMsg
            },
            "governed LEFT RESTRICT join on masked A" to { absent: Boolean ->
                MaskLineageFixtures.chainDef(
                    costSourceId = MaskLineageFixtures.governedCostsId,
                    costKind = DatasetJoinKind.LEFT,
                    costMode = JoinAccessMode.RESTRICT,
                    withAbsentSource = absent,
                ) to restrictMsg
            },
        ).flatMap { (label, build) ->
            listOf(false, true).map { withAbsent ->
                dynamicTest("$label (unrelated absent=$withAbsent)") {
                    val (def, expected) = build(withAbsent)
                    val invalid = DatasetBinder.bind(def, MaskLineageFixtures.catalog(withAbsent))
                        as DatasetBinder.Result.Invalid
                    invalid.absent.assert().describedAs(label).isFalse()
                    if (withAbsent) {
                        invalid.problems.assert().describedAs(label).contains(expected)
                    } else {
                        invalid.problems.assert().describedAs(label).containsExactly(expected)
                    }
                }
            }
        }

    @Test
    fun `INNER MASK_COLUMNS on masked A emits both MASK_COLUMNS and row-dropping refusals`() {
        val def = MaskLineageFixtures.chainDef(costKind = DatasetJoinKind.INNER, costMode = JoinAccessMode.MASK_COLUMNS)
        val invalid = DatasetBinder.bind(def, MaskLineageFixtures.catalog()) as DatasetBinder.Result.Invalid
        invalid.absent.assert().isFalse()
        invalid.problems.assert().containsExactly(
            "The join of c uses MASK_COLUMNS, which is only allowed on a LEFT JOIN.",
            innerMsg,
        )
    }

    @Test
    fun `transitive masked identity emits through wording even when intermediate source is absent`() {
        val transitiveIdentity = MaskLineageFixtures.chainDef(identity = "cost_code")
        val invalid = DatasetBinder.bind(transitiveIdentity, MaskLineageFixtures.catalog())
            as DatasetBinder.Result.Invalid
        invalid.absent.assert().isFalse()
        invalid.problems.assert().containsExactly(
            "The identity column cost_code reads [i (through c)], whose columns a LEFT join masks from callers its " +
                "access policy denies: masked, the key is null, and pages repeat or miss rows. Join it as INNER, or " +
                "with accessMode RESTRICT and a key that is never null (ifNull), or drop identity.",
        )
        val cAbsent = DatasetBinder.bind(
            transitiveIdentity,
            MaskLineageFixtures.catalog() + (MaskLineageFixtures.costsId to null),
        ) as DatasetBinder.Result.Invalid
        cAbsent.absent.assert().isFalse()
        cAbsent.problems.any { "reads [i (through c)]" in it }.assert().isTrue()
    }

    @Test
    fun `inherited rollup partial join omits join-as-INNER advice`() {
        val inheritedRollup = DatasetDefinition(
            sources = listOf(
                DatasetSource("o", MaskLineageFixtures.ordersId),
                DatasetSource("i", MaskLineageFixtures.invoicesId),
            ),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "c",
                    sourceId = MaskLineageFixtures.costsId,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "c.tenant_id"),
                        DatasetRollupKey("ref_id", "c.ref_id"),
                        DatasetRollupKey("region", "c.region"),
                    ),
                    metrics = listOf(DatasetRollupMetric("total", DatasetRollupFunction.SUM, "c.amount")),
                ),
            ),
            joins = listOf(
                MaskLineageFixtures.join("i", "o.aggregate_id"),
                MaskLineageFixtures.join("c", "i.aggregate_id"),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("total", from = "c.total"),
            ),
            identity = "order_id",
        )
        val rollupInvalid = DatasetBinder.bind(inheritedRollup, MaskLineageFixtures.catalog())
            as DatasetBinder.Result.Invalid
        rollupInvalid.absent.assert().isFalse()
        rollupInvalid.problems.assert().containsExactly(
            "The join of c leaves out the rollup's groupBy keys [region], which repeats the subject's rows and " +
                "breaks unique identity order_id: join on all groupBy keys, remove them from groupBy, or drop " +
                "identity if finer rows are intended.",
        )
    }

    @Test
    fun `masked eventTime is refused directly and transitively while unmasked eventTime is allowed`() {
        val directEventTime = MaskLineageFixtures.chainDef(identity = "order_id").copy(eventTime = "inv_code")
        val directInvalid = DatasetBinder.bind(directEventTime, MaskLineageFixtures.catalog())
            as DatasetBinder.Result.Invalid
        directInvalid.absent.assert().isFalse()
        directInvalid.problems.assert().containsExactly(
            "The eventTime column inv_code reads [i], whose columns a LEFT join masks from callers its " +
                "access policy denies: masked, the timestamp is null, and time-ordered aggregations skip " +
                "masked rows. Join it as INNER, or with accessMode RESTRICT, or drop eventTime.",
        )

        val chainedEventTime = MaskLineageFixtures.chainDef(identity = "order_id").copy(eventTime = "cost_code")
        val chainedInvalid = DatasetBinder.bind(chainedEventTime, MaskLineageFixtures.catalog())
            as DatasetBinder.Result.Invalid
        chainedInvalid.absent.assert().isFalse()
        chainedInvalid.problems.assert().containsExactly(
            "The eventTime column cost_code reads [i (through c)], whose columns a LEFT join masks from " +
                "callers its access policy denies: masked, the timestamp is null, and time-ordered aggregations " +
                "skip masked rows. Join it as INNER, or with accessMode RESTRICT, or drop eventTime.",
        )

        val withUnrelatedAbsent = MaskLineageFixtures.chainDef(identity = "order_id", withAbsentSource = true)
            .copy(eventTime = "cost_code")
        val absentInvalid = DatasetBinder.bind(withUnrelatedAbsent, MaskLineageFixtures.catalog(withAbsent = true))
            as DatasetBinder.Result.Invalid
        absentInvalid.absent.assert().isFalse()
        absentInvalid.problems.any { "The eventTime column cost_code reads [i (through c)]" in it }.assert().isTrue()

        // Guards: RESTRICT, INNER, ungoverned LEFT, and absent A.
        (
            DatasetBinder.bind(
                MaskLineageFixtures.chainDef(invoiceMode = JoinAccessMode.RESTRICT).copy(eventTime = "cost_code"),
                MaskLineageFixtures.catalog(),
            ) is DatasetBinder.Result.Bound
            ).assert().isTrue()
        (
            DatasetBinder.bind(
                MaskLineageFixtures.chainDef(invoiceKind = DatasetJoinKind.INNER).copy(eventTime = "inv_code"),
                MaskLineageFixtures.catalog(),
            ) is DatasetBinder.Result.Bound
            ).assert().isTrue()
        val aAbsent = DatasetBinder.bind(
            chainedEventTime,
            MaskLineageFixtures.catalog() + (MaskLineageFixtures.invoicesId to null),
        ) as DatasetBinder.Result.Invalid
        aAbsent.absent.assert().isTrue()
        aAbsent.problems.none { "masks from callers" in it }.assert().isTrue()
    }

    @Test
    fun `when masked source A is absent, bind reports absent true with no mask refusal`() {
        val sources = MaskLineageFixtures.catalog() + (MaskLineageFixtures.invoicesId to null)
        listOf(
            MaskLineageFixtures.chainDef(filters = listOf("i.code = 'x'")),
            MaskLineageFixtures.chainDef(costKind = DatasetJoinKind.INNER),
            MaskLineageFixtures.chainDef(
                costSourceId = MaskLineageFixtures.governedCostsId,
                costKind = DatasetJoinKind.LEFT,
                costMode = JoinAccessMode.RESTRICT,
            ),
            MaskLineageFixtures.chainDef(identity = "cost_code"),
        ).forEach { def ->
            val invalid = DatasetBinder.bind(def, sources) as DatasetBinder.Result.Invalid
            invalid.absent.assert().isTrue()
            invalid.problems.none { "masks from callers" in it }.assert().isTrue()
        }
    }
}
