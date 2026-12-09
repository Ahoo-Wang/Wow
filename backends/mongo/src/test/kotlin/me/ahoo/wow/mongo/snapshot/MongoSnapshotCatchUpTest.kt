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

package me.ahoo.wow.mongo.snapshot

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/**
 * The store's writes while its subscription is behind (#8687): sixteen, a quarter of a smaller pool, never under the
 * steady count. That the subscription's writes reach the count on full takes and fall back under a quarter of a batch
 * is [me.ahoo.wow.runtime.snapshot.SnapshotWritesCatchUpTest]'s, for any store whose two counts differ.
 */
class MongoSnapshotCatchUpTest {
    @Test
    fun `an unknown pool should give sixteen writes behind`() {
        MongoSnapshotStore.catchUpOf(null, 2).assert().isEqualTo(16)
    }

    @Test
    fun `the driver's default pool of 100 should give sixteen, the count's ceiling`() {
        MongoSnapshotStore.catchUpOf(100, 2).assert().isEqualTo(16)
        MongoSnapshotStore.catchUpOf(64, 2).assert().isEqualTo(16)
    }

    @Test
    fun `a smaller pool should give a quarter of itself`() {
        MongoSnapshotStore.catchUpOf(63, 2).assert().isEqualTo(15)
        MongoSnapshotStore.catchUpOf(20, 2).assert().isEqualTo(5)
    }

    @Test
    fun `a pool whose quarter is under the steady count should keep the steady count`() {
        MongoSnapshotStore.catchUpOf(7, 2).assert().isEqualTo(2)
        MongoSnapshotStore.catchUpOf(1, 2).assert().isEqualTo(2)
    }
}
