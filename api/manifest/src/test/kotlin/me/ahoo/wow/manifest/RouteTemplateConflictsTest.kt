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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Two routes whose templates differ only in their variables' names match the same requests (#6284, #9424): the edge
 * would mount both and serve every request with the first, so they conflict as two routes of one path do, whether the
 * variable is plain (`{id}`), regex-constrained (`{kind:[a-z]+}`, `{year:[0-9]{4}}`), or catch-all (`{*rest}`).
 */
class RouteTemplateConflictsTest {
    private fun route(name: String, path: String, method: String = "GET") =
        ServiceRouteManifest(
            name,
            RouteManifest(method, path),
            parameters = pathVariables(path).map { variable ->
                RouteParameterManifest(variable, RouteParameterManifest.Location.PATH, mapOf("type" to "string"))
            },
        )

    private fun pathVariables(path: String): List<String> {
        val names = linkedSetOf<String>()
        for (segment in path.split('/')) {
            var depth = 0
            var start = -1
            for (index in segment.indices) {
                when (segment[index]) {
                    '{' -> {
                        if (depth == 0) start = index + 1
                        depth++
                    }
                    '}' -> if (depth > 0 && --depth == 0) {
                        val name = segment.substring(start, index).removePrefix("*").substringBefore(':')
                        if (name.isNotEmpty()) names += name
                    }
                }
            }
        }
        return names.toList()
    }

    /** The domain's fragment, with [routes] as its context's service routes. */
    private fun domain(vararg routes: ServiceRouteManifest): ManifestFragment = Manifests.fragment().let { fragment ->
        val context = fragment.contexts.single().copyWith(routes = routes.toList())
        ManifestFragment("domain.json", fragment.copyWith(contexts = listOf(context)))
    }

    private fun conflicts(vararg fragments: ManifestFragment): List<String> =
        assertThrows<ManifestConflictException> { ManifestMerger.merge(fragments.toList()) }.conflicts

    @Test
    fun `routes of one fragment whose variables alone differ should conflict, naming both templates`() {
        conflicts(domain(route("byId", "/shop/lookup/{id}"), route("byKey", "/shop/lookup/{key}"))).assert()
            .containsExactly(
                "routes GET /shop/lookup/{id} and GET /shop/lookup/{key} match the same requests: declared by " +
                    "service route shop.byId (domain.json) as /shop/lookup/{id} and " +
                    "service route shop.byKey (domain.json) as /shop/lookup/{key}",
            )
    }

    @Test
    fun `routes of two fragments whose variables alone differ should conflict`() {
        val context = ContextManifest(name = "shop", routes = listOf(route("byKey", "/shop/lookup/{key}")))
        val server = ManifestFragment("server.json", Manifest(contexts = listOf(context)))
        conflicts(domain(route("byId", "/shop/lookup/{id}")), server).single().assert()
            .contains("service route shop.byKey (domain.json and server.json) as /shop/lookup/{key}")
    }

    @Test
    fun `a service route matching a command's route under other variable names should conflict`() {
        val command = Manifests.fragment().contexts.single().aggregates.single().commands.first().routes.first()
        val renamed = command.path.replace("{id}", "{cartId}")
        conflicts(domain(route("shadow", renamed, method = command.method))).filter { "match the same requests" in it }
            .assert().hasSize(1)
    }

    @Test
    fun `the same template twice should still conflict as before`() {
        conflicts(domain(route("byId", "/shop/lookup/{id}"), route("byKey", "/shop/lookup/{id}"))).assert()
            .containsExactly(
                "route GET /shop/lookup/{id} is declared by service route shop.byId (domain.json) and " +
                    "service route shop.byKey (domain.json)",
            )
    }

    @Test
    fun `other methods, other literal segments and a literal beside a variable should not conflict`() {
        val merged = ManifestMerger.merge(
            listOf(
                domain(
                    route("byId", "/shop/lookup/{id}"),
                    route("putById", "/shop/lookup/{key}", method = "POST"),
                    route("other", "/shop/other/{key}"),
                    route("latest", "/shop/lookup/latest"),
                    route("deeper", "/shop/lookup/{key}/notes"),
                ),
            ),
        )
        merged.contexts.single().routes.map { it.name }.assert()
            .containsExactlyInAnyOrder("byId", "putById", "other", "latest", "deeper")
    }

    @Test
    fun `constrained variables of one constraint named apart should conflict, including nested quantifiers`() {
        conflicts(
            domain(route("byKind", "/shop/entries/{kind:[a-z]+}"), route("byType", "/shop/entries/{type:[a-z]+}")),
        ).assert().containsExactly(
            "routes GET /shop/entries/{kind:[a-z]+} and GET /shop/entries/{type:[a-z]+} match the same requests: " +
                "declared by service route shop.byKind (domain.json) as /shop/entries/{kind:[a-z]+} and " +
                "service route shop.byType (domain.json) as /shop/entries/{type:[a-z]+}",
        )
        conflicts(
            domain(route("byYear", "/shop/entries/{year:[0-9]{4}}"), route("byYr", "/shop/entries/{yr:[0-9]{4}}")),
        ).assert().containsExactly(
            "routes GET /shop/entries/{year:[0-9]{4}} and GET /shop/entries/{yr:[0-9]{4}} match the same requests: " +
                "declared by service route shop.byYear (domain.json) as /shop/entries/{year:[0-9]{4}} and " +
                "service route shop.byYr (domain.json) as /shop/entries/{yr:[0-9]{4}}",
        )
    }

    @Test
    fun `constrained variables of different constraints or a plain variable beside a constrained one should merge`() {
        val merged = ManifestMerger.merge(
            listOf(
                domain(
                    route("byKind", "/shop/entries/{kind:[a-z]+}"),
                    route("byNumber", "/shop/entries/{n:[0-9]+}"),
                    route("byYear", "/shop/entries/{year:[0-9]{4}}"),
                    route("byPlain", "/shop/entries/{id}"),
                    route("byCatchAll", "/shop/entries/{*rest}"),
                ),
            ),
        )
        merged.contexts.single().routes.map { it.name }.assert()
            .containsExactlyInAnyOrder("byKind", "byNumber", "byYear", "byPlain", "byCatchAll")
    }

    @Test
    fun `two catch-all variables named apart should conflict`() {
        conflicts(
            domain(route("rest", "/shop/entries/{*rest}"), route("tail", "/shop/entries/{*tail}")),
        ).assert().containsExactly(
            "routes GET /shop/entries/{*rest} and GET /shop/entries/{*tail} match the same requests: declared by " +
                "service route shop.rest (domain.json) as /shop/entries/{*rest} and " +
                "service route shop.tail (domain.json) as /shop/entries/{*tail}",
        )
    }

    @Test
    fun `mixed literal and variable segments named apart should conflict while stray or unclosed braces stay distinct`() {
        conflicts(
            domain(
                route("byKind", "/shop/entries/by-{kind:[a-z]+}"),
                route("byType", "/shop/entries/by-{type:[a-z]+}"),
            ),
        ).single().assert().contains("match the same requests")
        val merged = ManifestMerger.merge(
            listOf(
                domain(
                    route("strayClose", "/shop/entries/{a}b}c"),
                    route("unclosed", "/shop/entries/x{unclosed"),
                ),
            ),
        )
        merged.contexts.single().routes.map { it.name }.assert()
            .containsExactlyInAnyOrder("strayClose", "unclosed")
    }
}
