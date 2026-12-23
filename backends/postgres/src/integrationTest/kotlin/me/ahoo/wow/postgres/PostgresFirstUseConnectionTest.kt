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
import me.ahoo.wow.spi.reservation.ConfirmOutcome
import me.ahoo.wow.spi.reservation.ReservationAttempt
import me.ahoo.wow.spi.reservation.ReservationScope
import me.ahoo.wow.spi.snapshot.SnapshotFill
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotSaveOutcome
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.time.Duration.Companion.minutes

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

            borrows.set(0)
            val reserveType = scope("reserve")
            store.reserve(
                reserveType,
                reserveType.digestOf("k1"),
                reserveType.type.ref("tenant", "a1"),
                ReservationAttempt.of("h1", "r-h1", 1),
                5.minutes
            )
                .assert().isNotNull()
            borrows.get().assert().isEqualTo(1)

            borrows.set(0)
            val abandonType = scope("abandon")
            store.abandon(
                abandonType,
                abandonType.digestOf("k1"),
                abandonType.type.ref("tenant", "a1"),
                ReservationAttempt.of("h1", "r-h1", 1)
            ).assert().isFalse()
            borrows.get().assert().isEqualTo(1)

            borrows.set(0)
            val confirmType = scope("confirm")
            store.confirm(confirmType, confirmType.digestOf("k1"), confirmType.type.ref("tenant", "a1"), 1)
                .assert().isEqualTo(ConfirmOutcome.Confirmed)
            borrows.get().assert().isEqualTo(1)

            borrows.set(0)
            val releaseType = scope("release")
            store.release(
                releaseType,
                releaseType.digestOf("k1"),
                releaseType.type.ref("tenant", "a1"),
                1
            ).assert().isFalse()
            borrows.get().assert().isEqualTo(1)

            borrows.set(0)
            val findType = scope("find")
            store.find(findType, findType.digestOf("k1")).assert().isNull()
            borrows.get().assert().isEqualTo(1)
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

            val distinct = listOf(
                async(Dispatchers.IO) {
                    store.reserve(
                        order,
                        order.digestOf("o@x"),
                        order.type.ref("tenant", "o1"),
                        ReservationAttempt.of("h1", "r-h1", 1),
                        5.minutes
                    )
                },
                async(Dispatchers.IO) {
                    store.reserve(
                        cart,
                        cart.digestOf("c@x"),
                        cart.type.ref("tenant", "c1"),
                        ReservationAttempt.of("h1", "r-h1", 1),
                        5.minutes
                    )
                },
            ).awaitAll()
            distinct.forEach { it.assert().isNotNull() }

            val same = listOf(
                async(Dispatchers.IO) {
                    store.reserve(
                        payment,
                        payment.digestOf("p1@x"),
                        payment.type.ref("tenant", "p1"),
                        ReservationAttempt.of("h1", "r-h1", 1),
                        5.minutes
                    )
                },
                async(Dispatchers.IO) {
                    store.reserve(
                        payment,
                        payment.digestOf("p2@x"),
                        payment.type.ref("tenant", "p2"),
                        ReservationAttempt.of("h2", "r-h2", 1),
                        5.minutes
                    )
                },
            ).awaitAll()
            same.forEach { it.assert().isNotNull() }
        }
    }

    @Test
    fun `snapshotTailsWith ensures snapshot table on the held connection in a pool of size 1`(): Unit = runBlocking {
        val ctx = PostgresFixture.newContext("held")
        val order = AggregateType(ctx, "order")
        val removed = AggregateType(ctx, "removed")
        PostgresFixture.log(1, ctx, aggregates = listOf("order", "removed"))
        // Make removed's snapshot table with a registry record and drop the table while keeping its record.
        PostgresFixture.snapshotStore(ctx).claim(removed, 1, SnapshotFill.SUBSCRIPTION, lower = false)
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

                checkSingleBorrow { store.save(snapshot(AggregateType(ctx, "s_save"), "a1", 1)).assert().isTrue() }
                checkSingleBorrow {
                    store.rewrite(snapshot(AggregateType(ctx, "s_rewrite"), "a1", 1)).assert().isTrue()
                }
                checkSingleBorrow {
                    store.saveAll(listOf(snapshot(AggregateType(ctx, "s_batch"), "a1", 1)))
                        .assert().containsExactly(SnapshotSaveOutcome.Written)
                }
                checkSingleBorrow { store.markStale(AggregateType(ctx, "s_stale").ref("tenant", "a1")) }
                checkSingleBorrow { store.pending(AggregateType(ctx, "s_pending"), 1, null, 10).assert().isEmpty() }
                checkSingleBorrow { store.table(AggregateType(ctx, "s_table")).assert().isNull() }
                checkSingleBorrow {
                    store.claim(AggregateType(ctx, "s_claim"), 1, SnapshotFill.SUBSCRIPTION, lower = false)
                        .assert().isNotNull()
                }
                checkSingleBorrow { store.renew(AggregateType(ctx, "s_renew"), 1).assert().isNull() }
                checkSingleBorrow { store.markBackfilled(AggregateType(ctx, "s_bf"), 1, 1) }
                checkSingleBorrow { store.mark(AggregateType(ctx, "s_mark"), 1, rebuilding = false, backfilled = true) }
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
            store.claim(type, 1, SnapshotFill.SUBSCRIPTION, lower = false)
            store.save(snapshot(type, "a1", 1)).assert().isTrue()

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
            store.save(snapshot(type, "a2", 1)).assert().isFalse()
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
    )

    private companion object {
        const val POOL_TIMEOUT_MS = 1_500L
    }
}
