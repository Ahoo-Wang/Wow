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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.postgres.timer.PostgresTimerTables
import org.junit.jupiter.api.Test

/** Unit tests for [PostgresIdentifiers.scanPrefix] and [PostgresIdentifiers.matchesContext]. */
class PostgresIdentifiersMatchTest {
    @Test
    fun `normal and hyphenated contexts match their own tables and reject sibling prefixes`() {
        val shop = PostgresTimerTables("shop")
        shop.scanPrefix.assert().isEqualTo("wow_timer__shop__")
        shop.matchesContext(PostgresIdentifiers.of("wow_timer", "shop", "order")).assert().isTrue()
        shop.matchesContext(PostgresIdentifiers.of("wow_timer", "shop", "order-item")).assert().isTrue()
        shop.matchesContext(PostgresIdentifiers.of("wow_timer", "shop", "a".repeat(80))).assert().isTrue()
        shop.matchesContext(PostgresIdentifiers.of("wow_timer", "shop-cart", "order")).assert().isFalse()
        shop.matchesContext("wow_timer_aggregate").assert().isFalse()

        val hyphen = PostgresTimerTables("my-shop")
        hyphen.scanPrefix.assert().isEqualTo("wow_timer__my_shop__")
        hyphen.matchesContext(PostgresIdentifiers.of("wow_timer", "my-shop", "order")).assert().isTrue()
    }

    @Test
    fun `boundary-length and truncated contexts match both untruncated and hashed tables without false positives`() {
        listOf(41, 42, 43, 44, 49, 50).forEach { length ->
            val context = "c".repeat(length - 1) + "z"
            val tables = PostgresTimerTables(context)
            val shortTable = PostgresIdentifiers.of("wow_timer", context, "order")
            val longTable = PostgresIdentifiers.of("wow_timer", context, "very-long-aggregate-name-" + "a".repeat(30))
            val sibling = PostgresIdentifiers.of("wow_timer", "$context-x", "order")

            shortTable.startsWith(tables.scanPrefix).assert()
                .describedAs("length=$length shortTable=$shortTable scanPrefix=${tables.scanPrefix}").isTrue()
            longTable.startsWith(tables.scanPrefix).assert()
                .describedAs("length=$length longTable=$longTable scanPrefix=${tables.scanPrefix}").isTrue()
            tables.matchesContext(shortTable).assert()
                .describedAs("length=$length shortTable=$shortTable").isTrue()
            tables.matchesContext(longTable).assert()
                .describedAs("length=$length longTable=$longTable").isTrue()
            if (length < 43) {
                // For context length >= 43, "$context-x" truncates to the exact same 43-char context prefix + 8-hex hash.
                tables.matchesContext(sibling).assert()
                    .describedAs("length=$length sibling=$sibling").isFalse()
            }
        }

        val longContext = "l".repeat(50)
        val longTables = PostgresTimerTables(longContext)
        longTables.matchesContext("wow_timer__${"l".repeat(43)}_notahash").assert().isFalse()
        longTables.matchesContext("wow_timer__other__order").assert().isFalse()
    }

    @Test
    fun `every log table of a context matches it, whatever the lengths, and the log's other tables match none`() {
        // A start without its counters looks for a context's log tables by name alone (#10550): one that matched
        // neither the prefix nor the shape would be passed over, and the counters begun again under its entries.
        val prefix = PostgresEventLogTables.PREFIX
        (1..60).forEach { length ->
            val context = "c".repeat(length)
            val scanPrefix = PostgresIdentifiers.scanPrefix(prefix, context)
            (1..60).forEach { aggregateLength ->
                val table = PostgresEventLogTables(context).aggregate("a".repeat(aggregateLength)).base
                table.startsWith(scanPrefix).assert().describedAs("$table begins with $scanPrefix").isTrue()
                PostgresIdentifiers.matchesContext(prefix, context, table).assert()
                    .describedAs("$table is of $context").isTrue()
            }
            listOf(PostgresEventLogTables.REGISTRY, PostgresEventLogTables(context).partitionsBase).forEach { other ->
                PostgresIdentifiers.matchesContext(prefix, context, other).assert()
                    .describedAs("$other is of $context").isFalse()
            }
        }
        // `_` is a letter here, no wildcard, and a context's name ends at `__`.
        listOf("wow_log__my_shop_cart__order", "wow_log__myxshop__order", "wow_log__my_shop2__order").forEach { other ->
            PostgresIdentifiers.matchesContext(prefix, "my-shop", other).assert().describedAs(other).isFalse()
        }
    }
}
