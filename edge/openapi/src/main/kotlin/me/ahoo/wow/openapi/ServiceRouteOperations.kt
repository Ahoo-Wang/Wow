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

import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.openapi.Json.obj
import me.ahoo.wow.openapi.OperationParts.POST
import me.ahoo.wow.openapi.OperationParts.json
import me.ahoo.wow.openapi.WowHttpContract as Http

/** The operation of a service route: its parameters, body, answer and refusals. */
internal class ServiceRouteOperations(
    private val schemas: SchemaComponents,
    private val errors: ErrorResponses,
    private val options: OpenApiOptions,
) {
    /** The operation of [context]'s service [route]. */
    fun of(context: ContextManifest, route: ServiceRouteManifest): Map<String, Any?> {
        val parameters = route.parameters.map { parameter ->
            obj(
                "name" to parameter.name,
                "in" to WireNames.of(parameter.location),
                "required" to parameter.required,
                "schema" to schemas.inlineInput(parameter.schema),
            )
        }
        // Its answers alone may carry Wow-Freshness, optional: a refusal has none.
        val headers = OpenApiParameters.routeFreshness()
        val noBody = obj("204" to obj("description" to "The route answers no body.", "headers" to headers))
        val post = route.route.method == POST
        val answer = route.response?.let { response ->
            obj(
                "200" to obj(
                    "description" to "The route's answer.",
                    "headers" to headers,
                    "content" to json(schemas.inline(response)),
                ),
            ) + if (route.responseOptional) noBody else emptyMap()
        } ?: noBody
        return obj(
            "tags" to listOf(context.name),
            "summary" to route.name,
            "description" to route.description,
            "operationId" to "${context.name}.${route.name}",
            "deprecated" to route.deprecated.takeIf { it },
            // The scope it acts in and the request id of its call, by any of the host's request id headers, which its
            // handler reads.
            "parameters" to parameters + listOf(Http.SCOPE_HEADER, Http.REQUEST_ID_HEADER).map(OpenApiParameters::ref) +
                OpenApiParameters.host(options, facts = false).map { it.asParameter() },
            "requestBody" to (route.request?.let(schemas::inlineInput) ?: WowSchemas.NO_BODY.takeIf { post })
                ?.let { obj("required" to true, "content" to json(it)) },
            "responses" to answer +
                errors.ofRoute(context.name, route.name, route.errors, route.request != null, typed = post),
            Json.ROUTE to obj("name" to route.name, "errors" to route.errors.ifEmpty { null }),
        )
    }
}
