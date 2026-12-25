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

package me.ahoo.wow.kernel.memory

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.ledger.DueCursor
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test

/**
 * [InMemoryFailureLedger] orders `list` and `due` by Unicode code point on every key component (context, aggregate
 * name, tenant, id), matching [me.ahoo.wow.spi.ledger.FailureLedger] and durable stores (#7893).
 */
class InMemoryFailureLedgerOrderTest {
    private val subscription = SubscriptionId.of("ledger", "order")

    private fun parked(ref: AggregateRef): ParkedAggregate =
        ParkedAggregate.of(subscription, ref, 0, 1, "boom", 0)

    @Test
    fun `list and due order entries by code point across context, aggregate name, tenant, and id`(): Unit = runBlocking {
        // U+FF21 (fullwidth A) < U+1F600 (emoji) by code point, while UTF-16 code units order surrogate 0xD83D first.
        val low = "\uFF21"
        val high = "\uD83D\uDE00"
        val cases = listOf(
            AggregateType(low, "agg").ref("t", "id") to AggregateType(high, "agg").ref("t", "id"),
            AggregateType("ctx", low).ref("t", "id") to AggregateType("ctx", high).ref("t", "id"),
            AggregateType("ctx", "agg").ref(low, "id") to AggregateType("ctx", "agg").ref(high, "id"),
            AggregateType("ctx", "agg").ref("t", low) to AggregateType("ctx", "agg").ref("t", high),
        )
        for ((first, second) in cases) {
            val ledger = InMemoryFailureLedger()
            // Park the higher code-point entry first so insertion order cannot decide listing order.
            ledger.replace(null, parked(second)).assert().isTrue()
            ledger.replace(null, parked(first)).assert().isTrue()
            ledger.list(subscription).map { it.ref }.assert().containsExactly(first, second)
            ledger.due(subscription, listOf(0), now = 1).map { it.ref }.assert().containsExactly(first, second)
            // Paging after the first returns the second, never skipping it across the surrogate boundary.
            ledger.list(subscription, after = first).map { it.ref }.assert().containsExactly(second)
            ledger.due(subscription, listOf(0), now = 1, after = DueCursor.of(0, null, first)).map { it.ref }
                .assert().containsExactly(second)
        }
    }
}
