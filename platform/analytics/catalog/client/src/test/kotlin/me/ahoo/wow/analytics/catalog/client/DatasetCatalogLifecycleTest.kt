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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.runtime.health.HealthStatus
import me.ahoo.wow.runtime.health.NodeHealth
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.ContinuationInterceptor

/** Worker-liveness, fatal-propagation, and start idempotency tests for [DatasetCatalogSubscriber]. */
class DatasetCatalogLifecycleTest {
    @Test
    fun `a poll round runs on Dispatchers IO and a LinkageError marks node liveness DOWN naming the loop`(): Unit =
        runBlocking {
            startHost().use { host ->
                val health = host.context.getBean(NodeHealth::class.java)
                val firstSync = AtomicBoolean(true)
                val pollDispatcher = AtomicReference<ContinuationInterceptor?>()
                val subscriber = DatasetCatalogSubscriber(
                    QueryDatasets(),
                    DatasetCatalogOptions(endpoint = "http://catalog", pollInterval = Duration.ofMillis(10)),
                    launch = host.node::launchWorker,
                    client = CatalogFeedClient {
                        if (firstSync.compareAndSet(true, false)) {
                            CatalogFeedReading.Read(PublicationFeed(cursor = 1L))
                        } else {
                            pollDispatcher.set(currentCoroutineContext()[ContinuationInterceptor])
                            throw LinkageError("catalog poll linkage")
                        }
                    },
                )
                subscriber.start()
                try {
                    val deadline = System.currentTimeMillis() + 5_000L
                    while (health.liveness().status == HealthStatus.UP && System.currentTimeMillis() < deadline) {
                        delay(10)
                    }
                    pollDispatcher.get().assert().isEqualTo(Dispatchers.IO)
                    val liveness = health.liveness()
                    liveness.status.assert().isEqualTo(HealthStatus.DOWN)
                    @Suppress("UNCHECKED_CAST")
                    val ended = liveness.details["ended"] as Map<String, Any?>
                    ended["loop"].assert().isEqualTo(DatasetCatalogSubscriber.WORKER)
                    ended["error"].assert().isEqualTo(LinkageError::class.java.name)
                } finally {
                    subscriber.stop()
                }
            }
        }

    @Test
    fun `a non-Exception failure in a catalog poll round marks node liveness DOWN naming the loop`(): Unit =
        runBlocking {
            startHost().use { host ->
                val health = host.context.getBean(NodeHealth::class.java)
                val firstSync = AtomicBoolean(true)
                val subscriber = DatasetCatalogSubscriber(
                    QueryDatasets(),
                    DatasetCatalogOptions(endpoint = "http://catalog", pollInterval = Duration.ofMillis(10)),
                    launch = host.node::launchWorker,
                    client = CatalogFeedClient {
                        if (firstSync.compareAndSet(true, false)) {
                            CatalogFeedReading.Read(PublicationFeed(cursor = 1L))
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
                    ended["loop"].assert().isEqualTo(DatasetCatalogSubscriber.WORKER)
                    ended["error"].assert().isEqualTo(AssertionError::class.java.name)
                } finally {
                    subscriber.stop()
                }
            }
        }

    @Test
    fun `calling start twice is idempotent and does not leak a second catalog polling worker`() {
        val launches = AtomicInteger(0)
        val subscriber = DatasetCatalogSubscriber(
            QueryDatasets(),
            DatasetCatalogOptions(endpoint = "http://catalog", pollInterval = Duration.ofSeconds(30)),
            launch = { name, round ->
                launches.incrementAndGet()
                testCatalogLaunch(name, round)
            },
            client = CatalogFeedClient { CatalogFeedReading.Read(PublicationFeed(cursor = 1L)) },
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
    fun `a start while another waits for its first feed leaves one catalog polling worker`() {
        val launches = AtomicInteger(0)
        val fetches = AtomicInteger(0)
        val fetching = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val subscriber = DatasetCatalogSubscriber(
            QueryDatasets(),
            DatasetCatalogOptions(endpoint = "http://catalog", pollInterval = Duration.ofSeconds(30)),
            launch = { name, round ->
                launches.incrementAndGet()
                testCatalogLaunch(name, round)
            },
            client = CatalogFeedClient {
                if (fetches.incrementAndGet() == 1) {
                    fetching.countDown()
                    check(answer.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "The feed was never to be answered." }
                }
                CatalogFeedReading.Read(PublicationFeed(cursor = 1L))
            },
        )
        val first = thread(isDaemon = true) { subscriber.start() }
        try {
            fetching.await(WAIT_SECONDS, TimeUnit.SECONDS).assert().isTrue()
            val second = thread(isDaemon = true) { subscriber.start() }
            // It is in `start` once it waits, for whatever it waits.
            val waiting = setOf(Thread.State.BLOCKED, Thread.State.WAITING, Thread.State.TIMED_WAITING)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
            var state = second.state
            while (state !in waiting && System.nanoTime() < deadline) {
                Thread.sleep(1)
                state = second.state
            }
            (state in waiting).assert().describedAs("$state").isTrue()
            launches.get().assert().isZero()

            answer.countDown()
            listOf(first, second).forEach { it.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS)) }
            listOf(first, second).none { it.isAlive }.assert().isTrue()
            launches.get().assert().isEqualTo(1)
            fetches.get().assert().isEqualTo(1)
            subscriber.isRunning.assert().isTrue()
        } finally {
            answer.countDown()
            subscriber.stop()
        }
        subscriber.isRunning.assert().isFalse()
    }

    @Test
    fun `wrapped fatal JVM error escapes catalog initialSync and background poll to mark liveness DOWN`(): Unit =
        runBlocking {
            val failingInitial = DatasetCatalogSubscriber(
                QueryDatasets(),
                DatasetCatalogOptions(endpoint = "http://catalog"),
                launch = testCatalogLaunch,
                client = CatalogFeedClient { throw IOException("wrapped", OutOfMemoryError("catalog-init-oom")) },
            )
            assertThrows<OutOfMemoryError> { failingInitial.initialSync() }
                .message.assert().isEqualTo("catalog-init-oom")

            startHost().use { host ->
                val health = host.context.getBean(NodeHealth::class.java)
                val firstSync = AtomicBoolean(true)
                val subscriber = DatasetCatalogSubscriber(
                    QueryDatasets(),
                    DatasetCatalogOptions(endpoint = "http://catalog", pollInterval = Duration.ofMillis(10)),
                    launch = host.node::launchWorker,
                    client = CatalogFeedClient {
                        if (firstSync.compareAndSet(true, false)) {
                            CatalogFeedReading.Read(PublicationFeed(cursor = 1L))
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

    @Test
    fun `foreign CancellationException in a catalog poll round retries without marking liveness DOWN`(): Unit =
        runBlocking {
            startHost().use { host ->
                val health = host.context.getBean(NodeHealth::class.java)
                val attempts = AtomicInteger(0)
                val subscriber = DatasetCatalogSubscriber(
                    QueryDatasets(),
                    DatasetCatalogOptions(endpoint = "http://catalog", pollInterval = Duration.ofMillis(10)),
                    launch = host.node::launchWorker,
                    client = CatalogFeedClient {
                        when (attempts.incrementAndGet()) {
                            1 -> CatalogFeedReading.Read(PublicationFeed(cursor = 1L))
                            2 -> throw CancellationException("downstream timeout")
                            else -> CatalogFeedReading.Read(PublicationFeed(cursor = 2L))
                        }
                    },
                )
                subscriber.start()
                try {
                    val deadline = System.currentTimeMillis() + 5_000L
                    while (attempts.get() < 3 && System.currentTimeMillis() < deadline) {
                        delay(10)
                    }
                    attempts.get().assert().isGreaterThanOrEqualTo(3)
                    health.liveness().status.assert().isEqualTo(HealthStatus.UP)
                } finally {
                    subscriber.stop()
                }
            }
        }

    private companion object {
        const val WAIT_SECONDS = 10L
    }
}
