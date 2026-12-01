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

package me.ahoo.wow.api.annotation

/**
 * A service route: an HTTP route of the module's bounded context whose handler is this function, not
 * a command or a query. The model processor lists it in the context's Manifest (`routes`), with its parameters and
 * the schemas of its request and response, and generates its binding; the edge mounts it from the Manifest and admits
 * its caller as it admits a query's, so it is a route of the service's contract like any other.
 *
 * The function is a `suspend` member of a class the host provides (a bean). Its parameters bind by kind:
 * - a parameter named as a variable of [path] (`{id}`) binds that path segment: a `String`, an `Int`, a `Long`, a
 *   `Double`, a `Boolean` or an enum;
 * - a [RouteQuery] parameter binds the query parameter of its name: nullable when it is optional;
 * - a `me.ahoo.wow.api.route.RouteCall` parameter is the call: the authenticated caller, the tenant and scope the call
 *   acts in (the `Wow-Scope` target the caller may name, else its own), and the commands and queries it runs there;
 * - the one other parameter, on a `POST`, `PUT` or `PATCH`, is the request body, which takes a JSON `null` when it is
 *   nullable.
 *
 * No parameter has a default value, which the binding cannot take: it passes every parameter. An optional query
 * parameter or body is nullable instead, and the function takes its default.
 *
 * The return type is the response, written as JSON; `Unit` answers `204 No Content`, and so does a nullable return
 * type when the function returns `null`, which the Manifest marks `responseOptional`. A body and a response are a
 * class of their own, or a `List`, a `Set` or a `Collection` of one; a map, a scalar, a bare `JsonNode` or a stream
 * (a `Flow`, a `Publisher`) fails the compilation. A Jackson `ObjectNode` (`tools.jackson.databind`; a Jackson 2 tree
 * fails the compilation), a JSON object of any shape, is for a route that relays a body it does not own, such as
 * another service's command: a route of your own takes a class, so its contract is typed. A handler refuses a call by
 * throwing a `me.ahoo.wow.api.route.RouteRefusal` with one of its [errors].
 *
 * @param method the HTTP method.
 * @param path the path below the context, `system-views/{id}`: its variables in braces, no reserved segment, and in a
 *   context with aggregates or schedule jobs a literal first segment, none of `{`, `*` and `?`, since the routes of
 *   the aggregates and the jobs, which the edge mounts first, may answer a request that fills a pattern there with one
 *   of their names.
 * @param name the route's name in the Manifest, its identity for compatibility and its generated client's method;
 *   the function's name when empty.
 * @param errors the codes the route refuses with, each a full code (`context.code`) of an `@ErrorCode` of the
 *   module; the service's merged Manifest refuses one its context does not declare. A code the handler throws that
 *   is not listed is still answered, and logged once.
 */
@Target(AnnotationTarget.FUNCTION)
@MustBeDocumented
annotation class ServiceRoute(
    val method: RouteMethod,
    val path: String,
    val name: String = "",
    val errors: Array<String> = [],
)

/**
 * The HTTP method of a [ServiceRoute].
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class RouteMethod {
    GET,
    POST,
    PUT,
    PATCH,
    DELETE,
    ;

    /** Whether a route of this method takes a request body. */
    val hasBody: Boolean
        get() = this == POST || this == PUT || this == PATCH
}

/**
 * A parameter of a [ServiceRoute] bound to the query parameter of its name, or [name]: optional when the parameter is
 * nullable, required otherwise.
 */
@Target(AnnotationTarget.VALUE_PARAMETER)
@MustBeDocumented
annotation class RouteQuery(val name: String = "")
