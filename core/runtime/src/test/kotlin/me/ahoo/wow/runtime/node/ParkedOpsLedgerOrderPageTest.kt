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

package me.ahoo.wow.runtime.node

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test

/**
 * Multi-holder paged listing of parked entries ([ParkedOps.list]) shows every entry across pages when supplementary
 * characters meet U+E000..U+FFFF (#7893).
 */
class ParkedOpsLedgerOrderPageTest {
    private val subscription = SubscriptionId("shop", "paged")
    private val type = AggregateType("shop", "order")

    private fun parked(id: String): ParkedAggregate =
        ParkedAggregate.of(subscription, type.ref("tenant", id), 0, 1, "boom", 0)

    @Test
    fun `a paged listing across holders does not skip an entry past U+E000 by code point`(): Unit = runBlocking {
        val groupA = InMemoryFailureLedger()
        val groupB = InMemoryFailureLedger()
        ParkedAggregates(groupA).park(parked("B")).changed.assert().isTrue()
        // By code point, U+E000 sits between "B" and U+10000x; by UTF-16 code unit, U+10000x sits before U+E000.
        ParkedAggregates(groupB).park(parked("\uD800\uDC00x")).changed.assert().isTrue()
        ParkedAggregates(groupB).park(parked("\uE000")).changed.assert().isTrue()

        val ops = ParkedOps {
            listOf(
                ParkedOps.Scope(
                    testGroup("shop#a"),
                    { setOf(subscription) },
                    groupA,
                    ParkedRetryOptions(),
                    { null },
                    { _, _ -> true },
                ),
                ParkedOps.Scope(
                    testGroup("shop#b"),
                    { setOf(subscription) },
                    groupB,
                    ParkedRetryOptions(),
                    { null },
                    { _, _ -> true },
                ),
            )
        }

        val listed = ArrayList<String>()
        var after: ParkedKey? = null
        do {
            val page = ops.list(subscription = subscription, after = after, limit = 2)
            listed += page.entries.map { it.entry.ref.id }
            after = page.next
        } while (after != null)

        listed.assert().containsExactly("B", "\uE000", "\uD800\uDC00x")
    }
}
