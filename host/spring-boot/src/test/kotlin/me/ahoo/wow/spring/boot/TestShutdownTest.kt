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

package me.ahoo.wow.spring.boot

import io.netty.channel.EventLoopGroup
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.springframework.http.client.ReactorResourceFactory
import reactor.core.publisher.Mono
import reactor.netty.resources.ConnectionProvider
import reactor.netty.resources.LoopResources
import java.time.Duration

/**
 * Unit test JVMs disable Reactor Netty's default 2-second shutdown quiet period so closing test hosts does not block
 * idle event loops; integration tests keep the production default.
 */
class TestShutdownTest {
    @Test
    fun `unit test JVM should disable Reactor Netty shutdown quiet period`() {
        System.getProperty("reactor.netty.ioShutdownQuietPeriod").assert().isEqualTo("0")
        LoopResources.DEFAULT_SHUTDOWN_QUIET_PERIOD.assert().isEqualTo(0L)

        var capturedQuietPeriod: Duration? = null
        val factory = ReactorResourceFactory().apply {
            isUseGlobalResources = false
            connectionProvider = ConnectionProvider.newConnection()
            setLoopResourcesSupplier {
                object : LoopResources {
                    override fun onServer(useNative: Boolean): EventLoopGroup =
                        throw UnsupportedOperationException()

                    override fun disposeLater(quietPeriod: Duration, timeout: Duration): Mono<Void> {
                        capturedQuietPeriod = quietPeriod
                        return Mono.empty()
                    }
                }
            }
        }
        factory.start()
        factory.stop()
        capturedQuietPeriod.assert().isEqualTo(Duration.ZERO)
    }
}
