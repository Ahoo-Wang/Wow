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
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration

/** `wow.snapshot.*`: a cache-miss load's timeout, below a command's default wait. */
class SnapshotPropertiesTest {
    @Test
    fun `a snapshot load should wait less than a command's default wait`() {
        SnapshotProperties().options().loadTimeout.assert().isEqualTo(KernelOptions.DEFAULT_SNAPSHOT_LOAD_TIMEOUT)
        SnapshotProperties().apply { loadTimeout = Duration.ofSeconds(4) }
            .options(Duration.ofSeconds(5)).loadTimeout.inWholeSeconds.assert().isEqualTo(4)
    }

    @Test
    fun `a timeout not below the default wait, or not above zero, should be refused`() {
        val late = assertThrows<WowConfigurationException> {
            SnapshotProperties().apply { loadTimeout = Duration.ofSeconds(10) }.options(Duration.ofSeconds(10))
        }
        late.key.assert().isEqualTo("wow.snapshot.load-timeout")
        late.message.assert().isEqualTo(
            "A snapshot load's timeout of PT10S is not between zero and a command's default wait of PT10S. Set it " +
                "above zero and below wow.wait.default-timeout (PT10S), so a command whose snapshot store does not " +
                "answer replays its log within its wait.",
        )
        val none = assertThrows<WowConfigurationException> {
            SnapshotProperties().apply { loadTimeout = Duration.ZERO }.options()
        }
        none.key.assert().isEqualTo("wow.snapshot.load-timeout")
        none.message.assert().startsWith(
            "A snapshot load's timeout of PT0S is not between zero and a command's default wait of PT10S.",
        )
    }

    @Test
    fun `a log read timeout should be between zero and a command's default wait (#8923)`() {
        LogProperties().readTimeout().assert().isEqualTo(KernelOptions.DEFAULT_LOG_READ_TIMEOUT)
        LogProperties().readTimeout(Duration.ofSeconds(3)).inWholeMilliseconds.assert().isEqualTo(1_500L)
        LogProperties().apply { readTimeout = Duration.ofSeconds(4) }
            .readTimeout(Duration.ofSeconds(5)).inWholeSeconds.assert().isEqualTo(4)

        val late = assertThrows<WowConfigurationException> {
            LogProperties().apply { readTimeout = Duration.ofSeconds(10) }.readTimeout(Duration.ofSeconds(10))
        }
        late.key.assert().isEqualTo("wow.log.read-timeout")
        late.message.assert().contains("PT10S", "wow.wait.default-timeout")

        val none = assertThrows<WowConfigurationException> {
            LogProperties().apply { readTimeout = Duration.ZERO }.readTimeout()
        }
        none.key.assert().isEqualTo("wow.log.read-timeout")
        none.message.assert().startsWith(
            "A log read's timeout of PT0S is not between zero and a command's default wait of PT10S.",
        )
    }

    @Test
    fun `snapshot backfill throttling properties should map cleanly and refuse invalid values`() {
        val defaults = SnapshotProperties().options()
        defaults.backfillMaxConcurrentWrites.assert().isEqualTo(0)
        defaults.backfillWriteRate.assert().isEqualTo(0)
        defaults.backfillWriteShare.assert().isEqualTo(1.0)

        val configured = SnapshotProperties().apply {
            backfill.maxConcurrentWrites = 2
            backfill.writeRate = 500
            backfill.writeShare = 0.25
        }.options()
        configured.backfillMaxConcurrentWrites.assert().isEqualTo(2)
        configured.backfillWriteRate.assert().isEqualTo(500)
        configured.backfillWriteShare.assert().isEqualTo(0.25)

        assertThrows<WowConfigurationException> {
            SnapshotProperties().apply { backfill.maxConcurrentWrites = -1 }.options()
        }.key.assert().isEqualTo("wow.snapshot.backfill.max-concurrent-writes")

        assertThrows<WowConfigurationException> {
            SnapshotProperties().apply { backfill.writeRate = -1 }.options()
        }.key.assert().isEqualTo("wow.snapshot.backfill.write-rate")

        listOf(0.0, -0.1, 0.0001, 1e-300, 1.1, Double.NaN, Double.MIN_VALUE).forEach { invalid ->
            assertThrows<WowConfigurationException> {
                SnapshotProperties().apply { backfill.writeShare = invalid }.options()
            }.key.assert().isEqualTo("wow.snapshot.backfill.write-share")
        }
        SnapshotProperties().apply { backfill.writeShare = 0.001 }.options()
            .backfillWriteShare.assert().isEqualTo(0.001)
    }

    @Test
    fun `a host should bind wow-snapshot-backfill properties into node snapshot options`() {
        startHost(
            "wow.snapshot.backfill.max-concurrent-writes" to "2",
            "wow.snapshot.backfill.write-rate" to "500",
            "wow.snapshot.backfill.write-share" to "0.25",
        ).use { host ->
            val snapshots = host.node.options.snapshots
            snapshots.backfillMaxConcurrentWrites.assert().isEqualTo(2)
            snapshots.backfillWriteRate.assert().isEqualTo(500)
            snapshots.backfillWriteShare.assert().isEqualTo(0.25)
        }
    }
}
