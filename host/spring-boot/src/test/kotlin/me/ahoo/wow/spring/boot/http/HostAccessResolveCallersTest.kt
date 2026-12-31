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

@file:OptIn(ExperimentalWowApi::class)

package me.ahoo.wow.spring.boot.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.cosec.CoSecCallerResolver
import me.ahoo.wow.cosec.CoSecIdentity
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.internal.InternalHttp
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.OpenToEveryone
import me.ahoo.wow.spring.boot.security.DecoratingCallerResolver
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.ServerRequest
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end host checks on the real internal port `POST /wow/internal/access/resolve`: caller identity comes only
 * from the resolver the host configured.
 */
class HostAccessResolveCallersTest {
    @Configuration(proxyBeanMethods = false)
    class SessionCallersConfig {
        val invocations = AtomicInteger(0)

        @Bean
        fun sessionCallers(): CallerResolver = CallerResolver { request ->
            invocations.incrementAndGet()
            val user = request.headers().firstHeader("X-Session") ?: return@CallerResolver null
            Caller.of(tenantId = "acme", subject = user)
        }
    }

    class SubjectPrefixDecorator(
        override val decorated: CallerResolver,
        private val prefix: String,
    ) : DecoratingCallerResolver {
        override suspend fun resolve(request: ServerRequest): Caller? {
            val inner = decorated.resolve(request) ?: return null
            return Caller.of(
                tenantId = inner.tenantId,
                scope = inner.scope,
                subject = "$prefix${inner.subject}",
                crossScope = inner.crossScope,
                attributes = inner.attributes,
                service = inner.service,
                tenantLevel = inner.tenantLevel,
            )
        }
    }

    @Configuration(proxyBeanMethods = false)
    class DecoratedCoSecConfig {
        @Bean
        fun decorateCoSecResolver(): BeanPostProcessor = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
                if (bean is CoSecCallerResolver) SubjectPrefixDecorator(bean, "decorated:") else bean
        }
    }

    private fun postAccessResolve(
        host: Host,
        statedSubject: String,
        identityHeader: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Int {
        val client = WebTestClient.bindToServer()
            .baseUrl("http://127.0.0.1:${host.internalPort}")
            .responseTimeout(Duration.ofSeconds(15))
            .build()
        val body = """
            {"requests":[{"aggregate":"bank.account","queryType":"list"}],"caller":{"subject":"$statedSubject"}}
        """.trimIndent()
        return client.post().uri(InternalHttp.ACCESS_RESOLVE_PATH)
            .contentType(MediaType.APPLICATION_JSON)
            .header(WowHeaders.SERVICE, "analytics-catalog")
            .header(CoSecIdentity.HEADER, identityHeader)
            .headers { headers -> extraHeaders.forEach { (k, v) -> headers.set(k, v) } }
            .bodyValue(body)
            .exchange()
            .expectBody(String::class.java)
            .returnResult()
            .status.value()
    }

    private fun identityHeader(subject: String = "user-99"): String = CoSecIdentity(
        subject = subject,
        tenant = "acme",
        ttl = Duration.ofHours(1),
    ).header()

    @Test
    fun `internal access resolve rejects CoSec-Identity when identity relaying is off`() {
        startHost(
            "spring.autoconfigure.exclude" to "",
            sources = listOf(HostTestApp::class.java, OpenToEveryone::class.java),
        ).use { host ->
            postAccessResolve(host, statedSubject = "user-99", identityHeader = identityHeader())
                .assert().isEqualTo(401)
        }
    }

    @Test
    fun `internal access resolve uses host custom CallerResolver instead of CoSec-Identity in gateway mode`() {
        startHost(
            "spring.autoconfigure.exclude" to "",
            "cosec.pipeline.mode" to "gateway",
            sources = listOf(HostTestApp::class.java, OpenToEveryone::class.java, SessionCallersConfig::class.java),
        ).use { host ->
            val config = host.context.getBean(SessionCallersConfig::class.java)
            val header = identityHeader("user-99")

            // Custom resolver resolves X-Session=sam; stated subject sam succeeds while user-99 is rejected 403.
            postAccessResolve(host, statedSubject = "sam", identityHeader = header, mapOf("X-Session" to "sam"))
                .assert().isEqualTo(200)
            postAccessResolve(host, statedSubject = "user-99", identityHeader = header, mapOf("X-Session" to "sam"))
                .assert().isEqualTo(403)

            // Without X-Session, custom resolver returns null (401) and is invoked only once.
            val before = config.invocations.get()
            postAccessResolve(host, statedSubject = "user-99", identityHeader = header)
                .assert().isEqualTo(401)
            (config.invocations.get() - before).assert().isEqualTo(1)
        }
    }

    @Test
    fun `internal access resolve runs DecoratingCallerResolver over CoSec-Identity in gateway mode`() {
        startHost(
            "spring.autoconfigure.exclude" to "",
            "cosec.pipeline.mode" to "gateway",
            sources = listOf(HostTestApp::class.java, OpenToEveryone::class.java, DecoratedCoSecConfig::class.java),
        ).use { host ->
            val header = identityHeader("user-99")
            postAccessResolve(host, statedSubject = "decorated:user-99", identityHeader = header)
                .assert().isEqualTo(200)
            postAccessResolve(host, statedSubject = "user-99", identityHeader = header)
                .assert().isEqualTo(403)
        }
    }
}
