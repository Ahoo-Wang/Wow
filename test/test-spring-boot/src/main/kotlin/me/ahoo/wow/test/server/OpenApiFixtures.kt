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

package me.ahoo.wow.test.server

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.openapi.ManifestOpenApi
import me.ahoo.wow.openapi.OpenApiOptions
import me.ahoo.wow.runtime.manifest.ManifestLoader
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode

/**
 * Loads the service's assembled [Manifest] from [classLoader] in-process and renders its OpenAPI 3.1 document as a
 * plain JSON-compatible map, without starting Spring or running Gradle OpenAPI tasks.
 */
fun serviceOpenApi(
    serviceName: String = "test-service",
    serviceVersion: String = "0.0.0",
    options: OpenApiOptions = OpenApiOptions.of(),
    classLoader: ClassLoader = defaultServerTestClassLoader(),
): Map<String, Any?> {
    val manifest = ManifestLoader(classLoader).load(ServiceInfo(serviceName, serviceVersion))
    return ManifestOpenApi.write(manifest, options)
}

/**
 * Loads the service's assembled [Manifest] from [classLoader] in-process and renders its OpenAPI 3.1 document as a
 * Jackson [JsonNode] for path, operation, and schema contract assertions.
 */
fun serviceOpenApiTree(
    serviceName: String = "test-service",
    serviceVersion: String = "0.0.0",
    options: OpenApiOptions = OpenApiOptions.of(),
    classLoader: ClassLoader = defaultServerTestClassLoader(),
): JsonNode = WowJson.mapper.valueToTree(serviceOpenApi(serviceName, serviceVersion, options, classLoader))

/** Renders [manifest]'s OpenAPI 3.1 document as a Jackson [JsonNode]. */
fun openApiTreeOf(
    manifest: Manifest,
    options: OpenApiOptions = OpenApiOptions.of(),
): JsonNode = WowJson.mapper.valueToTree(ManifestOpenApi.write(manifest, options))

private fun defaultServerTestClassLoader(): ClassLoader =
    Thread.currentThread().contextClassLoader ?: ManifestLoader::class.java.classLoader
