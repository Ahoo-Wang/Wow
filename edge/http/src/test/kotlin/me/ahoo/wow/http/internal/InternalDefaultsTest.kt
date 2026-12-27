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

package me.ahoo.wow.http.internal

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.net.Proxy
import java.net.URI
import java.time.Duration
import kotlin.time.Duration.Companion.seconds

class InternalDefaultsTest {
    @Test
    fun `cluster channel and internal HTTP client should share the unified 2s connect timeout default`() {
        InternalHttp.DEFAULT_CONNECT_TIMEOUT.assert().isEqualTo(2.seconds)
        HttpClusterChannel.DEFAULT_CONNECT_TIMEOUT.assert().isEqualTo(InternalHttp.DEFAULT_CONNECT_TIMEOUT)
        HttpClusterChannel.DEFAULT_NOTIFY_TIMEOUT.assert().isEqualTo(3.seconds)
        val client = InternalHttp.client()
        client.connectTimeout().orElseThrow().assert().isEqualTo(Duration.ofSeconds(2))
        val proxy = client.proxy().orElse(null)
        proxy.assert().isNotNull()
        proxy!!.select(URI.create("http://peer.internal:8080")).assert().containsExactly(Proxy.NO_PROXY)
    }

    @Test
    fun `HttpSignalSenderOptions should default queue capacity to 4096`() {
        HttpSignalSenderOptions.DEFAULT_QUEUE_CAPACITY.assert().isEqualTo(4_096)
        HttpSignalSenderOptions().queueCapacity.assert().isEqualTo(4_096)
    }
}
