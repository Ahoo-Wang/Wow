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
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationFunction
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.AggregationQuery
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.CountQuery
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DatasetQueryGateway
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows

/**
 * The access policy of a rolled-up source on a ClickHouse server: a view the analytics catalog compiles
 * (`DatasetCompilerSql.rollupSource`) has one row per order and holds the access records of its payments in one hidden
 * column. What the payments come to shows only to a caller who may read each of them, every record tested as a whole.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClickHouseRollupAccessIntegrationTest {
    private val service = QueryCaller.of(Caller.ofService("reports", "t1"))
    private val byOrder = listOf(Sort(QueryField("order_id"), Sort.Direction.ASC))

    @BeforeAll
    fun createViews() {
        execute("DROP DATABASE IF EXISTS $DB")
        execute("CREATE DATABASE $DB")
        execute("CREATE TABLE $DB.orders (tenant_id String, id String, amount Int64) ENGINE = MergeTree ORDER BY id")
        execute(
            "CREATE TABLE $DB.payments (tenant_id String, order_id String, paid Int64, access String, " +
                "access_owner Nullable(String), access_region Nullable(String), access_teams Array(String), " +
                "access_level Nullable(Int64)) ENGINE = MergeTree ORDER BY order_id",
        )
        execute(
            "INSERT INTO $DB.orders VALUES ('t1', 'east', 100), ('t1', 'mixed', 200), ('t1', 'none', 300), " +
                "('t1', 'unstamped', 400)",
        )
        // Two payments of the east, of two owners; one of the east and one of the west, each of one team alone; and one
        // of the east beside one that recorded no access.
        execute(
            "INSERT INTO $DB.payments VALUES " +
                "('t1', 'east', 1, '{\"owner\":\"u1\",\"region\":\"east\",\"teams\":[\"a1\",\"b1\"],\"level\":1}', " +
                "'u1', 'east', ['a1', 'b1'], 1), " +
                "('t1', 'east', 2, '{\"owner\":\"u2\",\"region\":\"east\",\"teams\":[\"a1\"],\"level\":1}', " +
                "'u2', 'east', ['a1'], 1), " +
                "('t1', 'mixed', 4, '{\"owner\":\"u1\",\"region\":\"east\",\"teams\":[\"b1\"],\"level\":null}', " +
                "'u1', 'east', ['b1'], NULL), " +
                "('t1', 'mixed', 8, '{\"owner\":\"u1\",\"region\":\"west\",\"teams\":[\"a1\"]}', " +
                "'u1', 'west', ['a1'], NULL), " +
                "('t1', 'unstamped', 16, '{\"owner\":\"u1\",\"region\":\"east\",\"teams\":[\"a1\"],\"level\":1}', " +
                "'u1', 'east', ['a1'], 1), " +
                "('t1', 'unstamped', 32, '', NULL, NULL, [], NULL)",
        )
        listOf("LEFT", "INNER").forEach { execute(viewOf(it)) }
    }

    private fun execute(sql: String) = ClickHouseContainers.execute(sql)

    private fun viewOf(join: String): String {
        val attributes = listOf("owner", "region", "teams", "level")
        val record = (listOf("`pay`.`access` AS `__access_pay__raw`") + attributes.map { "`pay`.`access_$it` AS `__access_pay_$it`" })
            .joinToString(", ")
        return """
            CREATE VIEW $DB.${join.lowercase()}_orders AS
            SELECT
                `o`.`tenant_id` AS `tenant_id`,
                `o`.`id` AS `order_id`,
                `o`.`amount` AS `amount`,
                `pay`.`paid` AS `paid`,
                `pay`.`__access_pay__records` AS `__access_pay__records`
            FROM $DB.`orders` AS `o`
            $join JOIN (SELECT `pay`.`tenant_id` AS `tenant_id`, `pay`.`order_id` AS `order_id`, sum(`pay`.`paid`) AS `paid`,
                CAST(groupUniqArray(tuple($record)), 'Array(Tuple(`__access_pay__raw` String,
                    `__access_pay_owner` Nullable(String), `__access_pay_region` Nullable(String),
                    `__access_pay_teams` Array(String), `__access_pay_level` Nullable(Int64)))') AS `__access_pay__records`
                FROM $DB.`payments` AS `pay` GROUP BY `pay`.`tenant_id`, `pay`.`order_id`) AS `pay`
            ON `o`.`tenant_id` = `pay`.`tenant_id` AND `o`.`id` = `pay`.`order_id`
            SETTINGS join_use_nulls = 1
        """.trimIndent()
    }

    /** The orders with what their payments come to, the payments governed in [mode], as a caller held to [read] reads them. */
    private fun ordersReadBy(
        read: FilterExpression,
        mode: DatasetJoinAccessMode,
        allowUnmatched: Boolean = true,
        role: DatasetAccessSourceRole = DatasetAccessSourceRole.LEFT,
    ): DatasetQueryGateway {
        val dataset = QueryDataset.of(AggregateType("bi", "rolled_up")) {
            tenant("tenant_id")
            identity("order_id")
            lineage(QueryDatasetLineage.DECLARED)
            storage(WowJson.mapper.createObjectNode().put("table", "$DB.${role.name.lowercase()}_orders"))
            accessSource(
                QueryDatasetAccessSource.of(
                    alias = "pay",
                    aggregate = AggregateType("shop", "payment"),
                    role = role,
                    mode = mode,
                    allowUnmatched = allowUnmatched,
                    accessColumnPrefix = PREFIX,
                    rawAccessColumn = RAW,
                    dependentColumns = setOf("paid"),
                ),
            )
            field("tenant_id") { types(QueryValueType.STRING) }
            field("order_id") { types(QueryValueType.STRING) }
            field("amount") { types(QueryValueType.INTEGER) }
            field("paid") {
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
        val policy = QueryPolicy { _, _ -> DatasetAccess.sourceRestriction("pay", read) }
        return DatasetQueryGateways.of(datasets, catalog, bindings, policies = listOf(policy))[dataset.name]!!
    }

    /** What the payments of each order the gateway gives come to; null where they are masked or there are none. */
    private suspend fun DatasetQueryGateway.paid(filter: FilterExpression = MatchAllFilter): Map<String, Long?> =
        list(ListQuery(filter, sort = byOrder), service).toList()
            .also { rows -> rows.map { it["order_id"] }.assert().doesNotHaveDuplicates() }
            .associate { row -> row["order_id"].asString() to row["paid"].takeUnless { it.isNull }?.asLong() }

    @Test
    fun `masked columns show what the payments come to only to a caller who may read each of them`(): Unit =
        runBlocking {
            fun masked(read: FilterExpression) = ordersReadBy(read, DatasetJoinAccessMode.MASK_COLUMNS)
            val east = masked(EAST)
            east.paid().assert()
                .isEqualTo(mapOf("east" to 3L, "mixed" to null, "none" to null, "unstamped" to null))
            masked(EAST_OR_WEST).paid().assert()
                .isEqualTo(mapOf("east" to 3L, "mixed" to 12L, "none" to null, "unstamped" to null))
            masked(MatchNoneFilter).paid().values.assert().containsOnly(null)
            // A caller every record of whose source is granted is held to none of them.
            masked(MatchAllFilter).paid().assert()
                .isEqualTo(mapOf("east" to 3L, "mixed" to 12L, "none" to null, "unstamped" to 48L))

            // Neither the total of the orders nor their number depends on who may read the payments.
            east.count(CountQuery(MatchAllFilter), service).count.assert().isEqualTo(4L)
            val sums = listOf("amount", "paid").map { field ->
                AggregationMetric.Numeric(
                    AggregationFunction.SUM,
                    AggregationExpression.Field(QueryField(field)),
                    "${field}_total",
                )
            }
            val totals = east.aggregate(AggregationQuery(filter = MatchAllFilter, metrics = sums), service).toList().single()
            totals["amount_total"].asLong().assert().isEqualTo(1000L)
            totals["paid_total"].asLong().assert().isEqualTo(3L)

            // Nor does a filter tell a masked total from none.
            east.paid(EqualFilter(QueryField("paid"), 12L)).assert().isEmpty()
            east.paid(NotEqualFilter(QueryField("paid"), 12L)).keys.assert().hasSize(4)
        }

    @Test
    fun `restricted rows go unless the caller may read each payment, and an order without payments is unmatched`(): Unit =
        runBlocking {
            fun restricted(read: FilterExpression, allowUnmatched: Boolean) = runBlocking {
                ordersReadBy(read, DatasetJoinAccessMode.RESTRICT, allowUnmatched).paid()
            }
            restricted(EAST, allowUnmatched = true).assert().isEqualTo(mapOf("east" to 3L, "none" to null))
            restricted(EAST, allowUnmatched = false).assert().isEqualTo(mapOf("east" to 3L))
            restricted(EAST_OR_WEST, allowUnmatched = true).keys.assert().containsExactly("east", "mixed", "none")
            restricted(EAST_OR_WEST, allowUnmatched = false).keys.assert().containsExactly("east", "mixed")
            restricted(MatchNoneFilter, allowUnmatched = true).keys.assert().containsExactly("none")
            restricted(MatchNoneFilter, allowUnmatched = false).assert().isEmpty()
            restricted(MatchAllFilter, allowUnmatched = true).keys.assert()
                .containsExactly("east", "mixed", "none", "unstamped")
            restricted(MatchAllFilter, allowUnmatched = false).keys.assert()
                .containsExactly("east", "mixed", "unstamped")

            fun inner(read: FilterExpression) = runBlocking {
                ordersReadBy(read, DatasetJoinAccessMode.RESTRICT, false, DatasetAccessSourceRole.INNER).paid()
            }
            inner(EAST).assert().isEqualTo(mapOf("east" to 3L))
            inner(EAST_OR_WEST).keys.assert().containsExactly("east", "mixed")
            inner(MatchNoneFilter).assert().isEmpty()
        }

    /**
     * The order `mixed` has a payment of the east and another of the team `a1`, and none of both: compared attribute by
     * attribute, over all its payments, it would pass a rule none of its records passes.
     */
    @Test
    fun `each record is tested as a whole, by every comparison a rule makes`(): Unit = runBlocking {
        val region = QueryField("region")
        val teams = QueryField("teams")
        val level = QueryField("level")
        mapOf(
            "both in one record" to AndFilter(listOf(EAST, InFilter(teams, listOf("a1")))) to setOf("east"),
            "either" to OrFilter(listOf(EqualFilter(region, "west"), InFilter(teams, listOf("b1")))) to setOf("mixed"),
            "every value" to ContainsAllFilter(teams, listOf("a1")) to setOf("east"),
            "a prefix of an element" to StartsWithFilter(teams, "a") to setOf("east"),
            "a prefix" to StartsWithFilter(region, "ea") to setOf("east"),
            "not" to NorFilter(listOf(EqualFilter(region, "west"))) to setOf("east"),
            "not, of a value one record lacks" to NorFilter(listOf(EqualFilter(level, 2L))) to setOf("east", "mixed"),
            "null" to IsNullFilter(level) to setOf("mixed"),
            "a null the record holds" to AndFilter(listOf(ExistsFilter(level), IsNullFilter(level))) to emptySet(),
            "not null" to IsNotNullFilter(level) to setOf("east"),
            "another type" to EqualFilter(level, "1") to emptySet(),
        ).forEach { (rule, passing) ->
            val (name, read) = rule
            ordersReadBy(read, DatasetJoinAccessMode.RESTRICT, allowUnmatched = false).paid().keys.assert()
                .describedAs(name).isEqualTo(passing)
        }
    }

    /**
     * A node of the version before looks for the raw access column its publication names before it reads anything, under
     * every rule, one that grants or denies all too, and refuses the query without it. It would have misread the records
     * under that name: an array is never null, so an order without payments would have counted as matched.
     */
    @Test
    fun `a node that knows no access records finds none of the columns it reads`() {
        listOf("left_orders", "inner_orders").forEach { view ->
            val columns = ClickHouseContainers.client
                .queryAll("SELECT name FROM system.columns WHERE database = '$DB' AND table = '$view'")
                .map { it.getString("name") }
            columns.assert().contains("order_id", "paid").doesNotContain(RAW, "${PREFIX}region")
            listOf("isNull($RAW)", "isNotNull($RAW)", "$RAW != ''", "${PREFIX}region IN ('east')").forEach { condition ->
                assertThrows<Exception> {
                    ClickHouseContainers.client.queryAll("SELECT count() FROM $DB.$view WHERE $condition")
                }.stackTraceToString().assert().describedAs(condition).contains("UNKNOWN_IDENTIFIER")
            }
        }
    }

    private companion object {
        const val DB = "wow_rollup_access_it"
        const val PREFIX = "__access_pay_"
        const val RAW = "__access_pay__raw"

        val EAST = EqualFilter(QueryField("region"), "east")
        val EAST_OR_WEST = InFilter(QueryField("region"), listOf("east", "west"))
    }
}
