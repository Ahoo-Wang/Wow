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

package me.ahoo.wow.spring.boot.observability

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.core.read.ListAppender
import com.fasterxml.jackson.annotation.JsonAnySetter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.propagation.ContextPropagators
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.observability.WowMetrics
import me.ahoo.wow.spring.boot.BANK
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.node.WowModels
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.MediaType
import org.springframework.web.reactive.function.server.RouterFunction
import org.springframework.web.reactive.function.server.ServerResponse
import org.springframework.web.reactive.function.server.awaitBody
import org.springframework.web.reactive.function.server.buildAndAwait
import org.springframework.web.reactive.function.server.coRouter
import kotlin.reflect.typeOf

/**
 * Principle L79 canary guard: commands and queries carrying a unique business marker value, and request bodies
 * carrying it as a map's key or a name that a `@JsonAnySetter` takes, leave zero occurrences of that marker across
 * captured Logback logs, Micrometer meter names/tags, OpenTelemetry spans, and framework-generated error responses.
 */
class CanaryValueRedactionTest {
    @Test
    fun `commands and queries carrying a canary marker never leak it into logs, metrics, spans or framework errors`() {
        val canary = "CANARY-BIZ-MARKER-9F8E7D6C5B4A"
        val sources = listOf(HostTestApp::class.java, TelemetryConfig::class.java, KeyedRoutes::class.java)
        startHost(sources = sources).use { host ->
            // Attach after Spring Boot finishes initializing its LoggingSystem so the appender stays attached.
            val rootLogger = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
            val wowLogger = LoggerFactory.getLogger("me.ahoo.wow") as Logger
            val previousWowLevel = wowLogger.level
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            rootLogger.addAppender(appender)
            wowLogger.level = Level.DEBUG
            try {
                exerciseCanaryTraffic(host, canary)
                exerciseCanaryMapKeys(host, canary)
                exerciseCanaryQueryKeys(host, canary)
                assertNoCanaryLeaks(host.context.getBean(TelemetryConfig::class.java), appender, canary)
            } finally {
                wowLogger.level = previousWowLevel
                rootLogger.detachAppender(appender)
                appender.stop()
            }
        }
    }

    private fun exerciseCanaryTraffic(host: me.ahoo.wow.spring.boot.Host, canary: String) {
        // 1. Valid command committing a business value equal to the canary marker.
        val opened = host.post(
            "/bank/account/open-account",
            """{"owner":"$canary"}""",
            mapOf(WowHeaders.WAIT to "snapshot"),
        )
        opened.status.assert().isEqualTo(200)
        val accountId = opened.body!!["ref"]["id"].asString()

        // 2. Malformed / wrong-type command body carrying the canary marker (triggers Jackson parse error).
        val wrongType = host.post("/bank/account/$accountId/deposit", """{"amount":"$canary"}""")
        wrongType.status.assert().isEqualTo(400)
        wrongType.body.toString().assert().doesNotContain(canary)

        // 3. Invalid JSON syntax carrying the canary marker.
        val brokenJson = host.post("/bank/account/$accountId/deposit", """{"amount":$canary}""")
        brokenJson.status.assert().isEqualTo(400)
        brokenJson.body.toString().assert().doesNotContain(canary)

        // 4. Valid snapshot queries (list, count, aggregate, and SSE stream) filtering on the canary marker.
        val filter = """{"op":"eq","field":"state.owner","value":"$canary"}"""
        val listQuery = host.post("/bank/account/snapshot/query", """{"kind":"list","filter":$filter,"limit":10}""")
        listQuery.status.assert().isEqualTo(200)
        listQuery.body!!["list"].size().assert().isEqualTo(1)

        val countQuery = host.post("/bank/account/snapshot/query", """{"kind":"count","filter":$filter}""")
        countQuery.status.assert().isEqualTo(200)
        countQuery.body!!["count"].asLong().assert().isEqualTo(1L)

        host.post(
            "/bank/account/snapshot/query",
            """{"kind":"aggregate","filter":$filter,"metrics":[{"type":"count","alias":"n"}]}""",
        ).status.assert().isEqualTo(200)

        host.client.post().uri("/bank/account/snapshot/query")
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.TEXT_EVENT_STREAM)
            .bodyValue("""{"kind":"list","filter":$filter,"limit":10}""")
            .exchange().expectBody(String::class.java).returnResult()
            .status.value().assert().isEqualTo(200)

        // 5. Valid events queries reading the stream containing the canary body and filtering on the canary.
        host.post(
            "/bank/account/events/query",
            """{"kind":"list","filter":{"op":"id","value":"$accountId"},"limit":10}"""
        )
            .status.assert().isEqualTo(200)
        host.post(
            "/bank/account/events/query",
            """{"kind":"list","filter":{"op":"eq","field":"requestId","value":"$canary"},"limit":10}"""
        )
            .status.assert().isEqualTo(200)

        // 6. Invalid query carrying the canary marker in a numeric filter value.
        val invalidQuery = host.post(
            "/bank/account/snapshot/query",
            """{"kind":"list","filter":{"op":"eq","field":"state.balance","value":"$canary"}}""",
        )
        invalidQuery.status.assert().isEqualTo(400)
        invalidQuery.body.toString().assert().doesNotContain(canary)
    }

    /** The canary as a map's key, which is data as a value is: the refusal has `{key}` in its place. */
    private fun exerciseCanaryMapKeys(host: Host, canary: String) {
        // 1. A service route's body: a null under the key, a value of another kind, and the key given twice.
        val unread = "The body does not read as the route's request: {key}"
        mapOf(
            """{"$canary":null}""" to "The body's {key} is null, which the route's request does not allow.",
            """{"$canary":1}""" to "$unread: Expected a string, given an integer.",
            """{"$canary":"a","$canary":"b"}""" to "$unread: Given more than once in its object.",
        ).forEach { (body, detail) ->
            val refused = host.post("/$BANK/$LABELS", body)
            refused.status.assert().describedAs(detail).isEqualTo(400)
            refused.body!!["detail"].asString().assert().isEqualTo(detail)
            refused.body.toString().assert().doesNotContain(canary)
        }

        // 2. A body of a route of the application's own, read by Spring's codecs.
        mapOf(
            """{"counts":{"$canary":"x"}}""" to "counts.{key}",
            """{"counts":{},"$canary":"x"}""" to "{key}",
        ).forEach { (body, path) ->
            val misread = host.post("/app/counts", body)
            misread.status.assert().describedAs(path).isEqualTo(400)
            misread.body!!["violations"][0]["path"].asString().assert().isEqualTo(path)
            misread.body.toString().assert().doesNotContain(canary)
        }
    }

    /** The canary as a name a query's body gives twice: in an operand's object, and where no kind tells the query. */
    private fun exerciseCanaryQueryKeys(host: Host, canary: String) {
        val twice = """{"$canary":1,"$canary":2}"""
        mapOf(
            """{"kind":"list","filter":{"op":"eq","field":"state.owner","value":$twice}}""" to "filter.value.{key}",
            twice to "{key}",
        ).forEach { (body, path) ->
            val refused = host.post("/bank/account/snapshot/query", body)
            refused.status.assert().describedAs(path).isEqualTo(400)
            refused.body!!["violations"][0]["path"].asString().assert().isEqualTo(path)
            refused.body.toString().assert().doesNotContain(canary)
        }
    }

    private fun assertNoCanaryLeaks(
        telemetry: TelemetryConfig,
        appender: ListAppender<ILoggingEvent>,
        canary: String,
    ) {
        // Positive controls: observability pipelines actually recorded activity, including an ERROR-status span.
        telemetry.meters.find(WowMetrics.COMMAND_DURATION.name).timers().assert().isNotEmpty()
        telemetry.meters.find(WowMetrics.QUERY_DURATION.name).timers().assert().isNotEmpty()
        telemetry.spans.finishedSpanItems.assert().isNotEmpty()
        telemetry.spans.finishedSpanItems.any { it.status.statusCode == StatusCode.ERROR }.assert()
            .describedAs("At least one finished span must record StatusCode.ERROR")
            .isTrue()
        appender.list.assert().isNotEmpty()

        val meterText = telemetry.meters.meters.joinToString("\n") { meter ->
            val tags = meter.id.tags.joinToString(",") { "${it.key}=${it.value}" }
            "${meter.id.name}|${meter.id.description.orEmpty()}|$tags"
        }
        meterText.assert().describedAs("Micrometer meters must not contain business canary").doesNotContain(canary)

        val spanText = telemetry.spans.finishedSpanItems.joinToString("\n") { span ->
            val attrs = span.attributes.asMap().entries.joinToString(",") { "${it.key}=${it.value}" }
            val events = span.events.joinToString(",") { ev ->
                "${ev.name}:${ev.attributes.asMap().entries.joinToString(";") { "${it.key}=${it.value}" }}"
            }
            val links = span.links.joinToString(",") { link ->
                link.attributes.asMap().entries.joinToString(";") { "${it.key}=${it.value}" }
            }
            "${span.name}|${span.status.statusCode}:${span.status.description}|$attrs|$events|$links"
        }
        spanText.assert().describedAs("OpenTelemetry spans must not contain business canary").doesNotContain(canary)

        val logText = appender.list.toList().joinToString("\n") { event -> formatEvent(event) }
        logText.assert().describedAs("Logback logs must not contain business canary").doesNotContain(canary)
    }

    private fun formatEvent(event: ILoggingEvent): String = buildString {
        append(event.loggerName).append(' ').append(event.formattedMessage)
        event.argumentArray?.forEach { append(" arg=").append(it) }
        event.mdcPropertyMap?.forEach { (k, v) -> append(" mdc[").append(k).append("]=").append(v) }
        appendThrowable(event.throwableProxy, this, mutableSetOf())
    }

    private fun appendThrowable(proxy: IThrowableProxy?, out: StringBuilder, seen: MutableSet<IThrowableProxy>) {
        if (proxy == null || !seen.add(proxy)) return
        out.append(" | ").append(proxy.className).append(": ").append(proxy.message)
        appendThrowable(proxy.cause, out, seen)
        proxy.suppressed?.forEach { appendThrowable(it, out, seen) }
    }

    @Configuration(proxyBeanMethods = false)
    class TelemetryConfig {
        val spans: InMemorySpanExporter = InMemorySpanExporter.create()
        val meters = SimpleMeterRegistry()

        @Bean
        fun openTelemetry(): OpenTelemetry = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build())
            .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
            .build()

        @Bean
        fun meterRegistry(): MeterRegistry = meters
    }

    /** It takes any name besides its own. */
    class Counts(val counts: Map<String, Int>, @param:JsonAnySetter val others: Map<String, Int> = emptyMap())

    /** Two routes that take a map: a `@ServiceRoute` of the bank context, as a service declares one, and Spring's. */
    @Configuration(proxyBeanMethods = false)
    class KeyedRoutes {
        @Bean
        fun labelsServiceRoutePostProcessor(): BeanPostProcessor = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any = when (bean) {
                is Manifest -> bean.copyWith(contexts = bean.contexts.map(::withLabels))
                is WowModels -> WowModels(bean.providers.map(::withLabelsHandler), bean.models, bean.leftOut)
                else -> bean
            }
        }

        @Bean
        fun countsRoutes(): RouterFunction<ServerResponse> = coRouter {
            POST("/app/counts") { request ->
                request.awaitBody<Counts>()
                ServerResponse.noContent().buildAndAwait()
            }
        }

        private fun withLabels(context: ContextManifest): ContextManifest = if (context.name != BANK) {
            context
        } else {
            val route = ServiceRouteManifest(
                name = LABELS,
                route = RouteManifest("POST", "/$BANK/$LABELS"),
                request = mapOf("type" to "object", "additionalProperties" to mapOf("type" to "string")),
            )
            context.copyWith(routes = context.routes + route)
        }

        private fun withLabelsHandler(provider: ModelProvider): ModelProvider = if (provider.context != BANK) {
            provider
        } else {
            object : ModelProvider by provider {
                override fun routes(dependencies: Dependencies): List<ServiceRouteHandler> =
                    provider.routes(dependencies) + labelsHandler
            }
        }

        private val labelsHandler = object : ServiceRouteHandler {
            override val context: String = BANK
            override val name: String = LABELS
            override suspend fun handle(call: RouteCall, request: RouteRequest): Any =
                request.body<Map<String, String>>(typeOf<Map<String, String>>())
        }
    }

    private companion object {
        const val LABELS = "labels"
    }
}
