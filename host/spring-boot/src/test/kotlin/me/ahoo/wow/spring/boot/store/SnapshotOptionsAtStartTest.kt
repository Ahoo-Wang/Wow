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

package me.ahoo.wow.spring.boot.store

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration

/**
 * The snapshot maintenance's options a start builds ([SnapshotProperties.options]) are refused for the same
 * `wow.snapshot.maintenance-interval` values as before the revision membership needed only a positive TTL (#7430): the
 * host gives the membership, as the rebuild lease, the longer of 30 s and three intervals, above every positive
 * interval, so its earlier check (a TTL above the interval) never decided a start; a non-positive interval is refused
 * by the interval's own check, before and after.
 */
class SnapshotOptionsAtStartTest {
    private fun optionsAt(interval: Duration) = SnapshotProperties().apply { maintenanceInterval = interval }.options()

    @Test
    fun `a start refuses the same maintenance intervals as before the membership needed only a positive TTL`() {
        listOf(
            Duration.ofMillis(1),
            Duration.ofSeconds(5),
            Duration.ofMillis(29_999),
            Duration.ofSeconds(30),
            Duration.ofMinutes(1),
            Duration.ofHours(1),
        ).forEach { interval ->
            val options = optionsAt(interval)
            // What the membership's earlier check required holds for every interval a start accepts.
            options.memberTtl.assert().isGreaterThan(options.maintenanceInterval)
        }
        listOf(Duration.ZERO, Duration.ofSeconds(-1)).forEach { interval ->
            assertThrows<IllegalArgumentException> { optionsAt(interval) }.message.assert()
                .isEqualTo("The snapshot maintenance runs at a positive interval.")
        }
    }
}
