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

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.client.CommandClient
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.runtime.node.ServiceNode
import org.junit.jupiter.api.Test
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner
import org.springframework.http.codec.ServerCodecConfigurer
import org.springframework.mock.http.server.reactive.MockServerHttpRequest
import org.springframework.mock.web.server.MockServerWebExchange
import org.springframework.web.reactive.HandlerMapping
import org.springframework.web.reactive.function.server.HandlerFunction

/**
 * #9221: a host whose context has no [ServerCodecConfigurer] bean — a non-web application (`WebApplicationType.NONE`,
 * as the component benchmark and worker nodes start) or a reactive web test slice without `WebFluxAutoConfiguration` —
 * must still start without failing on `wowFallbackHandlerMapping`.
 */
class HostNonWebContextTest {
    @Test
    fun `a host started with WebApplicationType NONE starts and executes commands without ServerCodecConfigurer`() {
        SpringApplicationBuilder(HostTestApp::class.java)
            .web(WebApplicationType.NONE)
            .properties(hostProperties)
            .run()
            .use { context ->
                context.getBeanNamesForType(ServerCodecConfigurer::class.java).assert().isEmpty()
                context.containsBean("wowFallbackHandlerMapping").assert().isFalse()
                context.getBean(ServiceNode::class.java).isReady.assert().isTrue()

                val commands = context.getBean(CommandClient::class.java).of(Caller.ofService("host-test"))
                runBlocking { commands.wait(CommandRequest.of(OpenAccount("worker"))) }.status.assert()
                    .isEqualTo(CommandResult.Status.SUCCEEDED)
            }
    }

    @Test
    fun `a reactive web context without WebFluxAutoConfiguration starts and serves the fallback mapping`() {
        val properties = hostProperties.map { (key, value) -> "$key=$value" }.toTypedArray()
        ReactiveWebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WowAutoConfiguration::class.java))
            .withBean(DecidedCommands::class.java)
            .withPropertyValues(*properties)
            .run { context ->
                context.startupFailure.assert().isNull()
                context.getBeanNamesForType(ServerCodecConfigurer::class.java).assert().isEmpty()
                context.containsBean("wowFallbackHandlerMapping").assert().isTrue()

                val mapping = context.getBean("wowFallbackHandlerMapping", HandlerMapping::class.java)
                val exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/$BANK/nowhere/x").build())
                val handler = mapping.getHandler(exchange).block()
                handler.assert().isInstanceOf(HandlerFunction::class.java)
            }
    }
}
