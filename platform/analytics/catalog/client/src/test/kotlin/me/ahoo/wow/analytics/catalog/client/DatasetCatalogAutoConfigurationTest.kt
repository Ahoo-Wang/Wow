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

@file:OptIn(InternalWowApi::class, WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path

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
            sources = listOf(CatalogTestApp::class.java, MemoryDatasets::class.java),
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

    @Test
    fun `enabling the subscription without a local dataset backend should refuse the start`() {
        refusal().assertNoDatasetBackend()
    }

    @Test
    fun `enabling the subscription with the node's queries off should refuse the start, backend or not`() {
        refusal("wow.query.enabled" to "false").assertQueryPlaneOff()
        refusal(
            "wow.query.enabled" to "false",
            sources = listOf(CatalogTestApp::class.java, MemoryDatasets::class.java),
        ).assertQueryPlaneOff()
    }

    @Test
    fun `host auto-configuration should wire subscriber and refuse invalid settings`(
        @TempDir tempDir: Path,
    ) {
        val failure = assertThrows<Exception> {
            startHost("wow.query.dataset.catalog.enabled" to "true").close()
        }
        generateSequence<Throwable>(failure) { it.cause }
            .filterIsInstance<WowConfigurationException>().first()
            .key.assert().isEqualTo("wow.query.dataset.catalog.endpoint")

        val badPoll = assertThrows<Exception> {
            startHost(
                "wow.query.dataset.catalog.enabled" to "true",
                "wow.query.dataset.catalog.endpoint" to "http://127.0.0.1:1",
                "wow.query.dataset.catalog.poll-interval" to "0s",
            ).close()
        }
        generateSequence<Throwable>(badPoll) { it.cause }
            .filterIsInstance<WowConfigurationException>().first()
            .key.assert().isEqualTo("wow.query.dataset.catalog.poll-interval")

        val badTimeout = assertThrows<Exception> {
            startHost(
                "wow.query.dataset.catalog.enabled" to "true",
                "wow.query.dataset.catalog.endpoint" to "http://127.0.0.1:1",
                "wow.query.dataset.catalog.request-timeout" to "-1s",
            ).close()
        }
        generateSequence<Throwable>(badTimeout) { it.cause }
            .filterIsInstance<WowConfigurationException>().first()
            .key.assert().isEqualTo("wow.query.dataset.catalog.request-timeout")

        val removedSse = assertThrows<Exception> {
            startHost("wow.query.dataset.catalog.sse.enabled" to "true").close()
        }
        generateSequence<Throwable>(removedSse) { it.cause }
            .filterIsInstance<WowConfigurationException>().first()
            .key.assert().isEqualTo("wow.query.dataset.catalog.sse.enabled")

        val lkgPath = tempDir.resolve("host-lkg.json")
        startHost(
            "wow.query.dataset.catalog.enabled" to "true",
            "wow.query.dataset.catalog.endpoint" to "http://127.0.0.1:1",
            "wow.query.dataset.catalog.app" to "bank-service",
            "wow.query.dataset.catalog.contexts[0]" to "bank",
            "wow.query.dataset.catalog.tags[0]" to "finance",
            "wow.query.dataset.catalog.channel" to "canary",
            "wow.query.dataset.catalog.poll-interval" to "10s",
            "wow.query.dataset.catalog.reconcile-interval" to "1m",
            "wow.query.dataset.catalog.request-timeout" to "200ms",
            "wow.query.dataset.catalog.lkg-path" to lkgPath.toString(),
            "wow.query.dataset.precedence" to "catalog-first",
            sources = listOf(CatalogTestApp::class.java, MemoryDatasets::class.java),
        ).use { host ->
            val subscriber = host.context.getBean(DatasetCatalogSubscriber::class.java)
            val health = host.context.getBean(NodeHealth::class.java)
            subscriber.isRunning.assert().isTrue()
            subscriber.degraded.assert().isEqualTo(DatasetCatalogSubscriber.DEGRADED_CATALOG_UNREACHABLE)
            // Stopping the subscriber cancels only its own job and leaves the node healthy.
            subscriber.stop()
            subscriber.isRunning.assert().isFalse()
            health.liveness().status.assert().isEqualTo(HealthStatus.UP)
        }
    }

    /** The configuration a subscribing node with [properties], made of [sources], refuses to start for. */
    private fun refusal(
        vararg properties: Pair<String, Any>,
        sources: List<Class<*>> = listOf(CatalogTestApp::class.java),
    ): WowConfigurationException {
        val failure = assertThrows<Exception> {
            startHost(
                "wow.query.dataset.catalog.enabled" to "true",
                "wow.query.dataset.catalog.endpoint" to "http://127.0.0.1:1",
                *properties,
                sources = sources,
            ).close()
        }
        return generateSequence<Throwable>(failure) { it.cause?.takeIf { cause -> cause !== it } }
            .filterIsInstance<WowConfigurationException>()
            .first()
    }

    private fun WowConfigurationException.assertNoDatasetBackend() {
        key.assert().isEqualTo("wow.query.dataset.catalog.enabled")
        value.assert().isEqualTo("true")
        reason.assert().contains("no dataset backend is active")
        fix.assert().contains("wow.clickhouse.dataset.enabled").contains("wow.peers.<context>.datasets")
    }

    private fun WowConfigurationException.assertQueryPlaneOff() {
        key.assert().isEqualTo("wow.query.dataset.catalog.enabled")
        value.assert().isEqualTo("true")
        reason.assert().contains("query plane (wow.query.enabled) is off")
        fix.assert().contains("wow.query.enabled")
            .doesNotContain("wow.clickhouse.dataset.enabled")
            .doesNotContain("wow.peers.<context>.datasets")
    }

    private fun health(host: Host, path: String): JsonNode {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${host.publicPort}$path")).build()
        return HttpClient.newHttpClient().use { client ->
            WowJson.mapper.readTree(client.send(request, HttpResponse.BodyHandlers.ofString()).body())
        }
    }
}
