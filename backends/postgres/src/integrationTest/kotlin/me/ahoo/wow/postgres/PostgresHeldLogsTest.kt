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
import me.ahoo.wow.api.aggregate.AggregateType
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

    /** The log of [context] on [dataSource], its registry made, and the tables of [aggregates]. */
    private fun log(dataSource: DataSource, vararg aggregates: String, context: String = CONTEXT): PostgresEventLog =
        PostgresEventLog(dataSource, context, PARTITIONS).also { log ->
            log.createSchema()
            aggregates.forEach { log.createTable(it) }
        }

    private fun PostgresEventLog.commit(type: AggregateType): Unit = runBlocking {
        append(stream("a-1", 1, aggregate = type)).assert().isInstanceOf(AppendOutcome.Committed::class.java)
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
            runBlocking { log.voidRequest(order.ref("tenant", "a-1"), "given-up") }
                .assert().isEqualTo(RequestLookup.Voided)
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
    }
}
