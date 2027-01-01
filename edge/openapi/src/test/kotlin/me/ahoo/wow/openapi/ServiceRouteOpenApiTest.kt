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

package me.ahoo.wow.openapi

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ErrorManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A service route's answers: its body (200), no body (204), or either, when its response is optional; and its
 * refusals, the statuses of the codes it lists, beside the framework's route answers in a route's words.
 */
class ServiceRouteOpenApiTest {
    private fun route(
        name: String,
        response: Map<String, Any?>?,
        responseOptional: Boolean = false,
        errors: List<String> = emptyList(),
        deprecated: Boolean = false,
    ) = ServiceRouteManifest(
        name = name,
        route = RouteManifest("GET", "/shop/$name"),
        response = response,
        responseOptional = responseOptional,
        errors = errors,
        deprecated = deprecated,
    )

    private val item = Manifest.refSchema("shop.Item")

    private val document = ManifestOpenApi.write(
        Manifest(
            service = ServiceInfo("shop"),
            contexts = listOf(
                ContextManifest(
                    "shop",
                    errors = listOf(
                        ErrorManifest("shop.limit-out-of-range", 400, "A page holds 1 to 50 items."),
                        ErrorManifest("shop.closed", 409, "The shop is closed."),
                        ErrorManifest("shop.cart.checked-out", 409, "The cart is checked out."),
                        // An @ErrorCode that declares no status: 422.
                        ErrorManifest("shop.out-of-stock", 422, "The item is out of stock."),
                    ),
                    routes = listOf(
                        route("find", item, responseOptional = true, errors = listOf("shop.limit-out-of-range")),
                        route("get", item),
                        route("ping", null),
                        route("open", item, errors = listOf("shop.closed")),
                        route("reserve", item, errors = listOf("shop.out-of-stock")),
                        // A framework code among a route's own.
                        route("lookup", item, errors = listOf("wow.aggregate.not-found", "shop.closed")),
                    ),
                ),
            ),
            defs = mapOf("shop.Item" to mapOf("type" to "object")),
        ),
    )

    @Suppress("UNCHECKED_CAST")
    private fun responses(name: String, of: Map<String, Any?> = document): Map<String, Map<String, Any?>> {
        val paths = of["paths"] as Map<String, Map<String, Map<String, Any?>>>
        return paths.getValue("/shop/$name").getValue("get")["responses"] as Map<String, Map<String, Any?>>
    }

    private fun answers(name: String): Set<String> = responses(name).keys.filter { it.startsWith("2") }.toSet()

    /** The component response each refusal status of the route [name] refers to, by status. */
    private fun refusals(name: String): Map<String, String> =
        responses(name).filterKeys { !it.startsWith("2") }.mapValues { (_, it) -> it.getValue("\$ref").toString() }

    @Suppress("UNCHECKED_CAST")
    private fun component(ref: String): Map<String, Any?> {
        val components = document["components"] as Map<String, Map<String, Map<String, Any?>>>
        return components.getValue("responses").getValue(ref.substringAfterLast('/'))
    }

    @Test
    fun `a POST route without a body should take the empty object as JSON and list 415, a PUT neither`() {
        @Suppress("UNCHECKED_CAST")
        fun operation(method: String): Map<String, Any?> {
            val written = ManifestOpenApi.write(
                Manifest(
                    service = ServiceInfo("shop"),
                    contexts = listOf(
                        ContextManifest(
                            "shop",
                            routes = listOf(ServiceRouteManifest("mark", RouteManifest(method, "/shop/marks"))),
                        ),
                    ),
                ),
            )
            val paths = written["paths"] as Map<String, Map<String, Map<String, Any?>>>
            return paths.getValue("/shop/marks").getValue(method.lowercase())
        }
        val post = operation("POST")
        post["requestBody"].assert().isEqualTo(
            mapOf(
                "required" to true,
                "content" to mapOf(
                    "application/json" to mapOf(
                        "schema" to mapOf(
                            "type" to "object",
                            "description" to "The route reads no body: send `{}`, as `application/json`, the type a " +
                                "POST takes.",
                        ),
                    ),
                ),
            ),
        )
        @Suppress("UNCHECKED_CAST")
        val listed = (post["responses"] as Map<String, Any?>).keys
        listed.assert().contains("415").doesNotContain("413")
        val put = operation("PUT")
        put.containsKey("requestBody").assert().isFalse()
        @Suppress("UNCHECKED_CAST")
        (put["responses"] as Map<String, Any?>).keys.assert().doesNotContain("413", "415")
    }

    @Test
    fun `a route whose response is optional should answer its body or none`() {
        answers("find").assert().containsExactlyInAnyOrder("200", "204")
        answers("get").assert().containsExactly("200")
        answers("ping").assert().containsExactly("204")
    }

    /** The `Wow-Freshness` [response] declares, or null. */
    @Suppress("UNCHECKED_CAST")
    private fun freshness(response: Map<String, Any?>): Map<String, Any?>? {
        val headers = response["headers"] as Map<String, Map<String, Any?>>?
        return headers?.get("Wow-Freshness")
    }

    @Test
    fun `a route's answers should declare Wow-Freshness as optional, and its refusals none`() {
        listOf("find", "get", "ping").forEach { name ->
            answers(name).forEach { status ->
                val header = checkNotNull(freshness(responses(name).getValue(status))) {
                    "$name $status declares no Wow-Freshness."
                }
                // Written inline: the shared header is required, as a query's answers always carry it.
                header.keys.assert().describedAs("$name $status").containsExactly("description", "schema")
                header["description"].toString().assert().contains("Present when the route reports read freshness")
                header["schema"].assert().isEqualTo(
                    mapOf("type" to "string", "enum" to listOf("current", "rebuilding", "behind", "unknown")),
                )
            }
        }
        listOf("find", "get", "ping", "open", "reserve", "lookup").forEach { name ->
            refusals(name).forEach { (status, ref) ->
                freshness(component(ref)).assert().describedAs("$name $status").isNull()
            }
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `a service route's Wow-Freshness should be optional beside the required one of the queries and datasets`() {
        val combined = ManifestOpenApi.write(
            OpenApiFixtures.MANIFEST.copyWith(
                contexts = OpenApiFixtures.MANIFEST.contexts.map { context ->
                    context.copyWith(
                        routes = listOf(
                            ServiceRouteManifest(
                                name = "lastOrder",
                                route = RouteManifest("GET", "/shop/last-order"),
                                response = Manifest.refSchema("sample.Item"),
                                responseOptional = true,
                            ),
                        ),
                    )
                },
            ),
            OpenApiOptions.of(datasets = true),
        )
        OpenApiChecks.check(combined)
        val combinedPaths = combined["paths"] as Map<String, Map<String, Map<String, Any?>>>
        val combinedHeaders = (combined["components"] as Map<String, Map<String, Map<String, Any?>>>)
            .getValue("headers")
        combinedHeaders.getValue("Wow-Freshness")["required"].assert().isEqualTo(true)
        val routeResponses = combinedPaths.getValue("/shop/last-order").getValue("get")["responses"]
            as Map<String, Map<String, Any?>>
        listOf("200", "204").forEach { status ->
            val header = checkNotNull(freshness(routeResponses.getValue(status))) { "lastOrder $status" }
            header.assert().describedAs(status).doesNotContainKey("\$ref").doesNotContainKey("required")
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun `a route's 404 that lists a query's not-found should declare no Wow-Freshness, and a query's 404 still should`() {
        val code = "wow.query.not-found"
        val combined = ManifestOpenApi.write(
            OpenApiFixtures.MANIFEST.copyWith(
                contexts = OpenApiFixtures.MANIFEST.contexts.map { context ->
                    context.copyWith(routes = listOf(route("lookup", null, errors = listOf(code))))
                },
            ),
        )
        OpenApiChecks.check(combined)
        val paths = combined["paths"] as Map<String, Map<String, Map<String, Any?>>>
        val components = (combined["components"] as Map<String, Map<String, Map<String, Any?>>>).getValue("responses")

        fun notFound(method: String, path: String): Map<String, Any?> {
            val answers = paths.getValue(path).getValue(method)["responses"] as Map<String, Map<String, Any?>>
            return components.getValue(answers.getValue("404").getValue("\$ref").toString().substringAfterLast('/'))
        }
        val refusal = notFound("get", "/shop/lookup")
        refusal["x-wow-error-codes"].assert().isEqualTo(listOf(code))
        freshness(refusal).assert().isNull()
        listOf("/shop/cart/snapshot/query", "/shop/order/events/query").forEach { path ->
            val unmatched = notFound("post", path)
            unmatched["x-wow-error-codes"].assert().describedAs(path).isEqualTo(listOf(code))
            freshness(unmatched).assert().describedAs(path)
                .isEqualTo(mapOf("\$ref" to "#/components/headers/Wow-Freshness"))
        }
    }

    /** #7063: a service route's operation carries its context's tag, which the document declares, as every tag. */
    @Test
    fun `every tag an operation carries should be one the document declares, a context's service routes among them`() {
        @Suppress("UNCHECKED_CAST")
        val declared = (document["tags"] as List<Map<String, Any?>>).associate { it["name"] to it["description"] }
        declared["shop"].assert().isEqualTo("The context's service routes.")
        @Suppress("UNCHECKED_CAST")
        val carried = (document["paths"] as Map<String, Map<String, Any?>>).values
            .flatMap { path -> path.values.filterIsInstance<Map<String, Any?>>() }
            .flatMap { operation -> operation["tags"] as? List<*> ?: emptyList<Any?>() }
            .toSet()
        carried.assert().contains("shop")
        declared.keys.assert().containsAll(carried)
    }

    @Test
    fun `a route should list the statuses of its own codes, beside the framework's route answers`() {
        val shared = "#/components/responses/wow.route"
        refusals("find").assert().containsExactlyEntriesOf(
            linkedMapOf(
                "400" to "#/components/responses/shop.route.find.400",
                "401" to "$shared.401",
                "403" to "$shared.403",
                "406" to "$shared.406",
                // The server's own refusals, met before any route or on a stalled body (#7063, #7997).
                "408" to "$shared.408",
                "414" to "$shared.414",
                "431" to "$shared.431",
                // An unexpected failure, which the answer says nothing of (#7317).
                "500" to "$shared.500",
            ),
        )
        component(refusals("find").getValue("400"))["x-wow-error-codes"].assert()
            .isEqualTo(listOf("wow.route.malformed", "wow.request.malformed", "shop.limit-out-of-range"))
        refusals("open").assert().containsExactlyEntriesOf(
            linkedMapOf(
                "400" to "$shared.400",
                "401" to "$shared.401",
                "403" to "$shared.403",
                "406" to "$shared.406",
                "408" to "$shared.408",
                "409" to "#/components/responses/shop.route.open.409",
                "414" to "$shared.414",
                "431" to "$shared.431",
                "500" to "$shared.500",
            ),
        )
        component(refusals("open").getValue("409"))["x-wow-error-codes"].assert().isEqualTo(listOf("shop.closed"))
        refusals("get").values.assert().allMatch { it.startsWith("$shared.") }
        // A code of the default status keeps 422, the route's own, with that code alone.
        refusals("reserve")["422"].assert().isEqualTo("#/components/responses/shop.route.reserve.422")
        component(refusals("reserve").getValue("422")).let {
            it["x-wow-error-codes"].assert().isEqualTo(listOf("shop.out-of-stock"))
            it["description"].toString().assert().doesNotContain("command")
        }
    }

    @Test
    fun `a framework code a route lists should be listed at its status`() {
        val lookup = refusals("lookup")
        lookup.keys.assert().containsExactly("400", "401", "403", "404", "406", "408", "409", "414", "431", "500")
        component(lookup.getValue("404"))["x-wow-error-codes"].assert().isEqualTo(listOf("wow.aggregate.not-found"))
        lookup.getValue("409").assert().isEqualTo("#/components/responses/shop.route.lookup.409")
    }

    /** A Manifest of the context `shop` with no codes of its own, whose one route lists [errors]. */
    private fun bare(vararg errors: String) = Manifest(
        service = ServiceInfo("shop"),
        contexts = listOf(ContextManifest("shop", routes = listOf(route("hold", null, errors = errors.toList())))),
    )

    @Test
    fun `a route of a context with no codes should list the framework's it lists, at the host's status`() {
        val configured = ManifestOpenApi.write(
            bare("wow.aggregate.not-found"),
            OpenApiOptions(errorStatuses = mapOf("wow.aggregate.not-found" to 410)),
        )
        responses("hold", configured).keys.assert()
            .containsExactly("204", "400", "401", "403", "406", "408", "410", "414", "431", "500")
    }

    @Test
    fun `a route should take the host's request id headers, which its handler reads, and no request fact`() {
        val hosted = ManifestOpenApi.write(
            bare(),
            OpenApiOptions.of(requestIdHeaders = listOf("CoSec-Request-Id"), requestFacts = setOf("X-Region")),
        )

        @Suppress("UNCHECKED_CAST")
        val paths = hosted["paths"] as Map<String, Map<String, Map<String, Any?>>>
        val names = (paths.getValue("/shop/hold").getValue("get")["parameters"] as List<Map<String, Any?>>).map {
            it["name"] ?: it.getValue("\$ref").toString().substringAfterLast('/')
        }
        // The scope and the request id of its call (#8636): `CoSec-Request-Id` as `Wow-Request-Id` when that is absent.
        names.assert().contains("Wow-Scope", "Wow-Request-Id", "CoSec-Request-Id").doesNotContain("X-Region")
    }

    @Test
    fun `a deprecated route should be a deprecated operation, and only that one`() {
        val legacy = bare().let { manifest ->
            val context = manifest.contexts.single()
            val old = route("old", null, deprecated = true)
            manifest.copyWith(contexts = listOf(context.copyWith(routes = context.routes + old)))
        }

        @Suppress("UNCHECKED_CAST")
        val paths = ManifestOpenApi.write(legacy)["paths"] as Map<String, Map<String, Map<String, Any?>>>
        paths.getValue("/shop/old").getValue("get")["deprecated"].assert().isEqualTo(true)
        paths.getValue("/shop/hold").getValue("get").assert().doesNotContainKey("deprecated")
    }

    @Test
    fun `a code neither table declares should fail the document, naming the route and the code`() {
        listOf("shop.undeclared", "wow.undeclared").forEach { code ->
            assertThrows<IllegalStateException> { ManifestOpenApi.write(bare(code)) }.message.assert()
                .isEqualTo(
                    "Service route shop.hold refuses with $code, which neither its context nor the framework declares."
                )
        }
    }

    @Test
    fun `a route's refusal should be told in a route's words`() {
        component("#/components/responses/wow.route.403")["description"].toString().assert()
            .contains("may not call this route").doesNotContain("command")
    }
}
