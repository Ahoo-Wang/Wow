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
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetAccessRole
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
import me.ahoo.wow.analytics.catalog.api.dataset.JoinAccessMode
import me.ahoo.wow.analytics.catalog.api.dataset.PublishedDatasetAccessSource
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceAccessAttribute
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.DatasetFixtures
import me.ahoo.wow.analytics.catalog.domain.FakeCatalog
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.canonicalAccessRuleJson
import me.ahoo.wow.api.access.sha256Hex
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import org.junit.jupiter.api.Test

/**
 * Verifies governed source binding, `JoinAccessMode` validation, hidden `__access_*` view inlining,
 * and `accessSources` metadata compilation in `DatasetBinder` and `DatasetCompiler`.
 */
class GovernedDatasetAccessTest {
    private val ordersId = DatasetFixtures.id("shop__order__state")
    private val customersId = DatasetFixtures.id("crm__customer__state")
    private val storesId = DatasetFixtures.id("org__store__state")

    private fun governedSource(
        table: String,
        context: String,
        aggregate: String,
        extraColumns: List<SourceColumn> = emptyList(),
        accessAttributes: List<SourceAccessAttribute> = listOf(
            SourceAccessAttribute("owner", "string"),
            SourceAccessAttribute("space", "string"),
            SourceAccessAttribute("department", "string"),
        ),
        includeAccessColumns: Boolean = true,
        sensitivity: List<FieldSensitivity> = emptyList(),
        policyMode: String = "declarative",
        policyDigest: String = "abc123",
        policyRule: String = """{"kind":"allow"}""",
        access: String = "policy",
    ): SourceState = SourceState().apply {
        val baseColumns = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("aggregate_id", "String"),
            SourceColumn("owner_id", "String"),
            SourceColumn("space_id", "String"),
        )
        val accessCols = if (includeAccessColumns) {
            listOf(SourceColumn("access", "String")) + accessAttributes.map { attr ->
                val chType = when (attr.type) {
                    "integer" -> if (attr.multiple) "Array(Int64)" else "Nullable(Int64)"
                    "boolean" -> if (attr.multiple) "Array(Bool)" else "Nullable(Bool)"
                    else -> if (attr.multiple) "Array(String)" else "Nullable(String)"
                }
                SourceColumn("access_${attr.name}", chType)
            }
        } else {
            emptyList()
        }
        onSourcing(
            WowEnrichmentAdopted(
                connection = FakeCatalog.CONNECTION,
                engine = "clickhouse",
                database = FakeCatalog.DATABASE,
                table = table,
                tableUuid = "uuid-$table",
                tableEngine = "ReplacingMergeTree",
                columns = baseColumns + accessCols + extraColumns,
                enrichment = WowEnrichment(
                    service = "$context-service",
                    context = context,
                    aggregate = aggregate,
                    role = "state",
                    ownership = "owner",
                    fingerprint = "fp-$table",
                    writer = "wow_sink",
                    writtenAt = "2026-12-15 00:00:00.000",
                    access = access,
                    accessAttributes = accessAttributes,
                    accessPolicyMode = policyMode,
                    accessPolicyDigest = policyDigest,
                    accessPolicyRule = policyRule,
                ),
                tenantColumn = "tenant_id",
                ownerColumn = "owner_id",
                spaceColumn = "space_id",
                sensitivity = sensitivity,
                describedColumns = baseColumns + accessCols + extraColumns,
                tableReadMode = TableReadMode.FINAL,
            ),
        )
    }

    private fun sources(): Map<String, SourceState> = mapOf(
        ordersId to governedSource(
            table = "shop__order__state",
            context = "shop",
            aggregate = "order",
            extraColumns = listOf(
                SourceColumn("customer_id", "String"),
                SourceColumn("store_id", "String"),
                SourceColumn("amount", "Decimal(18, 2)"),
            ),
            accessAttributes = listOf(
                SourceAccessAttribute("owner", "string"),
                SourceAccessAttribute("space", "string"),
                SourceAccessAttribute("department", "string"),
            ),
        ),
        customersId to governedSource(
            table = "crm__customer__state",
            context = "crm",
            aggregate = "customer",
            extraColumns = listOf(
                SourceColumn("vip_level", "String"),
                SourceColumn("phone", "String"),
            ),
            accessAttributes = listOf(
                SourceAccessAttribute("owner", "string"),
                SourceAccessAttribute("space", "string"),
                SourceAccessAttribute("region", "string"),
            ),
            sensitivity = listOf(FieldSensitivity("phone", SensitivityLevel.CONFIDENTIAL)),
        ),
        storesId to governedSource(
            table = "org__store__state",
            context = "org",
            aggregate = "store",
            extraColumns = listOf(
                SourceColumn("store_name", "String"),
                SourceColumn("manager_phone", "String"),
            ),
            accessAttributes = listOf(
                SourceAccessAttribute("owner", "string"),
                SourceAccessAttribute("space", "string"),
            ),
            sensitivity = listOf(FieldSensitivity("manager_phone", SensitivityLevel.DISPLAY)),
        ),
    )

    @Test
    fun `compiles governed wide-table view with hidden __access_* columns absent from exposed fields`() {
        val definition = DatasetDefinition(
            sources = listOf(
                DatasetSource("o", ordersId),
                DatasetSource("c", customersId),
            ),
            subject = "o",
            joins = listOf(
                DatasetJoin(
                    alias = "c",
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "c.tenant_id"),
                        DatasetJoinKey("o.customer_id", "c.aggregate_id"),
                    ),
                    kind = DatasetJoinKind.LEFT,
                ),
            ),
            columns = listOf(
                DatasetColumn("order_id", from = "o.aggregate_id"),
                DatasetColumn("amount", from = "o.amount"),
                DatasetColumn("vip_level", from = "c.vip_level"),
                DatasetColumn("label", expression = "concat(o.aggregate_id, ':', c.vip_level)"),
            ),
            identity = "order_id",
        )
        val compiled = DatasetCompiler.compile(definition, sources(), "bi", "order_overview", 1)
        val artifact = (compiled as DatasetCompilation.Compiled).artifact

        // Hidden __access_* columns are inlined in SQL SELECT for both o and c.
        artifact.select.assert()
            .contains("`o`.`access` AS `__access_o__raw`")
            .contains("`o`.`access_owner` AS `__access_o_owner`")
            .contains("`o`.`access_space` AS `__access_o_space`")
            .contains("`o`.`access_department` AS `__access_o_department`")
            .contains("`c`.`access` AS `__access_c__raw`")
            .contains("`c`.`access_region` AS `__access_c_region`")
            .contains("SETTINGS join_use_nulls = 1")

        // CRITICAL: hidden __access_* columns MUST NEVER appear in exposed DatasetArtifact.fields.
        artifact.fields.map { it.name }.assert().containsExactly("order_id", "amount", "vip_level", "label")
        artifact.fields.none { it.name.startsWith("__access_") }.assert().isTrue()

        // accessSources records join role, default MASK_COLUMNS on LEFT JOIN, prefix, and dependent columns.
        artifact.accessSources.size.assert().isEqualTo(2)
        val primary = artifact.accessSources[0]
        primary.alias.assert().isEqualTo("o")
        primary.service.assert().isEqualTo("shop-service")
        primary.role.assert().isEqualTo(DatasetAccessRole.PRIMARY)
        primary.accessMode.assert().isEqualTo(JoinAccessMode.RESTRICT)
        primary.accessColumnPrefix.assert().isEqualTo("__access_o_")
        primary.rawAccessColumn.assert().isEqualTo("__access_o__raw")
        primary.dependentColumns.assert().containsExactly("order_id", "amount", "label")

        val joined = artifact.accessSources[1]
        joined.alias.assert().isEqualTo("c")
        joined.service.assert().isEqualTo("crm-service")
        joined.role.assert().isEqualTo(DatasetAccessRole.LEFT)
        joined.accessMode.assert().isEqualTo(JoinAccessMode.MASK_COLUMNS)
        joined.accessColumnPrefix.assert().isEqualTo("__access_c_")
        joined.rawAccessColumn.assert().isEqualTo("__access_c__raw")
        joined.dependentColumns.assert().containsExactly("vip_level", "label")
    }

    /** The customers as an aggregate without an access policy: read by their own owner and space. */
    private fun withDefaultCustomers(): Map<String, SourceState> {
        val customers = governedSource(
            table = "crm__customer__state",
            context = "crm",
            aggregate = "customer",
            extraColumns = listOf(SourceColumn("vip_level", "String")),
            accessAttributes = OWNER_AND_SPACE,
            policyMode = "",
            policyDigest = "",
            policyRule = "",
            access = "default",
        )
        return sources() + (customersId to customers)
    }

    @Test
    fun `a joined source of the default rule is held to its own owner and space beside a governed subject`() {
        listOf(
            Triple(DatasetJoinKind.INNER, null, JoinAccessMode.RESTRICT),
            Triple(DatasetJoinKind.LEFT, null, JoinAccessMode.MASK_COLUMNS),
            Triple(DatasetJoinKind.LEFT, JoinAccessMode.RESTRICT, JoinAccessMode.RESTRICT),
        ).forEach { (kind, mode, effective) ->
            val definition = DatasetDefinition(
                sources = listOf(DatasetSource("o", ordersId), DatasetSource("c", customersId)),
                subject = "o",
                joins = listOf(
                    DatasetJoin(
                        alias = "c",
                        on = listOf(
                            DatasetJoinKey("o.tenant_id", "c.tenant_id"),
                            DatasetJoinKey("o.customer_id", "c.aggregate_id"),
                        ),
                        kind = kind,
                        accessMode = mode,
                    ),
                ),
                columns = listOf(
                    DatasetColumn("order_id", from = "o.aggregate_id"),
                    DatasetColumn("vip_level", from = "c.vip_level"),
                ),
            )
            val compiled = DatasetCompiler.compile(definition, withDefaultCustomers(), "bi", "order_overview", 1)
            val artifact = (compiled as DatasetCompilation.Compiled).artifact
            artifact.accessSources.map { it.alias }.assert().containsExactly("o", "c")
            val joined = artifact.accessSources.last()
            joined.accessMode.assert().describedAs("$kind $mode").isEqualTo(effective)
            joined.assertOwnerAndSpace()
            artifact.select.assert()
                .contains("`c`.`access` AS `__access_c__raw`")
                .contains("`c`.`access_owner` AS `__access_c_owner`")
                .contains("`c`.`access_space` AS `__access_c_space`")
        }
    }

    @Test
    fun `a rollup over a source of the default rule keeps the owner and space of each record`() {
        val definition = DatasetDefinition(
            sources = listOf(DatasetSource("o", ordersId)),
            subject = "o",
            rollups = listOf(
                DatasetRollup(
                    alias = "c",
                    sourceId = customersId,
                    groupBy = listOf(
                        DatasetRollupKey("tenant_id", "c.tenant_id"),
                        DatasetRollupKey("id", "c.aggregate_id")
                    ),
                    metrics = listOf(DatasetRollupMetric("customers", DatasetRollupFunction.COUNT)),
                ),
            ),
            joins = listOf(
                DatasetJoin(
                    alias = "c",
                    on = listOf(DatasetJoinKey("o.tenant_id", "c.tenant_id"), DatasetJoinKey("o.customer_id", "c.id")),
                    kind = DatasetJoinKind.LEFT,
                ),
            ),
            columns = listOf(DatasetColumn("customers", from = "c.customers")),
        )
        val compiled = DatasetCompiler.compile(definition, withDefaultCustomers(), "bi", "order_customers", 1)
        val artifact = (compiled as DatasetCompilation.Compiled).artifact
        val rolledUp = artifact.accessSources.single { it.alias == "c" }
        rolledUp.accessMode.assert().isEqualTo(JoinAccessMode.MASK_COLUMNS)
        rolledUp.dependentColumns.assert().containsExactly("customers")
        rolledUp.assertOwnerAndSpace()
        artifact.select.assert().contains("`__access_c__records`")
    }

    /** The rule and digest a node takes are those of the default rule written as any policy's is. */
    @OptIn(InternalWowApi::class)
    private fun PublishedDatasetAccessSource.assertOwnerAndSpace() {
        val rule = canonicalAccessRuleJson(AccessRule.OwnerAndSpace)
        attributes.assert().isEqualTo(OWNER_AND_SPACE)
        policyMode.assert().isEqualTo("declarative")
        policyRule.assert().isEqualTo(rule)
        policyDigest.assert().isEqualTo(sha256Hex(rule))
    }

    @Test
    fun `rejects MASK_COLUMNS on INNER JOIN, reserved __access_ columns, and missing access metadata fail-closed`() {
        val innerMask = DatasetDefinition(
            sources = listOf(DatasetSource("o", ordersId), DatasetSource("c", customersId)),
            subject = "o",
            joins = listOf(
                DatasetJoin(
                    alias = "c",
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "c.tenant_id"),
                        DatasetJoinKey("o.customer_id", "c.aggregate_id"),
                    ),
                    kind = DatasetJoinKind.INNER,
                    accessMode = JoinAccessMode.MASK_COLUMNS,
                ),
            ),
            columns = listOf(DatasetColumn("amount", from = "o.amount")),
        )
        val innerRes = DatasetBinder.bind(innerMask, sources()) as DatasetBinder.Result.Invalid
        innerRes.problems.joinToString(" ").assert().contains("MASK_COLUMNS")

        val reservedCol = DatasetDefinition(
            sources = listOf(DatasetSource("o", ordersId)),
            subject = "o",
            columns = listOf(DatasetColumn("__access_o_department", from = "o.amount")),
        )
        val reservedRes = DatasetBinder.bind(reservedCol, sources()) as DatasetBinder.Result.Invalid
        reservedRes.problems.joinToString(" ").assert().contains("__access_")

        // Governed source missing physical access columns fails closed: that is no absence.
        val missingCols = mapOf(
            ordersId to governedSource("shop__order__state", "shop", "order", includeAccessColumns = false),
        )
        val missingRes = DatasetBinder.bind(
            DatasetDefinition(
                sources = listOf(DatasetSource("o", ordersId)),
                subject = "o",
                columns = listOf(DatasetColumn("id", from = "o.aggregate_id")),
            ),
            missingCols,
        ) as DatasetBinder.Result.Invalid
        missingRes.absent.assert().isFalse()
    }

    @Test
    fun `REFERENCE_ONLY requires approval, exempts hidden access inlining, and forbids sensitive columns`() {
        val nonSensitiveRef = DatasetDefinition(
            sources = listOf(DatasetSource("o", ordersId), DatasetSource("s", storesId)),
            subject = "o",
            joins = listOf(
                DatasetJoin(
                    alias = "s",
                    on = listOf(
                        DatasetJoinKey("o.tenant_id", "s.tenant_id"),
                        DatasetJoinKey("o.store_id", "s.aggregate_id"),
                    ),
                    kind = DatasetJoinKind.LEFT,
                    accessMode = JoinAccessMode.REFERENCE_ONLY,
                ),
            ),
            columns = listOf(
                DatasetColumn("amount", from = "o.amount"),
                DatasetColumn("store_name", from = "s.store_name"),
            ),
        )
        val compiled = DatasetCompiler.compile(nonSensitiveRef, sources(), "bi", "order_stores", 1)
        val artifact = (compiled as DatasetCompilation.Compiled).artifact
        artifact.approvals.assert().contains(DatasetApproval.PolicyExempted("s", "org.store"))
        artifact.select.assert().doesNotContain("__access_s_")
        val storeAccess = artifact.accessSources.single { it.alias == "s" }
        storeAccess.service.assert().isEqualTo("org-service")
        storeAccess.accessMode.assert().isEqualTo(JoinAccessMode.REFERENCE_ONLY)
        storeAccess.accessColumnPrefix.assert().isNull()

        // Projecting a sensitive column from a REFERENCE_ONLY source is hard-rejected.
        val sensitiveRef = nonSensitiveRef.copy(
            columns = nonSensitiveRef.columns + DatasetColumn("manager_phone", from = "s.manager_phone"),
        )
        val rejected = DatasetBinder.bind(sensitiveRef, sources()) as DatasetBinder.Result.Invalid
        rejected.problems.joinToString(" ").assert().contains("REFERENCE_ONLY").contains("manager_phone")

        // Filtering on a sensitive column of a REFERENCE_ONLY source is also hard-rejected.
        val sensitiveFilter = nonSensitiveRef.copy(filters = listOf("s.manager_phone = '123'"))
        val filterRejected = DatasetBinder.bind(sensitiveFilter, sources()) as DatasetBinder.Result.Invalid
        filterRejected.problems.joinToString(" ").assert().contains("REFERENCE_ONLY")
    }

    @Test
    fun `hidden access column collisions across aliases are rejected`() {
        val aSource = governedSource(
            "shop__a__state",
            "shop",
            "a",
            accessAttributes = listOf(SourceAccessAttribute("b_c", "string", false)),
        )
        val abSource = governedSource(
            "shop__ab__state",
            "shop",
            "ab",
            accessAttributes = listOf(SourceAccessAttribute("c", "string", false)),
        )
        val collisionDef = DatasetDefinition(
            sources = listOf(DatasetSource("a", "w:db:a"), DatasetSource("a_b", "w:db:ab")),
            subject = "a",
            joins = listOf(
                DatasetJoin(
                    alias = "a_b",
                    on = listOf(DatasetJoinKey("a.tenant_id", "a_b.tenant_id")),
                    kind = DatasetJoinKind.LEFT,
                ),
            ),
            columns = listOf(DatasetColumn("id", from = "a.aggregate_id")),
        )
        val collision = DatasetBinder.bind(collisionDef, mapOf("w:db:a" to aSource, "w:db:ab" to abSource))
            as DatasetBinder.Result.Invalid
        collision.problems.joinToString(" ").assert().contains("__access_a_b_c").contains("collides")
    }

    /** A node takes a column of the raw name for the access of one row, so another alias must not give it to a rollup. */
    @Test
    fun `a rollup's hidden access column collides with another alias's attribute`() {
        listOf("records", "raw").forEach { attribute ->
            val order = governedSource(
                "shop__order__state",
                "shop",
                "order",
                accessAttributes = listOf(SourceAccessAttribute(attribute, "string")),
            )
            val definition = DatasetDefinition(
                sources = listOf(DatasetSource("pay_", "w:db:order")),
                subject = "pay_",
                rollups = listOf(
                    DatasetRollup(
                        alias = "pay",
                        sourceId = customersId,
                        groupBy = listOf(DatasetRollupKey("tenant_id", "pay.tenant_id")),
                        metrics = listOf(DatasetRollupMetric("customers", DatasetRollupFunction.COUNT)),
                    ),
                ),
                joins = listOf(DatasetJoin("pay", on = listOf(DatasetJoinKey("pay_.tenant_id", "pay.tenant_id")))),
                columns = listOf(DatasetColumn("customers", from = "pay.customers")),
            )
            val bound = DatasetBinder.bind(definition, sources() + ("w:db:order" to order))
            (bound as DatasetBinder.Result.Invalid).problems.assert().containsExactly(
                "Hidden access column __access_pay__$attribute collides between aliases pay_ and pay.",
            )
        }
    }

    private companion object {
        val OWNER_AND_SPACE = listOf(SourceAccessAttribute("owner", "string"), SourceAccessAttribute("space", "string"))
    }
}
