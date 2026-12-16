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

package me.ahoo.wow.spring.boot.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spring.boot.node.InternalProperties
import org.junit.jupiter.api.Test
import java.time.Duration

class NodeInternalPortTest {
    @Test
    fun `defaultClusterMaxConnections should scale with processors and clamp between 64 and 256`() {
        defaultClusterMaxConnections(processors = 1, maxInFlightPerNode = 1_024).assert().isEqualTo(64)
        defaultClusterMaxConnections(processors = 2, maxInFlightPerNode = 1_024).assert().isEqualTo(64)
        defaultClusterMaxConnections(processors = 4, maxInFlightPerNode = 1_024).assert().isEqualTo(128)
        defaultClusterMaxConnections(processors = 8, maxInFlightPerNode = 1_024).assert().isEqualTo(256)
        defaultClusterMaxConnections(processors = 16, maxInFlightPerNode = 1_024).assert().isEqualTo(256)
        defaultClusterMaxConnections(processors = 0, maxInFlightPerNode = 1_024).assert().isEqualTo(64)
    }

    @Test
    fun `defaultClusterMaxConnections should respect maxInFlightPerNode and floor at 1`() {
        defaultClusterMaxConnections(processors = 4, maxInFlightPerNode = 32).assert().isEqualTo(32)
        defaultClusterMaxConnections(processors = 8, maxInFlightPerNode = 100).assert().isEqualTo(100)
        defaultClusterMaxConnections(processors = 4, maxInFlightPerNode = 0).assert().isEqualTo(1)
        defaultClusterMaxConnections(processors = 4, maxInFlightPerNode = -5).assert().isEqualTo(1)
        val runtimeDefault = defaultClusterMaxConnections(maxInFlightPerNode = 1_024)
        (runtimeDefault in 64..256).assert().isTrue()
    }

    @Test
    fun `InternalProperties should align connect timeout and signal queue defaults`() {
        val properties = InternalProperties()
        properties.connectTimeout.assert().isEqualTo(Duration.ofSeconds(2))
        properties.signalQueueCapacity.assert().isEqualTo(4_096)
    }
}
