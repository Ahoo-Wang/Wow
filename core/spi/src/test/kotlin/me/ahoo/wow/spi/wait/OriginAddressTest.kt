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

package me.ahoo.wow.spi.wait

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.peer.PeerTargets
import org.junit.jupiter.api.Test
import java.net.URI

/**
 * [Origin] names the node a wait started on by service and node id alone (#7856), and formats itself for log lines
 * without control characters (#7788).
 */
class OriginAddressTest {
    @Test
    fun `a log line should name the wait, node and service without their control characters`() {
        val origin = Origin("basket\r\nWARN forged", "basket-1\u0000\t")
        origin.logged("w-1\n").assert().isEqualTo("wait w-1 of node basket-1 of service basketWARN forged")
    }

    @Test
    fun `PeerTargets default targetOf returns null when discovery does not track node ids`(): Unit = runBlocking {
        val targets = object : PeerTargets {
            override suspend fun targetsOf(service: String, context: String): List<URI> = emptyList()
        }
        targets.targetOf("basket-service", "basket-1").assert().isNull()
    }
}
