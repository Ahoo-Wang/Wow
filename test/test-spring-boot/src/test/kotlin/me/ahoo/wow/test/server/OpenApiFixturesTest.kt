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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.openapi.OpenApiOptions
import me.ahoo.wow.runtime.manifest.ManifestLoader
import org.junit.jupiter.api.Test

/** In-process rendered OpenAPI document fixtures in `wow-test-spring-boot` (#9721). */
class OpenApiFixturesTest {
    @Test
    fun `serviceOpenApi and serviceOpenApiTree render the classpath service Manifest without starting Spring`() {
        val options = OpenApiOptions.of(servers = listOf("https://api.example.com"))
        val document = serviceOpenApi(
            serviceName = "teller-service",
            serviceVersion = "2.0.0",
            options = options,
        )
        document["openapi"].assert().isEqualTo("3.1.0")

        val tree = serviceOpenApiTree(
            serviceName = "teller-service",
            serviceVersion = "2.0.0",
            options = options,
        )
        tree["openapi"].asString().assert().isEqualTo("3.1.0")
        tree["info"]["title"].asString().assert().isEqualTo("teller-service")
        tree["info"]["version"].asString().assert().isEqualTo("2.0.0")
        tree["servers"][0]["url"].asString().assert().isEqualTo("https://api.example.com")
        tree["paths"]["/teller/till/{id}/open-till"]["post"].assert().isNotNull()
        tree["components"]["schemas"].assert().isNotNull()
    }

    @Test
    fun `serviceOpenApi and serviceOpenApiTree apply default service metadata and fallback ClassLoader`() {
        val defaultDoc = serviceOpenApi()
        defaultDoc["openapi"].assert().isEqualTo("3.1.0")
        @Suppress("UNCHECKED_CAST")
        val info = defaultDoc["info"] as Map<String, Any?>
        info["title"].assert().isEqualTo("test-service")
        info["version"].assert().isEqualTo("0.0.0")

        val defaultTree = serviceOpenApiTree()
        defaultTree["info"]["title"].asString().assert().isEqualTo("test-service")
        defaultTree["info"]["version"].asString().assert().isEqualTo("0.0.0")
        defaultTree["paths"]["/teller/till/{id}/open-till"].assert().isNotNull()

        val thread = Thread.currentThread()
        val original = thread.contextClassLoader
        try {
            thread.contextClassLoader = null
            serviceOpenApiTree()["openapi"].asString().assert().isEqualTo("3.1.0")
        } finally {
            thread.contextClassLoader = original
        }
    }

    @Test
    fun `openApiTreeOf renders an assembled Manifest as a JsonNode`() {
        val manifest = ManifestLoader().load(ServiceInfo("teller-service", "1.0.0"))
        val tree = openApiTreeOf(manifest)
        tree["openapi"].asString().assert().isEqualTo("3.1.0")
        tree["paths"]["/teller/till/{id}/open-till"].assert().isNotNull()
    }
}
