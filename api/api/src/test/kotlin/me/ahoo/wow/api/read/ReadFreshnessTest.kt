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

package me.ahoo.wow.api.read

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

class ReadFreshnessTest {
    @Test
    fun `wire names and parse round-trip every value and fold absent or unknown text to UNKNOWN`() {
        ReadFreshness.CURRENT.wire.assert().isEqualTo("current")
        ReadFreshness.REBUILDING.wire.assert().isEqualTo("rebuilding")
        ReadFreshness.BEHIND.wire.assert().isEqualTo("behind")
        ReadFreshness.UNKNOWN.wire.assert().isEqualTo("unknown")

        ReadFreshness.entries.forEach { value ->
            ReadFreshness.parse(value.wire).assert().isEqualTo(value)
            ReadFreshness.parse("  ${value.wire}  ").assert().isEqualTo(value)
        }
        ReadFreshness.parse(null).assert().isEqualTo(ReadFreshness.UNKNOWN)
        ReadFreshness.parse("").assert().isEqualTo(ReadFreshness.UNKNOWN)
        ReadFreshness.parse("   ").assert().isEqualTo(ReadFreshness.UNKNOWN)
        ReadFreshness.parse("CURRENT").assert().isEqualTo(ReadFreshness.UNKNOWN)
        ReadFreshness.parse("future-value").assert().isEqualTo(ReadFreshness.UNKNOWN)
    }

    @Test
    fun `worse answers the worse of each of the 16 pairs by CURRENT lt UNKNOWN lt REBUILDING lt BEHIND`() {
        val ordered = listOf(
            ReadFreshness.CURRENT,
            ReadFreshness.UNKNOWN,
            ReadFreshness.REBUILDING,
            ReadFreshness.BEHIND,
        )
        ordered.assert().containsExactlyInAnyOrderElementsOf(ReadFreshness.entries)
        for (i in ordered.indices) {
            for (j in ordered.indices) {
                ordered[i].worse(ordered[j]).assert().describedAs("${ordered[i]} and ${ordered[j]}")
                    .isEqualTo(ordered[maxOf(i, j)])
            }
        }
    }

    @Test
    fun `worse is commutative, idempotent and associative`() {
        ReadFreshness.entries.forEach { one ->
            one.worse(one).assert().isEqualTo(one)
            ReadFreshness.entries.forEach { other ->
                one.worse(other).assert().describedAs("$one and $other").isEqualTo(other.worse(one))
                ReadFreshness.entries.forEach { third ->
                    one.worse(other).worse(third).assert().describedAs("$one, $other and $third")
                        .isEqualTo(one.worse(other.worse(third)))
                }
            }
        }
    }

    @Test
    fun `FreshnessSignal merges strictly by CURRENT lt UNKNOWN lt LAGGING lt REBUILDING lt HELD`() {
        val ordered = listOf(
            FreshnessSignal.CURRENT,
            FreshnessSignal.UNKNOWN,
            FreshnessSignal.LAGGING,
            FreshnessSignal.REBUILDING,
            FreshnessSignal.HELD,
        )
        for (i in ordered.indices) {
            for (j in ordered.indices) {
                val expected = ordered[maxOf(i, j)]
                ordered[i].merge(ordered[j]).assert().isEqualTo(expected)
            }
        }
        FreshnessSignal.LAGGING.merge(FreshnessSignal.REBUILDING).freshness.assert()
            .isEqualTo(ReadFreshness.REBUILDING)
        FreshnessSignal.REBUILDING.merge(FreshnessSignal.HELD).freshness.assert()
            .isEqualTo(ReadFreshness.BEHIND)
        FreshnessSignal.merge(emptyList()).assert().isEqualTo(FreshnessSignal.UNKNOWN)
        FreshnessSignal.merge(listOf(FreshnessSignal.CURRENT, FreshnessSignal.LAGGING, FreshnessSignal.REBUILDING))
            .assert().isEqualTo(FreshnessSignal.REBUILDING)
        FreshnessSignal.merge(listOf(FreshnessSignal.REBUILDING, FreshnessSignal.HELD))
            .assert().isEqualTo(FreshnessSignal.HELD)
    }
}
