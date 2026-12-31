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

import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.mongo.log.AggregateCollection
import me.ahoo.wow.mongo.log.MongoEventLog
import me.ahoo.wow.mongo.snapshot.MongoSnapshotStore
import me.ahoo.wow.mongo.timer.MongoTimerStore
import me.ahoo.wow.spi.store.StorageNames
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
        // With `wow_timer__`, a context of 41 characters ends at the cut of a shortened name, at 52.
        listOf(38, 39, 40, 41, 42, 43, 44, 49, 50).forEach { length ->
            val context = "c".repeat(length - 1) + "z"
            val scanPrefix = MongoNames.scanPrefix(prefix, context)
            val shortName = MongoNames.of(prefix, context, "order")
            val longName = MongoNames.of(prefix, context, "very-long-aggregate-name-" + "a".repeat(30))
            val shortSibling = MongoNames.of(prefix, "$context-x", "order")
            val longSibling = MongoNames.of(prefix, "$context-x", "a".repeat(60))

            shortName.startsWith(scanPrefix).assert()
                .describedAs("length=$length shortName=$shortName scanPrefix=$scanPrefix").isTrue()
            longName.startsWith(scanPrefix).assert()
                .describedAs("length=$length longName=$longName scanPrefix=$scanPrefix").isTrue()
            MongoNames.matchesContext(prefix, context, shortName).assert()
                .describedAs("length=$length shortName=$shortName").isTrue()
            MongoNames.matchesContext(prefix, context, longName).assert()
                .describedAs("length=$length longName=$longName").isTrue()
            if (length <= 43) {
                // Up to 43 characters, "$context-x__order" fits whole and stays distinct from "$context".
                MongoNames.matchesContext(prefix, context, shortSibling).assert()
                    .describedAs("length=$length shortSibling=$shortSibling").isFalse()
            }
            if (length <= 39) {
                // From 40 characters on, "$context-x" is cut before its `x`: a shortened name of either reads the same.
                MongoNames.matchesContext(prefix, context, longSibling).assert()
                    .describedAs("length=$length longSibling=$longSibling").isFalse()
            }
        }

        val longContext = "l".repeat(50)
        MongoNames.matchesContext(prefix, longContext, "wow_timer__${"l".repeat(41)}__0notahash").assert().isFalse()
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

    @Test
    fun `every collection named by a context is of a kind the start checks for names two aggregates would share`() {
        val log = MongoNames.of(MongoEventLog.PREFIX, "shop", "order")
        val claims = AggregateCollection("order", log, mockk(relaxed = true), 5_000L, "shop").claimsName
        val snapshots = MongoSnapshotStore.collectionName("shop", "order")
        val timers = MongoNames.of(MongoTimerStore.PREFIX, "shop", "order")
        // The reservations' kind is private to their store: MongoReservationCallsTest checks it.
        listOf(log, claims, snapshots, timers).forEach { collection ->
            collection.assert().endsWith("__shop__order")
            StorageNames.AGGREGATE_KINDS.assert().contains(collection.substringBefore("__"))
        }
        StorageNames.CONTEXT_KINDS.assert().contains(MongoEventLog.PARTITIONS_PREFIX)
    }
}
