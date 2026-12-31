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

package me.ahoo.wow.postgres.snapshot

import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.PostgresTimeouts
import org.junit.jupiter.api.Test
import javax.sql.DataSource

/**
 * [PostgresSnapshotStore.catchUpWritesInFlight]: a quarter of the pool, capped at 8, never below the steady count (2),
 * and staying at 2 when the pool size is unknown so a small pool is not starved. The pool's size is read through
 * [PostgresTimeouts.timed] wrappers.
 */
class PostgresSnapshotCatchUpTest {
    @Test
    fun `an unknown pool should stay at the steady count`() {
        PostgresSnapshotStore.catchUpOf(null, 2).assert().isEqualTo(2)
        val plain = mockk<DataSource>(relaxed = true)
        PostgresSnapshotStore(plain, "shop").catchUpWritesInFlight.assert().isEqualTo(2)
    }

    @Test
    fun `a small pool should stay at the steady count`() {
        PostgresSnapshotStore.catchUpOf(1, 2).assert().isEqualTo(2)
        PostgresSnapshotStore.catchUpOf(10, 2).assert().isEqualTo(2)
        PostgresSnapshotStore.catchUpOf(11, 2).assert().isEqualTo(2)
        PostgresSnapshotStore(PooledDataSource(10), "shop").catchUpWritesInFlight.assert().isEqualTo(2)
    }

    @Test
    fun `a mid-sized pool should scale at a quarter of its size`() {
        PostgresSnapshotStore.catchUpOf(12, 2).assert().isEqualTo(3)
        PostgresSnapshotStore.catchUpOf(16, 2).assert().isEqualTo(4)
        PostgresSnapshotStore.catchUpOf(24, 2).assert().isEqualTo(6)
        PostgresSnapshotStore(PooledDataSource(16), "shop").catchUpWritesInFlight.assert().isEqualTo(4)
    }

    @Test
    fun `a production or large pool should cap at eight writes in flight`() {
        PostgresSnapshotStore.catchUpOf(32, 2).assert().isEqualTo(8)
        PostgresSnapshotStore.catchUpOf(100, 2).assert().isEqualTo(8)
        PostgresSnapshotStore(PooledDataSource(32), "shop").catchUpWritesInFlight.assert().isEqualTo(8)
        PostgresSnapshotStore(PooledDataSource(100), "shop").catchUpWritesInFlight.assert().isEqualTo(8)
    }

    @Test
    fun `catchUpOf should never drop below an explicit steady count`() {
        PostgresSnapshotStore.catchUpOf(null, 4).assert().isEqualTo(4)
        PostgresSnapshotStore.catchUpOf(10, 4).assert().isEqualTo(4)
        PostgresSnapshotStore.catchUpOf(24, 4).assert().isEqualTo(6)
        PostgresSnapshotStore.catchUpOf(32, 4).assert().isEqualTo(8)

        PostgresSnapshotStore.catchUpOf(null, 10).assert().isEqualTo(10)
        PostgresSnapshotStore.catchUpOf(10, 10).assert().isEqualTo(10)
        PostgresSnapshotStore.catchUpOf(32, 10).assert().isEqualTo(10)
        PostgresSnapshotStore.catchUpOf(100, 10).assert().isEqualTo(10)
    }

    @Test
    fun `timed data source wrappers should still expose the pool size to the snapshot store`() {
        val timed = PostgresTimeouts.timed(PooledDataSource(32))
        val nested = PostgresTimeouts.timed(timed, PostgresTimeouts.DDL)
        PostgresSnapshotStore(timed, "shop").catchUpWritesInFlight.assert().isEqualTo(8)
        PostgresSnapshotStore(nested, "shop").catchUpWritesInFlight.assert().isEqualTo(8)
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
