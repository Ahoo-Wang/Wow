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

package me.ahoo.wow.spring.cloud

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.cloud.client.DefaultServiceInstance
import java.net.URI

/** The metadata of a node's instance in the registry, and the internal port it gives a peer. */
class WowInstanceMetadataTest {
    @Test
    fun `a node's metadata should be its service and the host and port of its internal address`() {
        WowInstanceMetadata.of("bank-service", "10.0.0.5:9090").assert().containsExactlyEntriesOf(
            linkedMapOf(
                "wow-service" to "bank-service",
                "wow-internal-host" to "10.0.0.5",
                "wow-internal-port" to "9090",
            ),
        )
        WowInstanceMetadata.of("bank-service", "10.0.0.5:9090", "bank-1").assert().containsExactlyEntriesOf(
            linkedMapOf(
                "wow-service" to "bank-service",
                "wow-internal-host" to "10.0.0.5",
                "wow-internal-port" to "9090",
                "wow-node" to "bank-1",
            ),
        )
        val withNode = WowInstanceMetadata.of("bank-service", "10.0.0.5:9090", "bank-1")
        WowInstanceMetadata.nodeOf(instance("10.0.0.9", withNode)).assert().isEqualTo("bank-1")
        WowInstanceMetadata.nodeOf(instance("10.0.0.9", WowInstanceMetadata.of("bank-service", "10.0.0.5:9090")))
            .assert().isNull()
        WowInstanceMetadata.of("bank-service", "[fd00::5]:9090")[WowInstanceMetadata.INTERNAL_HOST].assert()
            .isEqualTo("fd00::5")
        WowInstanceMetadata.of("bank-service", "10.0.0.5:1")[WowInstanceMetadata.INTERNAL_PORT].assert().isEqualTo("1")
        WowInstanceMetadata.of("bank-service", "10.0.0.5:65535")[WowInstanceMetadata.INTERNAL_PORT].assert()
            .isEqualTo("65535")
        assertThrows<IllegalArgumentException> { WowInstanceMetadata.of("bank-service", "10.0.0.5") }
        assertThrows<IllegalArgumentException> { WowInstanceMetadata.of("bank-service", "10.0.0.5:http") }
    }

    @Test
    fun `WowInstanceMetadata of should refuse empty, blank or malformed hosts and ports (#9318)`() {
        listOf(
            "[]:9090",
            "   :9090",
            "[   ]:9090",
            ":9090",
            "bad host:9090",
            "bad[host]:9090",
            "[10.0.0.5]:9090",
            "fd00::5:9090",
            "user@10.0.0.5:9090",
            "10.0.0.5:9090/path",
            "10.0.0.5:9090?q=1",
            "10.0.0.5:9090#frag",
            "10.0.0.5:0",
            "10.0.0.5:65536",
            "10.0.0.5:",
        ).forEach { bad ->
            assertThrows<IllegalArgumentException> {
                WowInstanceMetadata.of("bank-service", bad)
            }.message.assert().describedAs("refusal for $bad").contains("host:port")
        }
    }

    @Test
    fun `an instance's internal port should be at the host and port its metadata names`() {
        WowInstanceMetadata.internalUrlOf(instance("10.0.0.9", WowInstanceMetadata.of("bank-service", "10.0.0.5:9090")))
            .assert().isEqualTo(URI.create("http://10.0.0.5:9090"))
        // An instance registered by hand may name the port alone (or a blank host): its own host then.
        WowInstanceMetadata.internalUrlOf(instance("10.0.0.9", mapOf(WowInstanceMetadata.INTERNAL_PORT to "9090")))
            .assert().isEqualTo(URI.create("http://10.0.0.9:9090"))
        WowInstanceMetadata.internalUrlOf(
            instance(
                "10.0.0.9",
                mapOf(WowInstanceMetadata.INTERNAL_PORT to "9090", WowInstanceMetadata.INTERNAL_HOST to "   "),
            ),
        ).assert().isEqualTo(URI.create("http://10.0.0.9:9090"))
        WowInstanceMetadata.internalUrlOf(instance("fd00::9", mapOf(WowInstanceMetadata.INTERNAL_PORT to "9090")))
            .assert().isEqualTo(URI.create("http://[fd00::9]:9090"))
        WowInstanceMetadata.internalUrlOf(
            instance("10.0.0.9", WowInstanceMetadata.of("bank-service", "[fd00::5]:9090"))
        )
            .assert().isEqualTo(URI.create("http://[fd00::5]:9090"))
    }

    @Test
    fun `an instance whose metadata names no port should have no internal port`() {
        WowInstanceMetadata.internalUrlOf(instance("10.0.0.9", emptyMap())).assert().isNull()
        WowInstanceMetadata.internalUrlOf(instance("10.0.0.9", mapOf(WowInstanceMetadata.INTERNAL_PORT to "x")))
            .assert().isNull()
        WowInstanceMetadata.internalUrlOf(instance("10.0.0.9", mapOf(WowInstanceMetadata.INTERNAL_PORT to "0")))
            .assert().isNull()
        WowInstanceMetadata.internalUrlOf(instance("10.0.0.9", mapOf(WowInstanceMetadata.INTERNAL_PORT to "65536")))
            .assert().isNull()
        WowInstanceMetadata.internalUrlOf(instance("", mapOf(WowInstanceMetadata.INTERNAL_PORT to "9090")))
            .assert().isNull()
        WowInstanceMetadata.internalUrlOf(
            instance(
                "10.0.0.9",
                mapOf(WowInstanceMetadata.INTERNAL_PORT to "9090", WowInstanceMetadata.INTERNAL_HOST to "bad host")
            ),
        ).assert().isNull()
        WowInstanceMetadata.internalUrlOf(
            instance(
                "10.0.0.9",
                mapOf(WowInstanceMetadata.INTERNAL_PORT to "9090", WowInstanceMetadata.INTERNAL_HOST to "user@evil")
            ),
        ).assert().isNull()
        WowInstanceMetadata.internalUrlOf(
            instance(
                "10.0.0.9",
                mapOf(WowInstanceMetadata.INTERNAL_PORT to "9090", WowInstanceMetadata.INTERNAL_HOST to "bad_host")
            ),
        ).assert().isNull()
    }

    private fun instance(host: String, metadata: Map<String, String>) =
        DefaultServiceInstance("bank-1", "bank-service", host, 8080, false, metadata)
}
