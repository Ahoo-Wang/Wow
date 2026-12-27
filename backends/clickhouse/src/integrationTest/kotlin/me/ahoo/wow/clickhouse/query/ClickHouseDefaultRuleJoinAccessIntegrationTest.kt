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

package me.ahoo.wow.clickhouse.query

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.AccessQueryPolicy
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * The default rule of a joined source on a ClickHouse server: an aggregate without an access policy is read by its own
 * owner and space, joined to a wide table or rolled up beside it, whoever may read the table's subject. The views are
 * those the analytics catalog compiles for a joined source of the rule `owner-and-space`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClickHouseDefaultRuleJoinAccessIntegrationTest {
    /** Reads what `u1` owns, in every space. */
    private val owner = caller(Scope(ownerId = "u1"))

    /** Reads what is in the space `s1`, whoever owns it. */
    private val space = caller(Scope(spaceId = "s1"), tenantLevel = true)

    /** Reads the whole tenant. */
    private val tenant = caller(Scope.NONE, tenantLevel = true)

    /** Owns nothing, and does not reach the tenant. */
    private val nobody = caller(Scope.NONE)

    private fun caller(scope: Scope, tenantLevel: Boolean = false) =
        QueryCaller.of(Caller.of(tenantId = "t1", scope = scope, subject = "ada", tenantLevel = tenantLevel))

    @BeforeAll
    fun createViews() {
        execute("DROP DATABASE IF EXISTS $DB")
        execute("CREATE DATABASE $DB")
        execute("CREATE TABLE $DB.orders (tenant_id String, id String) ENGINE = MergeTree ORDER BY id")
        listOf("invoices", "payments").forEach { table ->
            execute(
                "CREATE TABLE $DB.$table (tenant_id String, order_id String, total Int64, access String, " +
                    "access_owner Nullable(String), access_space Nullable(String)) ENGINE = MergeTree ORDER BY order_id",
            )
        }
        execute(
            "INSERT INTO $DB.orders VALUES ('t1', 'mine'), ('t1', 'theirs'), ('t1', 'elsewhere'), " +
                "('t1', 'tenants'), ('t1', 'without')",
        )
        execute(
            "INSERT INTO $DB.invoices VALUES " + listOf(
                row("mine", 1, "u1", "s1"),
                row("theirs", 2, "u2", "s1"),
                row("elsewhere", 4, "u1", "s2"),
                row("tenants", 8, null, null),
            ).joinToString(),
        )
        // Two payments of one owner and space, two of different owners in one space, and one in another space.
        execute(
            "INSERT INTO $DB.payments VALUES " + listOf(
                row("mine", 1, "u1", "s1"),
                row("mine", 2, "u1", "s1"),
                row("theirs", 4, "u1", "s1"),
                row("theirs", 8, "u2", "s1"),
                row("elsewhere", 16, "u1", "s2"),
            ).joinToString(),
        )
        listOf("LEFT", "INNER").forEach { join ->
            execute(viewOf("joined", join, INVOICES))
            execute(viewOf("rolled_up", join, PAYMENTS))
        }
    }

    private fun execute(sql: String) = ClickHouseContainers.execute(sql)

    /** A row of a joined table as the Sink stamps it: the owner and space in `access`, and in a column each. */
    private fun row(order: String, total: Int, owner: String?, space: String?): String {
        fun json(value: String?) = value?.let { "\"$it\"" } ?: "null"
        fun sql(value: String?) = value?.let { "'$it'" } ?: "NULL"
        return "('t1', '$order', $total, '{\"owner\":${json(
            owner
        )},\"space\":${json(space)}}', ${sql(owner)}, ${sql(space)})"
    }

    private fun viewOf(name: String, join: String, right: Right): String = """
        CREATE VIEW $DB.${join.lowercase()}_$name AS
        SELECT `o`.`tenant_id` AS `tenant_id`, `o`.`id` AS `order_id`, `j`.`total` AS `total`, ${right.hidden}
        FROM $DB.`orders` AS `o`
        GLOBAL $join JOIN (${right.select}) AS `j`
        ON `o`.`tenant_id` = `j`.`tenant_id` AND `o`.`id` = `j`.`order_id`
        SETTINGS join_use_nulls = 1
    """.trimIndent()

    /** The total of each order [caller] is given from the view [name], joined by [role] in [mode]; null where masked or none. */
    private fun totals(
        name: String,
        caller: QueryCaller,
        mode: DatasetJoinAccessMode,
        role: DatasetAccessSourceRole = DatasetAccessSourceRole.LEFT,
    ): Map<String, Long?> = runBlocking {
        val dataset = QueryDataset.of(DatasetName.of("bi", name)) {
            tenant("tenant_id")
            identity("order_id")
            lineage(QueryDatasetLineage.DECLARED)
            storage(WowJson.mapper.createObjectNode().put("table", "$DB.${role.name.lowercase()}_$name"))
            accessSource(
                QueryDatasetAccessSource.of(
                    alias = "j",
                    aggregate = AggregateType("crm", "invoice"),
                    role = role,
                    mode = mode,
                    allowUnmatched = role == DatasetAccessSourceRole.LEFT,
                    accessColumnPrefix = "__access_j_",
                    rawAccessColumn = "__access_j__raw",
                    dependentColumns = setOf("total"),
                    accessRule = AccessRule.OwnerAndSpace,
                    ownership = Ownership.OWNER,
                ),
            )
            field("tenant_id") { types(QueryValueType.STRING) }
            field("order_id") { types(QueryValueType.STRING) }
            field("total") {
                types(QueryValueType.INTEGER)
                nullable(true)
            }
        }
        val datasets = QueryDatasets(listOf(dataset))
        val bindings = ClickHouseDatasetBindings(ClickHouseContainers.client, ClickHouseDatasetOptions(DB))
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = bindings, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val policies = listOf(AccessQueryPolicy(AccessPolicies.NONE))
        val gateway = DatasetQueryGateways.of(datasets, catalog, bindings, policies = policies)[dataset.name]!!
        gateway.list(ListQuery(MatchAllFilter, sort = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))), caller)
            .toList()
            .associate { row -> row["order_id"].asString() to row["total"].takeUnless { it.isNull }?.asLong() }
    }

    @Test
    fun `a LEFT join that masks should show each caller the values of its own owner and space alone`() {
        fun masked(caller: QueryCaller) = totals("joined", caller, DatasetJoinAccessMode.MASK_COLUMNS)
        masked(owner).assert().isEqualTo(
            mapOf("mine" to 1L, "theirs" to null, "elsewhere" to 4L, "tenants" to null, "without" to null),
        )
        masked(space).assert().isEqualTo(
            mapOf("mine" to 1L, "theirs" to 2L, "elsewhere" to null, "tenants" to null, "without" to null),
        )
        masked(tenant).assert().isEqualTo(
            mapOf("mine" to 1L, "theirs" to 2L, "elsewhere" to 4L, "tenants" to 8L, "without" to null),
        )
        // A caller without an owner reads no row that has one.
        (masked(nobody) - "tenants").assert().isEqualTo(
            mapOf("mine" to null, "theirs" to null, "elsewhere" to null, "without" to null),
        )
    }

    @Test
    fun `a LEFT join that restricts should keep the caller's rows and those that match nothing`() {
        fun restricted(caller: QueryCaller) = totals("joined", caller, DatasetJoinAccessMode.RESTRICT)
        restricted(owner).assert().isEqualTo(mapOf("mine" to 1L, "elsewhere" to 4L, "without" to null))
        restricted(space).assert().isEqualTo(mapOf("mine" to 1L, "theirs" to 2L, "without" to null))
        restricted(tenant).keys.assert()
            .containsExactlyInAnyOrder("mine", "theirs", "elsewhere", "tenants", "without")
        restricted(nobody).keys.assert().doesNotContain("mine", "theirs", "elsewhere")
    }

    @Test
    fun `an INNER join should keep the caller's rows alone`() {
        fun inner(caller: QueryCaller) =
            totals("joined", caller, DatasetJoinAccessMode.RESTRICT, DatasetAccessSourceRole.INNER)
        inner(owner).assert().isEqualTo(mapOf("mine" to 1L, "elsewhere" to 4L))
        inner(space).assert().isEqualTo(mapOf("mine" to 1L, "theirs" to 2L))
        inner(tenant).assert().isEqualTo(mapOf("mine" to 1L, "theirs" to 2L, "elsewhere" to 4L, "tenants" to 8L))
        inner(nobody).keys.assert().doesNotContain("mine", "theirs", "elsewhere")
    }

    @Test
    fun `a rollup should show what it comes to only to a caller who may read each record of it`() {
        fun masked(caller: QueryCaller) = totals("rolled_up", caller, DatasetJoinAccessMode.MASK_COLUMNS)
        val none = mapOf<String, Long?>("tenants" to null, "without" to null)
        masked(owner).assert().isEqualTo(none + mapOf("mine" to 3L, "theirs" to null, "elsewhere" to 16L))
        masked(space).assert().isEqualTo(none + mapOf("mine" to 3L, "theirs" to 12L, "elsewhere" to null))
        masked(tenant).assert().isEqualTo(none + mapOf("mine" to 3L, "theirs" to 12L, "elsewhere" to 16L))
        masked(nobody).values.assert().containsOnlyNulls()

        fun restricted(caller: QueryCaller, role: DatasetAccessSourceRole) =
            totals("rolled_up", caller, DatasetJoinAccessMode.RESTRICT, role).keys
        restricted(owner, DatasetAccessSourceRole.LEFT).assert()
            .containsExactlyInAnyOrder("mine", "elsewhere", "tenants", "without")
        restricted(space, DatasetAccessSourceRole.LEFT).assert()
            .containsExactlyInAnyOrder("mine", "theirs", "tenants", "without")
        restricted(owner, DatasetAccessSourceRole.INNER).assert().containsExactlyInAnyOrder("mine", "elsewhere")
        restricted(space, DatasetAccessSourceRole.INNER).assert().containsExactlyInAnyOrder("mine", "theirs")
        restricted(tenant, DatasetAccessSourceRole.INNER).assert()
            .containsExactlyInAnyOrder("mine", "theirs", "elsewhere")
    }

    /** The joined side of a view: the hidden columns the view gives of it, and what it selects. */
    private class Right(val hidden: String, val select: String)

    private companion object {
        const val DB = "wow_default_join_access_it"

        val INVOICES = Right(
            hidden = "`j`.`access` AS `__access_j__raw`, `j`.`access_owner` AS `__access_j_owner`, " +
                "`j`.`access_space` AS `__access_j_space`",
            select = "SELECT * FROM $DB.`invoices`",
        )
        val PAYMENTS = Right(
            hidden = "`j`.`__access_j__records` AS `__access_j__records`",
            select = "SELECT `p`.`tenant_id` AS `tenant_id`, `p`.`order_id` AS `order_id`, sum(`p`.`total`) AS `total`, " +
                "CAST(groupUniqArray(tuple(`p`.`access`, `p`.`access_owner`, `p`.`access_space`)), " +
                "'Array(Tuple(`access` String, `access_owner` Nullable(String), `access_space` Nullable(String)))') " +
                "AS `__access_j__records` FROM $DB.`payments` AS `p` GROUP BY `p`.`tenant_id`, `p`.`order_id`",
        )
    }
}
