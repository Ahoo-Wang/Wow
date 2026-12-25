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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.RouteParameterManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.INTEGER
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.STRING
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.def
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.schema
import me.ahoo.wow.manifest.tools.compat.compareServiceRoute
import org.junit.jupiter.api.Test

/** A service route's changes ([compareServiceRoute]): its request an input, its response an output. */
class ServiceRouteCompatibilityTest {
    private val summary = ServiceRouteManifest(
        name = "summary",
        route = RouteManifest("GET", "/shop/summaries/{day}"),
        parameters = listOf(
            RouteParameterManifest("day", RouteParameterManifest.Location.PATH, mapOf("type" to "string")),
            RouteParameterManifest("limit", RouteParameterManifest.Location.QUERY, INTEGER, required = false),
        ),
        request = Manifest.refSchema("shop.Filter"),
        response = Manifest.arraySchema(Manifest.refSchema("shop.Summary")),
        errors = listOf("shop.summary.closed"),
    )

    private val routeBaseline = BASELINE.context { it.copyWith(routes = listOf(summary)) }
        .def("shop.Filter", schema("status" to STRING))
        .def("shop.Summary", schema("total" to INTEGER, required = listOf("total")))

    private fun routeChanges(current: Manifest) =
        ManifestCompatibility.compare(routeBaseline, current).changes.map { it.toString() }

    private fun route(change: (ServiceRouteManifest) -> ServiceRouteManifest) =
        routeBaseline.context { it.copyWith(routes = it.routes.map(change)) }

    @Test
    fun `a service route's changes should be classified, its request an input and its response an output`() {
        routeChanges(routeBaseline.context { it.copyWith(routes = emptyList()) }).assert()
            .containsExactly("BREAKING contexts[shop].routes[summary]: service route removed")
        routeChanges(route { it.copyWith(route = RouteManifest("GET", "/shop/days/{day}")) }).assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].route: route changed from GET /shop/summaries/{day} to " +
                "GET /shop/days/{day}",
        )
        routeChanges(
            route { it.copyWith(parameters = it.parameters.map { p -> p.copyWith(required = true) }) }
        ).assert()
            .containsExactly("BREAKING contexts[shop].routes[summary].parameters[query:limit]: parameter made required")
        routeChanges(
            route {
                it.copyWith(
                    parameters = it.parameters +
                        RouteParameterManifest("page", RouteParameterManifest.Location.QUERY, INTEGER, required = true),
                )
            },
        ).assert().contains("BREAKING contexts[shop].routes[summary].parameters[query:page]: required parameter added")
        // The request may accept more; the response may not produce more.
        routeChanges(routeBaseline.def("shop.Filter", schema("status" to STRING, "since" to STRING))).assert()
            .containsExactly("ADDITIVE contexts[shop].routes[summary].request.since: optional field added")
        routeChanges(routeBaseline.def("shop.Summary", schema("total" to INTEGER))).assert()
            .containsExactly("BREAKING contexts[shop].routes[summary].response[].total: field made optional")
        routeChanges(route { it.copyWith(response = null) }).assert()
            .containsExactly("BREAKING contexts[shop].routes[summary].response: body removed")
        val deprecated = route { it.copyWith(deprecated = true) }
        routeChanges(deprecated).assert()
            .containsExactly("ADDITIVE contexts[shop].routes[summary].deprecated: route deprecated")
        ManifestCompatibility.compare(deprecated, routeBaseline).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE contexts[shop].routes[summary].deprecated: route no longer deprecated")
    }

    @Test
    fun `a path variable and a query parameter of one name should each be compared with its own`() {
        val lookup = summary.copyWith(
            route = RouteManifest("GET", "/shop/summaries/{day}"),
            parameters = listOf(
                RouteParameterManifest("day", RouteParameterManifest.Location.PATH, STRING),
                RouteParameterManifest("day", RouteParameterManifest.Location.QUERY, STRING, required = false),
            ),
        )
        val baseline = routeBaseline.context { it.copyWith(routes = listOf(lookup)) }
        ManifestCompatibility.compare(baseline, baseline).changes.assert().isEmpty()
        val required = baseline.context {
            it.copyWith(
                routes = listOf(
                    lookup.copyWith(parameters = lookup.parameters.map { p -> p.copyWith(required = true) })
                )
            )
        }
        ManifestCompatibility.compare(baseline, required).changes.map { it.toString() }.assert()
            .containsExactly("BREAKING contexts[shop].routes[summary].parameters[query:day]: parameter made required")
        val withoutQuery = baseline.context {
            it.copyWith(routes = listOf(lookup.copyWith(parameters = lookup.parameters.take(1))))
        }
        ManifestCompatibility.compare(baseline, withoutQuery).changes.map { it.toString() }.assert()
            .containsExactly("BREAKING contexts[shop].routes[summary].parameters[query:day]: parameter removed")
        ManifestCompatibility.compare(withoutQuery, baseline).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE contexts[shop].routes[summary].parameters[query:day]: parameter added")
    }

    @Test
    fun `a path variable renamed at its position should break, since a caller fills it by its name`() {
        val renamed = route {
            it.copyWith(
                route = RouteManifest("GET", "/shop/summaries/{date}"),
                parameters = it.parameters.map { p -> if (p.name == "day") p.copyWith(name = "date") else p },
            )
        }
        routeChanges(renamed).assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].parameters[path:day]: path variable {day} renamed to {date} in " +
                "GET /shop/summaries/{date}: a caller fills it by its name, as the OpenAPI document names it",
        )
        ManifestCompatibility.compare(renamed, routeBaseline).changes.map { it.toString() }.assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].parameters[path:date]: path variable {date} renamed to {day} in " +
                "GET /shop/summaries/{day}: a caller fills it by its name, as the OpenAPI document names it",
        )
        // Renamed and retyped: matched by its position, both are reported.
        val retyped = route {
            it.copyWith(
                route = RouteManifest("GET", "/shop/summaries/{date}"),
                parameters = it.parameters.map { p ->
                    if (p.name == "day") p.copyWith(name = "date", schema = INTEGER) else p
                },
            )
        }
        routeChanges(retyped).assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].parameters[path:day]: type narrowed from [string] to [integer]",
            "BREAKING contexts[shop].routes[summary].parameters[path:day]: path variable {day} renamed to {date} in " +
                "GET /shop/summaries/{date}: a caller fills it by its name, as the OpenAPI document names it",
        )
    }

    @Test
    fun `a parameter's schema should be compared as an input, widened additive and narrowed breaking`() {
        val long = mapOf("type" to "integer", "format" to "int64")
        val int = mapOf("type" to "integer", "format" to "int32")
        val status = mapOf("type" to "string", "enum" to listOf("OPEN", "CLOSED"))
        val more = mapOf("type" to "string", "enum" to listOf("OPEN", "CLOSED", "ARCHIVED"))
        fun typed(day: Map<String, Any?>, limit: Map<String, Any?>) = route {
            it.copyWith(
                parameters = listOf(it.parameters[0].copyWith(schema = day), it.parameters[1].copyWith(schema = limit)),
            )
        }
        val parameters = "contexts[shop].routes[summary].parameters"
        // A query parameter: a number widened and an enum case added accept what callers sent, and more.
        ManifestCompatibility.compare(typed(status, int), typed(more, long)).changes.map { it.toString() }.assert()
            .containsExactly(
                "ADDITIVE $parameters[path:day]: enum value ARCHIVED added",
                "ADDITIVE $parameters[query:limit]: range changed from int32 (an Int) to int64 (a Long)",
            )
        // Narrowed, the parameter refuses what callers sent.
        ManifestCompatibility.compare(typed(more, long), typed(status, int)).changes.map { it.toString() }.assert()
            .containsExactly(
                "BREAKING $parameters[path:day]: enum value ARCHIVED removed",
                "BREAKING $parameters[query:limit]: range changed from int64 (a Long) to int32 (an Int): an Int cannot hold " +
                    "every Long",
            )
    }

    @Test
    fun `a parameter's schema that refers to a definition should be compared through it`() {
        val status = mapOf("type" to "string", "enum" to listOf("OPEN", "CLOSED"))
        val more = mapOf("type" to "string", "enum" to listOf("OPEN", "CLOSED", "ARCHIVED"))
        val byRef = route {
            it.copyWith(parameters = listOf(it.parameters[0].copyWith(schema = Manifest.refSchema("shop.Status"))))
        }
        // The reference is written the same on both sides; the enum it names lost a case, which callers sent.
        ManifestCompatibility.compare(byRef.def("shop.Status", more), byRef.def("shop.Status", status)).changes
            .map { it.toString() }.assert()
            .containsExactly(
                "BREAKING contexts[shop].routes[summary].parameters[path:day]: enum value ARCHIVED removed",
            )
        ManifestCompatibility.compare(byRef.def("shop.Status", status), byRef.def("shop.Status", more)).changes
            .map { it.toString() }.assert()
            .containsExactly("ADDITIVE contexts[shop].routes[summary].parameters[path:day]: enum value ARCHIVED added")
    }

    @Test
    fun `path variables that trade places should break, compared by position and not by name`() {
        fun between(first: String, second: String, day: Map<String, Any?>) = summary.copyWith(
            route = RouteManifest("GET", "/shop/stores/{$first}/days/{$second}"),
            parameters = listOf(
                RouteParameterManifest("store", RouteParameterManifest.Location.PATH, STRING),
                RouteParameterManifest("day", RouteParameterManifest.Location.PATH, day),
            ),
        )
        fun traded(day: Map<String, Any?>) = ManifestCompatibility.compare(
            routeBaseline.context { it.copyWith(routes = listOf(between("store", "day", day))) },
            routeBaseline.context { it.copyWith(routes = listOf(between("day", "store", day))) },
        ).changes.map { it.toString() }
        val parameters = "contexts[shop].routes[summary].parameters"
        val moved = "the variables moved, and a caller fills the path by position"
        // Of one type, nothing else tells them apart: a caller's store is read as its day.
        traded(STRING).assert().containsExactly(
            "BREAKING $parameters[path:store]: its position in the path now takes {day}: $moved",
            "BREAKING $parameters[path:day]: its position in the path now takes {store}: $moved",
        )
        // The first variable was a string and is an integer.
        traded(INTEGER).assert().containsExactly(
            "BREAKING $parameters[path:store]: type narrowed from [string] to [integer]",
            "BREAKING $parameters[path:store]: its position in the path now takes {day}: $moved",
            "BREAKING $parameters[path:day]: type narrowed from [integer] to [string]",
            "BREAKING $parameters[path:day]: its position in the path now takes {store}: $moved",
        )
        // A name that moves beside a new one is no rename either.
        val shifted = routeBaseline.context {
            it.copyWith(
                routes = listOf(
                    between("store", "day", STRING).copyWith(
                        route = RouteManifest("GET", "/shop/stores/{region}/days/{store}"),
                        parameters = listOf(
                            RouteParameterManifest("region", RouteParameterManifest.Location.PATH, STRING),
                            RouteParameterManifest("store", RouteParameterManifest.Location.PATH, STRING),
                        ),
                    ),
                ),
            )
        }
        ManifestCompatibility.compare(
            routeBaseline.context { it.copyWith(routes = listOf(between("store", "day", STRING))) },
            shifted,
        ).changes.map { it.toString() }.assert().containsExactly(
            "BREAKING $parameters[path:store]: its position in the path now takes {region}: $moved",
            "BREAKING $parameters[path:day]: its position in the path now takes {store}: $moved",
        )
    }

    @Test
    fun `a path variable added or removed should change the route, and a query parameter stays matched by name`() {
        val longer = route {
            it.copyWith(
                route = RouteManifest("GET", "/shop/summaries/{day}/{hour}"),
                parameters = it.parameters +
                    RouteParameterManifest("hour", RouteParameterManifest.Location.PATH, INTEGER),
            )
        }
        routeChanges(longer).assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].route: route changed from GET /shop/summaries/{day} to " +
                "GET /shop/summaries/{day}/{hour}",
            "ADDITIVE contexts[shop].routes[summary].parameters[path:hour]: parameter added",
            "BREAKING contexts[shop].routes[summary].parameters[path:hour]: required parameter added",
        )
        ManifestCompatibility.compare(longer, routeBaseline).changes.map { it.toString() }.assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].route: route changed from GET /shop/summaries/{day}/{hour} to " +
                "GET /shop/summaries/{day}",
            "BREAKING contexts[shop].routes[summary].parameters[path:hour]: parameter removed",
        )
        // A query parameter is named on the wire: renamed, it is one removed and one added.
        val renamedQuery = route {
            it.copyWith(parameters = it.parameters.map { p -> if (p.name == "limit") p.copyWith(name = "size") else p })
        }
        routeChanges(renamedQuery).assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].parameters[query:limit]: parameter removed",
            "ADDITIVE contexts[shop].routes[summary].parameters[query:size]: parameter added",
        )
        // A literal segment is the route: changed beside a renamed variable, both break.
        routeChanges(
            route {
                it.copyWith(
                    route = RouteManifest("GET", "/shop/days/{date}"),
                    parameters = it.parameters.map { p -> if (p.name == "day") p.copyWith(name = "date") else p },
                )
            },
        ).assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].route: route changed from GET /shop/summaries/{day} to " +
                "GET /shop/days/{date}",
            "BREAKING contexts[shop].routes[summary].parameters[path:day]: path variable {day} renamed to {date} in " +
                "GET /shop/days/{date}: a caller fills it by its name, as the OpenAPI document names it",
        )
    }

    @Test
    fun `a route's number narrowed should break its request, widened its response`() {
        val long = mapOf("type" to "integer", "format" to "int64")
        val int = mapOf("type" to "integer", "format" to "int32")
        val baseline = routeBaseline.def("shop.Filter", schema("amount" to long))
            .def("shop.Summary", schema("total" to int, required = listOf("total")))
        ManifestCompatibility.compare(baseline, baseline.def("shop.Filter", schema("amount" to int))).changes
            .map { it.toString() }.assert()
            .containsExactly(
                "BREAKING contexts[shop].routes[summary].request.amount: range changed from int64 (a Long) to int32 " +
                    "(an Int): an Int cannot hold every Long"
            )
        ManifestCompatibility.compare(
            baseline,
            baseline.def("shop.Summary", schema("total" to long, required = listOf("total"))),
        ).changes.map { it.toString() }.assert()
            .containsExactly(
                "BREAKING contexts[shop].routes[summary].response[].total: range changed from int32 (an Int) to int64 " +
                    "(a Long): an Int cannot hold every Long"
            )
    }

    @Test
    fun `a response made optional should break its readers, made required should not`() {
        val optional = route { it.copyWith(responseOptional = true) }
        routeChanges(optional).assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].response: response made optional: the route may answer 204 No Content",
        )
        ManifestCompatibility.compare(optional, routeBaseline).changes.map { it.toString() }.assert().containsExactly(
            "ADDITIVE contexts[shop].routes[summary].response: response made required: the route always answers its body",
        )
        ManifestCompatibility.compare(optional, optional).changes.assert().isEmpty()
    }

    @Test
    fun `a service route's parameters, bodies and refusal codes should be classified`() {
        routeChanges(
            route {
                it.copyWith(
                    parameters = listOf(
                        RouteParameterManifest(
                            "day",
                            RouteParameterManifest.Location.QUERY,
                            mapOf("type" to "string"),
                            true
                        ),
                    ),
                )
            },
        ).assert().containsExactlyInAnyOrder(
            "BREAKING contexts[shop].routes[summary].parameters[path:day]: parameter removed",
            "ADDITIVE contexts[shop].routes[summary].parameters[query:day]: parameter added",
            "BREAKING contexts[shop].routes[summary].parameters[query:day]: required parameter added",
            "BREAKING contexts[shop].routes[summary].parameters[query:limit]: parameter removed",
        )
        routeChanges(
            route {
                it.copyWith(
                    parameters = it.parameters.map { p -> p.copyWith(schema = mapOf("type" to "string")) }
                )
            }
        )
            .assert().contains(
                "BREAKING contexts[shop].routes[summary].parameters[query:limit]: type narrowed from [integer] to " +
                    "[string]",
            )
        routeChanges(route { it.copyWith(request = null) }).assert()
            .containsExactly("BREAKING contexts[shop].routes[summary].request: body removed")
        routeChanges(route { it.copyWith(errors = it.errors + "shop.summary.late") }).assert()
            .containsExactly("ADDITIVE contexts[shop].routes[summary].errors: refusal code shop.summary.late added")
        routeChanges(
            routeBaseline.context { it.copyWith(routes = it.routes + it.routes.single().copyWith(name = "today")) }
        )
            .assert().containsExactly("ADDITIVE contexts[shop].routes[today]: service route added")
        routeChanges(route { it.copyWith(errors = emptyList()) }).assert().containsExactly(
            "ADDITIVE contexts[shop].routes[summary].errors: refusal code shop.summary.closed no longer listed",
        )
    }

    @Test
    fun `a baseline listing a route parameter twice should report each change of it once`() {
        val duplicateLimit = RouteParameterManifest("limit", RouteParameterManifest.Location.QUERY, INTEGER, false)
        val duplicatedBaseline = route { it.copyWith(parameters = it.parameters + duplicateLimit) }
        // Still readable and unchanged when current lists it once with the same shape (#9138).
        ManifestCompatibility.compare(duplicatedBaseline, routeBaseline).changes.assert().isEmpty()
        // Schema change on the duplicated parameter is reported once, not twice.
        val narrowed = route {
            it.copyWith(
                parameters = it.parameters.map { parameter ->
                    if (parameter.name == "limit") parameter.copyWith(schema = STRING) else parameter
                },
            )
        }
        ManifestCompatibility.compare(duplicatedBaseline, narrowed).changes.map { it.toString() }.assert()
            .containsExactly(
                "BREAKING contexts[shop].routes[summary].parameters[query:limit]: type narrowed from [integer] to " +
                    "[string]",
            )
        // Removal of the duplicated parameter is reported once, not twice.
        val removed = route { it.copyWith(parameters = it.parameters.filterNot { p -> p.name == "limit" }) }
        ManifestCompatibility.compare(duplicatedBaseline, removed).changes.map { it.toString() }.assert()
            .containsExactly("BREAKING contexts[shop].routes[summary].parameters[query:limit]: parameter removed")
    }

    @Test
    fun `regex-constrained and catch-all routes should detect narrowed constraints and match variables by position`() {
        fun constrained(path: String, vararg names: String) = routeBaseline.context {
            it.copyWith(
                routes = listOf(
                    summary.copyWith(
                        route = RouteManifest("GET", path),
                        parameters = names.map { name ->
                            RouteParameterManifest(name, RouteParameterManifest.Location.PATH, STRING)
                        },
                    ),
                ),
            )
        }
        // Narrowing a plain variable to a regex constraint or changing the regex constraint breaks the route.
        ManifestCompatibility.compare(
            constrained("/shop/entries/{kind}", "kind"),
            constrained("/shop/entries/{kind:[a-z]+}", "kind"),
        ).changes.map { it.toString() }.assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].route: route changed from GET /shop/entries/{kind} to " +
                "GET /shop/entries/{kind:[a-z]+}",
        )
        ManifestCompatibility.compare(
            constrained("/shop/entries/{year:[0-9]{4}}", "year"),
            constrained("/shop/entries/{year:[0-9]{2}}", "year"),
        ).changes.map { it.toString() }.assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].route: route changed from GET /shop/entries/{year:[0-9]{4}} to " +
                "GET /shop/entries/{year:[0-9]{2}}",
        )
        // Changing between catch-all and single-segment breaks the route.
        ManifestCompatibility.compare(
            constrained("/shop/files/{*rest}", "rest"),
            constrained("/shop/files/{rest}", "rest"),
        ).changes.map { it.toString() }.assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].route: route changed from GET /shop/files/{*rest} to " +
                "GET /shop/files/{rest}",
        )
        // Renaming a constrained or catch-all variable with the same match form reports a rename at its position.
        ManifestCompatibility.compare(
            constrained("/shop/entries/{kind:[a-z]+}", "kind"),
            constrained("/shop/entries/{type:[a-z]+}", "type"),
        ).changes.map { it.toString() }.assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].parameters[path:kind]: path variable {kind} renamed to {type} " +
                "in GET /shop/entries/{type:[a-z]+}: a caller fills it by its name, as the OpenAPI document names it",
        )
        ManifestCompatibility.compare(
            constrained("/shop/files/{*rest}", "rest"),
            constrained("/shop/files/{*tail}", "tail"),
        ).changes.map { it.toString() }.assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].parameters[path:rest]: path variable {rest} renamed to {tail} " +
                "in GET /shop/files/{*tail}: a caller fills it by its name, as the OpenAPI document names it",
        )
        // Swapping constrained variables reports positional move rather than remove+add.
        val moved = "the variables moved, and a caller fills the path by position"
        ManifestCompatibility.compare(
            constrained("/shop/entries/{kind:[a-z]+}/{year:[0-9]{4}}", "kind", "year"),
            constrained("/shop/entries/{year:[a-z]+}/{kind:[0-9]{4}}", "year", "kind"),
        ).changes.map { it.toString() }.assert().containsExactly(
            "BREAKING contexts[shop].routes[summary].parameters[path:kind]: its position in the path now takes " +
                "{year}: $moved",
            "BREAKING contexts[shop].routes[summary].parameters[path:year]: its position in the path now takes " +
                "{kind}: $moved",
        )
    }
}
