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

package me.ahoo.wow.platform.console

import me.ahoo.test.asserts.assert
import me.ahoo.wow.platform.console.relay.RelayHttpClients
import me.ahoo.wow.test.server.Answer
import me.ahoo.wow.test.server.WowHttp
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.core.env.Environment
import org.springframework.http.client.ReactorResourceFactory
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import tools.jackson.databind.JsonNode
import java.net.URI

private const val HTTP_OK = 200

/** The body as JSON, which the response must have. */
val Answer.json: JsonNode get() = requireNotNull(body) { "The response has no body." }

/** Asserts the HTTP response succeeded (`200 OK`), and returns it. */
fun Answer.assertOk(): Answer {
    status.assert().describedAs(text).isEqualTo(HTTP_OK)
    return this
}

/** Minimal Spring Boot WebFlux host wiring [ConsoleViewStoreRoutes] for unit and integration tests. */
@SpringBootApplication(
    excludeName = [
        "me.ahoo.wow.spring.boot.WowAutoConfiguration",
        "me.ahoo.wow.spring.boot.query.QueryAutoConfiguration",
        "me.ahoo.wow.spring.boot.transport.InMemoryTopicsAutoConfiguration",
        "me.ahoo.wow.spring.boot.transport.TransportAutoConfiguration",
        "me.ahoo.wow.spring.boot.transport.SinkAutoConfiguration",
    ],
)
@EnableConfigurationProperties(ConsoleProperties::class)
open class ConsoleRelayTestApp {
    @Bean
    open fun consoleViewStoreRouter(
        consoleProperties: ConsoleProperties,
        resourceFactory: ObjectProvider<ReactorResourceFactory>,
        environment: Environment,
    ): RouterFunction<ServerResponse> = ConsoleViewStoreRoutes.router(
        consoleProperties,
        RelayHttpClients.webClient(
            responseTimeout = consoleProperties.viewStore.timeout,
            resourceFactory = resourceFactory.ifAvailable,
        ),
        environment,
    )
}

/** Running [ConsoleRelayTestApp] bound to loopback port 0 with its own Reactor Netty event loops. */
class ConsoleRelayServer(private val context: ConfigurableApplicationContext) : AutoCloseable {
    val port: Int = context.environment.getRequiredProperty("local.server.port", Int::class.java)
    val http: WowHttp = WowHttp(URI.create("http://127.0.0.1:$port"))

    override fun close() {
        http.close()
        context.close()
    }
}

private object OwnEventLoops : BeanPostProcessor {
    override fun postProcessBeforeInitialization(bean: Any, beanName: String): Any {
        if (bean is ReactorResourceFactory) bean.isUseGlobalResources = false
        return bean
    }
}

/** Starts [ConsoleRelayTestApp] on loopback port 0 with [properties]. */
fun startConsoleRelay(vararg properties: Pair<String, Any?>): ConsoleRelayServer {
    val merged = linkedMapOf<String, Any>(
        "server.address" to "127.0.0.1",
        "server.port" to 0,
        "spring.main.banner-mode" to "off",
    )
    properties.forEach { (key, value) -> if (value != null) merged[key] = value }
    val context = SpringApplicationBuilder(ConsoleRelayTestApp::class.java)
        .web(WebApplicationType.REACTIVE)
        .initializers({ ctx -> ctx.beanFactory.addBeanPostProcessor(OwnEventLoops) })
        .properties(merged)
        .run()
    return ConsoleRelayServer(context)
}
