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

package me.ahoo.wow.spring.boot.openapi

import io.swagger.v3.oas.models.Components
import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.info.Info
import io.swagger.v3.oas.models.media.StringSchema
import io.swagger.v3.oas.models.parameters.Parameter
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.cosec.CoSecFilterCodes
import me.ahoo.wow.cosec.CoSecRequestIds
import me.ahoo.wow.cosec.CoSecSpaceHeader
import me.ahoo.wow.http.WowHttpOptions
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.openapi.OpenApiSecurityScheme
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.AnonymousCallers
import me.ahoo.wow.spring.boot.Host
import me.ahoo.wow.spring.boot.HostTestApp
import me.ahoo.wow.spring.boot.node.WowModels
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springdoc.core.models.GroupedOpenApi
import org.springdoc.core.properties.AbstractSwaggerUiConfigProperties.SwaggerUrl
import org.springdoc.core.properties.SwaggerUiConfigProperties
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode

/**
 * The springdoc bridge (decision D233): the Wow routes in springdoc's default document beside the application's own
 * controllers, the `wow` group with the Wow routes alone, and a conflict that fails the startup.
 */
class HostSpringdocTest {
    @Test
    fun `the default document should list the application's controllers and the Wow routes`() {
        // An application anonymous on purpose, whose document has no security scheme.
        springdocHost(sources = listOf(AnonymousCallers::class.java)).use { host ->
            val document = host.get(API_DOCS).body!!
            document["openapi"].asString().assert().isEqualTo("3.1.0")
            val paths = document["paths"].propertyNames().toList()
            paths.assert().contains("/accounts/{owner}/summary", "/bank/account/{id}/deposit", "/wow/openapi")
            paths.filter { it.startsWith("/wow/internal") }.assert().isEmpty()
            document["paths"]["/bank/account/{id}/deposit"]["post"]["operationId"].asString()
                .assert().isEqualTo("bank.account.Deposit")
            document["components"]["schemas"].has("wow.CommandResult").assert().isTrue()
            document["components"]["parameters"].has("Wow-Request-Id").assert().isTrue()
            document["tags"].toList().map { it["name"].asString() }.assert().contains("bank.account", "wow")
            // Without an application OpenAPI bean, the document is the service's.
            document["info"]["title"].asString().assert().isEqualTo("bank-service")
            // The anonymous caller: no security scheme.
            document.has("security").assert().isFalse()
        }
    }

    @Test
    fun `the wow group should list the Wow routes alone, those GET wow openapi lists`() {
        springdocHost().use { host ->
            val group = host.get("$API_DOCS/${SpringdocAutoConfiguration.DEFAULT_GROUP}").body!!
            val served = host.get("/wow/openapi").body!!
            pathsOf(group).assert().isEqualTo(pathsOf(served))
            pathsOf(group).assert().doesNotContain("/accounts/{owner}/summary")
            pathsOf(served).filter { it.startsWith("/wow/ops/") }.assert().isEmpty()
        }
    }

    @Test
    fun `ops routes should appear in wow openapi and springdoc when wow-http-ops-enabled is true`() {
        springdocHost("wow.http.ops.enabled" to true).use { host ->
            listOf(API_DOCS, "$API_DOCS/${SpringdocAutoConfiguration.DEFAULT_GROUP}", "/wow/openapi").forEach { path ->
                val document = host.get(path).body!!
                val paths = document["paths"].propertyNames().toList()
                paths.assert().describedAs(path).contains(
                    "/wow/ops/schedules/run-job",
                    "/wow/ops/schedules/fire-timer",
                    "/wow/ops/parked/list",
                    "/wow/ops/parked/entry",
                    "/wow/ops/parked/retry",
                    "/wow/ops/parked/skip",
                    "/wow/ops/parked/mark-recoverable",
                    "/wow/ops/parked/apply-retry-spec",
                    "/wow/ops/subscriptions",
                    "/wow/ops/query-indexes/drop-unplanned",
                )
                document["tags"].toList().map { it["name"].asString() }.assert().describedAs(path).contains("ops")
                val runJob = document["paths"]["/wow/ops/schedules/run-job"]["post"]
                runJob["tags"].toList().map { it.asString() }.assert().contains("ops")
                runJob["responses"].propertyNames().toList().assert().contains("200", "400", "401", "403", "404")
            }
        }
    }

    /** What CoSec adds to the edge's options while it is on: its request id header, space header, and filters' codes. */
    @Configuration(proxyBeanMethods = false)
    class CoSecAdditions {
        @Bean
        fun coSecAdditions(): BeanPostProcessor = object : BeanPostProcessor {
            override fun postProcessAfterInitialization(bean: Any, beanName: String): Any =
                if (bean is WowHttpOptions) {
                    CoSecSpaceHeader.applyTo(CoSecFilterCodes.addTo(CoSecRequestIds.addTo(bean)))
                } else {
                    bean
                }
        }
    }

    @Test
    fun `springdoc's documents should list what the host adds, as GET wow openapi does`() {
        val host = springdocHost("wow.http.request-facts" to "X-Region", sources = listOf(CoSecAdditions::class.java))
        host.use {
            listOf(API_DOCS, "$API_DOCS/${SpringdocAutoConfiguration.DEFAULT_GROUP}", "/wow/openapi").forEach { path ->
                val document = host.get(path).body!!
                val deposit = document["paths"]["/bank/account/{id}/deposit"]["post"]
                // A parameter by reference, or inline as springdoc may write it: by its name either way.
                val components = document["components"]["parameters"]
                val headers = deposit["parameters"].values().map { parameter ->
                    val ref = parameter.get("\$ref")
                    if (ref == null) parameter else components.get(ref.asString().substringAfterLast('/'))
                }.filter { it.get("in").asString() == "header" }.map { it.get("name").asString() }
                headers.assert().describedAs(path).contains(CoSecRequestIds.HEADER, CoSecSpaceHeader.HEADER, "X-Region")
                    .doesNotContain(WowHeaders.SPACE)
                components.has(CoSecSpaceHeader.HEADER).assert().describedAs(path).isTrue()
                components.has(WowHeaders.SPACE).assert().describedAs(path).isFalse()
                deposit["responses"].propertyNames().toList().assert().describedAs(path).contains("429", "503")
            }
        }
    }

    @Test
    fun `the group should be the one the configuration names`() {
        springdocHost("wow.http.openapi.springdoc.group" to "bank-routes").use { host ->
            host.get("$API_DOCS/bank-routes").status.assert().isEqualTo(200)
            host.context.getBean(GroupedOpenApi::class.java).group.assert().isEqualTo("bank-routes")
            host.context.containsBean("wowApplicationGroupedOpenApi").assert().isFalse()
        }
    }

    @Test
    fun `the application group should list the application's routes alone without duplicating Wow routes`() {
        springdocHost("wow.http.openapi.springdoc.application-group" to "app").use { host ->
            val groups = host.context.getBeansOfType(GroupedOpenApi::class.java)
            groups.keys.assert().containsExactlyInAnyOrder("wowGroupedOpenApi", "wowApplicationGroupedOpenApi")
            val appGroupBean = groups.getValue("wowApplicationGroupedOpenApi")
            appGroupBean.group.assert().isEqualTo("app")
            appGroupBean.displayName.assert().isEqualTo("Application routes")

            val appDoc = host.get("$API_DOCS/app").body!!
            pathsOf(appDoc).assert().containsExactly("/accounts/{owner}/summary")

            val defaultDoc = host.get(API_DOCS).body!!
            pathsOf(defaultDoc).assert().contains(
                "/accounts/{owner}/summary",
                "/bank/account/{id}/deposit",
                "/wow/openapi",
            )

            val wowDoc = host.get("$API_DOCS/${SpringdocAutoConfiguration.DEFAULT_GROUP}").body!!
            pathsOf(wowDoc).assert().contains("/bank/account/{id}/deposit", "/wow/openapi")
                .doesNotContain("/accounts/{owner}/summary")
        }
    }

    @Test
    fun `a blank or duplicate application group should fail the startup`() {
        listOf(
            listOf("wow.http.openapi.springdoc.application-group" to "   "),
            listOf("wow.http.openapi.springdoc.application-group" to SpringdocAutoConfiguration.DEFAULT_GROUP),
            listOf(
                "wow.http.openapi.springdoc.group" to "bank-routes",
                "wow.http.openapi.springdoc.application-group" to "bank-routes",
            ),
        ).forEach { properties ->
            val failure = assertThrows<Exception> { springdocHost(*properties.toTypedArray()).close() }
            val configFailure = generateSequence<Throwable>(failure) { it.cause?.takeIf { cause -> cause !== it } }
                .filterIsInstance<WowConfigurationException>()
                .firstOrNull()
            configFailure.assert().isNotNull()
            configFailure!!.key.assert().isEqualTo("wow.http.openapi.springdoc.application-group")
        }
    }

    @Test
    fun `the application group should stay off when the springdoc bridge is disabled`() {
        startHost(
            "wow.http.openapi.springdoc.application-group" to "app",
            sources = listOf(HostTestApp::class.java, AccountController::class.java),
        ).use { host ->
            host.context.containsBean("wowApplicationGroupedOpenApi").assert().isFalse()
            host.context.getBeansOfType(GroupedOpenApi::class.java).assert().isEmpty()
        }
    }

    @Test
    fun `the application's security schemes should be the document's global security`() {
        springdocHost(sources = listOf(SecuredBank::class.java)).use { host ->
            val document = host.get(API_DOCS).body!!
            document["components"]["securitySchemes"]["user"]["in"].asString().assert().isEqualTo("header")
            document["security"][0].has("user").assert().isTrue()
            val group = host.get("$API_DOCS/${SpringdocAutoConfiguration.DEFAULT_GROUP}").body!!
            group["security"][0].has("user").assert().isTrue()
            // The application's OpenAPI bean keeps its info.
            document["info"]["title"].asString().assert().isEqualTo("Bank")
        }
    }

    @Test
    fun `GET wow openapi should declare the application's security schemes, with the bridge on or off`() {
        // One document, the same schemes, whether or not springdoc is on the class path (#7317).
        fun JsonNode.assertSecured() {
            this["components"]["securitySchemes"]["user"]["in"].asString().assert().isEqualTo("header")
            this["security"][0].has("user").assert().isTrue()
        }
        springdocHost(sources = listOf(SecuredBank::class.java)).use { host ->
            host.get("/wow/openapi").body!!.assertSecured()
        }
        // The bridge off: its configuration, where the schemes came from, is not applied, as without springdoc's jar;
        // the node's own bean names no springdoc type.
        startHost(sources = listOf(HostTestApp::class.java, SecuredBank::class.java)).use { host ->
            host.context.containsBean("wowOpenApiCustomizer").assert().isFalse()
            host.get("/wow/openapi").body!!.assertSecured()
        }
    }

    @Test
    fun `the development callers' headers should be one security requirement, and the document declare no dialect`() {
        springdocHost("spring.profiles.active" to "dev").use { host ->
            val springdoc = listOf(
                host.get(API_DOCS).body!!,
                host.get("$API_DOCS/${SpringdocAutoConfiguration.DEFAULT_GROUP}").body!!,
            )
            springdoc.forEach { document ->
                // The parts of one identity, sent together, not five alternatives (UI-65).
                document["security"].size().assert().isEqualTo(1)
                document["security"][0].propertyNames().toList().assert().containsExactlyInAnyOrder(
                    "Wow-User",
                    "Wow-Owner",
                    "Wow-Roles",
                    "Wow-Tenant",
                    "Wow-App",
                )
            }
            (springdoc + host.get("/wow/openapi").body!!).forEach { document ->
                // OpenAPI 3.1's default dialect, the one Swagger UI takes without a warning (UI-63).
                document.has("jsonSchemaDialect").assert().isFalse()
            }
        }
    }

    @Test
    fun `a route both define should fail the startup`() {
        val failure = assertThrows<Exception> { springdocHost(sources = listOf(ConflictingController::class.java)) }
        generateSequence<Throwable>(failure) { it.cause }.map { it.message.orEmpty() }.joinToString("\n")
            .assert().contains("POST /bank/account/{id}/deposit is a route of both")
    }

    @Test
    fun `a regex-constrained Wow service route conflicting with a springdoc controller should fail startup`() {
        val failure = assertThrows<Exception> {
            springdocHost(
                "cosec.enabled" to false,
                sources = listOf(
                    AnonymousCallers::class.java,
                    RegexServiceRouteManifest::class.java,
                    ConflictingRegexController::class.java,
                ),
            )
        }
        generateSequence<Throwable>(failure) { it.cause }.map { it.message.orEmpty() }.joinToString("\n")
            .assert().contains("GET /bank/archive/{kind:[a-z]+}/{year:[0-9]{4}} is a route of both")
    }

    @Test
    fun `a component both define differently should fail the startup`() {
        val failure = assertThrows<Exception> { springdocHost(sources = listOf(ConflictingComponent::class.java)) }
        generateSequence<Throwable>(failure) { it.cause }.map { it.message.orEmpty() }.joinToString("\n")
            .assert().contains("the component parameters/Wow-Request-Id is defined differently")
    }

    @Test
    fun `the bridge should be off when the configuration turns it off`() {
        startHost(sources = listOf(HostTestApp::class.java, AccountController::class.java)).use { host ->
            host.context.containsBean("wowOpenApiCustomizer").assert().isFalse()
            host.context.getBeansOfType(GroupedOpenApi::class.java).assert().isEmpty()
            pathsOf(host.get(API_DOCS).body!!).assert().containsExactly("/accounts/{owner}/summary")
        }
    }

    @Test
    fun `Swagger UI should list the default document first, unless the application lists its own`() {
        val processor = SpringdocAutoConfiguration.wowSwaggerUiDefaultDocument(MockEnvironment())
        val ui = SwaggerUiConfigProperties()
        processor.postProcessBeforeInitialization(ui, "ui")
        ui.urls.single().url.assert().isEqualTo(API_DOCS)
        ui.urlsPrimaryName.assert().isEqualTo(SpringdocAutoConfiguration.DEFAULT_DOCUMENT)
        val own = SwaggerUiConfigProperties().apply { urls = linkedSetOf(SwaggerUrl("mine", "/mine", "Mine")) }
        processor.postProcessBeforeInitialization(own, "ui")
        own.urls.single().name.assert().isEqualTo("mine")
        val off = SwaggerUiConfigProperties()
        SpringdocAutoConfiguration.wowSwaggerUiDefaultDocument(
            MockEnvironment().withProperty("springdoc.enable-default-api-docs", "false"),
        ).postProcessBeforeInitialization(off, "ui")
        off.urls.isNullOrEmpty().assert().isTrue()
        processor.postProcessBeforeInitialization("other", "other").assert().isEqualTo("other")
    }

    @Test
    fun `behind a proxy that strips a prefix, the document should carry it only with web-server and use-prefix`() {
        // What guide/openapi says: the host defaults forwarded strategy to none, and Spring Boot 4.2 also requires
        // use-prefix under web-server before X-Forwarded-Prefix is honored.
        val forwarded = mapOf("X-Forwarded-Prefix" to "/bank-api")
        springdocHost().use { host ->
            host.get(API_DOCS, forwarded).body!!["servers"][0]["url"].asString()
                .assert().isEqualTo("http://127.0.0.1:${host.publicPort}")
        }
        springdocHost("server.request.header.forwarded.use-prefix" to true).use { host ->
            host.get(API_DOCS, forwarded).body!!["servers"][0]["url"].asString()
                .assert().isEqualTo("http://127.0.0.1:${host.publicPort}")
        }
        springdocHost(
            "server.request.header.forwarded.strategy" to "web-server",
            "server.request.header.forwarded.use-prefix" to true,
        ).use { host ->
            host.get(API_DOCS, forwarded).body!!["servers"][0]["url"].asString()
                .assert().isEqualTo("http://127.0.0.1:${host.publicPort}/bank-api")
        }
    }

    private fun springdocHost(
        vararg properties: Pair<String, Any>,
        sources: List<Class<*>> = emptyList(),
    ): Host = startHost(
        "wow.http.openapi.springdoc.enabled" to true,
        *properties,
        sources = listOf(HostTestApp::class.java, AccountController::class.java) + sources,
    )

    private fun pathsOf(document: JsonNode): List<String> = document["paths"].propertyNames().toList()

    private companion object {
        const val API_DOCS = "/v3/api-docs"
    }
}

/** An application controller beside the Wow routes. */
@RestController
class AccountController {
    @GetMapping("/accounts/{owner}/summary")
    fun summary(@PathVariable owner: String): Map<String, String> = mapOf("owner" to owner)
}

/** An application controller that takes a Wow route, its path variable named otherwise. */
@RestController
class ConflictingController {
    @PostMapping("/bank/account/{accountId}/deposit")
    fun deposit(@PathVariable accountId: String): String = accountId
}

/** Adds a regex-constrained Wow service route to the host's Manifest and models so springdoc merge checks it verbatim. */
@Configuration(proxyBeanMethods = false)
class RegexServiceRouteManifest {
    @Bean
    fun regexRouteManifest(): BeanPostProcessor = object : BeanPostProcessor {
        override fun postProcessAfterInitialization(bean: Any, beanName: String): Any = when (bean) {
            is Manifest -> {
                val route = ServiceRouteManifest(
                    name = "archive",
                    route = RouteManifest("GET", "/bank/archive/{kind:[a-z]+}/{year:[0-9]{4}}"),
                )
                Manifest(
                    format = bean.format,
                    service = bean.service,
                    contexts = bean.contexts.map { context ->
                        if (context.name == "bank") {
                            ContextManifest(
                                name = context.name,
                                description = context.description,
                                aggregates = context.aggregates,
                                subscriptions = context.subscriptions,
                                published = context.published,
                                errors = context.errors,
                                commands = context.commands,
                                routes = context.routes + route,
                                requires = context.requires,
                            )
                        } else {
                            context
                        }
                    },
                    errors = bean.errors,
                    defs = bean.defs,
                    requires = bean.requires,
                )
            }

            is WowModels -> WowModels(
                bean.providers.map { provider ->
                    if (provider.context == "bank") {
                        object : ModelProvider by provider {
                            override fun routes(dependencies: Dependencies): List<ServiceRouteHandler> =
                                provider.routes(dependencies) + archiveRouteHandler()
                        }
                    } else {
                        provider
                    }
                },
                bean.models,
                bean.leftOut,
            )
            else -> bean
        }
    }

    private fun archiveRouteHandler(): ServiceRouteHandler = object : ServiceRouteHandler {
        override val context: String = "bank"
        override val name: String = "archive"
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any = "ok"
    }
}

/** A real Spring controller with regex-constrained variables, which springdoc emits stripped as `{kind}/{year}`. */
@RestController
class ConflictingRegexController {
    @GetMapping("/bank/archive/{kind:[a-z]+}/{year:[0-9]{4}}")
    fun archive(@PathVariable kind: String, @PathVariable year: String): String = "$kind-$year"
}

/**
 * An application document that defines a Wow component name otherwise: a parameter, which springdoc keeps unreferenced
 * (it drops the unreferenced schemas before the customizers run).
 */
@Configuration(proxyBeanMethods = false)
class ConflictingComponent {
    @Bean
    fun bankOpenApi(): OpenAPI = OpenAPI().components(
        Components().addParameters(
            "Wow-Request-Id",
            Parameter().name("X-Request-Id").`in`("header").schema(StringSchema())
        ),
    )
}

/** An application that authenticates its callers by a header of its own, and names its document. */
@Configuration(proxyBeanMethods = false)
class SecuredBank {
    @Bean
    fun bankOpenApiSecurity(): WowOpenApiSecurity =
        WowOpenApiSecurity(mapOf("user" to OpenApiSecurityScheme.header("X-User")))

    @Bean
    fun bankOpenApi(): OpenAPI = OpenAPI().info(Info().title("Bank").version("1"))
}
