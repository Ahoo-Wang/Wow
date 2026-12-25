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

package me.ahoo.wow.mongo

import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.timer.MongoTimerStore
import org.junit.jupiter.api.Test

/** Unit tests for [MongoNames.matchesContext]. */
class MongoNamesMatchTest {
    @Test
    fun `normal and hyphenated contexts match their own collections and reject sibling prefixes`() {
        val prefix = MongoTimerStore.PREFIX
        MongoNames.matchesContext(prefix, "shop", MongoNames.of(prefix, "shop", "order")).assert().isTrue()
        MongoNames.matchesContext(prefix, "shop", MongoNames.of(prefix, "shop", "order-item")).assert().isTrue()
        MongoNames.matchesContext(prefix, "shop", MongoNames.of(prefix, "shop", "a".repeat(80))).assert().isTrue()
        MongoNames.matchesContext(prefix, "shop", MongoNames.of(prefix, "shop-cart", "order")).assert().isFalse()
        MongoNames.matchesContext(prefix, "shop", MongoTimerStore.REGISTRY).assert().isFalse()
        MongoNames.matchesContext(prefix, "my-shop", MongoNames.of(prefix, "my-shop", "order")).assert().isTrue()
    }

    @Test
    fun `boundary-length and truncated contexts match both untruncated and hashed collections without false positives`() {
        val prefix = MongoTimerStore.PREFIX
        listOf(41, 42, 43, 44, 49, 50).forEach { length ->
            val context = "c".repeat(length - 1) + "z"
            val scanPrefix = MongoNames.scanPrefix(prefix, context)
            val shortName = MongoNames.of(prefix, context, "order")
            val longName = MongoNames.of(prefix, context, "very-long-aggregate-name-" + "a".repeat(30))
            val sibling = MongoNames.of(prefix, "$context-x", "order")

            shortName.startsWith(scanPrefix).assert()
                .describedAs("length=$length shortName=$shortName scanPrefix=$scanPrefix").isTrue()
            longName.startsWith(scanPrefix).assert()
                .describedAs("length=$length longName=$longName scanPrefix=$scanPrefix").isTrue()
            MongoNames.matchesContext(prefix, context, shortName).assert()
                .describedAs("length=$length shortName=$shortName").isTrue()
            MongoNames.matchesContext(prefix, context, longName).assert()
                .describedAs("length=$length longName=$longName").isTrue()
            if (length < 43) {
                MongoNames.matchesContext(prefix, context, sibling).assert()
                    .describedAs("length=$length sibling=$sibling").isFalse()
            }
        }

        val longContext = "l".repeat(50)
        MongoNames.matchesContext(prefix, longContext, "wow_timer__${"l".repeat(43)}_notahash").assert().isFalse()
        MongoNames.matchesContext(prefix, longContext, "wow_timer__other__order").assert().isFalse()
    }

    @Test
    fun `every log collection of a context matches it, whatever the lengths, and the log's others match none`() {
        // A start without its counters looks for a context's log collections by name alone (#11102): one that matched
        // neither the prefix nor the shape would be passed over, and the counters begun again under its entries.
        val prefix = MongoEventLog.PREFIX
        (1..60).forEach { length ->
            val context = "c".repeat(length)
            val scanPrefix = MongoNames.scanPrefix(prefix, context)
            (1..60).forEach { aggregateLength ->
                val collection = MongoNames.of(prefix, context, "a".repeat(aggregateLength))
                collection.startsWith(scanPrefix).assert()
                    .describedAs("$collection begins with $scanPrefix").isTrue()
                MongoNames.matchesContext(prefix, context, collection).assert()
                    .describedAs("$collection is of $context").isTrue()
            }
            val counters = MongoNames.of(MongoEventLog.PARTITIONS_PREFIX, context)
            val claims = MongoNames.of("wow_claim", context, "order")
            listOf(MongoEventLog.REGISTRY, counters, claims).forEach { other ->
                MongoNames.matchesContext(prefix, context, other).assert()
                    .describedAs("$other is of $context").isFalse()
            }
        }
        // `_` is a letter here, no wildcard, and a context's name ends at `__`.
        listOf("wow_log__my_shop_cart__order", "wow_log__myxshop__order", "wow_log__my_shop2__order").forEach { other ->
            MongoNames.matchesContext(prefix, "my-shop", other).assert().describedAs(other).isFalse()
        }
    }
}
