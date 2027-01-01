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

package me.ahoo.wow.spi.snapshot

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import org.junit.jupiter.api.Test

class SnapshotNewestTest {
    @Test
    fun `Found factory, None and Unsupported hold expected values`() {
        val snapshot = SnapshotRecord.of(
            ref = AggregateType("shop", "order").ref("t1", "o-1"),
            version = 2,
            schemaFingerprint = "fp",
            state = "{}",
            scope = Scope("alice"),
            deleted = false,
            firstEventTime = 100L,
            lastEventTime = 200L,
            appendId = "append-2",
        )
        val found = SnapshotNewest.Found.of(snapshot)
        found.snapshot.assert().isEqualTo(snapshot)
        found.assert().isEqualTo(SnapshotNewest.Found(snapshot))
        found.hashCode().assert().isEqualTo(SnapshotNewest.Found(snapshot).hashCode())
        found.toString().assert().contains("o-1")
        SnapshotNewest.None.assert().isNotEqualTo(SnapshotNewest.Unsupported)
    }
}
