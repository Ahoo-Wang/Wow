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

class SnapshotRecordIncompleteTest {
    private fun snapshot(schemaFingerprint: String) = SnapshotRecord.of(
        ref = AggregateType("shop", "order").ref("t1", "order-1"),
        version = 1,
        schemaFingerprint = schemaFingerprint,
        state = "{}",
        firstEventTime = 1,
        lastEventTime = 1,
        appendId = "append-1",
    )

    @Test
    fun `a snapshot is incomplete when its fingerprint names the fields its state lacks`() {
        snapshot("0123456789abcdef").incomplete.assert().isFalse()
        snapshot("0123456789abcdef without OrderPlaced:shop.OrderPlaced.discount").incomplete.assert().isTrue()
        snapshot("0123456789abcdef without *").incomplete.assert().isTrue()
    }

    @Test
    fun `what says so is the fingerprint alone, which the text and equality already tell`() {
        val incomplete = snapshot("0123456789abcdef without *")
        incomplete.toString().assert().contains("without *").doesNotContain("incomplete")
        incomplete.assert().isEqualTo(snapshot("0123456789abcdef without *")).isNotEqualTo(snapshot("0123456789abcdef"))
    }
}
