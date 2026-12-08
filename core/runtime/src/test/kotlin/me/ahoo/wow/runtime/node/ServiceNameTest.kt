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

package me.ahoo.wow.runtime.node

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import org.junit.jupiter.api.Test

/**
 * A node's service is a name of letters, digits, `.`, `_` and `-`, at most 253 characters, on every host
 * ([ServiceName]): the stores key their rows by it as a column of its own, and a name holding `/` or `#` (or none,
 * which marks a tool's own group) is refused as the node is built, before it starts.
 */
class ServiceNameTest {
    private fun node(service: String): ServiceNode = ServiceNode(
        service,
        "node-1",
        "node-1.internal:9090",
        listOf(accountModel(BANK)),
        accountsManifest(BANK, service = null),
        InMemoryBackends(),
        LoopbackClusterChannel(),
    )

    @Test
    fun `a service named outside the rule is refused as its node is built`() {
        listOf("a/b", "a#b", "order service", "", " ", "-order", ".order", "a".repeat(ServiceName.MAX_LENGTH + 1))
            .forEach { service ->
                assertThrownBy<IllegalArgumentException> { node(service) }
                    .describedAs(service)
                    .hasMessage(
                        "A node's service is named with letters, digits, '.', '_' and '-' alone, starting with a " +
                            "letter or a digit, at most 253 characters, such as ordering-service: [$service] is not.",
                    )
            }
    }

    @Test
    fun `a service named by the rule is a node's`() {
        listOf("ordering-service", "Order_2.v1", "a".repeat(ServiceName.MAX_LENGTH)).forEach { service ->
            ServiceName.isName(service).assert().describedAs(service).isTrue()
            node(service).service.assert().isEqualTo(service)
        }
        ServiceName.isName("a/b").assert().isFalse()
    }

    private companion object {
        const val BANK = "bank"
    }
}
