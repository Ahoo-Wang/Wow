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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spring.boot.Answer
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.NO_DEVELOPMENT
import me.ahoo.wow.spring.boot.answer
import me.ahoo.wow.spring.boot.security.DevelopmentCallerResolver
import me.ahoo.wow.spring.boot.security.SignedInCallerResolver
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpMethod
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.config.ApiVersionConfigurer
import org.springframework.web.reactive.config.CorsRegistry
import org.springframework.web.reactive.config.WebFluxConfigurer

/**
 * On a whole host, a request without credentials is answered alike, its headers too, on a path of a context that has a
 * route and on one that has none, with the CORS mappings and the API versions the application configures.
 */
class AlikeWithoutCredentialsTest {
    private fun Host.send(method: HttpMethod, path: String, headers: Map<String, String>): Answer {
        val web = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:$publicPort").build()
        return web.method(method).uri(path).headers { http -> headers.forEach(http::set) }.answer()
    }

    private fun Answer.told(): String = "$status $body " + headers.headerNames().map { it.lowercase() }.sorted()
        .filterNot { it == "date" }.map { name -> "$name=${headers.get(name)}" }

    @Test
    fun `a path that has a route and one that has none are told apart by nothing`() {
        val origin = mapOf("Origin" to "https://shop.example")
        val rows = listOf(
            emptyMap(),
            origin,
            mapOf("Origin" to "https://other.example"),
            mapOf("Wow-Scope" to "owner"),
            mapOf("X-Version" to "9"),
            mapOf("X-Version" to "1"),
        )
        listOf(
            SignedIn::class.java to true,
            SignedInWithCors::class.java to false,
            SignedInVersioned::class.java to false
        )
            .forEach { (config, direct) ->
                startHost(NO_DEVELOPMENT, "wow.backend" to "memory", sources = listOf(HostTestApp::class.java, config))
                    .use { host ->
                        (host.context.getBean(FastCommandHolder::class.java).active != null).assert().isEqualTo(direct)
                        rows.forEach { headers ->
                            val json = headers + ("Content-Type" to "application/json")
                            host.send(HttpMethod.POST, "/bank/account/a-1/deposit", json).told().assert()
                                .describedAs("${config.simpleName} $headers")
                                .isEqualTo(host.send(HttpMethod.POST, "/bank/account/a-1/no-such", json).told())
                            host.send(HttpMethod.GET, "/bank/account/a-1/state", headers).told().assert()
                                .describedAs("${config.simpleName} $headers")
                                .isEqualTo(host.send(HttpMethod.GET, "/bank/account/a-1/no-such", headers).told())
                        }
                        val preflight = origin + ("Access-Control-Request-Method" to "POST")
                        host.send(HttpMethod.OPTIONS, "/bank/account/a-1/deposit", preflight).told().assert()
                            .describedAs(config.simpleName)
                            .isEqualTo(host.send(HttpMethod.OPTIONS, "/bank/account/a-1/no-such", preflight).told())
                    }
            }
    }

    @Configuration(proxyBeanMethods = false)
    class SignedIn {
        @Bean
        fun signedInCallers() = SignedInCallerResolver(DevelopmentCallerResolver())
    }

    @Configuration(proxyBeanMethods = false)
    class SignedInWithCors : WebFluxConfigurer {
        @Bean
        fun signedInCallers() = SignedInCallerResolver(DevelopmentCallerResolver())

        override fun addCorsMappings(registry: CorsRegistry) {
            registry.addMapping("/**").allowedOrigins("https://shop.example").allowedMethods("*")
        }

        /** Overlaps the one above and comes first: the order they are read in decides. */
        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        fun firstCors(): WebFluxConfigurer = object : WebFluxConfigurer {
            override fun addCorsMappings(registry: CorsRegistry) {
                registry.addMapping("/bank/**").allowedOrigins("https://bank.example").allowedMethods("GET")
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    class SignedInVersioned : WebFluxConfigurer {
        @Bean
        fun signedInCallers() = SignedInCallerResolver(DevelopmentCallerResolver())

        override fun configureApiVersioning(configurer: ApiVersionConfigurer) {
            configurer.useRequestHeader("X-Version").addSupportedVersions("1")
        }
    }
}
