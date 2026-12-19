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

package me.ahoo.wow.api.aggregate

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

class AggregateRefTest {
    private val type = AggregateType("shop", "order")

    @Test
    fun `a ref names its id, or none yet for a creation that leaves it to admission`() {
        type.ref("t", "o-1").isAssigned.assert().isTrue()
        val unassigned = type.unassigned("t")
        unassigned.isAssigned.assert().isFalse()
        unassigned.id.assert().isEqualTo(AggregateRef.UNASSIGNED)
        unassigned.tenantId.assert().isEqualTo("t")
        unassigned.toString().assert().isEqualTo("shop.order/t/(none)")
    }

    @Test
    fun `sequential aggregate ids disperse evenly across HashMap buckets without treeification`() {
        val count = 100_000
        val tableSize = 131_072 // HashMap table size for 100k entries at 0.75 load factor
        val mask = tableSize - 1
        val buckets = IntArray(tableSize)
        val account = AggregateType("transfer", "account")
        repeat(count) { i ->
            val ref = account.ref("default", "account-${i.toString().padStart(6, '0')}")
            val h = ref.hashCode()
            val spread = h xor (h ushr 16)
            buckets[spread and mask]++
        }
        val maxBucket = buckets.max()
        // HashMap treeifies at TREEIFY_THRESHOLD = 8; with Murmur3 fmix32 over 100k keys in 131k buckets,
        // the maximum bucket length stays strictly below 8.
        maxBucket.assert().isLessThan(8)
        account.ref("default", "account-000001").hashCode()
            .assert().isEqualTo(account.ref("default", "account-000001").hashCode())
    }

    @Test
    fun `AggregateType and AggregateRef equals honor identity, hash mismatches, and hash collisions`() {
        // "Aa" and "BB" share the exact Java String hashCode (2112).
        val t1 = AggregateType("Aa", "Aa")
        val t1Copy = AggregateType("Aa", "Aa")
        val tDiffNameSameHash = AggregateType("Aa", "BB")
        val tDiffCtxSameHash = AggregateType("BB", "Aa")
        val tDiffHash = AggregateType("shop", "cart")

        (t1 == t1).assert().isTrue()
        (t1 == t1Copy).assert().isTrue()
        t1.equals("not-a-type").assert().isFalse()
        (t1 == tDiffHash).assert().isFalse()
        t1.hashCode().assert().isEqualTo(tDiffNameSameHash.hashCode())
        (t1 == tDiffNameSameHash).assert().isFalse()
        t1.hashCode().assert().isEqualTo(tDiffCtxSameHash.hashCode())
        (t1 == tDiffCtxSameHash).assert().isFalse()

        val r1 = t1.ref("Aa", "Aa")
        val r1Copy = t1Copy.ref("Aa", "Aa")
        val rDiffIdSameHash = t1.ref("Aa", "BB")
        val rDiffTenantSameHash = t1.ref("BB", "Aa")
        val rDiffTypeSameHash = tDiffNameSameHash.ref("Aa", "Aa")
        val rDiffHash = tDiffHash.ref("t", "other")

        (r1 == r1).assert().isTrue()
        (r1 == r1Copy).assert().isTrue()
        r1.equals("not-a-ref").assert().isFalse()
        (r1 == rDiffHash).assert().isFalse()
        r1.hashCode().assert().isEqualTo(rDiffIdSameHash.hashCode())
        (r1 == rDiffIdSameHash).assert().isFalse()
        r1.hashCode().assert().isEqualTo(rDiffTenantSameHash.hashCode())
        (r1 == rDiffTenantSameHash).assert().isFalse()
        r1.hashCode().assert().isEqualTo(rDiffTypeSameHash.hashCode())
        (r1 == rDiffTypeSameHash).assert().isFalse()
    }
}
