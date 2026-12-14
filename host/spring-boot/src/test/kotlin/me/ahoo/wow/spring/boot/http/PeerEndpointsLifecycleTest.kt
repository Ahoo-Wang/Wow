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

import kotlinx.coroutines.CancellationException
import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.peer.PeerDiscovery
import me.ahoo.wow.spi.peer.PeerDiscoveryConfig
import me.ahoo.wow.spi.peer.PeerTargets
import me.ahoo.wow.spring.boot.WowProperties
import me.ahoo.wow.spring.boot.transport.ProviderSettingsSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.env.MockEnvironment
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

/** Resource lifecycle checks for [PeerEndpoints.of] partial-init failure paths (#9304). */
class PeerEndpointsLifecycleTest {
    private fun trackingDiscovery(
        opened: AtomicBoolean,
        closed: AtomicBoolean,
        closeFailure: Throwable? = null,
    ): PeerDiscovery = object : PeerDiscovery {
        override val type: String = "custom"
        override fun open(config: PeerDiscoveryConfig): PeerTargets {
            opened.set(true)
            return object : PeerTargets {
                override suspend fun targetsOf(service: String, context: String): List<URI> = emptyList()
                override fun close() {
                    closed.set(true)
                    closeFailure?.let { throw it }
                }
            }
        }
    }

    @Test
    fun `PeerEndpoints of validates peer URLs before opening PeerTargets`() {
        listOf(
            "internal url" to WowProperties().apply {
                peer.discovery = "custom"
                peers["billing"] = PeerTargetProperties().apply {
                    url = URI.create("ftp://billing:9090")
                }
            },
            "public url" to WowProperties().apply {
                peer.discovery = "custom"
                peers["billing"] = PeerTargetProperties().apply {
                    url = URI.create("http://billing:9090")
                    publicUrl = URI.create("ftp://billing:8080")
                }
            },
        ).forEach { (case, properties) ->
            val opened = AtomicBoolean(false)
            val closed = AtomicBoolean(false)
            val discovery = trackingDiscovery(opened, closed)

            assertThrows<IllegalArgumentException> {
                PeerEndpoints.of(
                    properties = properties,
                    discoveries = PeerDiscoveries(mapOf("custom" to discovery)),
                    settings = ProviderSettingsSource(MockEnvironment()),
                    localContexts = emptySet(),
                    serviceOf = { "billing-service" },
                )
            }

            opened.get().assert()
                .describedAs("$case: discovery.open must not be called when peer URL validation fails")
                .isFalse()
            closed.get().assert().isFalse()
        }
    }

    @Test
    fun `PeerEndpoints of closes opened PeerTargets on post-open Throwable and suppresses close failures`() {
        val cases = listOf<Pair<String, Throwable>>(
            "RuntimeException" to IllegalStateException("service lookup failed"),
            "Error" to AssertionError("fatal service lookup error"),
            "CancellationException" to CancellationException("cancelled during init"),
        )
        cases.forEach { (name, primary) ->
            val opened = AtomicBoolean(false)
            val closed = AtomicBoolean(false)
            val closeError = IllegalStateException("close failed for $name")
            val discovery = trackingDiscovery(opened, closed, closeFailure = closeError)
            val properties = WowProperties().apply {
                peer.discovery = "custom"
                peers["billing"] = PeerTargetProperties().apply {
                    url = URI.create("http://billing:9090")
                }
            }

            val thrown = assertThrows<Throwable> {
                PeerEndpoints.of(
                    properties = properties,
                    discoveries = PeerDiscoveries(mapOf("custom" to discovery)),
                    settings = ProviderSettingsSource(MockEnvironment()),
                    localContexts = emptySet(),
                    serviceOf = { throw primary },
                )
            }

            thrown.assert()
                .describedAs("$name: primary Throwable must not be masked by close failure")
                .isSameAs(primary)
            thrown.suppressed.toList().assert().containsExactly(closeError)
            opened.get().assert().isTrue()
            closed.get().assert()
                .describedAs("$name: opened PeerTargets must be closed on post-open failure")
                .isTrue()
        }
    }
}
