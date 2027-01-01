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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.postgres.reservation.PostgresReservationStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotTables
import me.ahoo.wow.spi.Ddl
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.spi.snapshot.SnapshotTable
import me.ahoo.wow.spi.snapshot.SnapshotTag
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * First-use table ensure uses the operation's already-held connection rather than borrowing a second connection from
 * the pool (#7533): a pool of size 1 never deadlocks on [PostgresReservationStore] or
 * [PostgresEventLog.snapshotTailsWith], concurrent first uses filling a pool of size `N` complete cleanly, and
 * [PostgresSnapshotStore] operations borrow one connection per first-use call.
 */
class PostgresFirstUseConnectionTest {
    private inline fun <T> withPool(size: Int, block: (DataSource, AtomicInteger) -> T): T {
        val pg = WowContainers.postgres
        val pool = HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = pg.jdbcUrl
                username = pg.username
                password = pg.password
                maximumPoolSize = size
                connectionTimeout = POOL_TIMEOUT_MS
            },
        )
        val borrows = AtomicInteger()
        val counted = Proxy.newProxyInstance(
            DataSource::class.java.classLoader,
            arrayOf(DataSource::class.java),
        ) { _, method, args ->
            if (method.name == "getConnection") borrows.incrementAndGet()
            method.invoke(pool, *args.orEmpty())
        } as DataSource
        return try {
            block(counted, borrows)
        } finally {
            pool.close()
        }
    }

    @Test
    fun `reservation store operations ensure on the held connection in a pool of size 1`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("held")
        withPool(1) { dataSource, borrows ->
            val store = PostgresReservationStore(dataSource)

            fun scope(aggregate: String) = ReservationScope(AggregateType(ctx, aggregate), "tenant", "email")

            val calls: List<suspend (ReservationScope, String) -> Any?> = listOf(
                { scope, digest -> store.replace(scope, digest, null, "row").assert().isTrue() },
                { scope, digest -> store.replace(scope, digest, "row", "other").assert().isFalse() },
                { scope, digest -> store.replace(scope, digest, "row", null).assert().isFalse() },
                { scope, digest -> store.read(scope, digest).assert().isNull() },
            )
            calls.forEachIndexed { n, call ->
                val scope = scope("type_$n")
                borrows.set(0)
                call(scope, scope.digestOf("k1"))
                borrows.get().assert().describedAs("call $n").isEqualTo(1)
            }
        }
    }

    @Test
    fun `reservation store concurrent first uses filling a pool of size 2 do not deadlock`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("held")
        withPool(2) { dataSource, _ ->
            val store = PostgresReservationStore(dataSource)
            val order = ReservationScope(AggregateType(ctx, "order"), "tenant", "email")
            val cart = ReservationScope(AggregateType(ctx, "cart"), "tenant", "email")
            val payment = ReservationScope(AggregateType(ctx, "payment"), "tenant", "email")

            suspend fun insertBoth(first: ReservationScope, second: ReservationScope) =
                listOf(first to "k1@x", second to "k2@x").map { (scope, key) ->
                    async(Dispatchers.IO) { store.replace(scope, scope.digestOf(key), null, "row") }
                }.awaitAll().assert().containsExactly(true, true)

            insertBoth(order, cart)
            insertBoth(payment, payment)
        }
    }

    @Test
    fun `snapshotTailsWith ensures snapshot table on the held connection in a pool of size 1`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("held")
        val order = AggregateType(ctx, "order")
        val removed = AggregateType(ctx, "removed")
        PostgresFixture.log(1, ctx, aggregates = listOf("order", "removed"))
        // Make removed's snapshot table with a registry record and drop the table while keeping its record.
        PostgresFixture.snapshotStore(ctx).let { store ->
            store.prepare(removed)
            store.replace(removed, null, SnapshotTable.of(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
        }
        PostgresFixture.dataSource.connection.use { connection ->
            connection.createStatement().use {
                it.execute("DROP TABLE ${PostgresSnapshotTables(ctx, "removed").snapshot}")
            }
        }

        withPool(1) { dataSource, borrows ->
            val log = PostgresEventLog(dataSource, ctx, 1)
            val snapshots = PostgresSnapshotStore(dataSource, ctx)
            val reader = log.snapshotTailsWith(snapshots)

            borrows.set(0)
            reader.readWithSnapshot(order.ref("tenant", "o1"), 0).snapshot.assert().isNull()
            borrows.get().assert().isEqualTo(1)

            borrows.set(0)
            reader.readWithSnapshot(removed.ref("tenant", "r1"), 0).snapshot.assert().isNull()
            borrows.get().assert().isEqualTo(1)
            snapshots.removed("removed").assert().isTrue()
        }
    }

    @Test
    fun `snapshot store operations borrow one connection on first use and zero when empty or already removed`(): Unit =
        runBlocking {
            val ctx = PostgresFixture.newContext("held")
            withPool(1) { dataSource, borrows ->
                val store = PostgresSnapshotStore(dataSource, ctx)

                fun checkSingleBorrow(block: suspend () -> Unit) = runBlocking {
                    borrows.set(0)
                    block()
                    borrows.get().assert().isEqualTo(1)
                }

                checkSingleBorrow {
                    store.save(snapshot(AggregateType(ctx, "s_save"), "a1", 1)).written.assert().isTrue()
                }
                checkSingleBorrow {
                    store.rewrite(
                        snapshot(AggregateType(ctx, "s_rewrite"), "a1", 1),
                        SnapshotTag.of(1, 0, "fp-1"),
                    ).assert().isFalse()
                }
                checkSingleBorrow {
                    store.saveAll(listOf(snapshot(AggregateType(ctx, "s_batch"), "a1", 1)))
                        .assert().containsExactly(SnapshotSaveOutcome.Written)
                }
                checkSingleBorrow { store.markStale(AggregateType(ctx, "s_stale").ref("tenant", "a1")) }
                checkSingleBorrow { store.pending(AggregateType(ctx, "s_pending"), 1, null, 10).assert().isEmpty() }
                checkSingleBorrow { store.table(AggregateType(ctx, "s_table")).assert().isNull() }
                checkSingleBorrow { store.prepare(AggregateType(ctx, "s_prepare")) }
                checkSingleBorrow {
                    store.replace(
                        AggregateType(ctx, "s_replace"),
                        null,
                        SnapshotTable.of(1, fill = SnapshotFill.SUBSCRIPTION),
                    ).assert().isTrue()
                }
                checkSingleBorrow { store.load(AggregateType(ctx, "s_load").ref("tenant", "a1")).assert().isNull() }

                borrows.set(0)
                store.saveAll(emptyList()).assert().isEmpty()
                borrows.get().assert().isZero()
            }
        }

    @Test
    fun `snapshot store detects a table dropped under its record on the held connection`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("held")
        val type = AggregateType(ctx, "dropped")
        withPool(1) { dataSource, borrows ->
            val store = PostgresSnapshotStore(dataSource, ctx, ddl = Ddl.AUTO)
            store.prepare(type)
            store.replace(type, null, SnapshotTable.of(1, fill = SnapshotFill.SUBSCRIPTION)).assert().isTrue()
            store.save(snapshot(type, "a1", 1)).written.assert().isTrue()

            PostgresFixture.dataSource.connection.use { connection ->
                connection.createStatement().use {
                    it.execute("DROP TABLE ${PostgresSnapshotTables(ctx, "dropped").snapshot}")
                }
            }

            borrows.set(0)
            store.load(type.ref("tenant", "a1")).assert().isNull()
            borrows.get().assert().isEqualTo(1)

            // Once detected removed, subsequent reads and writes borrow no connection at all.
            borrows.set(0)
            store.load(type.ref("tenant", "a1")).assert().isNull()
            store.save(snapshot(type, "a2", 1)).written.assert().isFalse()
            borrows.get().assert().isZero()
        }
    }

    private fun snapshot(type: AggregateType, id: String, version: Int) = SnapshotRecord(
        ref = type.ref("tenant", id),
        version = version,
        schemaFingerprint = "fp-1",
        state = """{"id":"$id"}""",
        scope = Scope.NONE,
        firstEventTime = 1_000L,
        lastEventTime = 2_000L,
        appendId = "append-$version",
    )

    private companion object {
        const val POOL_TIMEOUT_MS = 1_500L
    }
}
