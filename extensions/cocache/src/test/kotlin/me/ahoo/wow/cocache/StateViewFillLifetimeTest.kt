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

package me.ahoo.wow.cocache

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.runBlocking
import me.ahoo.cocache.api.CacheClock
import me.ahoo.cocache.api.spi.CoherenceBackend
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.clock.ManualClock
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.spring.boot.CoCacheAutoConfiguration
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.read.QueryApi
import me.ahoo.wow.api.read.Snapshot
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.cocache.api.StateKey
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import tools.jackson.databind.node.ObjectNode
import java.time.Duration

/**
 * What a reader itself fills lives for ten seconds at most (#10448), with CoCache's starter, whose settings may ask for
 * more: the owner of these states writes none of its commits into the cache, and nothing tells the reader so. What the
 * owner writes lives for the lifetime the owner passes, whatever the cache's settings say.
 */
class StateViewFillLifetimeTest {
    private val clock = ManualClock()
    private val snapshots = mockk<TenantSnapshotQueries<ObjectNode>>()
    private val key = StateKey("t", "o-1")

    private val runner = ApplicationContextRunner()
        .withClassLoader(ContractClassLoader(javaClass.classLoader, ORDER_VIEWS))
        .withConfiguration(
            AutoConfigurations.of(CoCacheAutoConfiguration::class.java, WowCoCacheAutoConfiguration::class.java),
        )
        .withBean(CacheClock::class.java, { clock })
        .withBean(QueryApi::class.java, { observedQueryApiOf(snapshots) })
        .withPropertyValues("cocache.backend=memory")

    private val settings = mapOf(
        "none" to emptyArray<String>(),
        "longer" to LONGER.map { (key, value) -> "cocache.caches.[wow.shop.order].$key=$value" }.toTypedArray(),
        "global" to LONGER.map { (key, value) -> "cocache.defaults.cache.$key=$value" }.toTypedArray(),
    )

    /** The owner's log holds [state] now; null when the aggregate was never created. */
    private fun ownerHolds(state: Snapshot<ObjectNode>?) {
        coEvery { snapshots.state("o-1") } returns state
        every { snapshots.list(any()) } answers { listOfNotNull(state).asFlow() }
    }

    private fun stateAt(name: String): Snapshot<ObjectNode>? = when (name) {
        "absent" -> null
        "deleted" -> stateOf("o-1", 1, "gone", deleted = true)
        "first" -> stateOf("o-1", 1, "first")
        else -> stateOf("o-1", 2, "second")
    }

    private suspend fun StateViewCaches.read(how: String): String? = when (how) {
        "get" -> of<OrderView>().get(key)
        else -> of<OrderView>().getAll(listOf(key))[key]
    }?.item

    @ParameterizedTest
    @CsvSource(
        "first, none, get",
        "first, longer, get",
        "first, global, get",
        "first, longer, getAll",
        "deleted, none, get",
        "deleted, longer, get",
        "deleted, longer, getAll",
        "absent, none, get",
        "absent, longer, get",
        "absent, longer, getAll",
    )
    fun `a commit its owner does not write is read within ten seconds, whatever lifetime is set`(
        first: String,
        set: String,
        how: String,
    ) {
        runner.withPropertyValues(*settings.getValue(set)).run { context ->
            context.startupFailure.assert().isNull()
            val reader = context.getBean(StateViewCaches::class.java)
            val backend = context.getBean(CoherenceBackend::class.java) as InMemoryBackend
            runtimeOn(backend).use { other ->
                val otherReader = StateViewCaches(CoCacheFactory(other)) { observedQueryApiOf(snapshots) }
                runBlocking {
                    val before = "first".takeIf { first == "first" }
                    ownerHolds(stateAt(first))
                    reader.read(how).assert().isEqualTo(before)
                    ownerHolds(stateAt("second"))
                    clock.advance(Duration.ofMillis(9_999))
                    // Still the fill, in the shared cache and in the reader's copy; the other reader copies it now.
                    reader.read(how).assert().isEqualTo(before)
                    otherReader.read(how).assert().isEqualTo(before)
                    clock.advance(Duration.ofMillis(1))
                    otherReader.read(how).assert().isEqualTo("second")
                    reader.read(how).assert().isEqualTo("second")
                }
            }
        }
    }

    @ParameterizedTest
    @CsvSource("none", "longer")
    fun `what the owner writes lives for an hour unless it says otherwise, not for the cache's own lifetime`(
        set: String,
    ) {
        runner.withPropertyValues(*settings.getValue(set)).run { context ->
            val caches = context.getBean(StateViewCaches::class.java)
            val writer = caches.writerOf(OrderView::class.java)
            val deleted = StateKey("t", "o-2")
            runBlocking {
                ownerHolds(stateAt("second"))
                coEvery { snapshots.state("o-2") } returns null
                writer.write(key, OrderView("written"), 1).assert().isTrue()
                writer.delete(deleted, 5).assert().isTrue()
                clock.advance(Duration.ofMinutes(59))
                caches.read("get").assert().isEqualTo("written")
                caches.of<OrderView>().get(deleted).assert().isNull()
                writer.write(deleted, OrderView("older"), 4).assert().isFalse()
                coVerify(exactly = 0) { snapshots.state(any<String>()) }
                clock.advance(Duration.ofMinutes(1))
                caches.read("get").assert().isEqualTo("second")
            }
        }
    }

    @Test
    fun `settings that are cut down are named in one line, shorter ones hold and say nothing`() {
        warnings {
            runner.withPropertyValues(*settings.getValue("longer")).run { context ->
                context.startupFailure.assert().isNull()
            }
        }.single().assert().contains("wow.shop.order", "PT10S", "wow.cocache.ttl")
            .contains("ttl=PT30M", "absent-ttl=PT20M", "tombstone-ttl=PT40M", "ttl-jitter=PT2M", "refresh-window=PT3M")
        warnings {
            runner.withPropertyValues(
                "cocache.caches.[wow.shop.order].ttl=6s",
                "cocache.caches.[wow.shop.order].absent-ttl=2s",
                "cocache.caches.[wow.shop.order].refresh-window=1s",
            ).run { context ->
                context.startupFailure.assert().isNull()
                val reader = context.getBean(StateViewCaches::class.java)
                runBlocking {
                    ownerHolds(null)
                    reader.read("get").assert().isNull()
                    ownerHolds(stateAt("first"))
                    clock.advance(Duration.ofSeconds(2))
                    reader.read("get").assert().isEqualTo("first")
                    ownerHolds(stateAt("second"))
                    clock.advance(Duration.ofSeconds(6))
                    reader.read("get").assert().isEqualTo("second")
                }
            }
        }.assert().isEmpty()
    }

    private fun warnings(run: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger(StateViewCaches::class.java.name) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            run()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
    }

    private companion object {
        /** Settings of a cache that ask for longer than a fill may live. */
        val LONGER = mapOf(
            "ttl" to "30m",
            "absent-ttl" to "20m",
            "tombstone-ttl" to "40m",
            "ttl-jitter" to "2m",
            "refresh-window" to "3m",
        )
    }
}
