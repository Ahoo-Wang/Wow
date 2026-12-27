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

package me.ahoo.wow.client

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.net.Proxy
import java.net.URI
import java.net.http.HttpClient

/** Verifies internal peer HTTP clients bypass ambient proxy configuration (NO_PROXY). */
class ClientNoProxyTest {
    @Test
    fun `HttpCommandCaller default client bypasses ambient proxies with NO_PROXY`() {
        HttpCommandCaller.client().use { client ->
            val selector = client.proxy().orElse(null)
            selector.assert().isNotNull()
            selector!!.select(URI.create("http://peer.internal:8080/wow/internal/call"))
                .assert().containsExactly(Proxy.NO_PROXY)
        }
    }

    @Test
    fun `AccessResolveClient default client bypasses ambient proxies with NO_PROXY`() {
        AccessResolveClient(
            service = "insights-service",
            endpoints = EndpointResolver.NONE,
            identityHeaders = { emptyMap() },
        ).use { client ->
            val field = AccessResolveClient::class.java.getDeclaredField("httpClient").apply { isAccessible = true }
            val httpClient = field.get(client) as HttpClient
            val selector = httpClient.proxy().orElse(null)
            selector.assert().isNotNull()
            selector!!.select(URI.create("http://peer.internal:8080/wow/internal/access/resolve"))
                .assert().containsExactly(Proxy.NO_PROXY)
        }
    }
}
