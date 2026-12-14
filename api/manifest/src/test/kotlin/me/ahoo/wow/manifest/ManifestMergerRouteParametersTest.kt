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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.RouteParameterManifest.Location
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * A service route lists one parameter per name and location (#9043): a fragment that lists one twice, as a compiler
 * before the compiler refused it wrote, or a hand-written one, is refused where the fragments are merged, naming the
 * route and the parameter, before the OpenAPI document or a generated client is written from it; a path variable and a
 * query parameter of one name are two parameters (#5528).
 */
class ManifestMergerRouteParametersTest {
    private val string = mapOf("type" to "string")

    private fun merge(vararg parameters: RouteParameterManifest): Manifest =
        mergePath("/shop/entries/{id}", *parameters)

    private fun mergePath(path: String, vararg parameters: RouteParameterManifest): Manifest {
        val fragment = Manifests.fragment().let { fragment ->
            val route = ServiceRouteManifest(
                "lookup",
                RouteManifest("GET", path),
                parameters = parameters.toList(),
            )
            fragment.copyWith(contexts = listOf(fragment.contexts.single().copyWith(routes = listOf(route))))
        }
        return ManifestMerger.merge(listOf(ManifestFragment("a.json", fragment)))
    }

    @Test
    fun `a query parameter listed twice should conflict, naming the route and the parameter`() {
        assertThrows<ManifestConflictException> {
            merge(
                RouteParameterManifest("id", Location.PATH, string),
                RouteParameterManifest("limit", Location.QUERY, string, required = false),
                RouteParameterManifest("limit", Location.QUERY, string, required = false),
            )
        }.conflicts.assert().isEqualTo(
            listOf(
                "service route shop.lookup (a.json) lists the query parameter limit twice: give each of its " +
                    "parameters its own @RouteQuery name and rebuild the module that owns the route, or correct " +
                    "what wrote a.json",
            ),
        )
    }

    @Test
    fun `a path variable listed three times should conflict once, naming the route and the variable`() {
        assertThrows<ManifestConflictException> {
            merge(
                RouteParameterManifest("id", Location.PATH, string),
                RouteParameterManifest("id", Location.PATH, mapOf("type" to "integer")),
                RouteParameterManifest("id", Location.PATH, string),
            )
        }.conflicts.assert().isEqualTo(
            listOf(
                "service route shop.lookup (a.json) lists the path variable {id} 3 times: a route lists each path " +
                    "variable once; rebuild the module that owns the route, or correct what wrote a.json",
            ),
        )
    }

    @Test
    fun `a route a server fragment adds should conflict naming that fragment alone`() {
        // The usual layout: the domain module declares the context, the server module adds its routes to it.
        val limit = RouteParameterManifest("limit", Location.QUERY, string, required = false)
        val server = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    routes = listOf(
                        ServiceRouteManifest(
                            "search",
                            RouteManifest("GET", "/shop/search"),
                            parameters = listOf(limit, limit),
                        ),
                    ),
                ),
            ),
        )
        assertThrows<ManifestConflictException> {
            ManifestMerger.merge(
                listOf(
                    ManifestFragment("shop-domain.json", Manifests.fragment()),
                    ManifestFragment("shop-server.json", server),
                ),
            )
        }.conflicts.assert().isEqualTo(
            listOf(
                "service route shop.search (shop-server.json) lists the query parameter limit twice: give each of its " +
                    "parameters its own @RouteQuery name and rebuild the module that owns the route, or correct " +
                    "what wrote shop-server.json",
            ),
        )
    }

    @Test
    fun `a path variable and a query parameter of one name should merge`() {
        val parameters = listOf(
            RouteParameterManifest("id", Location.PATH, string),
            RouteParameterManifest("id", Location.QUERY, string, required = false),
        )
        merge(*parameters.toTypedArray()).contexts.single().routes.single().parameters.assert()
            .isEqualTo(parameters)
    }

    @Test
    fun `a path variable not declared by a PATH parameter should conflict, naming context, route and variable`() {
        assertThrows<ManifestConflictException> {
            merge()
        }.conflicts.assert().isEqualTo(
            listOf(
                "service route shop.lookup (a.json) names the path variable {id} in GET /shop/entries/{id}, " +
                    "which no path parameter declares: declare a path parameter for {id} and rebuild the module " +
                    "that owns the route, or correct what wrote a.json",
            ),
        )
    }

    @Test
    fun `a query parameter of the same name should not satisfy a path template variable`() {
        assertThrows<ManifestConflictException> {
            merge(RouteParameterManifest("id", Location.QUERY, string, required = false))
        }.conflicts.assert().isEqualTo(
            listOf(
                "service route shop.lookup (a.json) names the path variable {id} in GET /shop/entries/{id}, " +
                    "which no path parameter declares: declare a path parameter for {id} and rebuild the module " +
                    "that owns the route, or correct what wrote a.json",
            ),
        )
    }

    @Test
    fun `a route with multiple undeclared path variables should report each once and name the server fragment`() {
        val server = Manifest(
            contexts = listOf(
                ContextManifest(
                    name = "shop",
                    routes = listOf(
                        ServiceRouteManifest(
                            "summaryOfDay",
                            RouteManifest("GET", "/shop/times/{day}/{hour}/{day}"),
                        ),
                    ),
                ),
            ),
        )
        assertThrows<ManifestConflictException> {
            ManifestMerger.merge(
                listOf(
                    ManifestFragment("shop-domain.json", Manifests.fragment()),
                    ManifestFragment("shop-server.json", server),
                ),
            )
        }.conflicts.assert().isEqualTo(
            listOf(
                "service route shop.summaryOfDay (shop-server.json) names the path variable {day} in " +
                    "GET /shop/times/{day}/{hour}/{day}, which no path parameter declares: declare a path " +
                    "parameter for {day} and rebuild the module that owns the route, or correct what wrote " +
                    "shop-server.json",
                "service route shop.summaryOfDay (shop-server.json) names the path variable {hour} in " +
                    "GET /shop/times/{day}/{hour}/{day}, which no path parameter declares: declare a path " +
                    "parameter for {hour} and rebuild the module that owns the route, or correct what wrote " +
                    "shop-server.json",
            ),
        )
    }

    @Test
    fun `a constrained regex segment and nested quantifiers should extract the variable name`() {
        mergePath(
            "/shop/entries/{kind:[a-z]+}/{year:[0-9]{4}}",
            RouteParameterManifest("kind", Location.PATH, string),
            RouteParameterManifest("year", Location.PATH, string),
        ).contexts.single().routes.single().route.path.assert()
            .isEqualTo("/shop/entries/{kind:[a-z]+}/{year:[0-9]{4}}")
    }

    @Test
    fun `an undeclared constrained regex segment should conflict naming only the variable name`() {
        assertThrows<ManifestConflictException> {
            mergePath("/shop/entries/{kind:[a-z]+}")
        }.conflicts.assert().isEqualTo(
            listOf(
                "service route shop.lookup (a.json) names the path variable {kind} in " +
                    "GET /shop/entries/{kind:[a-z]+}, which no path parameter declares: declare a path " +
                    "parameter for {kind} and rebuild the module that owns the route, or correct what wrote a.json",
            ),
        )
    }

    @Test
    fun `a catch-all segment should extract the variable name without the leading star`() {
        mergePath(
            "/shop/entries/list/{*rest}",
            RouteParameterManifest("rest", Location.PATH, string),
        ).contexts.single().routes.single().route.path.assert()
            .isEqualTo("/shop/entries/list/{*rest}")
    }

    @Test
    fun `an undeclared catch-all segment should conflict naming only the variable name`() {
        assertThrows<ManifestConflictException> {
            mergePath("/shop/entries/list/{*rest}")
        }.conflicts.assert().isEqualTo(
            listOf(
                "service route shop.lookup (a.json) names the path variable {rest} in " +
                    "GET /shop/entries/list/{*rest}, which no path parameter declares: declare a path " +
                    "parameter for {rest} and rebuild the module that owns the route, or correct what wrote a.json",
            ),
        )
    }

    @Test
    fun `a segment mixing a literal and a variable or stray braces should resolve variables cleanly`() {
        mergePath(
            "/shop/entries/by-{kind}/a}b/{}/{*}/{:[a-z]+}",
            RouteParameterManifest("kind", Location.PATH, string),
        ).contexts.single().routes.single().parameters.map { it.name }.assert().containsExactly("kind")
    }

    @Test
    fun `a declared PATH parameter not named by a static path should conflict`() {
        assertThrows<ManifestConflictException> {
            mergePath("/shop/entries", RouteParameterManifest("id", Location.PATH, string))
        }.conflicts.assert().isEqualTo(
            listOf(
                "service route shop.lookup (a.json) lists the path parameter {id}, which the path " +
                    "GET /shop/entries does not name: remove the path parameter for {id} or add {id} to the path " +
                    "and rebuild the module that owns the route, or correct what wrote a.json",
            ),
        )
    }

    @Test
    fun `a route with both an undeclared path variable and an unnamed PATH parameter should report both`() {
        assertThrows<ManifestConflictException> {
            mergePath(
                "/shop/entries/{kind}",
                RouteParameterManifest("id", Location.PATH, string),
                RouteParameterManifest("limit", Location.QUERY, string, required = false),
            )
        }.conflicts.assert().isEqualTo(
            listOf(
                "service route shop.lookup (a.json) names the path variable {kind} in GET /shop/entries/{kind}, " +
                    "which no path parameter declares: declare a path parameter for {kind} and rebuild the module " +
                    "that owns the route, or correct what wrote a.json",
                "service route shop.lookup (a.json) lists the path parameter {id}, which the path " +
                    "GET /shop/entries/{kind} does not name: remove the path parameter for {id} or add {id} to the " +
                    "path and rebuild the module that owns the route, or correct what wrote a.json",
            ),
        )
    }

    @Test
    fun `a QUERY parameter on a static path should merge without conflict`() {
        val query = RouteParameterManifest("limit", Location.QUERY, string, required = false)
        mergePath("/shop/entries", query).contexts.single().routes.single().parameters.assert().containsExactly(query)
    }
}
