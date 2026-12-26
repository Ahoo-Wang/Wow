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

@file:OptIn(InternalWowApi::class)

package me.ahoo.wow.spring.boot.query

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.query.dataset.CatalogDatasetPublications
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import me.ahoo.wow.spring.boot.startHost
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Worker-liveness, fatal-propagation, and start idempotency tests for [HostDatasetCatalogSubscriber]. */
class HostDatasetCatalogLifecycleTest {
    @Test
    fun `a non-Exception failure in a catalog poll round marks node liveness DOWN naming the loop`(): Unit =
        runBlocking {
            startHost().use { host ->
                val health = host.context.getBean(NodeHealth::class.java)
                val firstSync = AtomicBoolean(true)
                val subscriber = HostDatasetCatalogSubscriber(
                    QueryDatasets(),
                    HostDatasetCatalogOptions(endpoint = "http://catalog", pollInterval = Duration.ofMillis(10)),
                    launch = host.node::launchWorker,
                    client = CatalogFeedClient {
                        if (firstSync.compareAndSet(true, false)) {
                            CatalogFeedReading.Read(CatalogDatasetPublications.Feed(cursor = 1L))
                        } else {
                            throw AssertionError("catalog poll bug")
                        }
                    },
                )
                subscriber.start()
                try {
                    val deadline = System.currentTimeMillis() + 5_000L
                    while (health.liveness().status == HealthStatus.UP && System.currentTimeMillis() < deadline) {
                        delay(10)
                    }
                    val liveness = health.liveness()
                    liveness.status.assert().isEqualTo(HealthStatus.DOWN)
                    @Suppress("UNCHECKED_CAST")
                    val ended = liveness.details["ended"] as Map<String, Any?>
                    ended["loop"].assert().isEqualTo(HostDatasetCatalogSubscriber.WORKER)
                    ended["error"].assert().isEqualTo(AssertionError::class.java.name)
                } finally {
                    subscriber.stop()
                }
            }
        }

    @Test
    fun `calling start twice is idempotent and does not leak a second catalog polling worker`() {
        val launches = AtomicInteger(0)
        val subscriber = HostDatasetCatalogSubscriber(
            QueryDatasets(),
            HostDatasetCatalogOptions(endpoint = "http://catalog", pollInterval = Duration.ofSeconds(30)),
            launch = { name, round ->
                launches.incrementAndGet()
                testCatalogLaunch(name, round)
            },
            client = CatalogFeedClient { CatalogFeedReading.Read(CatalogDatasetPublications.Feed(cursor = 1L)) },
        )
        subscriber.start()
        subscriber.start()
        try {
            launches.get().assert().isEqualTo(1)
        } finally {
            subscriber.stop()
        }
    }

    @Test
    fun `wrapped fatal JVM error escapes catalog initialSync and background poll to mark liveness DOWN`(): Unit =
        runBlocking {
            val failingInitial = HostDatasetCatalogSubscriber(
                QueryDatasets(),
                HostDatasetCatalogOptions(endpoint = "http://catalog"),
                launch = testCatalogLaunch,
                client = CatalogFeedClient { throw IOException("wrapped", OutOfMemoryError("catalog-init-oom")) },
            )
            assertThrows<OutOfMemoryError> { failingInitial.initialSync() }
                .message.assert().isEqualTo("catalog-init-oom")

            startHost().use { host ->
                val health = host.context.getBean(NodeHealth::class.java)
                val firstSync = AtomicBoolean(true)
                val subscriber = HostDatasetCatalogSubscriber(
                    QueryDatasets(),
                    HostDatasetCatalogOptions(endpoint = "http://catalog", pollInterval = Duration.ofMillis(10)),
                    launch = host.node::launchWorker,
                    client = CatalogFeedClient {
                        if (firstSync.compareAndSet(true, false)) {
                            CatalogFeedReading.Read(CatalogDatasetPublications.Feed(cursor = 1L))
                        } else {
                            throw IOException("wrapped", OutOfMemoryError("catalog-poll-oom"))
                        }
                    },
                )
                subscriber.start()
                try {
                    val deadline = System.currentTimeMillis() + 5_000L
                    while (health.liveness().status == HealthStatus.UP && System.currentTimeMillis() < deadline) {
                        delay(10)
                    }
                    health.liveness().status.assert().isEqualTo(HealthStatus.DOWN)
                } finally {
                    subscriber.stop()
                }
            }
        }
}
