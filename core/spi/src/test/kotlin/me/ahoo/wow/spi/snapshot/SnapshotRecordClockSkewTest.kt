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
import org.junit.jupiter.api.Test

/**
 * Multi-node NTP / wall-clock skew (#11568): a later version's commit time may precede version 1's.
 */
class SnapshotRecordClockSkewTest {
    private val ref = AggregateType("shop", "order").ref("t1", "order-1")

    @Test
    fun `SnapshotRecord tolerates firstEventTime after lastEventTime from inter-node clock skew`() {
        val viaOf = SnapshotRecord.of(
            ref = ref,
            version = 2,
            schemaFingerprint = "0123456789abcdef",
            state = "{}",
            firstEventTime = 1_000L,
            lastEventTime = 995L,
            appendId = "append-2",
        )
        viaOf.firstEventTime.assert().isEqualTo(1_000L)
        viaOf.lastEventTime.assert().isEqualTo(995L)

        val viaConstructor = SnapshotRecord(
            ref = ref,
            version = 3,
            schemaFingerprint = "0123456789abcdef",
            state = "{}",
            firstEventTime = 1_000L,
            lastEventTime = 998L,
        )
        viaConstructor.firstEventTime.assert().isEqualTo(1_000L)
        viaConstructor.lastEventTime.assert().isEqualTo(998L)

        val viaCopy = viaOf.copyWith(version = 4, lastEventTime = 990L)
        viaCopy.firstEventTime.assert().isEqualTo(1_000L)
        viaCopy.lastEventTime.assert().isEqualTo(990L)
    }
}
