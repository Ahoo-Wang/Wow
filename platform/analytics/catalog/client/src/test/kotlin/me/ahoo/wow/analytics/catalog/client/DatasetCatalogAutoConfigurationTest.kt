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

@file:OptIn(WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/** The module subscribes a node only where the application turns it on, and reports its health beside the node's. */
class DatasetCatalogAutoConfigurationTest {
    private val details = arrayOf<Pair<String, Any>>(
        "management.endpoint.health.show-components" to "always",
        "management.endpoint.health.show-details" to "always",
    )

    @Test
    fun `the subscription's health should be the Actuator component wowDatasetCatalog, beside the node's`() {
        startHost(
            "wow.query.dataset.catalog.enabled" to "true",
            "wow.query.dataset.catalog.endpoint" to "http://127.0.0.1:1",
            *details,
        ).use { host ->
            val components = health(host, "/actuator/health")["components"]
            components["wowDatasetCatalog"]["details"]["degraded"].asString().assert()
                .isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
            components["wow"]["components"].propertyNames().assert().doesNotContain("datasetCatalog")
        }
    }

    @Test
    fun `a node should subscribe nothing unless the subscription is turned on`() {
        startHost(*details).use { host ->
            host.context.getBeanNamesForType(DatasetCatalogSubscriber::class.java).assert().isEmpty()
            health(host, "/actuator/health")["components"].propertyNames().assert()
                .doesNotContain("wowDatasetCatalog")
        }
    }

    private fun health(host: Host, path: String): JsonNode {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${host.publicPort}$path")).build()
        return HttpClient.newHttpClient().use { client ->
            WowJson.mapper.readTree(client.send(request, HttpResponse.BodyHandlers.ofString()).body())
        }
    }
}
