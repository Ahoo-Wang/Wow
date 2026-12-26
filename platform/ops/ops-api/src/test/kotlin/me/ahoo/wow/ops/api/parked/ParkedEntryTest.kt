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

package me.ahoo.wow.ops.api.parked

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

class ParkedEntryTest {
    private val aggregate = EntryAggregate("eshop-ordering", "order", "acme", "o-1")
    private val spec = EntryRetrySpec(maxRetries = 5, initialBackoff = "PT30S", claimTtl = "PT1M")

    private fun entry(reason: String = "timeout"): ParkedEntry = ParkedEntry.of(
        service = "ordering",
        context = "eshop-ordering",
        subscription = "order.projection",
        aggregate = aggregate,
        fromVersion = 2,
        reason = reason,
        failedAt = 1000L,
        retrySpec = spec,
        status = "scheduled",
        recordedAt = 1100L,
    )

    @Test
    fun `of constructs a value with defaults, value equality and no data-class members`() {
        val one = entry()
        val same = entry()
        val other = entry(reason = "boom")

        one.assert().isEqualTo(one)
        one.assert().isEqualTo(same)
        one.hashCode().assert().isEqualTo(same.hashCode())
        one.assert().isNotEqualTo(other)
        one.assert().isNotEqualTo("not-an-entry")
        one.toString().assert().contains("service=ordering").contains("status=scheduled")
        one.fromPosition.assert().isNull()
        one.skipOnly.assert().isFalse()
        one.retries.assert().isZero()
        one.lastRetryAt.assert().isNull()
        one.recoverable.assert().isEqualTo(ParkedEntry.UNKNOWN)
        one.request.assert().isNull()
        one.nextRetryAt.assert().isNull()
        one.parkingId.assert().isEqualTo("")

        val methods = ParkedEntry::class.java.declaredMethods.map { it.name }.toSet()
        methods.none { it == "copy" || it.startsWith("component") }.assert().isTrue()
    }
}
