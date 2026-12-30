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

package me.ahoo.wow.analytics.catalog.server

import com.clickhouse.client.api.Client
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.dataset.DatasetArtifact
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
import me.ahoo.wow.analytics.catalog.api.source.FieldSensitivity
import me.ahoo.wow.analytics.catalog.api.source.SourceColumn
import me.ahoo.wow.analytics.catalog.api.source.SourceDrafted
import me.ahoo.wow.analytics.catalog.api.source.SourcePathType
import me.ahoo.wow.analytics.catalog.api.source.SourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SourceRevised
import me.ahoo.wow.analytics.catalog.api.source.SourceSensitivityReviewed
import me.ahoo.wow.analytics.catalog.api.source.TableReadMode
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichment
import me.ahoo.wow.analytics.catalog.api.source.WowEnrichmentAdopted
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompilation
import me.ahoo.wow.analytics.catalog.domain.dataset.DatasetCompiler
import me.ahoo.wow.analytics.catalog.domain.dataset.Described
import me.ahoo.wow.analytics.catalog.domain.source.SourceState
import me.ahoo.wow.tck.containers.ClickHouseCluster
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.TimeUnit

/**
 * Multi-shard ClickHouse verification of analytics catalog joins (`GLOBAL INNER JOIN` / `GLOBAL LEFT JOIN`) when the
 * subject is a `Distributed` `DIRECT` table across two containers (C1-C7).
 *
 * Partner rows are inserted straight into opposite shards so any local-only join fails visibly.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatasetShardedJoinTest {
    private val cluster = WowContainers.clickHouseCluster
    private val ch1: Client = clientFor(cluster.first)
    private val ch2: Client = clientFor(cluster.second)
    private val warehouse = ClickHouseDatasetWarehouse(ch1)

    private fun clientFor(container: org.testcontainers.clickhouse.ClickHouseContainer): Client = Client.Builder()
        .addEndpoint(container.httpUrl)
        .setUsername(container.username)
        .setPassword(container.password)
        .build()

    private fun execute(client: Client, sql: String) {
        client.execute(sql).get(1, TimeUnit.MINUTES).close()
    }

    private fun executeBoth(sql: String) {
        execute(ch1, sql)
        execute(ch2, sql)
    }

    @BeforeAll
    fun setupCluster() {
        listOf(DATABASE, VIEWS).forEach { db ->
            executeBoth("DROP DATABASE IF EXISTS $db")
            executeBoth("CREATE DATABASE $db")
        }
        setupSubjects()
        setupDistributedDimensionTables()
        setupDistributedFactTables()
        setupLocalDimensionTables()
        setupLocalFactTables()
    }

    @AfterAll
    fun tearDown() {
        listOf(DATABASE, VIEWS).forEach { db -> runCatching { executeBoth("DROP DATABASE IF EXISTS $db") } }
        ch1.close()
        ch2.close()
    }

    private fun setupSubjects() {
        // Primary subject: Distributed DIRECT over MergeTree. o_unmatched lives on remote shard ch2 to verify C6.
        executeBoth(
            "CREATE TABLE `$DATABASE`.`orders_local` " +
                "(tenant_id String, order_id String, customer_id String, region_code String, amount Int64) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, order_id)",
        )
        executeBoth(
            "CREATE TABLE `$DATABASE`.`orders_dist` AS `$DATABASE`.`orders_local` " +
                "ENGINE = Distributed('${ClickHouseCluster.TWO_SHARDS}', `$DATABASE`, `orders_local`, " +
                "sipHash64(tenant_id, order_id))",
        )
        execute(ch1, "INSERT INTO `$DATABASE`.`orders_local` VALUES ('t1', 'o1', 'c1', 'r1', 100)")
        execute(
            ch2,
            "INSERT INTO `$DATABASE`.`orders_local` VALUES " +
                "('t1', 'o2', 'c2', 'r2', 200), ('t1', 'o_unmatched', 'c_none', 'r_none', 50)",
        )

        // C5 green controls: Distributed FINAL subject, local subject, and view subject
        executeBoth(
            "CREATE TABLE `$DATABASE`.`orders_final_local` " +
                "(tenant_id String, order_id String, customer_id String, ver UInt32, amount Int64) " +
                "ENGINE = ReplacingMergeTree(ver) ORDER BY (tenant_id, order_id)",
        )
        executeBoth(
            "CREATE TABLE `$DATABASE`.`orders_final_dist` AS `$DATABASE`.`orders_final_local` " +
                "ENGINE = Distributed('${ClickHouseCluster.TWO_SHARDS}', `$DATABASE`, `orders_final_local`, " +
                "sipHash64(tenant_id, order_id))",
        )
        executeBoth("SYSTEM STOP MERGES `$DATABASE`.`orders_final_local`")
        execute(
            ch1,
            "INSERT INTO `$DATABASE`.`orders_final_local` VALUES ('t1', 'o1', 'c1', 1, 999), ('t1', 'o1', 'c1', 2, 100)",
        )
        execute(
            ch2,
            "INSERT INTO `$DATABASE`.`orders_final_local` VALUES ('t1', 'o2', 'c2', 1, 888), ('t1', 'o2', 'c2', 2, 200)",
        )

        execute(
            ch1,
            "CREATE TABLE `$DATABASE`.`orders_local_subject` " +
                "(tenant_id String, order_id String, customer_id String, amount Int64) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, order_id)",
        )
        execute(
            ch1,
            "INSERT INTO `$DATABASE`.`orders_local_subject` VALUES ('t1', 'o1', 'c1', 100), ('t1', 'o2', 'c2', 200)",
        )
        execute(
            ch1,
            "CREATE VIEW `$DATABASE`.`orders_view_subject` AS " +
                "SELECT tenant_id, order_id, customer_id, amount FROM `$DATABASE`.`orders_local_subject`",
        )
    }

    private fun setupDistributedDimensionTables() {
        // C1a + C7: Distributed DIRECT with JSON columns, partners on opposite shards
        executeBoth(
            "CREATE TABLE `$DATABASE`.`customers_local` " +
                "(tenant_id String, customer_id String, name String, profile JSON, typed_profile JSON(city String)) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, customer_id)",
        )
        executeBoth(
            "CREATE TABLE `$DATABASE`.`customers_dist` AS `$DATABASE`.`customers_local` " +
                "ENGINE = Distributed('${ClickHouseCluster.TWO_SHARDS}', `$DATABASE`, `customers_local`, " +
                "sipHash64(tenant_id, customer_id))",
        )
        execute(
            ch2,
            "INSERT INTO `$DATABASE`.`customers_local` VALUES " +
                "('t1', 'c1', 'Alice', '{\"city\":\"Hangzhou\"}', '{\"city\":\"Hangzhou\"}')",
        )
        execute(
            ch1,
            "INSERT INTO `$DATABASE`.`customers_local` VALUES " +
                "('t1', 'c2', 'Bob', '{\"city\":\"Shanghai\"}', '{\"city\":\"Shanghai\"}')",
        )

        // C1b: Distributed FINAL over ReplacingMergeTree, partners on opposite shards
        executeBoth(
            "CREATE TABLE `$DATABASE`.`members_local` " +
                "(tenant_id String, member_id String, ver UInt32, tier String) " +
                "ENGINE = ReplacingMergeTree(ver) ORDER BY (tenant_id, member_id)",
        )
        executeBoth(
            "CREATE TABLE `$DATABASE`.`members_dist` AS `$DATABASE`.`members_local` " +
                "ENGINE = Distributed('${ClickHouseCluster.TWO_SHARDS}', `$DATABASE`, `members_local`, " +
                "sipHash64(tenant_id, member_id))",
        )
        executeBoth("SYSTEM STOP MERGES `$DATABASE`.`members_local`")
        execute(
            ch2,
            "INSERT INTO `$DATABASE`.`members_local` VALUES ('t1', 'c1', 1, 'old'), ('t1', 'c1', 2, 'gold')",
        )
        execute(
            ch1,
            "INSERT INTO `$DATABASE`.`members_local` VALUES ('t1', 'c2', 1, 'old'), ('t1', 'c2', 2, 'silver')",
        )
    }

    private fun setupDistributedFactTables() {
        // C1c + C3: Distributed credits for pre-unnest and post-LEFT-join unnest, partners on opposite shards
        executeBoth(
            "CREATE TABLE `$DATABASE`.`credits_local` (tenant_id String, credit_id String, state String, $ACCESS_DDL) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, credit_id)",
        )
        executeBoth(
            "CREATE TABLE `$DATABASE`.`credits_dist` AS `$DATABASE`.`credits_local` " +
                "ENGINE = Distributed('${ClickHouseCluster.TWO_SHARDS}', `$DATABASE`, `credits_local`, " +
                "sipHash64(tenant_id, credit_id))",
        )
        execute(
            ch2,
            "INSERT INTO `$DATABASE`.`credits_local` VALUES " +
                "('t1', 'cr1', '{\"lines\":[{\"orderId\":\"o1\",\"tag\":\"T1\"}]}')",
        )
        execute(
            ch1,
            "INSERT INTO `$DATABASE`.`credits_local` VALUES " +
                "('t1', 'cr2', '{\"lines\":[{\"orderId\":\"o2\",\"tag\":\"T2\"}]}')",
        )

        // C1d: Distributed payments for rollup, split across both shards per order
        executeBoth(
            "CREATE TABLE `$DATABASE`.`payments_local` " +
                "(tenant_id String, payment_id String, order_id String, paid Int64) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, payment_id)",
        )
        executeBoth(
            "CREATE TABLE `$DATABASE`.`payments_dist` AS `$DATABASE`.`payments_local` " +
                "ENGINE = Distributed('${ClickHouseCluster.TWO_SHARDS}', `$DATABASE`, `payments_local`, " +
                "sipHash64(tenant_id, payment_id))",
        )
        execute(
            ch1,
            "INSERT INTO `$DATABASE`.`payments_local` VALUES ('t1', 'p1', 'o1', 10), ('t1', 'p3', 'o2', 40)",
        )
        execute(
            ch2,
            "INSERT INTO `$DATABASE`.`payments_local` VALUES ('t1', 'p2', 'o1', 20), ('t1', 'p4', 'o2', 80)",
        )
    }

    private fun setupLocalDimensionTables() {
        // C2a: local DIRECT on both nodes, empty on ch2
        executeBoth(
            "CREATE TABLE `$DATABASE`.`customers_local_only` " +
                "(tenant_id String, customer_id String, name String, profile JSON, typed_profile JSON(city String)) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, customer_id)",
        )
        execute(
            ch1,
            "INSERT INTO `$DATABASE`.`customers_local_only` VALUES " +
                "('t1', 'c1', 'Alice', '{\"city\":\"Hangzhou\"}', '{\"city\":\"Hangzhou\"}'), " +
                "('t1', 'c2', 'Bob', '{\"city\":\"Shanghai\"}', '{\"city\":\"Shanghai\"}')",
        )

        // C2b: local FINAL on both nodes, empty on ch2
        executeBoth(
            "CREATE TABLE `$DATABASE`.`members_local_only` " +
                "(tenant_id String, member_id String, ver UInt32, tier String) " +
                "ENGINE = ReplacingMergeTree(ver) ORDER BY (tenant_id, member_id)",
        )
        executeBoth("SYSTEM STOP MERGES `$DATABASE`.`members_local_only`")
        execute(
            ch1,
            "INSERT INTO `$DATABASE`.`members_local_only` VALUES " +
                "('t1', 'c1', 1, 'old'), ('t1', 'c1', 2, 'gold'), " +
                "('t1', 'c2', 1, 'old'), ('t1', 'c2', 2, 'silver')",
        )

        // C3: local tenantless dimension on both nodes, empty on ch2
        executeBoth(
            "CREATE TABLE `$DATABASE`.`regions_local_only` (code String, label String) " +
                "ENGINE = MergeTree ORDER BY code",
        )
        execute(
            ch1,
            "INSERT INTO `$DATABASE`.`regions_local_only` VALUES ('r1', 'East'), ('r2', 'West')",
        )
    }

    private fun setupLocalFactTables() {
        // C2c: local pre-unnest on both nodes, empty on ch2
        executeBoth(
            "CREATE TABLE `$DATABASE`.`credits_local_only` (tenant_id String, credit_id String, state String, $ACCESS_DDL) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, credit_id)",
        )
        execute(
            ch1,
            "INSERT INTO `$DATABASE`.`credits_local_only` VALUES " +
                "('t1', 'cr1', '{\"lines\":[{\"orderId\":\"o1\",\"tag\":\"T1\"}]}'), " +
                "('t1', 'cr2', '{\"lines\":[{\"orderId\":\"o2\",\"tag\":\"T2\"}]}')",
        )

        // C2d: local rollup on both nodes; ch2 holds a stale partial row for o2 so local execution gives wrong sum
        executeBoth(
            "CREATE TABLE `$DATABASE`.`payments_local_only` " +
                "(tenant_id String, payment_id String, order_id String, paid Int64) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, payment_id)",
        )
        execute(
            ch1,
            "INSERT INTO `$DATABASE`.`payments_local_only` VALUES " +
                "('t1', 'p1', 'o1', 10), ('t1', 'p2', 'o1', 20), ('t1', 'p3', 'o2', 40), ('t1', 'p4', 'o2', 80)",
        )
        execute(ch2, "INSERT INTO `$DATABASE`.`payments_local_only` VALUES ('t1', 'p_stale', 'o2', 1)")

        // C3: local order notes for post-LEFT-join unnest (empty on ch2)
        executeBoth(
            "CREATE TABLE `$DATABASE`.`notes_local_only` (tenant_id String, order_id String, state String, $ACCESS_DDL) " +
                "ENGINE = MergeTree ORDER BY (tenant_id, order_id)",
        )
        execute(
            ch1,
            "INSERT INTO `$DATABASE`.`notes_local_only` VALUES " +
                "('t1', 'o1', '{\"tags\":[{\"code\":\"N1\"}]}'), " +
                "('t1', 'o2', '{\"tags\":[{\"code\":\"N2\"}]}')",
        )
    }

    private fun publish(name: String, definition: DatasetDefinition): DatasetArtifact {
        val compiled = DatasetCompiler.compile(definition, SOURCES, "shop", name, 1, database = VIEWS)
            as DatasetCompilation.Compiled
        return compiled.artifact.copy(columns = runBlocking { warehouse.create(compiled.artifact) })
    }

    private fun queryRows(published: DatasetArtifact, vararg columns: String): List<List<String?>> = ch1.queryAll(
        "SELECT ${columns.joinToString(", ")} FROM `${published.database}`.`${published.view}` ORDER BY order_id",
    ).map { row -> columns.map { col -> row.getObject(col)?.toString() } }

    private fun assertDirectAndFinalJoins(
        prefix: String,
        kind: DatasetJoinKind,
        customersId: String,
        membersId: String,
    ) {
        val tag = kind.name.lowercase()
        val direct = publish(
            "${prefix}_direct_$tag",
            DatasetDefinition(
                sources = listOf(DatasetSource("o", ORDERS_DIST_ID), DatasetSource("c", customersId)),
                subject = "o",
                joins = listOf(
                    DatasetJoin(
                        "c",
                        listOf(
                            DatasetJoinKey("o.tenant_id", "c.tenant_id"),
                            DatasetJoinKey("o.customer_id", "c.customer_id"),
                        ),
                        kind,
                    ),
                ),
                columns = listOf(
                    DatasetColumn("order_id", from = "o.order_id"),
                    DatasetColumn("customer_name", from = "c.name"),
                ),
            ),
        )
        val expectedDirect = buildList {
            add(listOf("o1", "Alice"))
            add(listOf("o2", "Bob"))
            if (kind == DatasetJoinKind.LEFT) add(listOf("o_unmatched", null))
        }
        queryRows(direct, "order_id", "customer_name").assert().describedAs("${prefix}a-$tag")
            .containsExactlyElementsOf(expectedDirect)

        val finalJoin = publish(
            "${prefix}_final_$tag",
            DatasetDefinition(
                sources = listOf(DatasetSource("o", ORDERS_DIST_ID), DatasetSource("m", membersId)),
                subject = "o",
                joins = listOf(
                    DatasetJoin(
                        "m",
                        listOf(
                            DatasetJoinKey("o.tenant_id", "m.tenant_id"),
                            DatasetJoinKey("o.customer_id", "m.member_id"),
                        ),
                        kind,
                    ),
                ),
                columns = listOf(
                    DatasetColumn("order_id", from = "o.order_id"),
                    DatasetColumn("tier", from = "m.tier"),
                ),
            ),
        )
        val expectedFinal = buildList {
            add(listOf("o1", "gold"))
            add(listOf("o2", "silver"))
            if (kind == DatasetJoinKind.LEFT) add(listOf("o_unmatched", null))
        }
        queryRows(finalJoin, "order_id", "tier").assert().describedAs("${prefix}b-$tag")
            .containsExactlyElementsOf(expectedFinal)
    }

    private fun assertPreUnnestJoin(prefix: String, kind: DatasetJoinKind, creditsId: String) {
        val tag = kind.name.lowercase()
        val preUnnest = publish(
            "${prefix}_pre_unnest_$tag",
            DatasetDefinition(
                sources = listOf(DatasetSource("o", ORDERS_DIST_ID), DatasetSource("cr", creditsId)),
                subject = "o",
                unnests = listOf(DatasetUnnest("line", "cr.state.lines")),
                joins = listOf(
                    DatasetJoin(
                        "cr",
                        listOf(
                            DatasetJoinKey("o.tenant_id", "cr.tenant_id"),
                            DatasetJoinKey("o.order_id", "line.orderId"),
                        ),
                        kind,
                    ),
                ),
                columns = listOf(
                    DatasetColumn("order_id", from = "o.order_id"),
                    DatasetColumn("tag", from = "line.tag"),
                ),
            ),
        )
        val expectedPreUnnest = buildList {
            add(listOf("o1", "T1"))
            add(listOf("o2", "T2"))
            if (kind == DatasetJoinKind.LEFT) add(listOf("o_unmatched", null))
        }
        queryRows(preUnnest, "order_id", "tag").assert().describedAs("${prefix}c-$tag")
            .containsExactlyElementsOf(expectedPreUnnest)
    }

    private fun assertRollupJoin(prefix: String, kind: DatasetJoinKind, paymentsId: String) {
        val tag = kind.name.lowercase()
        val rollup = publish(
            "${prefix}_rollup_$tag",
            DatasetDefinition(
                sources = listOf(DatasetSource("o", ORDERS_DIST_ID)),
                subject = "o",
                rollups = listOf(
                    DatasetRollup(
                        alias = "pay",
                        sourceId = paymentsId,
                        groupBy = listOf("tenant_id", "order_id").map { DatasetRollupKey(it, "pay.$it") },
                        metrics = listOf(
                            DatasetRollupMetric("paid", DatasetRollupFunction.SUM, "pay.paid"),
                            DatasetRollupMetric("cnt", DatasetRollupFunction.COUNT),
                        ),
                    ),
                ),
                joins = listOf(
                    DatasetJoin(
                        "pay",
                        listOf(
                            DatasetJoinKey("o.tenant_id", "pay.tenant_id"),
                            DatasetJoinKey("o.order_id", "pay.order_id"),
                        ),
                        kind,
                    ),
                ),
                columns = listOf(
                    DatasetColumn("order_id", from = "o.order_id"),
                    DatasetColumn("paid", from = "pay.paid"),
                    DatasetColumn("cnt", from = "pay.cnt"),
                ),
            ),
        )
        val expectedRollup = buildList {
            add(listOf("o1", "30", "2"))
            add(listOf("o2", "120", "2"))
            if (kind == DatasetJoinKind.LEFT) add(listOf("o_unmatched", null, null))
        }
        queryRows(rollup, "order_id", "paid", "cnt").assert().describedAs("${prefix}d-$tag")
            .containsExactlyElementsOf(expectedRollup)
    }

    @Test
    fun `C1 Distributed subject joined with Distributed DIRECT, FINAL, pre-unnest, and rollup for INNER and LEFT`() {
        DatasetJoinKind.entries.forEach { kind ->
            assertDirectAndFinalJoins("c1", kind, CUSTOMERS_DIST_ID, MEMBERS_DIST_ID)
            assertPreUnnestJoin("c1", kind, CREDITS_DIST_ID)
            assertRollupJoin("c1", kind, PAYMENTS_DIST_ID)
        }
    }

    @Test
    fun `C2 Distributed subject joined with node-local DIRECT, FINAL, pre-unnest, and rollup for INNER and LEFT`() {
        DatasetJoinKind.entries.forEach { kind ->
            assertDirectAndFinalJoins("c2", kind, CUSTOMERS_LOCAL_ID, MEMBERS_LOCAL_ID)
            assertPreUnnestJoin("c2", kind, CREDITS_LOCAL_ID)
            assertRollupJoin("c2", kind, PAYMENTS_LOCAL_ID)
        }
    }

    @Test
    fun `C3 three-join chain with unnest after a LEFT join returns all matched and unmatched rows across shards`() {
        val published = publish(
            "c3_chain",
            DatasetDefinition(
                sources = listOf(
                    DatasetSource("o", ORDERS_DIST_ID),
                    DatasetSource("c", CUSTOMERS_DIST_ID),
                    DatasetSource("r", REGIONS_LOCAL_ID),
                    DatasetSource("n", NOTES_LOCAL_ID),
                ),
                subject = "o",
                unnests = listOf(DatasetUnnest("nt", "n.state.tags")),
                joins = listOf(
                    DatasetJoin(
                        "c",
                        listOf(
                            DatasetJoinKey("o.tenant_id", "c.tenant_id"),
                            DatasetJoinKey("o.customer_id", "c.customer_id"),
                        ),
                        DatasetJoinKind.LEFT,
                    ),
                    DatasetJoin(
                        "r",
                        listOf(DatasetJoinKey("o.region_code", "r.code")),
                        DatasetJoinKind.LEFT,
                    ),
                    DatasetJoin(
                        "n",
                        listOf(
                            DatasetJoinKey("o.tenant_id", "n.tenant_id"),
                            DatasetJoinKey("o.order_id", "n.order_id"),
                        ),
                        DatasetJoinKind.LEFT,
                    ),
                ),
                columns = listOf(
                    DatasetColumn("order_id", from = "o.order_id"),
                    DatasetColumn("customer_name", from = "c.name"),
                    DatasetColumn("region", from = "r.label"),
                    DatasetColumn("note_code", from = "nt.code"),
                ),
            ),
        )
        queryRows(published, "order_id", "customer_name", "region", "note_code").assert().containsExactly(
            listOf("o1", "Alice", "East", "N1"),
            listOf("o2", "Bob", "West", "N2"),
            listOf("o_unmatched", null, null, null),
        )
    }

    @Test
    fun `C4 warehouse describe matches published columns for Distributed subject joined with Distributed right`() {
        val published = publish(
            "c4_describe",
            DatasetDefinition(
                sources = listOf(DatasetSource("o", ORDERS_DIST_ID), DatasetSource("c", CUSTOMERS_DIST_ID)),
                subject = "o",
                joins = listOf(
                    DatasetJoin(
                        "c",
                        listOf(
                            DatasetJoinKey("o.tenant_id", "c.tenant_id"),
                            DatasetJoinKey("o.customer_id", "c.customer_id"),
                        ),
                        DatasetJoinKind.INNER,
                    ),
                ),
                columns = listOf(
                    DatasetColumn("order_id", from = "o.order_id"),
                    DatasetColumn("customer_name", from = "c.name"),
                ),
            ),
        )
        runBlocking { warehouse.describe(published.select) }.assert().isEqualTo(Described.Columns(published.columns))
    }

    @Test
    fun `C5 Distributed FINAL, local, and view subjects joined with Distributed right succeed as green control`() {
        listOf(
            "final_sub" to ORDERS_FINAL_DIST_ID,
            "local_sub" to ORDERS_LOCAL_SUB_ID,
            "view_sub" to ORDERS_VIEW_SUB_ID,
        ).forEach { (label, subjectId) ->
            val published = publish(
                "c5_$label",
                DatasetDefinition(
                    sources = listOf(DatasetSource("o", subjectId), DatasetSource("c", CUSTOMERS_DIST_ID)),
                    subject = "o",
                    joins = listOf(
                        DatasetJoin(
                            "c",
                            listOf(
                                DatasetJoinKey("o.tenant_id", "c.tenant_id"),
                                DatasetJoinKey("o.customer_id", "c.customer_id"),
                            ),
                            DatasetJoinKind.INNER,
                        ),
                    ),
                    columns = listOf(
                        DatasetColumn("order_id", from = "o.order_id"),
                        DatasetColumn("amount", from = "o.amount"),
                        DatasetColumn("customer_name", from = "c.name"),
                    ),
                ),
            )
            queryRows(published, "order_id", "amount", "customer_name").assert().describedAs(label).containsExactly(
                listOf("o1", "100", "Alice"),
                listOf("o2", "200", "Bob"),
            )
        }
    }

    @Test
    fun `C6 unmatched LEFT JOIN row on remote shard yields NULL instead of empty string`() {
        val published = publish(
            "c6_left_nulls",
            DatasetDefinition(
                sources = listOf(DatasetSource("o", ORDERS_DIST_ID), DatasetSource("c", CUSTOMERS_DIST_ID)),
                subject = "o",
                joins = listOf(
                    DatasetJoin(
                        "c",
                        listOf(
                            DatasetJoinKey("o.tenant_id", "c.tenant_id"),
                            DatasetJoinKey("o.customer_id", "c.customer_id"),
                        ),
                        DatasetJoinKind.LEFT,
                    ),
                ),
                columns = listOf(
                    DatasetColumn("order_id", from = "o.order_id"),
                    DatasetColumn("customer_name", from = "c.name"),
                ),
            ),
        )
        val unmatched = ch1.queryAll(
            "SELECT isNull(customer_name) AS is_null, customer_name " +
                "FROM `${published.database}`.`${published.view}` WHERE order_id = 'o_unmatched'",
        ).single()
        unmatched.getInteger("is_null").assert().isEqualTo(1)
        unmatched.getObject("customer_name").assert().isNull()
    }

    @Test
    fun `C7 Distributed subject joined with Distributed and local DIRECT right reading JSON sub-path`() {
        listOf("dist" to CUSTOMERS_DIST_ID, "local" to CUSTOMERS_LOCAL_ID).forEach { (label, rightId) ->
            val published = publish(
                "c7_json_$label",
                DatasetDefinition(
                    sources = listOf(DatasetSource("o", ORDERS_DIST_ID), DatasetSource("c", rightId)),
                    subject = "o",
                    joins = listOf(
                        DatasetJoin(
                            "c",
                            listOf(
                                DatasetJoinKey("o.tenant_id", "c.tenant_id"),
                                DatasetJoinKey("o.customer_id", "c.customer_id"),
                            ),
                            DatasetJoinKind.LEFT,
                        ),
                    ),
                    columns = listOf(
                        DatasetColumn("order_id", from = "o.order_id"),
                        DatasetColumn("city", expression = "toString(c.profile.city)"),
                        DatasetColumn("typed_city", from = "c.typed_profile.city"),
                    ),
                ),
            )
            queryRows(published, "order_id", "city", "typed_city").assert().describedAs("C7-$label").containsExactly(
                listOf("o1", "Hangzhou", "Hangzhou"),
                listOf("o2", "Shanghai", "Shanghai"),
                listOf("o_unmatched", "", null),
            )
        }
    }

    private companion object {
        const val DATABASE = "wow_sharded_join_it"
        const val VIEWS = "wow_sharded_join_views"

        fun id(table: String) = AnalyticsCatalogContext.sourceIdOf("warehouse", DATABASE, table)

        val ORDERS_DIST_ID = id("orders_dist")
        val ORDERS_FINAL_DIST_ID = id("orders_final_dist")
        val ORDERS_LOCAL_SUB_ID = id("orders_local_subject")
        val ORDERS_VIEW_SUB_ID = id("orders_view_subject")
        val CUSTOMERS_DIST_ID = id("customers_dist")
        val CUSTOMERS_LOCAL_ID = id("customers_local_only")
        val MEMBERS_DIST_ID = id("members_dist")
        val MEMBERS_LOCAL_ID = id("members_local_only")
        val CREDITS_DIST_ID = id("credits_dist")
        val CREDITS_LOCAL_ID = id("credits_local_only")
        val PAYMENTS_DIST_ID = id("payments_dist")
        val PAYMENTS_LOCAL_ID = id("payments_local_only")
        val REGIONS_LOCAL_ID = id("regions_local_only")
        val NOTES_LOCAL_ID = id("notes_local_only")

        fun analyst(
            table: String,
            engine: String,
            columns: List<SourceColumn>,
            tenant: String? = "tenant_id",
            readMode: TableReadMode = TableReadMode.DIRECT,
        ): SourceState = SourceState().apply {
            onSourcing(
                SourceDrafted("warehouse", "clickhouse", DATABASE, table, "u-$table", engine, columns, readMode),
            )
            onSourcing(SourceRevised(tenantColumn = tenant, tenantless = tenant == null))
            onSourcing(SourceSensitivityReviewed(columns.map { FieldSensitivity(it.name) }))
            onSourcing(SourceReviewed)
        }

        fun stateColumns(id: String) = listOf("tenant_id", id, "state", "access").map { SourceColumn(it, "String") } +
            listOf("access_owner", "access_space").map { SourceColumn(it, "Nullable(String)") }

        fun jsonStateSource(
            table: String,
            engine: String,
            columns: List<SourceColumn>,
            declaredPaths: List<String>,
            pathTypes: List<SourcePathType>,
        ): SourceState = SourceState().apply {
            onSourcing(
                WowEnrichmentAdopted(
                    connection = "warehouse",
                    engine = "clickhouse",
                    database = DATABASE,
                    table = table,
                    tableUuid = "u-$table",
                    tableEngine = engine,
                    columns = columns,
                    enrichment = WowEnrichment(
                        service = "shop-service",
                        context = "shop",
                        aggregate = table,
                        role = "state",
                        ownership = "tenant",
                        fingerprint = "fp",
                        writer = "w",
                        writtenAt = "t",
                        access = "default",
                    ),
                    tenantColumn = "tenant_id",
                    sensitivity = emptyList(),
                    declaredPaths = declaredPaths,
                    describedColumns = columns,
                    tableReadMode = TableReadMode.DIRECT,
                    pathTypes = pathTypes,
                ),
            )
        }

        val ORDER_COLS = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("order_id", "String"),
            SourceColumn("customer_id", "String"),
            SourceColumn("region_code", "String"),
            SourceColumn("amount", "Int64"),
        )
        val CUSTOMER_COLS = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("customer_id", "String"),
            SourceColumn("name", "String"),
            SourceColumn("profile", "JSON"),
            SourceColumn("typed_profile", "JSON(city String)"),
        )
        val MEMBER_COLS = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("member_id", "String"),
            SourceColumn("ver", "UInt32"),
            SourceColumn("tier", "String"),
        )

        /** The access columns of a Sink's table, of rows no owner or space holds; an `INSERT` by position skips them. */
        const val ACCESS_DDL = "access String MATERIALIZED '{}', " +
            "access_owner Nullable(String) MATERIALIZED NULL, access_space Nullable(String) MATERIALIZED NULL"
        val CREDIT_COLS = stateColumns("credit_id")
        val CREDIT_PATHS = listOf("state.lines", "state.lines.orderId", "state.lines.tag")
        val CREDIT_PATH_TYPES = listOf(
            SourcePathType("state.lines", SourcePathType.ARRAY, arrayDepth = 0),
            SourcePathType("state.lines.orderId", SourcePathType.SCALAR, "string", arrayDepth = 1),
            SourcePathType("state.lines.tag", SourcePathType.SCALAR, "string", arrayDepth = 1),
        )
        val PAYMENT_COLS = listOf(
            SourceColumn("tenant_id", "String"),
            SourceColumn("payment_id", "String"),
            SourceColumn("order_id", "String"),
            SourceColumn("paid", "Int64"),
        )
        val NOTE_COLS = stateColumns("order_id")
        val NOTE_PATHS = listOf("state.tags", "state.tags.code")
        val NOTE_PATH_TYPES = listOf(
            SourcePathType("state.tags", SourcePathType.ARRAY, arrayDepth = 0),
            SourcePathType("state.tags.code", SourcePathType.SCALAR, "string", arrayDepth = 1),
        )

        val SOURCES: Map<String, SourceState> = mapOf(
            ORDERS_DIST_ID to analyst("orders_dist", "Distributed", ORDER_COLS),
            ORDERS_FINAL_DIST_ID to analyst(
                "orders_final_dist",
                "Distributed",
                listOf(
                    SourceColumn("tenant_id", "String"),
                    SourceColumn("order_id", "String"),
                    SourceColumn("customer_id", "String"),
                    SourceColumn("ver", "UInt32"),
                    SourceColumn("amount", "Int64"),
                ),
                readMode = TableReadMode.FINAL,
            ),
            ORDERS_LOCAL_SUB_ID to analyst(
                "orders_local_subject",
                "MergeTree",
                listOf(
                    SourceColumn("tenant_id", "String"),
                    SourceColumn("order_id", "String"),
                    SourceColumn("customer_id", "String"),
                    SourceColumn("amount", "Int64"),
                ),
            ),
            ORDERS_VIEW_SUB_ID to analyst(
                "orders_view_subject",
                "View",
                listOf(
                    SourceColumn("tenant_id", "String"),
                    SourceColumn("order_id", "String"),
                    SourceColumn("customer_id", "String"),
                    SourceColumn("amount", "Int64"),
                ),
            ),
            CUSTOMERS_DIST_ID to analyst("customers_dist", "Distributed", CUSTOMER_COLS),
            CUSTOMERS_LOCAL_ID to analyst("customers_local_only", "MergeTree", CUSTOMER_COLS),
            MEMBERS_DIST_ID to analyst("members_dist", "Distributed", MEMBER_COLS, readMode = TableReadMode.FINAL),
            MEMBERS_LOCAL_ID to analyst(
                "members_local_only",
                "ReplacingMergeTree",
                MEMBER_COLS,
                readMode = TableReadMode.FINAL,
            ),
            CREDITS_DIST_ID to jsonStateSource("credits_dist", "Distributed", CREDIT_COLS, CREDIT_PATHS, CREDIT_PATH_TYPES),
            CREDITS_LOCAL_ID to jsonStateSource(
                "credits_local_only",
                "MergeTree",
                CREDIT_COLS,
                CREDIT_PATHS,
                CREDIT_PATH_TYPES,
            ),
            PAYMENTS_DIST_ID to analyst("payments_dist", "Distributed", PAYMENT_COLS),
            PAYMENTS_LOCAL_ID to analyst("payments_local_only", "MergeTree", PAYMENT_COLS),
            REGIONS_LOCAL_ID to analyst(
                "regions_local_only",
                "MergeTree",
                listOf(SourceColumn("code", "String"), SourceColumn("label", "String")),
                tenant = null,
            ),
            NOTES_LOCAL_ID to jsonStateSource("notes_local_only", "MergeTree", NOTE_COLS, NOTE_PATHS, NOTE_PATH_TYPES),
        )
    }
}
