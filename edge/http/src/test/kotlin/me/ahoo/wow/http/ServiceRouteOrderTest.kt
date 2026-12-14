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

package me.ahoo.wow.http

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.route.RouteCall
import me.ahoo.wow.http.route.ServiceRoutes
import me.ahoo.wow.kernel.route.RouteRequest
import me.ahoo.wow.kernel.route.ServiceRouteHandler
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ManifestMerger
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.RouteParameterManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.admission.RouteAction
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test

/**
 * #7627: of two overlapping service routes of one context and method, the more specific one answers, whatever the
 * routes are named or which fragment declared them: literal before partial/regex pattern before `{variable}` before
 * `*` before exact end before catch-all (`**`, `{*rest}`), segment by segment from left to right.
 */
class ServiceRouteOrderTest {
    private fun route(
        name: String,
        path: String,
        method: String = "GET",
        parameters: List<RouteParameterManifest> = emptyList(),
    ) = ServiceRouteManifest(name = name, route = RouteManifest(method, path), parameters = parameters)

    private fun manifest(routes: List<ServiceRouteManifest>): Manifest = cartManifest().let { base ->
        val context = base.contexts.single()
        base.copyWith(contexts = listOf(context.copyWith(routes = routes)))
    }

    private fun handler(
        name: String,
        pathVars: List<String> = emptyList(),
        queryVars: List<String> = emptyList(),
    ) = object : ServiceRouteHandler {
        override val context: String = CONTEXT
        override val name: String = name
        override suspend fun handle(call: RouteCall, request: RouteRequest): Any = buildMap {
            put("route", name)
            pathVars.forEach { put(it, request.path(it, String::class)) }
            queryVars.forEach { request.query(it, String::class)?.let { value -> put(it, value) } }
        }
    }

    private fun node(
        routes: List<ServiceRouteManifest>,
        handlers: List<ServiceRouteHandler> = routes.map { handler(it.name) },
        authorizers: List<ServiceRouteAuthorizer> = emptyList(),
    ): HttpNode = HttpNode(
        manifest = manifest(routes),
        serviceRoutes = ServiceRoutes(handlers = handlers, authorizers = authorizers),
    )

    @Test
    fun `a literal segment answers before a variable in both name orders`() {
        val cases = listOf(
            "variable first by name" to listOf(
                route("byId", "/$CONTEXT/lookup/{id}"),
                route("latest", "/$CONTEXT/lookup/latest"),
            ),
            "literal first by name" to listOf(
                route("aLatest", "/$CONTEXT/lookup/latest"),
                route("zById", "/$CONTEXT/lookup/{id}"),
            ),
        )
        cases.forEach { (label, routes) ->
            val literal = routes.single { it.route.path.endsWith("/latest") }.name
            val variable = routes.single { it.route.path.endsWith("/{id}") }.name
            val http = node(
                routes,
                listOf(handler(literal), handler(variable, pathVars = listOf("id"))),
            )
            http.get("/$CONTEXT/lookup/latest").let { answer ->
                answer.status.assert().describedAs("$label: latest").isEqualTo(200)
                answer.body!!["route"].asString().assert().describedAs("$label: latest").isEqualTo(literal)
            }
            http.get("/$CONTEXT/lookup/42").let { answer ->
                answer.status.assert().describedAs("$label: 42").isEqualTo(200)
                answer.body!!["route"].asString().assert().describedAs("$label: 42").isEqualTo(variable)
                answer.body["id"].asString().assert().describedAs("$label: 42 id").isEqualTo("42")
            }
        }
    }

    @Test
    fun `routes merged from separate fragments answer by specificity rather than fragment order`() {
        val domain = ManifestFragment(
            "domain.json",
            manifest(
                listOf(
                    route(
                        "byId",
                        "/$CONTEXT/lookup/{id}",
                        parameters = listOf(
                            RouteParameterManifest(
                                "id",
                                RouteParameterManifest.Location.PATH,
                                mapOf("type" to "string"),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val server = ManifestFragment(
            "server.json",
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        name = CONTEXT,
                        routes = listOf(route("latest", "/$CONTEXT/lookup/latest")),
                    ),
                ),
            ),
        )
        val merged = ManifestMerger.merge(listOf(domain, server))
        val http = HttpNode(
            manifest = merged,
            serviceRoutes = ServiceRoutes(listOf(handler("byId", listOf("id")), handler("latest"))),
        )
        http.get("/$CONTEXT/lookup/latest").body!!["route"].asString().assert().isEqualTo("latest")
        http.get("/$CONTEXT/lookup/42").body!!["route"].asString().assert().isEqualTo("byId")
    }

    @Test
    fun `a multi-segment dominance chain answers from most literals to fewest`() {
        val routes = listOf(
            route("aBothVars", "/$CONTEXT/a/{x}/{y}"),
            route("bOneVar", "/$CONTEXT/a/{x}/end"),
            route("cAllLiterals", "/$CONTEXT/a/fixed/end"),
        )
        val http = node(
            routes,
            listOf(
                handler("aBothVars", listOf("x", "y")),
                handler("bOneVar", listOf("x")),
                handler("cAllLiterals"),
            ),
        )
        http.get("/$CONTEXT/a/fixed/end").body!!["route"].asString().assert().isEqualTo("cAllLiterals")
        http.get("/$CONTEXT/a/foo/end").body!!.let {
            it["route"].asString().assert().isEqualTo("bOneVar")
            it["x"].asString().assert().isEqualTo("foo")
        }
        http.get("/$CONTEXT/a/foo/bar").body!!.let {
            it["route"].asString().assert().isEqualTo("aBothVars")
            it["x"].asString().assert().isEqualTo("foo")
            it["y"].asString().assert().isEqualTo("bar")
        }
    }

    @Test
    fun `crossed overlapping pairs answer by earlier literal segment regardless of route name or literal length`() {
        // Equal-literal crossed pair: "top" (3 chars) is shorter than "latest" (6 chars), yet earlier at segment 2.
        val equalLiteral = node(
            listOf(
                route("aLaterLiteral", "/$CONTEXT/items/{category}/latest"),
                route("zEarlierLiteral", "/$CONTEXT/items/top/{id}"),
            ),
            listOf(
                handler("aLaterLiteral", listOf("category")),
                handler("zEarlierLiteral", listOf("id")),
            ),
        )
        equalLiteral.get("/$CONTEXT/items/top/latest").body!!["route"].asString().assert().isEqualTo("zEarlierLiteral")
        equalLiteral.get("/$CONTEXT/items/books/latest").body!!["route"].asString().assert().isEqualTo("aLaterLiteral")
        equalLiteral.get("/$CONTEXT/items/top/99").body!!["route"].asString().assert().isEqualTo("zEarlierLiteral")

        // Unequal-literal crossed pair: pure left-to-right segment-by-segment picks earlier literal at segment 2.
        val unequalLiteral = node(
            listOf(
                route("aLaterPair", "/$CONTEXT/items/{a}/x/y"),
                route("zEarlierLiteral", "/$CONTEXT/items/p/{b}/{c}"),
            ),
            listOf(
                handler("aLaterPair", listOf("a")),
                handler("zEarlierLiteral", listOf("b", "c")),
            ),
        )
        unequalLiteral.get("/$CONTEXT/items/p/x/y").body!!["route"].asString().assert().isEqualTo("zEarlierLiteral")
        unequalLiteral.get("/$CONTEXT/items/q/x/y").body!!["route"].asString().assert().isEqualTo("aLaterPair")
        unequalLiteral.get("/$CONTEXT/items/p/q/r").body!!["route"].asString().assert().isEqualTo("zEarlierLiteral")
    }

    @Test
    fun `partial and regex patterns rank between literals and variables, and variables before single-segment wildcards`() {
        val http = node(
            listOf(
                route("aWildcard", "/$CONTEXT/pat/*"),
                route("bVariable", "/$CONTEXT/pat/{id}"),
                route("cPartial", "/$CONTEXT/pat/item-{id}"),
                route("dRegex", "/$CONTEXT/pat/{id:[0-9]+}"),
                route("eLiteral", "/$CONTEXT/pat/item-1"),
            ),
            listOf(
                handler("aWildcard"),
                handler("bVariable", listOf("id")),
                handler("cPartial", listOf("id")),
                handler("dRegex", listOf("id")),
                handler("eLiteral"),
            ),
        )
        http.get("/$CONTEXT/pat/item-1").body!!["route"].asString().assert().isEqualTo("eLiteral")
        http.get("/$CONTEXT/pat/item-42").body!!.let {
            it["route"].asString().assert().isEqualTo("cPartial")
            it["id"].asString().assert().isEqualTo("42")
        }
        http.get("/$CONTEXT/pat/123").body!!.let {
            it["route"].asString().assert().isEqualTo("dRegex")
            it["id"].asString().assert().isEqualTo("123")
        }
        http.get("/$CONTEXT/pat/abc").body!!.let {
            it["route"].asString().assert().isEqualTo("bVariable")
            it["id"].asString().assert().isEqualTo("abc")
        }
    }

    @Test
    fun `exact, literal, variable and nested paths answer before multi-segment catch-alls`() {
        val http = node(
            listOf(
                route("aCatchAll", "/$CONTEXT/files/{*rest}"),
                route("bVar", "/$CONTEXT/files/{id}"),
                route("cLiteral", "/$CONTEXT/files/latest"),
                route("dExact", "/$CONTEXT/files"),
                route("eNestedCatchAll", "/$CONTEXT/files/docs/{*rest}"),
                route("fRawAll", "/$CONTEXT/raw/**"),
                route("gRawExact", "/$CONTEXT/raw"),
                route("hRawLeaf", "/$CONTEXT/raw/info"),
            ),
            listOf(
                handler("aCatchAll", listOf("rest")),
                handler("bVar", listOf("id")),
                handler("cLiteral"),
                handler("dExact"),
                handler("eNestedCatchAll", listOf("rest")),
                handler("fRawAll"),
                handler("gRawExact"),
                handler("hRawLeaf"),
            ),
        )
        http.get("/$CONTEXT/files").body!!["route"].asString().assert().isEqualTo("dExact")
        http.get("/$CONTEXT/files/latest").body!!["route"].asString().assert().isEqualTo("cLiteral")
        http.get("/$CONTEXT/files/42").body!!["route"].asString().assert().isEqualTo("bVar")
        http.get("/$CONTEXT/files/docs/a/b").body!!["route"].asString().assert().isEqualTo("eNestedCatchAll")
        http.get("/$CONTEXT/files/other/a/b").body!!["route"].asString().assert().isEqualTo("aCatchAll")
        http.get("/$CONTEXT/raw").body!!["route"].asString().assert().isEqualTo("gRawExact")
        http.get("/$CONTEXT/raw/info").body!!["route"].asString().assert().isEqualTo("hRawLeaf")
        http.get("/$CONTEXT/raw/a/b").body!!["route"].asString().assert().isEqualTo("fRawAll")
    }

    @Test
    fun `different HTTP methods on overlapping paths stay isolated`() {
        val http = node(
            listOf(
                route("byId", "/$CONTEXT/lookup/{id}", method = "GET"),
                route("postLatest", "/$CONTEXT/lookup/latest", method = "POST"),
            ),
            listOf(handler("byId", listOf("id")), handler("postLatest")),
        )
        http.get("/$CONTEXT/lookup/latest").body!!.let {
            it["route"].asString().assert().isEqualTo("byId")
            it["id"].asString().assert().isEqualTo("latest")
        }
        http.post("/$CONTEXT/lookup/latest", "{}").body!!["route"].asString().assert().isEqualTo("postLatest")
    }

    @Test
    fun `authorizer action and declared query parameters follow the winning more-specific route`() {
        val actions = mutableListOf<String>()
        val recorder = ServiceRouteAuthorizer { _, action: RouteAction ->
            actions += action.name
            Authorization.Allowed
        }
        val http = node(
            listOf(
                route("byId", "/$CONTEXT/lookup/{id}"),
                route(
                    "latest",
                    "/$CONTEXT/lookup/latest",
                    parameters = listOf(
                        RouteParameterManifest(
                            "limit",
                            RouteParameterManifest.Location.QUERY,
                            mapOf("type" to "string"),
                        ),
                    ),
                ),
            ),
            listOf(handler("byId", listOf("id")), handler("latest", queryVars = listOf("limit"))),
            listOf(recorder),
        )
        http.get("/$CONTEXT/lookup/latest?limit=5").let { answer ->
            answer.status.assert().isEqualTo(200)
            answer.body!!["route"].asString().assert().isEqualTo("latest")
            answer.body["limit"].asString().assert().isEqualTo("5")
        }
        http.get("/$CONTEXT/lookup/42?limit=5").let { refused ->
            refused.status.assert().isEqualTo(400)
            refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.ROUTE_MALFORMED)
        }
        http.get("/$CONTEXT/lookup/42").status.assert().isEqualTo(200)
        actions.assert().containsExactly("latest", "byId", "byId")
    }

    @Test
    fun `ordering handles root path without misclassifying it as a literal and preserves input order on ties`() {
        ServiceRoutes.comparePaths("/", "/{*rest}").assert().isLessThan(0)
        ServiceRoutes.comparePaths("/shop", "/").assert().isLessThan(0)
        ServiceRoutes.comparePaths("/", "/").assert().isEqualTo(0)

        val tied = listOf(
            route("first", "/$CONTEXT/alpha", method = "GET"),
            route("second", "/$CONTEXT/beta", method = "POST"),
            route("third", "/$CONTEXT/gamma", method = "GET"),
        )
        ServiceRoutes.order(tied).map { it.name }.assert().containsExactly("first", "second", "third")
    }
}
