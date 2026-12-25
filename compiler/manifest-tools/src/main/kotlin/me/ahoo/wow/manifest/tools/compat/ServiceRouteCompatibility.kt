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

package me.ahoo.wow.manifest.tools.compat

import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.RouteParameterManifest
import me.ahoo.wow.manifest.RouteTemplate
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.tools.Changes
import me.ahoo.wow.manifest.tools.SchemaDirection

// The comparison of a service route ([ServiceRouteManifest]) with its baseline, as [ManifestCompatibility] states it.

internal fun Changes.compareServiceRoute(path: String, baseline: ServiceRouteManifest, current: ServiceRouteManifest) {
    if (unnamed(baseline.route) != unnamed(current.route)) {
        breaking("$path.route", "route changed from ${route(baseline.route)} to ${route(current.route)}")
    }
    compareParameters("$path.parameters", baseline, current)
    compareBody("$path.request", baseline.request, current.request, SchemaDirection.INPUT)
    compareBody("$path.response", baseline.response, current.response, SchemaDirection.OUTPUT)
    // Whether the answer may be absent is an output's fact: a reader that expects a body gets none.
    if (baseline.responseOptional != current.responseOptional) {
        if (current.responseOptional) {
            breaking("$path.response", "response made optional: the route may answer 204 No Content")
        } else {
            additive("$path.response", "response made required: the route always answers its body")
        }
    }
    (baseline.errors - current.errors.toSet()).forEach { additive("$path.errors", "refusal code $it no longer listed") }
    (current.errors - baseline.errors.toSet()).forEach { additive("$path.errors", "refusal code $it added") }
    if (baseline.deprecated != current.deprecated) {
        additive("$path.deprecated", if (current.deprecated) "route deprecated" else "route no longer deprecated")
    }
}

/**
 * The parameters of a route: a path variable is matched by its position in the path, so that variables that trade
 * places are told from a rename; any other parameter by where it is read from and its name ([parameter]). One removed
 * or made required breaks, and so does a required one added. Its schema is an input, as the route's request is: one
 * that accepts more is additive, one that accepts less breaks. A variable renamed at its position breaks: a caller
 * that fills the path by name (`ServiceRoutes.call` of `@ahoo-wang/wow-client`) and the OpenAPI document's path
 * parameter use its name. A position that takes a variable the other path names elsewhere is reported as moved: a
 * caller's path, filled by position, means another thing.
 */
private fun Changes.compareParameters(path: String, baseline: ServiceRouteManifest, current: ServiceRouteManifest) {
    val oldVariables = variables(baseline.route)
    val newVariables = variables(current.route)
    val oldKey = identity(oldVariables)
    val newKey = identity(newVariables)
    val currentByKey = current.parameters.associateBy(newKey)
    val matched = mutableSetOf<String>()
    baseline.parameters.distinctBy(oldKey).forEach { old ->
        val entry = "$path[${parameter(old)}]"
        val new = currentByKey[oldKey(old)]
        if (new == null) {
            breaking(entry, "parameter removed")
            return@forEach
        }
        matched += newKey(new)
        if (new.required && !old.required) breaking(entry, "parameter made required")
        list += schemas.compareInline(entry, old.schema, new.schema, SchemaDirection.INPUT)
        when {
            old.name == new.name -> Unit
            new.name in oldVariables || old.name in newVariables -> breaking(
                entry,
                "its position in the path now takes {${new.name}}: the variables moved, and a caller fills the path " +
                    "by position",
            )

            else -> breaking(
                entry,
                "path variable {${old.name}} renamed to {${new.name}} in ${route(current.route)}: a caller fills it " +
                    "by its name, as the OpenAPI document names it",
            )
        }
    }
    val added = current.parameters.filter { newKey(it) !in matched }
    added.forEach { additive("$path[${parameter(it)}]", "parameter added") }
    added.filter { it.required }.forEach { breaking("$path[${parameter(it)}]", "required parameter added") }
}

/**
 * What matches a parameter with the other side's, given its route's path [variables]: a path variable's position in
 * the path (`path:#0`), any other parameter's [parameter]. A path parameter the path does not name is matched as the
 * others are.
 */
private fun identity(variables: List<String>): (RouteParameterManifest) -> String = { parameter ->
    val position = if (parameter.location == RouteParameterManifest.Location.PATH) {
        variables.indexOf(parameter.name)
    } else {
        -1
    }
    if (position < 0) parameter(parameter) else "${WireNames.of(parameter.location)}:#$position"
}

/** The names of the variables of [route]'s path, in the order the path holds them. */
private fun variables(route: RouteManifest): List<String> = RouteTemplate(route.path).variables

/**
 * [route] with its path variables left unnamed while preserving regex constraints and catch-all form
 * (`GET /shop/summaries/{}`, `GET /shop/entries/{:[a-z]+}`, `GET /shop/entries/{*}`): what a caller's request is
 * matched by.
 */
private fun unnamed(route: RouteManifest): String = "${route.method} ${RouteTemplate(route.path).matchForm}"

/**
 * A parameter as a change names it: where it is read from and its name, `query:limit`. A path variable and a query
 * parameter may share a name; a parameter moved from one to the other is one removed and another added.
 */
private fun parameter(parameter: RouteParameterManifest): String =
    "${WireNames.of(parameter.location)}:${parameter.name}"

private fun Changes.compareBody(
    path: String,
    baseline: Map<String, Any?>?,
    current: Map<String, Any?>?,
    direction: SchemaDirection,
) {
    when {
        baseline != null && current != null -> list += schemas.compareInline(path, baseline, current, direction)
        baseline != current -> breaking(path, if (current == null) "body removed" else "body added")
    }
}
