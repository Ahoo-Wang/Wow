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

import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.snapshot.PostgresSnapshotStore
import me.ahoo.wow.spi.log.AppendConcurrency
import me.ahoo.wow.spi.store.StoreConfig
import org.junit.jupiter.api.Test
import javax.sql.DataSource

/**
 * [PostgresEventLog.catchUpAppendsInFlight]: a quarter of the pool, capped at 8, never below the steady count (2),
 * staying at 2 when the pool size is unknown or small, and unwrapping [PostgresTimeouts.timed] wrappers.
 */
class PostgresEventLogCatchUpTest {
    @Test
    fun `an unknown or non-positive pool should stay at the steady count`() {
        PostgresEventLog.catchUpOf(null).assert().isEqualTo(2)
        val plain = mockk<DataSource>(relaxed = true)
        PostgresEventLog(plain, "shop", 8).catchUpAppendsInFlight.assert().isEqualTo(2)
        PostgresEventLog(PooledDataSource(0), "shop", 8).catchUpAppendsInFlight.assert().isEqualTo(2)
        PostgresEventLog(PooledDataSource(-1), "shop", 8).catchUpAppendsInFlight.assert().isEqualTo(2)
    }

    @Test
    fun `a small pool should stay at the steady count`() {
        PostgresEventLog.catchUpOf(1).assert().isEqualTo(2)
        PostgresEventLog.catchUpOf(10).assert().isEqualTo(2)
        PostgresEventLog.catchUpOf(11).assert().isEqualTo(2)
        PostgresEventLog(PooledDataSource(10), "shop", 8).catchUpAppendsInFlight.assert().isEqualTo(2)
    }

    @Test
    fun `a mid-sized pool should scale at a quarter of its size`() {
        PostgresEventLog.catchUpOf(12).assert().isEqualTo(3)
        PostgresEventLog.catchUpOf(16).assert().isEqualTo(4)
        PostgresEventLog.catchUpOf(24).assert().isEqualTo(6)
        PostgresEventLog(PooledDataSource(16), "shop", 8).catchUpAppendsInFlight.assert().isEqualTo(4)
    }

    @Test
    fun `a production or large pool should cap at eight appends in flight`() {
        PostgresEventLog.catchUpOf(32).assert().isEqualTo(8)
        PostgresEventLog.catchUpOf(100).assert().isEqualTo(8)
        PostgresEventLog(PooledDataSource(32), "shop", 8).catchUpAppendsInFlight.assert().isEqualTo(8)
        PostgresEventLog(PooledDataSource(100), "shop", 8).catchUpAppendsInFlight.assert().isEqualTo(8)
    }

    @Test
    fun `catchUpOf should never drop below an explicit steady count`() {
        PostgresEventLog.catchUpOf(null, 4).assert().isEqualTo(4)
        PostgresEventLog.catchUpOf(10, 4).assert().isEqualTo(4)
        PostgresEventLog.catchUpOf(24, 4).assert().isEqualTo(6)
        PostgresEventLog.catchUpOf(32, 4).assert().isEqualTo(8)
        PostgresEventLog.catchUpOf(100, 10).assert().isEqualTo(10)
    }

    @Test
    fun `timed data source wrappers should still expose the pool size to log and snapshot store`() {
        val pooled = PooledDataSource(32)
        val timed = PostgresTimeouts.timed(pooled)
        val nested = PostgresTimeouts.timed(timed, PostgresTimeouts.DDL)
        PostgresEventLog(timed, "shop", 8).catchUpAppendsInFlight.assert().isEqualTo(8)
        PostgresEventLog(nested, "shop", 8).catchUpAppendsInFlight.assert().isEqualTo(8)
        PostgresSnapshotStore(timed, "shop").catchUpWritesInFlight.assert().isEqualTo(8)

        val smallStore = PostgresStore(StoreConfig("small", PostgresStoreProvider.TYPE), PooledDataSource(10))
        val largeStore = PostgresStore(StoreConfig("large", PostgresStoreProvider.TYPE), pooled)
        (smallStore.log("shop", 8) as AppendConcurrency).catchUpAppendsInFlight.assert().isEqualTo(2)
        (largeStore.log("shop", 8) as AppendConcurrency).catchUpAppendsInFlight.assert().isEqualTo(8)
    }

    /** A DataSource exposing HikariCP's `getMaximumPoolSize()` without opening connections. */
    class PooledDataSource(
        private val maxSize: Int,
        private val delegate: DataSource = mockk(relaxed = true),
    ) : DataSource by delegate {
        @Suppress("unused")
        fun getMaximumPoolSize(): Int = maxSize
    }
}
