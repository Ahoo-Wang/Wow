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

package me.ahoo.wow.spi.store

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import org.junit.jupiter.api.Test

/**
 * The names of storage, held to the very characters: every store finds what it wrote by them, so a hash here is never
 * recomputed by the code under test.
 */
class StorageNamesTest {
    @Test
    fun `a part should be lower-cased, with each character outside the storage alphabet replaced`() {
        StorageNames.part("Order-Item.V1").assert().isEqualTo("order_item_v1")
        StorageNames.part("Größe").assert().isEqualTo("gr__e")
        StorageNames.part("订单").assert().isEqualTo("__")
    }

    @Test
    fun `a name should join its prefix and its parts`() {
        StorageNames.of("wow_log_partition", "My-Shop").assert().isEqualTo("wow_log_partition__my_shop")
        StorageNames.of("wow_snapshot", "My-Shop", "Order").assert().isEqualTo("wow_snapshot__my_shop__order")
    }

    @Test
    fun `a name of 63 characters should stay whole and one of 64 should be cut and hashed`() {
        StorageNames.MAX_LENGTH.assert().isEqualTo(63)
        val whole = "a".repeat(63)
        StorageNames.limited(whole).assert().isEqualTo(whole)
        StorageNames.limited(whole + "a").assert().isEqualTo("a".repeat(52) + "__0ffe054fe")

        StorageNames.of("wow_timer", "shop", "o".repeat(46)).assert()
            .isEqualTo("wow_timer__shop__" + "o".repeat(46))
        StorageNames.of("wow_timer", "shop", "o".repeat(47)).assert()
            .isEqualTo("wow_timer__shop__" + "o".repeat(35) + "__0d8d62517")
        StorageNames.of("wow_reservation", "shop".repeat(5), "order".repeat(6)).assert()
            .isEqualTo("wow_reservation__shopshopshopshopshop__orderorderord__0e18c3c94")
        StorageNames.of("wow_log_partition", "c".repeat(45)).assert()
            .isEqualTo("wow_log_partition__" + "c".repeat(33) + "__0c08f749f")
    }

    @Test
    fun `a name cut at underscores should drop them, so that its marker is the only one there`() {
        StorageNames.limited("b".repeat(50) + "____" + "c".repeat(20)).assert()
            .isEqualTo("b".repeat(50) + "__0b83da9a6")
    }

    @Test
    fun `the hash should be of the name's UTF-8 bytes`() {
        StorageNames.limited("\u00e9".repeat(64)).assert().isEqualTo("\u00e9".repeat(52) + "__0845836d7")
    }

    @Test
    fun `a derived name should keep its suffix whole and cut only its base`() {
        StorageNames.limited("wow_log__c__order", "version_key").assert().isEqualTo("wow_log__c__order__version_key")
        StorageNames.limited("a".repeat(57), "pkey").assert().isEqualTo("a".repeat(57) + "__pkey")
        StorageNames.limited("a".repeat(58), "pkey").assert().isEqualTo("a".repeat(46) + "__0d5c039b7__pkey")
    }

    @Test
    fun `a suffix that is no lower-case words, or leaves the base no room, should be refused`() {
        listOf("", "a__b", "0abc", "_x", "x_", "Pkey", "a-b").forEach { suffix ->
            assertThrownBy<IllegalArgumentException> { StorageNames.limited("wow_log__c__order", suffix) }
                .hasMessageContaining("\"$suffix\"")
        }
        // A long suffix whose joined name fits within 63 characters stays whole without needing shortening room.
        StorageNames.limited("wow_format", "s".repeat(51)).assert()
            .isEqualTo("wow_format__" + "s".repeat(51)).hasSize(63)
        // Past 63 characters, `__` and 50+ characters leave <= 11: no room for a base prefix before `__0<8 hex>`.
        assertThrownBy<IllegalArgumentException> { StorageNames.limited("wow_format_x", "s".repeat(51)) }
            .hasMessageContaining("budget 10")
        assertThrownBy<IllegalArgumentException> { StorageNames.limited("wow_log__c__order", "s".repeat(50)) }
            .hasMessageContaining("budget 11")
        StorageNames.limited("wow_log__c__order", "s".repeat(49)).assert()
            .isEqualTo("w__0b46b1651__" + "s".repeat(49)).hasSize(63)
    }

    @Test
    fun `a whole name that reads as a shortened one should be refused`() {
        fun refused(name: () -> String) = assertThrownBy<IllegalArgumentException> { name() }
            .hasMessageContaining("reads as a shortened one")
        refused { StorageNames.of("wow_log", "shop", "0123abcde") }
        refused { StorageNames.of("wow_log", "0123abcde", "order") }
        refused { StorageNames.of("wow_log_partition", "0123abcde") }
        refused { StorageNames.limited("wow_log__shop__0123abcde", "pkey") }
        refused { StorageNames.limited(StorageNames.limited("a".repeat(64))) }

        // Another count of digits, another digit or a single `_` is no marker.
        listOf("0123abcd", "0123abcdef", "1123abcde", "a_0123abcde").forEach { aggregate ->
            StorageNames.of("wow_log", "shop", aggregate).assert().isEqualTo("wow_log__shop__$aggregate")
        }
    }

    @Test
    fun `a scan should begin with the whole context until its names may be cut inside it`() {
        StorageNames.scanPrefix("wow_timer", "My-Shop").assert().isEqualTo("wow_timer__my_shop__")
        StorageNames.scanPrefix("wow_timer", "c".repeat(41)).assert().isEqualTo("wow_timer__" + "c".repeat(41) + "__")
        StorageNames.scanPrefix("wow_timer", "c".repeat(42)).assert().isEqualTo("wow_timer__" + "c".repeat(41))
        StorageNames.scanPrefix("wow_timer", "c".repeat(60)).assert().isEqualTo("wow_timer__" + "c".repeat(41))
    }

    @Test
    fun `a context that ends in an underscore, which none declared does, should still find its names`() {
        // With the prefix, 39 to 41 characters end within 2 of the cut, which drops the `_` they end in.
        StorageNames.scanPrefix("wow_timer", "c".repeat(37) + "_").assert()
            .isEqualTo("wow_timer__" + "c".repeat(37) + "___")
        StorageNames.scanPrefix("wow_timer", "c".repeat(38) + "_").assert()
            .isEqualTo("wow_timer__" + "c".repeat(38))
        (30..60).forEach { length ->
            val context = "c".repeat(length - 1) + "_"
            val scanPrefix = StorageNames.scanPrefix("wow_timer", context)
            (1..60).forEach { aggregateLength ->
                val name = StorageNames.of("wow_timer", context, "a".repeat(aggregateLength))
                name.assert().startsWith(scanPrefix)
                StorageNames.matchesContext("wow_timer", context, name).assert().describedAs(name).isTrue()
            }
        }
    }

    @Test
    fun `a context should match its own names, whole or cut, and none of another's`() {
        fun matches(context: String, name: String) = StorageNames.matchesContext("wow_timer", context, name)
        matches("my-shop", "wow_timer__my_shop__order").assert().isTrue()
        matches("my-shop", StorageNames.of("wow_timer", "my-shop", "a".repeat(80))).assert().isTrue()
        matches("my-shop", "wow_timer__my_shop_cart__order").assert().isFalse()
        matches("my-shop", "wow_timer__myxshop__order").assert().isFalse()
        matches("my-shop", "wow_timer_aggregate").assert().isFalse()

        val atCut = "l".repeat(41)
        matches(atCut, "wow_timer__${atCut}__order").assert().isTrue()
        matches(atCut, "wow_timer__${atCut}__00123abcd").assert().isTrue()
        matches(atCut, "wow_timer__${atCut}__0notahash").assert().isFalse()
        matches(atCut, "wow_timer__${atCut}__00123abcde").assert().isFalse()
        matches(atCut, "wow_timer__${atCut}__00123abcd__due").assert().isFalse()

        val long = "l".repeat(50)
        matches(long, StorageNames.of("wow_timer", long, "order")).assert().isTrue()
        matches(long, "wow_timer__${"l".repeat(41)}__00123abcd").assert().isTrue()
        matches(long, "wow_timer__${"l".repeat(41)}__0notahash").assert().isFalse()
        matches(long, "wow_timer__${"l".repeat(41)}__00123abcde").assert().isFalse()
        matches(long, "wow_timer__${"l".repeat(41)}__00123abcd__due").assert().isFalse()
        matches(long, "wow_timer__${"l".repeat(43)}_0123abcd").assert().isFalse()
        matches(long, "wow_timer__other__order").assert().isFalse()
    }
}
