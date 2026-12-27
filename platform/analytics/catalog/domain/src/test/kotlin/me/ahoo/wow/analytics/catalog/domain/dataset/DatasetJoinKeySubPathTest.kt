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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetReadUse
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollup
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupFunction
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupKey
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetRollupMetric
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSensitiveValue
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetSource
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetUnnest
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceSensitivity
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test

/**
 * Nested JSON sub-path join keys in [DatasetBinder] and [DatasetCompiler] (#9626):
 * verifies left, right, both-sides, native JSON, unnest, SQL escaping, `FINAL` column pruning,
 * tenant-key spoofing defense, sensitivity lineage, and fail-closed validation.
 */
class DatasetJoinKeySubPathTest {
    private val poId = DatasetFixtures.id("erp__purchase_order__state")
    private val supId = DatasetFixtures.id("erp__supplier__state")
    private val invId = DatasetFixtures.id("erp__invoice__state")
    private val jsonPoId = DatasetFixtures.id("erp__json_po")
    private val jsonSupId = DatasetFixtures.id("erp__json_sup")

    private fun wowSource(
        table: String,
        aggregate: String,
        declaredPaths: List<String>,
        sensitive: List<FieldSensitivity> = emptyList(),
        columns: List<SourceColumn> = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("version", "UInt32"),
            SourceColumn("state", "String"),
        ) + DatasetFixtures.ACCESS_COLUMNS,
    ): SourceState = SourceState().apply {
        val claimed = SourceSensitivity.claimed(sensitive, columns)
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = table,
                tableUuid = "uuid-$aggregate",
                tableEngine = "ReplacingMergeTree",
                columns = columns,
                enrichment = WowEnrichment(
                    service = "erp-service",
                    context = "erp",
                    aggregate = aggregate,
                    role = "state",
                    ownership = "TENANT",
                    fingerprint = "fp-$aggregate",
                    writer = "wow_sink",
                    writtenAt = "t",
                    access = "default",
                ),
                tenantColumn = "tenant_id",
                sensitivity = claimed,
                claimed = claimed,
                declaredPaths = declaredPaths,
                describedColumns = columns,
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }

    private fun poSource(): SourceState = wowSource(
        table = "erp__purchase_order__state",
        aggregate = "purchase_order",
        declaredPaths = listOf(
            "state.supplierBusinessPartner",
            "state.supplierBusinessPartner.id",
            "state.supplierBusinessPartner.code",
            "state.contact",
            "state.contact.phone",
            "state.supplier's key",
            "state.supplier's key.id",
            "state.items",
            "state.items.supplier",
            "state.items.supplier.id",
        ),
        sensitive = listOf(
            FieldSensitivity("state.contact.phone", SensitivityLevel.DISPLAY, keepPrefix = 3),
        ),
    )

    private fun supplierSource(): SourceState = wowSource(
        table = "erp__supplier__state",
        aggregate = "supplier",
        declaredPaths = listOf(
            "state.name",
            "state.profile",
            "state.profile.code",
            "state.secretCode",
        ),
        sensitive = listOf(
            FieldSensitivity("state.secretCode", SensitivityLevel.CONFIDENTIAL),
        ),
    )

    private fun invoiceSource(): SourceState = wowSource(
        table = "erp__invoice__state",
        aggregate = "invoice",
        declaredPaths = listOf(
            "state.purchaseOrder",
            "state.purchaseOrder.id",
            "state.total",
        ),
    )

    private fun jsonAnalystSource(table: String): SourceState = DatasetFixtures.analyst(
        table = table,
        columns = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("id", "String"),
            SourceColumn("payload", "JSON"),
            SourceColumn("title", "String"),
        ),
        tenant = "tenant_id",
    )

    @Test
    fun `should bind and compile nested JSON sub-path join keys on left, right, and both sides`() {
        val sources = mapOf(poId to poSource(), supId to supplierSource(), invId to invoiceSource())
        val definition = DatasetDefinition(
            sources = listOf(
                DatasetSource("po", poId),
                DatasetSource("sup", supId),
                DatasetSource("inv", invId),
            ),
            subject = "po",
            joins = listOf(
                DatasetJoin(
                    alias = "sup",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "sup.tenant_id"),
                        DatasetJoinKey("po.state.supplierBusinessPartner.id", "sup.aggregate_id"),
                        DatasetJoinKey("po.state.supplierBusinessPartner.code", "sup.state.profile.code"),
                    ),
                ),
                DatasetJoin(
                    alias = "inv",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "inv.tenant_id"),
                        DatasetJoinKey("po.aggregate_id", "inv.state.purchaseOrder.id"),
                    ),
                ),
            ),
            // Project only top-level columns to verify readOf still selects `state` in FINAL subqueries.
            columns = listOf(
                DatasetColumn("po_id", from = "po.aggregate_id"),
                DatasetColumn("sup_id", from = "sup.aggregate_id"),
                DatasetColumn("inv_id", from = "inv.aggregate_id"),
            ),
            identity = "po_id",
        )
        val compiled = DatasetCompiler.compile(definition, sources, "erp", "po_supplier_invoice", 1)
            as DatasetCompilation.Compiled
        val sql = compiled.artifact.select
        sql.assert().contains(
            "ON `po`.`tenant_id` = `sup`.`tenant_id` AND " +
                "nullIf(JSONExtractString(`po`.`state`, 'supplierBusinessPartner', 'id'), '') = `sup`.`aggregate_id` AND " +
                "nullIf(JSONExtractString(`po`.`state`, 'supplierBusinessPartner', 'code'), '') = " +
                "nullIf(JSONExtractString(`sup`.`state`, 'profile', 'code'), '')",
        )
        sql.assert().contains(
            "ON `po`.`tenant_id` = `inv`.`tenant_id` AND " +
                "`po`.`aggregate_id` = nullIf(JSONExtractString(`inv`.`state`, 'purchaseOrder', 'id'), '')",
        )
        // Each FINAL subquery selects `state` because its join key reads a sub-path inside `state`.
        val db = FakeCatalog.DATABASE
        sql.assert().contains(
            "SELECT `tenant_id`, `aggregate_id`, `state` FROM `$db`.`erp__purchase_order__state` FINAL",
        )
        // A joined one is held to its own owner and space, so it is read with them.
        listOf("supplier", "invoice").forEach { joined ->
            sql.assert().contains(
                "SELECT `tenant_id`, `aggregate_id`, `state`, `access`, `access_owner`, `access_space` " +
                    "FROM `$db`.`erp__${joined}__state` FINAL",
            )
        }
    }

    @Test
    fun `should compile native JSON subcolumn syntax and escape quoted segments in join keys`() {
        val jsonSources = mapOf(
            jsonPoId to jsonAnalystSource("erp__json_po"),
            jsonSupId to jsonAnalystSource("erp__json_sup"),
        )
        val jsonDef = DatasetDefinition(
            sources = listOf(DatasetSource("po", jsonPoId), DatasetSource("sup", jsonSupId)),
            subject = "po",
            joins = listOf(
                DatasetJoin(
                    alias = "sup",
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "sup.tenant_id"),
                        DatasetJoinKey("po.payload.supplier.id", "sup.payload.key.id"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("po_id", from = "po.id"), DatasetColumn("sup_title", from = "sup.title")),
        )
        val jsonCompiled = DatasetCompiler.compile(jsonDef, jsonSources, "erp", "json_join", 1)
            as DatasetCompilation.Compiled
        jsonCompiled.artifact.select.assert().contains(
            "ON `po`.`tenant_id` = `sup`.`tenant_id` AND `po`.`payload`.`supplier`.`id` = `sup`.`payload`.`key`.`id`",
        )

        // Backtick-quoted JSON key segment containing a single quote must be SQL-escaped.
        val quotedDef = DatasetDefinition(
            sources = listOf(DatasetSource("po", poId), DatasetSource("sup", supId)),
            subject = "po",
            joins = listOf(
                DatasetJoin(
                    alias = "sup",
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "sup.tenant_id"),
                        DatasetJoinKey("po.state.`supplier's key`.id", "sup.aggregate_id"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("po_id", from = "po.aggregate_id")),
        )
        val quotedCompiled = DatasetCompiler.compile(
            quotedDef,
            mapOf(poId to poSource(), supId to supplierSource()),
            "erp",
            "quoted_join",
            1,
        ) as DatasetCompilation.Compiled
        quotedCompiled.artifact.select.assert().contains(
            "nullIf(JSONExtractString(`po`.`state`, 'supplier\\'s key', 'id'), '') = `sup`.`aggregate_id`",
        )
    }

    @Test
    fun `should reject tenant key spoofing via JSON sub-paths on tenant column`() {
        val sources = mapOf(
            jsonPoId to jsonAnalystSource("erp__json_po"),
            jsonSupId to jsonAnalystSource("erp__json_sup"),
        )
        val leftSpoof = DatasetDefinition(
            sources = listOf(DatasetSource("po", jsonPoId), DatasetSource("sup", jsonSupId)),
            subject = "po",
            joins = listOf(
                DatasetJoin(
                    alias = "sup",
                    on = listOf(
                        DatasetJoinKey("po.tenant_id.sub", "sup.tenant_id"),
                        DatasetJoinKey("po.id", "sup.id"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("po_id", from = "po.id")),
        )
        (DatasetBinder.bind(leftSpoof, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("keys on no tenant")

        val rightSpoof = leftSpoof.copy(
            joins = listOf(
                DatasetJoin(
                    alias = "sup",
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "sup.tenant_id.sub"),
                        DatasetJoinKey("po.id", "sup.id"),
                    ),
                ),
            ),
        )
        (DatasetBinder.bind(rightSpoof, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("keys on no tenant")
    }

    @Test
    fun `should enforce sensitivity approval and REFERENCE_ONLY protection on nested join keys`() {
        val sources = mapOf(poId to poSource(), supId to supplierSource())
        val sensitiveLeft = DatasetDefinition(
            sources = listOf(DatasetSource("po", poId), DatasetSource("sup", supId)),
            subject = "po",
            joins = listOf(
                DatasetJoin(
                    alias = "sup",
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "sup.tenant_id"),
                        DatasetJoinKey("po.state.contact.phone", "sup.aggregate_id"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("po_id", from = "po.aggregate_id")),
        )
        val bound = (DatasetBinder.bind(sensitiveLeft, sources) as DatasetBinder.Result.Bound).dataset
        bound.approvals.single().assert().isEqualTo(
            DatasetApproval.SensitiveRead(
                DatasetReadUse.JOIN_KEY,
                "sup",
                values = listOf(DatasetSensitiveValue("po.state.contact.phone", SensitivityLevel.DISPLAY)),
            ),
        )

        val refOnlySensitiveRight = DatasetDefinition(
            sources = listOf(DatasetSource("po", poId), DatasetSource("sup", supId)),
            subject = "po",
            joins = listOf(
                DatasetJoin(
                    alias = "sup",
                    kind = DatasetJoinKind.LEFT,
                    accessMode = JoinAccessMode.REFERENCE_ONLY,
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "sup.tenant_id"),
                        DatasetJoinKey("po.state.supplierBusinessPartner.code", "sup.state.secretCode"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("po_id", from = "po.aggregate_id")),
        )
        (DatasetBinder.bind(refOnlySensitiveRight, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("REFERENCE_ONLY").contains("sup.state.secretCode (CONFIDENTIAL)")
    }

    @Test
    fun `should name the sensitive values a join keys on whatever its access mode`() {
        val sources = mapOf(poId to poSource(), supId to supplierSource(), invId to invoiceSource())
        val phone = DatasetJoinKey("po.state.contact.phone", "sup.aggregate_id")
        val exempt = DatasetApproval.PolicyExempted("sup", "erp.supplier")
        val keyed = DatasetApproval.SensitiveRead(
            DatasetReadUse.JOIN_KEY,
            "sup",
            values = listOf(DatasetSensitiveValue("po.state.contact.phone", SensitivityLevel.DISPLAY)),
        )
        fun approvals(join: DatasetJoin, unnests: List<DatasetUnnest> = emptyList()): List<DatasetApproval> {
            val definition = DatasetDefinition(
                sources = listOf(DatasetSource("po", poId), DatasetSource("sup", supId)),
                subject = "po",
                unnests = unnests,
                joins = listOf(join),
                columns = listOf(DatasetColumn("sup_id", from = "sup.aggregate_id")),
            )
            return (DatasetBinder.bind(definition, sources) as DatasetBinder.Result.Bound).dataset.approvals
        }
        fun join(kind: DatasetJoinKind, mode: JoinAccessMode?, key: DatasetJoinKey) = DatasetJoin(
            alias = "sup",
            on = listOf(DatasetJoinKey("po.tenant_id", "sup.tenant_id"), key),
            kind = kind,
            accessMode = mode,
        )

        listOf(
            join(DatasetJoinKind.INNER, JoinAccessMode.REFERENCE_ONLY, phone) to listOf(exempt, keyed),
            join(DatasetJoinKind.LEFT, JoinAccessMode.REFERENCE_ONLY, phone) to listOf(exempt, keyed),
            join(DatasetJoinKind.INNER, JoinAccessMode.RESTRICT, phone) to listOf(keyed),
            join(DatasetJoinKind.LEFT, JoinAccessMode.MASK_COLUMNS, phone) to listOf(keyed),
            join(DatasetJoinKind.INNER, null, phone) to listOf(keyed),
            // No sensitive key: the exemption alone.
            join(
                DatasetJoinKind.INNER,
                JoinAccessMode.REFERENCE_ONLY,
                DatasetJoinKey("po.state.supplierBusinessPartner.id", "sup.aggregate_id"),
            ) to listOf(exempt),
        ).forEach { (join, expected) -> approvals(join).assert().describedAs("$join").isEqualTo(expected) }
    }

    @Test
    fun `should reject undeclared Wow sub-paths and non-JSON sub-paths in join keys`() {
        val sources = mapOf(poId to poSource(), supId to supplierSource())
        val undeclaredLeft = DatasetDefinition(
            sources = listOf(DatasetSource("po", poId), DatasetSource("sup", supId)),
            subject = "po",
            joins = listOf(
                DatasetJoin(
                    alias = "sup",
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "sup.tenant_id"),
                        DatasetJoinKey("po.state.undeclared.id", "sup.aggregate_id"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("po_id", from = "po.aggregate_id")),
        )
        (DatasetBinder.bind(undeclaredLeft, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("state.undeclared.id is not declared by the schema of erp.purchase_order")

        val undeclaredRight = undeclaredLeft.copy(
            joins = listOf(
                DatasetJoin(
                    alias = "sup",
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "sup.tenant_id"),
                        DatasetJoinKey("po.aggregate_id", "sup.state.hidden.id"),
                    ),
                ),
            ),
        )
        (DatasetBinder.bind(undeclaredRight, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("state.hidden.id is not declared by the schema of erp.supplier")

        val nonJsonColumn = undeclaredLeft.copy(
            joins = listOf(
                DatasetJoin(
                    alias = "sup",
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "sup.tenant_id"),
                        DatasetJoinKey("po.version.sub", "sup.aggregate_id"),
                    ),
                ),
            ),
        )
        (DatasetBinder.bind(nonJsonColumn, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("version is UInt32, not a JSON value with a path inside")
    }

    @Test
    fun `should reject sub-paths on rollup output join keys`() {
        val sources = mapOf(poId to poSource(), invId to invoiceSource())
        val rollupSubPath = DatasetDefinition(
            sources = listOf(DatasetSource("po", poId)),
            subject = "po",
            rollups = listOf(
                DatasetRollup(
                    alias = "inv_r",
                    sourceId = invId,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "inv_r.tenant_id"),
                        DatasetRollupKey("po_id", "inv_r.state.purchaseOrder.id"),
                    ),
                    metrics = listOf(DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT)),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "inv_r",
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "inv_r.tenant_id"),
                        DatasetJoinKey("po.aggregate_id", "inv_r.po_id.sub"),
                    ),
                ),
            ),
            columns = listOf(DatasetColumn("po_id", from = "po.aggregate_id")),
        )
        (DatasetBinder.bind(rollupSubPath, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("rollup column po_id has no sub-path")
    }

    @Test
    fun `should support declared nested unnest sub-path join keys and reject undeclared ones`() {
        val sources = mapOf(poId to poSource(), supId to supplierSource())
        val valid = DatasetDefinition(
            sources = listOf(DatasetSource("po", poId), DatasetSource("sup", supId)),
            subject = "po",
            unnests = listOf(DatasetUnnest("item", "po.state.items")),
            joins = listOf(
                DatasetJoin(
                    alias = "sup",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "sup.tenant_id"),
                        DatasetJoinKey("item.supplier.id", "sup.aggregate_id"),
                    ),
                ),
            ),
            columns = listOf(
                DatasetColumn("po_id", from = "po.aggregate_id"),
                DatasetColumn("sup_name", from = "sup.state.name"),
            ),
        )
        val compiled = DatasetCompiler.compile(valid, sources, "erp", "po_item_sup", 1) as DatasetCompilation.Compiled
        compiled.artifact.select.assert().contains(
            "nullIf(JSONExtractString(`item`, 'supplier', 'id'), '') = `sup`.`aggregate_id`",
        )

        val undeclared = valid.copy(
            joins = listOf(
                DatasetJoin(
                    alias = "sup",
                    kind = DatasetJoinKind.LEFT,
                    on = listOf(
                        DatasetJoinKey("po.tenant_id", "sup.tenant_id"),
                        DatasetJoinKey("item.supplier.undeclared", "sup.aggregate_id"),
                    ),
                ),
            ),
        )
        (DatasetBinder.bind(undeclared, sources) as DatasetBinder.Result.Invalid).problems.single()
            .assert().contains("state.items.supplier.undeclared is not declared by the schema of erp.purchase_order")
    }
}
