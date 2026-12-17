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

package me.ahoo.wow.clickhouse

import com.clickhouse.client.api.Client
import com.clickhouse.client.api.ClientConfigProperties
import io.mockk.every
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.query.ClickHouseDatasetProvider
import me.ahoo.wow.clickhouse.sink.ClickHouseSinkProvider
import me.ahoo.wow.spi.config.ProviderSettings
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.store.StoreResources
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The one rule the Sink and the datasets find their ClickHouse client by. */
class ClickHouseClientsTest {
    private fun settings(vararg values: Pair<String, String>, key: String = "wow.clickhouse"): ProviderSettings =
        ProviderSettings(key, mapOf(*values))

    @Test
    fun `the application's client should be used and never closed by Wow`() {
        val application = ClickHouseClients.of(mapOf("endpoint" to "http://127.0.0.1:1"))
        application.use {
            val found = ClickHouseClients.clientOf(
                StoreResources.of(mapOf("clickhouse" to it)),
                settings("endpoint" to "http://other:8123"),
                "The ClickHouse Sink",
            )
            found.client.assert().isSameAs(it)
            found.owned.assert().isFalse()
            found.close()
        }
    }

    @Test
    fun `without the application's client one of the endpoint should be opened and owned, with or without credentials`() {
        listOf(
            settings("endpoint" to "http://127.0.0.1:1"),
            settings("endpoint" to "http://127.0.0.1:1", "username" to "wow", "password" to "secret"),
        ).forEach { setting ->
            val own = ClickHouseClients.clientOf(StoreResources.NONE, setting, "The ClickHouse Sink")
            own.owned.assert().isTrue()
            own.client.assert().isNotNull()
            own.client.configuration[ClientConfigProperties.SOCKET_OPERATION_TIMEOUT.key].assert().isEqualTo("30000")
            own.client.configuration[ClientConfigProperties.CONNECTION_TIMEOUT.key].assert().isEqualTo("30000")
            own.client.configuration[ClientConfigProperties.CONNECTION_REQUEST_TIMEOUT.key].assert().isEqualTo("30000")
            own.client.configuration[ClientConfigProperties.HTTP_KEEP_ALIVE_TIMEOUT.key].assert().isEqualTo("5000")
            own.client.configuration[ClientConfigProperties.CONNECTION_TTL.key].assert().isEqualTo("60000")
            ClickHouseClients.socketTimeoutMillis(own.client).assert().isEqualTo(30_000L)
            own.close()
        }
    }

    @Test
    fun `operation-timeout should configure socket, connect and pool request timeouts on the client`() {
        ClickHouseClients.of(mapOf("endpoint" to "http://127.0.0.1:1", "operation-timeout" to "5s")).use { client ->
            client.configuration[ClientConfigProperties.SOCKET_OPERATION_TIMEOUT.key].assert().isEqualTo("5000")
            client.configuration[ClientConfigProperties.CONNECTION_TIMEOUT.key].assert().isEqualTo("5000")
            client.configuration[ClientConfigProperties.CONNECTION_REQUEST_TIMEOUT.key].assert().isEqualTo("5000")
            ClickHouseClients.socketTimeoutMillis(client).assert().isEqualTo(5_000L)
        }
        ClickHouseClients.of(mapOf("endpoint" to "http://127.0.0.1:1", "operation-timeout" to "   ")).use { client ->
            client.configuration[ClientConfigProperties.SOCKET_OPERATION_TIMEOUT.key].assert().isEqualTo("30000")
        }
        val emptyConfig = mockk<Client> { every { configuration } returns emptyMap() }
        val nonNumeric = mockk<Client> {
            every { configuration } returns mapOf(ClientConfigProperties.SOCKET_OPERATION_TIMEOUT.key to "bad")
        }
        ClickHouseClients.socketTimeoutMillis(emptyConfig).assert().isNull()
        ClickHouseClients.socketTimeoutMillis(nonNumeric).assert().isNull()
        val own = ClickHouseClients.clientOf(
            StoreResources.NONE,
            settings("endpoint" to "http://127.0.0.1:1", "operation-timeout" to "2500ms"),
            "The ClickHouse datasets",
        )
        own.use {
            it.client.configuration[ClientConfigProperties.SOCKET_OPERATION_TIMEOUT.key].assert().isEqualTo("2500")
            it.client.configuration[ClientConfigProperties.CONNECTION_TIMEOUT.key].assert().isEqualTo("2500")
            it.client.configuration[ClientConfigProperties.CONNECTION_REQUEST_TIMEOUT.key].assert().isEqualTo("2500")
        }
    }

    @Test
    fun `a zero, negative or overflowing operation-timeout should fail naming its key`() {
        listOf("0s", "-1s", "25d").forEach { invalid ->
            val failure = assertThrows<WowConfigurationException> {
                ClickHouseClients.of(mapOf("endpoint" to "http://127.0.0.1:1", "operation-timeout" to invalid))
            }
            failure.key.assert().isEqualTo("wow.clickhouse.operation-timeout")
            failure.fix.assert().contains("at least a millisecond")
        }
    }

    @Test
    fun `keep-alive-timeout and connection-ttl should configure pooled HTTP connection expiry and lifetime`() {
        ClickHouseClients.of(
            mapOf(
                "endpoint" to "http://127.0.0.1:1",
                "keep-alive-timeout" to "2s",
                "connection-ttl" to "30s",
            ),
        ).use { client ->
            client.configuration[ClientConfigProperties.HTTP_KEEP_ALIVE_TIMEOUT.key].assert().isEqualTo("2000")
            client.configuration[ClientConfigProperties.CONNECTION_TTL.key].assert().isEqualTo("30000")
        }
        ClickHouseClients.of(
            mapOf(
                "endpoint" to "http://127.0.0.1:1",
                "keep-alive-timeout" to "   ",
                "connection-ttl" to "   ",
            ),
        ).use { client ->
            client.configuration[ClientConfigProperties.HTTP_KEEP_ALIVE_TIMEOUT.key].assert().isEqualTo("5000")
            client.configuration[ClientConfigProperties.CONNECTION_TTL.key].assert().isEqualTo("60000")
        }
        val own = ClickHouseClients.clientOf(
            StoreResources.NONE,
            settings(
                "endpoint" to "http://127.0.0.1:1",
                "keep-alive-timeout" to "1500ms",
                "connection-ttl" to "2m",
            ),
            "The ClickHouse datasets",
        )
        own.use {
            it.client.configuration[ClientConfigProperties.HTTP_KEEP_ALIVE_TIMEOUT.key].assert().isEqualTo("1500")
            it.client.configuration[ClientConfigProperties.CONNECTION_TTL.key].assert().isEqualTo("120000")
        }
    }

    @Test
    fun `a non-positive or infinite keep-alive-timeout or connection-ttl should fail naming its key`() {
        listOf("keep-alive-timeout", "connection-ttl").forEach { optionKey ->
            listOf("0s", "-1s", "500us", "100000000000d").forEach { invalid ->
                val failure = assertThrows<WowConfigurationException> {
                    ClickHouseClients.of(mapOf("endpoint" to "http://127.0.0.1:1", optionKey to invalid))
                }
                failure.key.assert().isEqualTo("wow.clickhouse.$optionKey")
                failure.fix.assert().contains("at least 1ms")
            }
        }
    }

    @Test
    fun `both ClickHouse providers should declare operation-timeout, keep-alive-timeout and connection-ttl`() {
        ClickHouseSinkProvider().options.assert().contains(
            ClickHouseClients.OPERATION_TIMEOUT,
            ClickHouseClients.KEEP_ALIVE_TIMEOUT,
            ClickHouseClients.CONNECTION_TTL,
        )
        ClickHouseDatasetProvider().options.assert().contains(
            ClickHouseClients.OPERATION_TIMEOUT,
            ClickHouseClients.KEEP_ALIVE_TIMEOUT,
            ClickHouseClients.CONNECTION_TTL,
        )
    }

    /** An endpoint may hold a credential: the refusal names its key, never it, in its message or a cause (#7640). */
    @Test
    fun `an endpoint the client refuses should fail naming its key and not the endpoint`() {
        val endpoint = "http://admin:s3cret@[bad/"
        listOf(
            {
                ClickHouseClients.clientOf(
                    StoreResources.NONE,
                    settings("endpoint" to endpoint, key = "wow.sink"),
                    "Sink",
                )
            },
            { ClickHouseClients.of(mapOf("endpoint" to endpoint), "wow.sink") },
        ).forEach { open ->
            val refused = assertThrows<IllegalArgumentException> { open() }
            refused.message.assert().startsWith("wow.sink.endpoint is not a URL the ClickHouse client takes")
            generateSequence<Throwable>(refused) { it.cause }.forEach {
                it.message.orEmpty().assert().doesNotContain("s3cret")
            }
        }
    }

    @Test
    fun `neither the application's client nor an endpoint should fail, naming both ways`() {
        assertThrows<IllegalArgumentException> {
            ClickHouseClients.clientOf(StoreResources.NONE, settings(), "The ClickHouse datasets")
        }.message.assert().contains(
            "The ClickHouse datasets needs a ClickHouse client",
            "a ClickHouse Client bean",
            "wow.clickhouse.endpoint",
        )
    }
}
