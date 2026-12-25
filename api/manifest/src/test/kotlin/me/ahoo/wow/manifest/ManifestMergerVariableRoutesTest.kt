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
 * Where a service route lies (#7523). Always below its own context; and in a context with aggregates or jobs, its
 * first segment below the context is a literal, none of `{`, `*` and `?`: the edge mounts the aggregates' and the
 * jobs' routes first, and a request may fill a pattern there with one of their names, so
 * `DELETE /shop/{kind}/{id}` with `kind = cart` deleted the cart. The rule does not follow the edge's route table, so
 * a route the framework adds later cannot begin to shadow a route that merged.
 */
class ManifestMergerVariableRoutesTest {
    private fun fragment(
        vararg routes: RouteManifest,
        aggregates: Boolean = true,
        jobs: Boolean = false,
    ): ManifestFragment = ManifestFragment(
        "a.json",
        Manifests.fragment().let { fragment ->
            val context = fragment.contexts.single()
            fragment.copyWith(
                contexts = listOf(
                    context.copyWith(
                        aggregates = if (aggregates) context.aggregates + WISHLIST else emptyList(),
                        subscriptions = if (aggregates) context.subscriptions else emptyList(),
                        published = if (aggregates) context.published else emptyList(),
                        commands = if (jobs) SystemCommands.jobs(context.name) else emptyList(),
                        routes = routes.mapIndexed { index, route ->
                            ServiceRouteManifest("r$index", route, parameters = pathParameters(route.path))
                        },
                    ),
                ),
            )
        },
    )

    private fun conflicts(vararg fragments: ManifestFragment): List<String> =
        assertThrows<ManifestConflictException> { ManifestMerger.merge(fragments.toList()) }.conflicts

    private fun pattern(source: String, route: String, first: String, takes: String, rest: String) =
        "service route shop.r0 ($source) begins, below its context, with the pattern $first, which a request may fill " +
            "with $takes, whose routes may answer first: $route. Begin it with a literal segment of its own, such as " +
            "/shop/<literal>/$rest"

    @Test
    fun `a first segment below the context holding a pattern should be refused, naming what it may take`() {
        listOf("{kind}/{id}", "{*rest}", "{kind:[a-z]+}/x", "c{rest}", "*/x", "x?").forEach { rest ->
            val first = rest.substringBefore('/')
            conflicts(fragment(RouteManifest("DELETE", "/shop/$rest"))).assert().containsExactly(
                pattern("a.json", "DELETE /shop/$rest", first, "cart or wishlist", rest),
            )
        }
        // With jobs, the job aggregate's segment too; of any method and length.
        conflicts(fragment(RouteManifest("GET", "/shop/{kind}"), jobs = true)).assert().containsExactly(
            pattern("a.json", "GET /shop/{kind}", "{kind}", "cart or wishlist or schedule", "{kind}"),
        )
        conflicts(fragment(RouteManifest("POST", "/shop/{kind}/x"), aggregates = false, jobs = true)).assert()
            .containsExactly(pattern("a.json", "POST /shop/{kind}/x", "{kind}", "schedule", "{kind}/x"))
    }

    @Test
    fun `a route declared by a server fragment of its own should be refused the same`() {
        // The production layout: the aggregates in the domain module's fragment, the route in the server's.
        val server = ManifestFragment(
            "server.json",
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "shop",
                        routes = listOf(
                            ServiceRouteManifest(
                                "r0",
                                RouteManifest("DELETE", "/shop/{kind}/{id}"),
                                parameters = pathParameters("/shop/{kind}/{id}"),
                            ),
                        ),
                    ),
                ),
            ),
        )
        conflicts(fragment(), server).assert().containsExactly(
            pattern("a.json and server.json", "DELETE /shop/{kind}/{id}", "{kind}", "cart or wishlist", "{kind}/{id}"),
        )
    }

    @Test
    fun `a route with two problems should be told of both`() {
        conflicts(fragment(RouteManifest("GET", "/shop/{kind}/{id}/state"))).assert().containsExactly(
            "service route shop.r0 (a.json) takes a segment an aggregate, the jobs or the framework reserves: " +
                "GET /shop/{kind}/{id}/state",
            pattern("a.json", "GET /shop/{kind}/{id}/state", "{kind}", "cart or wishlist", "{kind}/{id}/state"),
        )
    }

    @Test
    fun `a route outside its own context should be refused, with aggregates or without`() {
        listOf(true, false).forEach { aggregates ->
            // The context itself, with a slash or without, is not below it either: a route has a segment there.
            conflicts(
                fragment(
                    RouteManifest("GET", "/other/x"),
                    RouteManifest("GET", "/shop"),
                    RouteManifest("GET", "/shop/"),
                    aggregates = aggregates,
                ),
            ).assert().containsExactly(
                "service route shop.r0 (a.json) does not lie below its context, /shop/…: GET /other/x",
                "service route shop.r1 (a.json) does not lie below its context, /shop/…: GET /shop",
                "service route shop.r2 (a.json) does not lie below its context, /shop/…: GET /shop/",
            )
        }
    }

    @Test
    fun `a pattern after the first segment, or first in a context with no aggregate and no job, should merge`() {
        ManifestMerger.merge(listOf(fragment(RouteManifest("DELETE", "/shop/reports/{id}")))).contexts.single()
            .routes.map { it.route.path }.assert().containsExactly("/shop/reports/{id}")
        // Service route with a non-id path variable stays accepted (control).
        ManifestMerger.merge(listOf(fragment(RouteManifest("GET", "/shop/categories/{categoryId}/listings"))))
            .contexts.single().routes.map { it.route.path }
            .assert().containsExactly("/shop/categories/{categoryId}/listings")
        // Nothing of the context is mounted below it first: no aggregate, no job.
        ManifestMerger.merge(listOf(fragment(RouteManifest("DELETE", "/shop/{kind}/{id}"), aggregates = false)))
            .contexts.single().routes.map { it.route.path }.assert().containsExactly("/shop/{kind}/{id}")
    }

    @Test
    fun `command routes whose path variables are not none or {id} alone should be refused`() {
        val badRoutes = listOf(
            "AddItem" to "/shop/cart/{cartId}/add-item",
            "UpdateItem" to "/shop/cart/{id}/{itemId}/update-item",
            "DuplicateId" to "/shop/cart/{id}/{id}/dup",
            "RegexId" to "/shop/cart/{id:[a-z]+}/regex",
            "WildcardId" to "/shop/cart/{*id}/wild",
            "PrefixedId" to "/shop/cart/pre-{id}/pref",
        )
        val aggregateBad = ManifestFragment(
            "a.json",
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "shop",
                        aggregates = listOf(
                            AggregateManifest(
                                "cart",
                                state = StateManifest(Manifest.schemaRef("sample.CartState")),
                                commands = badRoutes.map { (name, path) ->
                                    CommandManifest(
                                        name,
                                        schema = Manifest.schemaRef("sample.$name"),
                                        routes = listOf(RouteManifest("POST", path)),
                                    )
                                },
                            ),
                        ),
                        commands = listOf(
                            CommandManifest(
                                "wow.schedule.EnableJob",
                                schema = Manifest.schemaRef("wow.schedule.EnableJob"),
                                routes = listOf(
                                    RouteManifest("POST", "/shop/schedule/{jobId}/wow.schedule.enable-job"),
                                ),
                                system = true,
                            ),
                        ),
                    ),
                ),
            ),
        )
        conflicts(aggregateBad).assert().containsExactly(
            "route POST /shop/schedule/{jobId}/wow.schedule.enable-job of shop.wow.schedule.EnableJob (a.json) " +
                "uses path variable {jobId}: a command route takes no path variable or {id} alone",
            "route POST /shop/cart/{cartId}/add-item of shop.cart.AddItem (a.json) " +
                "uses path variable {cartId}: a command route takes no path variable or {id} alone",
            "route POST /shop/cart/{id}/{itemId}/update-item of shop.cart.UpdateItem (a.json) " +
                "uses path variable {id}, {itemId}: a command route takes no path variable or {id} alone",
            "route POST /shop/cart/{id}/{id}/dup of shop.cart.DuplicateId (a.json) " +
                "uses path variable {id}, {id}: a command route takes no path variable or {id} alone",
            "route POST /shop/cart/{id:[a-z]+}/regex of shop.cart.RegexId (a.json) " +
                "uses path variable {id:[a-z]+}: a command route takes no path variable or {id} alone",
            "route POST /shop/cart/{*id}/wild of shop.cart.WildcardId (a.json) " +
                "uses path variable {*id}: a command route takes no path variable or {id} alone",
            "route POST /shop/cart/pre-{id}/pref of shop.cart.PrefixedId (a.json) " +
                "uses path variable pre-{id}: a command route takes no path variable or {id} alone",
        )
    }

    private companion object {
        /** A second aggregate of the shop, so a refusal names every aggregate a pattern may take. */
        val WISHLIST = AggregateManifest("wishlist", state = StateManifest(Manifest.schemaRef("sample.CartState")))

        private val TEMPLATE = Regex("\\{([^/{}]+)}")

        fun pathParameters(path: String): List<RouteParameterManifest> =
            TEMPLATE.findAll(path)
                .map { it.groupValues[1].removePrefix("*").substringBefore(':') }
                .filter { it.isNotEmpty() }
                .distinct()
                .map { name ->
                    RouteParameterManifest(name, RouteParameterManifest.Location.PATH, mapOf("type" to "string"))
                }
                .toList()
    }
}
