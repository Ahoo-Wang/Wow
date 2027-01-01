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

package me.ahoo.wow.postgres

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.RequestLookup
import me.ahoo.wow.spi.store.HeldLogs
import me.ahoo.wow.spi.store.StoreConfig
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.SQLException
import javax.sql.DataSource

/**
 * Where a PostgreSQL store holds the streams of a type ([HeldLogs], #10783): its table, the same one for every pool of
 * one database and schema and no other's. The answer creates nothing, whatever the store holds and whatever its `ddl`.
 */
class PostgresHeldLogsTest : PostgresLogFixtures() {
    private val order = AggregateType(CONTEXT, "order")

    private fun store(dataSource: DataSource, ddl: Ddl = Ddl.AUTO) =
        PostgresStore(StoreConfig.of("main", PostgresStoreProvider.TYPE, ddl), dataSource)

    private fun PostgresStore.placeOf(type: AggregateType): Any? =
        runBlocking { checkNotNull(facet(HeldLogs::class.java)).placeOf(type) }

    private fun PostgresStore.recordedTypes(): Set<AggregateType> =
        runBlocking { checkNotNull(facet(HeldLogs::class.java)).types() }

    private fun PostgresStore.outside(type: AggregateType, tenant: String): AggregateRef? =
        runBlocking { checkNotNull(facet(HeldLogs::class.java)).outside(type, tenant) }

    /** The log of [context] on [dataSource], its registry made, and the tables of [aggregates]. */
    private fun log(dataSource: DataSource, vararg aggregates: String, context: String = CONTEXT): PostgresEventLog =
        PostgresEventLog(dataSource, context, PARTITIONS).also { log ->
            log.createSchema()
            aggregates.forEach { log.createTable(it) }
        }

    private fun PostgresEventLog.commit(type: AggregateType, tenant: String = "tenant", id: String = "a-1"): Unit =
        runBlocking {
            append(stream(id, 1, tenant = tenant, aggregate = type)).assert()
                .isInstanceOf(AppendOutcome.Committed::class.java)
        }

    private fun query(dataSource: DataSource, sql: String): List<String> = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                generateSequence { if (rows.next()) rows.getString(1) else null }.toList()
            }
        }
    }

    private fun relations(dataSource: DataSource): List<String> =
        query(dataSource, "SELECT relname FROM pg_class WHERE relnamespace = current_schema()::regnamespace ORDER BY 1")

    @Test
    fun `an empty database holds none and stays empty, whatever the store's ddl`() {
        PostgresFixture.isolated("held_empty").use { empty ->
            Ddl.entries.forEach { ddl ->
                store(empty, ddl).placeOf(order).assert().describedAs("$ddl").isNull()
                store(empty, ddl).recordedTypes().assert().describedAs("$ddl").isEmpty()
            }
            relations(empty).assert().isEmpty()
        }
    }

    @Test
    fun `a type registered without a commit is held nowhere, nor is one the store never had, and nothing is made`() {
        PostgresFixture.isolated("held_none").use { pool ->
            val log = log(pool, "order")
            val before = relations(pool)
            query(pool, REGISTERED).assert().containsExactly("order")

            store(pool).placeOf(order).assert().isNull()
            store(pool).placeOf(AggregateType(CONTEXT, "cart")).assert().isNull()
            // A void is no commit: its request was given up before it had one.
            runBlocking { log.voidRequest(order.ref("tenant", "a-1"), "given-up", null) }
                .assert().isEqualTo(RequestLookup.Voided.of(null))
            store(pool).placeOf(order).assert().isNull()

            relations(pool).assert().isEqualTo(before)
            query(pool, REGISTERED).assert().containsExactly("order")
        }
    }

    @Test
    fun `a committed type is held at one place, whichever pool asks, and at another in another schema`() {
        PostgresFixture.isolated("held_one").use { pool ->
            log(pool, "order", "cart").commit(order)
            val place = store(pool).placeOf(order)
            place.assert().isNotNull()
            store(pool, Ddl.NONE).placeOf(order).assert().isEqualTo(place)
            store(pool).placeOf(AggregateType(CONTEXT, "cart")).assert().isNull()
            store(pool).placeOf(AggregateType("other", "order")).assert().isNull()

            HikariDataSource(HikariConfig().apply { pool.copyStateTo(this) }).use { again ->
                again.assert().isNotEqualTo(pool)
                store(again).placeOf(order).assert().isEqualTo(place)
            }
            PostgresFixture.isolated("held_other").use { other ->
                log(other, "order").commit(order)
                store(other).placeOf(order).assert().isNotNull().isNotEqualTo(place)
            }
        }
    }

    @Test
    fun `a store that found no log yet finds one made later`() {
        PostgresFixture.isolated("held_later").use { pool ->
            val store = store(pool)
            store.placeOf(order).assert().isNull()
            log(pool, "order").commit(order)
            store.placeOf(order).assert().isNotNull()
        }
    }

    @Test
    fun `two servers set up alike are two places, though every oid in them is the same`() {
        val places = List(2) {
            PostgreSQLContainer(WowContainers.POSTGRES_IMAGE).use { server ->
                server.start()
                pool(server).use { pool ->
                    log(pool, "order").commit(order)
                    store(pool).placeOf(order) as PostgresLogPlace
                }
            }
        }
        // The control: the oids alone would call them one.
        places[1].copy(started = places[0].started).assert().isEqualTo(places[0])
        places[1].assert().isNotEqualTo(places[0])
    }

    @Test
    fun `a dropped table is no place, though its registry row stands`() {
        PostgresFixture.isolated("held_dropped").use { pool ->
            log(pool, "order").commit(order)
            pool.connection.use { connection ->
                connection.createStatement().use {
                    it.execute("DROP TABLE ${PostgresEventLogTables(CONTEXT).aggregate("order").log}")
                }
            }
            query(pool, REGISTERED).assert().containsExactly("order")
            store(pool).placeOf(order).assert().isNull()
        }
    }

    @Test
    fun `a context whose name makes the same table is not answered with another's commits`() {
        PostgresFixture.isolated("held_alike").use { pool ->
            val alike = AggregateType("shop-a", "order")
            log(pool, "order", context = "shop_a").commit(AggregateType("shop_a", "order"))
            store(pool).placeOf(AggregateType("shop_a", "order")).assert().isNotNull()
            store(pool).placeOf(alike).assert().isNull()
        }
    }

    @Test
    fun `a type a store holds none of costs one statement, and a held one two, once the registry is found`() {
        PostgresFixture.isolated("held_cost").use { pool ->
            val counted = CountedDataSource(pool)
            val store = store(counted.dataSource)
            fun statementsOf(type: AggregateType) = counted.begin().let { mark ->
                store.placeOf(type)
                counted.since(mark).size
            }
            // No registry: that alone is asked.
            statementsOf(order).assert().isEqualTo(1)
            log(pool, "order").commit(order)
            statementsOf(order).assert().isEqualTo(3)
            statementsOf(order).assert().isEqualTo(2)
            statementsOf(AggregateType(CONTEXT, "cart")).assert().isEqualTo(1)
        }
    }

    @Test
    fun `asking a store of snapshots alone does not judge its connections as a log's`(): Unit = runBlocking {
        PostgresFixture.isolated("held_async").use { pool ->
            log(pool, "order").commit(order)
            val config = HikariConfig().apply {
                pool.copyStateTo(this)
                connectionInitSql = "SET synchronous_commit = off"
            }
            HikariDataSource(config).use { asynchronous ->
                val store = store(asynchronous)
                val snapshots = store.snapshots(CONTEXT)
                store.createSchemas()
                store.placeOf(order).assert().isNotNull()
                snapshots.load(order.ref("tenant", "a-1")).assert().isNull()
            }
        }
    }

    @Test
    fun `types lists every registered aggregate type across contexts without creating anything`() {
        PostgresFixture.isolated("held_types").use { pool ->
            log(pool, "order", "cart", context = "shop").commit(AggregateType("shop", "order"))
            log(pool, "account", context = "bank")
            val before = relations(pool)
            store(pool, Ddl.NONE).recordedTypes().assert().containsExactlyInAnyOrder(
                AggregateType("shop", "order"),
                AggregateType("shop", "cart"),
                AggregateType("bank", "account"),
            )
            relations(pool).assert().isEqualTo(before)
        }
    }

    @Test
    fun `an aggregate outside a tenant is one committed in another, before it or after, and nothing is made`() {
        PostgresFixture.isolated("held_outside").use { pool ->
            store(pool).outside(order, SHARED).assert().describedAs("no log").isNull()
            relations(pool).assert().isEmpty()

            val log = log(pool, "order")
            val before = relations(pool)
            store(pool).outside(order, SHARED).assert().describedAs("no commit").isNull()
            store(pool).outside(AggregateType(CONTEXT, "cart"), SHARED).assert().describedAs("no table").isNull()
            runBlocking {
                log.voidRequest(order.ref("A", "a-0"), "given-up", null)
            }.assert().isEqualTo(RequestLookup.Voided.of(null))
            store(pool).outside(order, SHARED).assert().describedAs("a void alone").isNull()

            log.commit(order, SHARED)
            store(pool).outside(order, SHARED).assert().describedAs("the tenant's own").isNull()
            log.commit(order, "zone", "z-1")
            store(pool).outside(order, SHARED).assert().isEqualTo(order.ref("zone", "z-1"))
            log.commit(order, "A", "a-2")
            store(pool, Ddl.NONE).outside(order, SHARED).assert().isEqualTo(order.ref("A", "a-2"))

            relations(pool).assert().isEqualTo(before)
            query(pool, REGISTERED).assert().containsExactly("order")
        }
    }

    @Test
    fun `a dropped table and a context that makes the same one hold no aggregate outside a tenant`() {
        PostgresFixture.isolated("held_outside_none").use { pool ->
            val holder = AggregateType("shop_a", "order")
            log(pool, "order", context = holder.context).commit(holder)
            store(pool).outside(holder, SHARED).assert().isEqualTo(holder.ref("tenant", "a-1"))
            store(pool).outside(AggregateType("shop-a", "order"), SHARED).assert().isNull()

            pool.connection.use { connection ->
                connection.createStatement().use {
                    it.execute("DROP TABLE ${PostgresEventLogTables(holder.context).aggregate("order").log}")
                }
            }
            store(pool).outside(holder, SHARED).assert().isNull()
        }
    }

    @Test
    fun `an aggregate outside a tenant is sought along the version key alone in a large table never analyzed`() {
        PostgresFixture.isolated("held_outside_plan").use { pool ->
            val log = log(pool, "order")
            val table = PostgresEventLogTables(CONTEXT).aggregate("order")
            pool.connection.use { connection ->
                connection.createStatement().use {
                    it.execute("ALTER TABLE ${table.log} SET (autovacuum_enabled = false)")
                    // Past the sequences the log's own counter gives.
                    it.execute(
                        "INSERT INTO ${table.log} (partition, sequence, tenant_id, aggregate_id, version, command_id, " +
                            "request_id, command_type, commit_time, append_id, events, headers) " +
                            "SELECT 0, $LARGE + n, '$SHARED', 'a-' || n, 1, 'c-' || n, 'r-' || n, 'held.order.Act', n, " +
                            "'append-' || n, '[]'::jsonb, '{}' FROM generate_series(1, $LARGE) AS n",
                    )
                }
            }
            // The control: the planner knows nothing of the table.
            query(
                pool,
                "SELECT count(*) FROM pg_stats WHERE schemaname = current_schema()"
            ).assert().containsExactly("0")

            store(pool).outside(order, SHARED).assert().isNull()
            assertSoughtByVersionKey(planOf(pool, table), table)

            log.commit(order, "zone", "z-1")
            store(pool).outside(order, SHARED).assert().isEqualTo(order.ref("zone", "z-1"))
            assertSoughtByVersionKey(planOf(pool, table), table)
        }
    }

    @Test
    fun `void-only tenants are stepped over by tenant along the version key without scanning their voids`() {
        PostgresFixture.isolated("held_outside_voids").use { pool ->
            val log = log(pool, "order")
            val table = PostgresEventLogTables(CONTEXT).aggregate("order")
            pool.connection.use { connection ->
                connection.createStatement().use {
                    it.execute("ALTER TABLE ${table.log} SET (autovacuum_enabled = false)")
                    // Two void-only tenants below SHARED and one above it, each with thousands of voids and no stream.
                    it.execute(
                        "INSERT INTO ${table.log} (partition, sequence, tenant_id, request_id) " +
                            "SELECT -1, n, 'A', 'v-a-' || n FROM generate_series(1, $VOIDS) AS n",
                    )
                    it.execute(
                        "INSERT INTO ${table.log} (partition, sequence, tenant_id, request_id) " +
                            "SELECT -1, $VOIDS + n, 'B', 'v-b-' || n FROM generate_series(1, $VOIDS) AS n",
                    )
                    it.execute(
                        "INSERT INTO ${table.log} (partition, sequence, tenant_id, request_id) " +
                            "SELECT -1, ${2 * VOIDS} + n, 'y-void', 'v-y-' || n FROM generate_series(1, $VOIDS) AS n",
                    )
                }
            }
            log.commit(order, SHARED, "s-1")

            store(pool).outside(order, SHARED).assert().describedAs("only voids outside").isNull()
            val nonePlan = planOf(pool, table)
            assertSoughtByVersionKey(nonePlan, table)
            // Three void-only tenants stepped over (A, B, y-void) plus one terminating seek per side: far below VOIDS.
            actualLoopsOf(nonePlan).assert().describedAs(nonePlan).isLessThanOrEqualTo(10)
            rootSharedBlocksOf(nonePlan).assert().describedAs(nonePlan).isLessThanOrEqualTo(64)

            log.commit(order, "zone", "z-1")
            store(pool).outside(order, SHARED).assert().isEqualTo(order.ref("zone", "z-1"))
            val foundPlan = planOf(pool, table)
            assertSoughtByVersionKey(foundPlan, table)
            actualLoopsOf(foundPlan).assert().describedAs(foundPlan).isLessThanOrEqualTo(10)
            rootSharedBlocksOf(foundPlan).assert().describedAs(foundPlan).isLessThanOrEqualTo(64)
        }
    }

    /** The plan of [PostgresHeldLogs.firstOutsideOf] outside [SHARED], as the store runs it, with what it read. */
    private fun planOf(dataSource: DataSource, table: AggregateLogTable): String =
        dataSource.connection.use { connection ->
            inTransaction(connection, readOnly = true) { bound ->
                bound.createStatement().use { it.execute(PostgresSnapshotTables.KEY_ORDER_ONLY) }
                bound.prepareStatement(
                    "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) ${PostgresHeldLogs.firstOutsideOf(table)}",
                ).use { query ->
                    query.setString(1, SHARED)
                    query.setString(2, SHARED)
                    query.setString(3, SHARED)
                    query.executeQuery().use { rows ->
                        rows.next()
                        rows.getString(1)
                    }
                }
            }
        }

    /** Holds that [plan] descends [table]'s version key on every seek and reads no row in vain. */
    private fun assertSoughtByVersionKey(plan: String, table: AggregateLogTable) {
        INDEX_NAME.findAll(plan).map { it.groupValues[1] }.toList().assert().describedAs(plan)
            .containsExactly(table.versionKey, table.versionKey, table.versionKey, table.versionKey)
        plan.assert().containsPattern("\"Node Type\": \"Index (Only )?Scan\"")
            .doesNotContain("Seq Scan", "Bitmap", "\"Sort\"")
        INDEX_SCAN_FILTER.find(plan).assert().describedAs(plan).isNull()
    }

    /** Sum of `Actual Loops` across every Index Scan node in [plan]. */
    private fun actualLoopsOf(plan: String): Int =
        INDEX_SCAN_LOOPS.findAll(plan).sumOf { it.groupValues[1].toInt() }

    /** Total shared blocks hit or read by the root plan node of [plan]. */
    private fun rootSharedBlocksOf(plan: String): Int =
        ROOT_SHARED_HIT.find(plan)!!.groupValues[1].toInt() + ROOT_SHARED_READ.find(plan)!!.groupValues[1].toInt()

    @Test
    fun `a store that does not answer fails, and says nothing of what it holds`() {
        val pool = PostgresFixture.isolated("held_closed")
        val store = store(pool)
        pool.close()
        assertThrownBy<SQLException> { store.placeOf(order) }
    }

    private fun pool(server: PostgreSQLContainer) = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = server.jdbcUrl
            username = server.username
            password = server.password
            maximumPoolSize = 2
        },
    )

    private companion object {
        const val CONTEXT = "held"
        const val REGISTERED = "SELECT aggregate FROM ${PostgresEventLogTables.REGISTRY}"
        const val SHARED = "shared"
        const val LARGE = 20_000
        const val VOIDS = 5_000
        val INDEX_NAME = Regex("\"Index Name\": \"([^\"]+)\"")
        val INDEX_SCAN_FILTER = Regex("\"Node Type\": \"Index (?:Only )?Scan\"[^{}]*\"Filter\":")
        val INDEX_SCAN_LOOPS = Regex("\"Index Name\": \"[^\"]+\"[\\s\\S]*?\"Actual Loops\": (\\d+)")
        val ROOT_SHARED_HIT = Regex("\"Shared Hit Blocks\": (\\d+)")
        val ROOT_SHARED_READ = Regex("\"Shared Read Blocks\": (\\d+)")
    }
}
