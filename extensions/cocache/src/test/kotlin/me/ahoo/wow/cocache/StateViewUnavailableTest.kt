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
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import me.ahoo.cocache.api.CacheReadException
import me.ahoo.cocache.api.spi.CoherenceBackend
import me.ahoo.cocache.core.CacheLayers
import me.ahoo.cocache.core.CacheRuntime
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.Layered
import me.ahoo.cocache.core.Locks
import me.ahoo.cocache.core.SourceLoadCancelledException
import me.ahoo.cocache.core.SourceLoadRejectedException
import me.ahoo.cocache.core.SourceLoadTimeoutException
import me.ahoo.cocache.core.VersionedCacheSpec
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.cocache.core.policy.CachePolicy
import me.ahoo.cocache.core.policy.LoadPolicy
import me.ahoo.cocache.core.policy.ReadFailureMode
import me.ahoo.cocache.test.HookedBackend
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.read.TenantSnapshotQueries
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.cocache.api.StateViewUnavailableException
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.read.TenantQueryApi
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.slf4j.LoggerFactory
import tools.jackson.databind.DatabindException
import tools.jackson.databind.exc.InvalidFormatException
import tools.jackson.databind.exc.InvalidTypeIdException
import tools.jackson.databind.node.ObjectNode
import java.net.ConnectException
import java.time.Duration

/** A view of `shop.order` that needs a field the owner's state does not have: one that does not decode. */
@StateView("shop.order")
data class StrictOrderView(val item: String, val required: Int)

/** A domain enum without `@JsonEnumDefaultValue`, representing a 10.0 reader facing a 10.1 enum constant. */
enum class ClosedOrderStatus { CREATED, PAID }

@StateView("shop.order")
data class ClosedEnumOrderView(val item: String, val status: ClosedOrderStatus)

/** A polymorphic hierarchy on 10.0 facing an unknown 10.1 subtype. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes(JsonSubTypes.Type(LegacyCard::class, name = "card"))
sealed interface LegacyPayment

data class LegacyCard(val last4: String) : LegacyPayment

@StateView("shop.order")
data class LegacyPaymentOrderView(val item: String, val payment: LegacyPayment)

/**
 * What a read that cannot be served throws: a [StateViewUnavailableException] when the state's source cannot be read
 * now or when a cached payload cannot be decoded as this reader's view (without hammering the owner), and anything
 * else, such as an owner's non-retryable refusal or a defect in the reading code, as it is.
 */
class StateViewUnavailableTest {
    private val backend = InMemoryBackend()
    private val runtime = runtimeOn(backend)
    private val snapshots = mockk<TenantSnapshotQueries<ObjectNode>>()
    private val caches = StateViewCaches(CoCacheFactory(runtime)) { observedQueryApiOf(snapshots) }
    private val key = StateKey("t", "o-1")

    @AfterEach
    fun close() {
        runtime.close()
    }

    private fun readFailure(read: suspend () -> Any?): Throwable? = runCatching { runBlocking { read() } }.exceptionOrNull()

    @Test
    fun `a miss whose owner is unreachable should be unavailable, naming the key`() {
        coEvery { snapshots.state("o-1") } throws ConnectException("Connection refused")
        val failure = readFailure { caches.of<OrderView>().get(key) } as StateViewUnavailableException
        failure.key.assert().isEqualTo(key)
        failure.message.assert().contains("unreachable")
        generateSequence(failure.cause) { it.cause }.any { it is ConnectException }.assert().isTrue()
    }

    @Test
    fun `a cache should say once that it cannot serve, and again only after it served`() {
        coEvery { snapshots.state(any<String>()) } throws ConnectException("Connection refused")
        val cache = caches.of<OrderView>()
        val events = capture {
            readFailure { cache.get(key) }
            readFailure { cache.get(StateKey("t", "o-2")) }
            // The owner's write puts the order in the cache: it serves it, so the next outage says so again.
            runBlocking { caches.writerOf(OrderView::class.java).write(key, OrderView("book"), 1) }
            runBlocking { cache.get(key) }.assert().isEqualTo(OrderView("book"))
            readFailure { cache.get(StateKey("t", "o-3")) }
        }
        events.filter { it.level == Level.WARN }.map { it.formattedMessage }.let { warned ->
            warned.size.assert().isEqualTo(2)
            warned.forEach { it.assert().startsWith("The cache wow.") }
        }
        events.filter { it.level == Level.DEBUG }.map { it.formattedMessage }.single().assert().contains("o-2")
    }

    enum class Tier { GOLD }

    /** A view whose tier an owner of a later release writes with a constant this reader does not know. */
    @StateView("shop.order")
    data class TieredOrderView(val item: String, val tier: Tier)

    @Test
    fun `a cached value a reader cannot decode is quoted in neither its failure's message nor a line`() {
        val secret = "VIP-4111"
        val state = WowJson.mapper.readTree("""{"item":"book","tier":"$secret"}""")
        runBlocking { caches.writerOf(OrderView::class.java).writeRaw(key, state, 1) }.assert().isTrue()
        runtimeOn(backend).use { other ->
            val tiered = StateViewCaches(CoCacheFactory(other)) { queryApiOf(snapshots) }.of<TieredOrderView>()
            val failures = ArrayList<StateViewUnavailableException>()
            val events = captured {
                repeat(2) { failures += readFailure { tiered.get(key) } as StateViewUnavailableException }
            }.filter { it.throwableProxy != null }
            failures.forEach { failure ->
                failure.message.assert().contains("InvalidFormatException", "as Tier").doesNotContain(secret)
                // A reader that asks for the cause still has it whole.
                failure.cause.assert().isInstanceOf(InvalidFormatException::class.java)
            }
            events.map { it.level }.assert().containsExactly(Level.WARN, Level.DEBUG)
            events.forEach { event ->
                event.formattedMessage.assert().contains("as Tier").doesNotContain(secret)
                ThrowableProxyUtil.asString(event.throwableProxy).assert()
                    .contains("InvalidFormatException").doesNotContain(secret)
            }
        }
    }

    @ParameterizedTest
    @CsvSource("wow.query.busy, 429", "wow.unavailable, 503")
    fun `the detail of a problem the owner answered is in the failure's cause and in no line`(
        code: String,
        status: Int,
    ) {
        val detail = "CANARY-PEER-DETAIL-98765"
        val problem = WowProblemException(code, status, RetryAdvice.NONE, null, detail)
        every { snapshots.list(any()) } throws problem
        coEvery { snapshots.state("o-1") } throws problem
        // CoCache's own failure, with the problem further down its causes.
        coEvery { snapshots.state("o-3") } throws CancellationException("The owner's read gave up.", problem)
        val cache = caches.of<OrderView>()
        val failures = ArrayList<StateViewUnavailableException>()
        val events = captured {
            failures += readFailure { cache.get(key) } as StateViewUnavailableException
            failures += readFailure { cache.getAll(listOf(key, StateKey("t", "o-2"))) } as StateViewUnavailableException
            failures += readFailure { cache.get(StateKey("t", "o-3")) } as StateViewUnavailableException
        }.filter { it.throwableProxy != null }

        failures.forEach { failure ->
            failure.message.assert().doesNotContain(detail)
            // A reader that asks for the cause still has it whole.
            generateSequence<Throwable>(failure) { it.cause }.any { it === problem }.assert().isTrue()
        }
        problem.message.assert().isEqualTo(detail)
        failures.last().message.assert().contains(SourceLoadCancelledException::class.java.name)
        events.map { it.level }.assert().containsExactly(Level.WARN, Level.DEBUG, Level.DEBUG)
        events.forEach { event ->
            event.formattedMessage.assert().doesNotContain(detail)
            event.throwableProxy.className.assert().isEqualTo(StateViewUnavailableException::class.java.name)
            ThrowableProxyUtil.asString(event.throwableProxy).assert()
                .contains(WowProblemException::class.java.name).doesNotContain(detail)
        }
    }

    private fun capture(block: () -> Unit): List<ILoggingEvent> =
        captured(block).filter { it.throwableProxy?.className == StateViewUnavailableException::class.java.name }

    private fun captured(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger("me.ahoo.wow.cocache") as Logger
        val level = logger.level
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            block()
            return appender.list.filter { it.loggerName.startsWith("me.ahoo.wow.cocache") }
        } finally {
            logger.detachAppender(appender)
            logger.level = level
        }
    }

    @Test
    fun `a batch of misses whose owner answers a problem a retry may get past should be unavailable`() {
        every { snapshots.list(any()) } throws
            WowProblemException("wow.unavailable", SERVICE_UNAVAILABLE, RetryAdvice.SAME_REQUEST, null, "Down for a moment.")
        val keys = listOf(key, StateKey("t", "o-2"))
        val failure = readFailure { caches.of<OrderView>().getAll(keys) } as StateViewUnavailableException
        failure.keys.assert().containsExactlyInAnyOrderElementsOf(keys)
        failure.key.assert().isNull()
        failure.message.assert().contains("503")
    }

    @Test
    fun `a node with no route to the owner should be unavailable`() {
        val noRoute: TenantQueryApi = mockk {
            every { tenant(any()) } answers {
                mockk<SubscriptionQueries> {
                    every { snapshots(ORDER) } throws
                        IllegalArgumentException("No aggregate of this node has a state of shop.order.")
                }
            }
        }
        val failure = readFailure {
            StateViewCaches(CoCacheFactory(runtime)) { noRoute }.of<OrderView>().get(key)
        }
        (failure as StateViewUnavailableException).message.assert().contains("no route")
    }

    @Test
    fun `a miss whose unlisted peer has no reachable address should be unavailable`() {
        val noAddress = Misuse.State(
            "No URL calls context shop on its internal port: set wow.peers.shop.url, " +
                "or give the client an EndpointResolver that finds it.",
        )
        coEvery { snapshots.state("o-1") } throws noAddress
        val single = readFailure { caches.of<OrderView>().get(key) }
        (single as StateViewUnavailableException).message.assert().contains("no route")
        single.cause.assert().isSameAs(noAddress)

        every { snapshots.list(any()) } throws noAddress
        val batch = readFailure { caches.of<OrderView>().getAll(listOf(key, StateKey("t", "o-2"))) }
        (batch as StateViewUnavailableException).message.assert().contains("no route")
        batch.cause.assert().isSameAs(noAddress)
    }

    @Test
    fun `an owner's refusal or an error of the reading code should be thrown as it is`() {
        coEvery { snapshots.state("o-1") } throws
            WowProblemException("wow.forbidden", FORBIDDEN, RetryAdvice.NONE, null, "Not yours.")
        (readFailure { caches.of<OrderView>().get(key) } is StateViewUnavailableException).assert().isFalse()
        coEvery { snapshots.state("o-2") } throws IllegalStateException("A defect.")
        val defect = readFailure { caches.of<OrderView>().get(StateKey("t", "o-2")) }
        (defect is StateViewUnavailableException).assert().isFalse()
        generateSequence(defect) { it.cause }.any { it.message == "A defect." }.assert().isTrue()
    }

    @Test
    fun `a cached state that does not decode as a view stays cached without hammering the owner`() =
        runBlocking<Unit> {
            caches.writerOf(OrderView::class.java).write(key, OrderView("book"), 1).assert().isTrue()
            val strictSnapshots = mockk<TenantSnapshotQueries<ObjectNode>>()
            val strictApi = queryApiOf(strictSnapshots)
            runtimeOn(backend).use { other ->
                val strict = StateViewCaches(CoCacheFactory(other)) { strictApi }.of<StrictOrderView>()
                repeat(3) {
                    val failure = readFailure { strict.get(key) } as StateViewUnavailableException
                    failure.key.assert().isEqualTo(key)
                    failure.cause.assert().isInstanceOf(DatabindException::class.java)
                }
            }
            // The cached JSON is valid, so CoCache never falls back to the owner.
            coVerify(exactly = 0) { strictSnapshots.state(any<String>()) }
            // The owner's state stays at its version: a reader of OrderView still reads it, without reading the owner.
            runtimeOn(backend).use { third ->
                StateViewCaches(CoCacheFactory(third)) { queryApiOf(snapshots) }.of<OrderView>().get(key)
                    .assert().isEqualTo(OrderView("book"))
            }
            coVerify(exactly = 0) { snapshots.state(any<String>()) }
        }

    @Test
    fun `an unknown domain enum without default or unknown subtype fails cleanly without an origin storm`() =
        runBlocking<Unit> {
            // 1. Unknown domain enum constant on cold miss: loads from owner ONCE, caches raw JSON, no origin storm.
            val enumKey = StateKey("t", "enum-1")
            coEvery { snapshots.state("enum-1") } returns rawStateOf(
                "enum-1",
                3,
                """{"item":"book","status":"PARTIALLY_REFUNDED"}""",
            )
            runtimeOn(backend).use { enumReader ->
                val cache = StateViewCaches(CoCacheFactory(enumReader)) { observedQueryApiOf(snapshots) }
                    .of<ClosedEnumOrderView>()
                repeat(5) {
                    val failure = readFailure { cache.get(enumKey) } as StateViewUnavailableException
                    failure.key.assert().isEqualTo(enumKey)
                    failure.cause.assert().isInstanceOf(InvalidFormatException::class.java)
                }
                val batchFailure = readFailure { cache.getAll(listOf(enumKey)) } as StateViewUnavailableException
                batchFailure.cause.assert().isInstanceOf(InvalidFormatException::class.java)
            }
            coVerify(exactly = 1) { snapshots.state("enum-1") }

            // 2. Unknown polymorphic subtype on cold miss: loads ONCE, caches raw JSON, no origin storm.
            val subtypeKey = StateKey("t", "sub-1")
            coEvery { snapshots.state("sub-1") } returns rawStateOf(
                "sub-1",
                4,
                """{"item":"book","payment":{"kind":"apple_pay","token":"tok"}}""",
            )
            runtimeOn(backend).use { subtypeReader ->
                val cache = StateViewCaches(CoCacheFactory(subtypeReader)) { queryApiOf(snapshots) }
                    .of<LegacyPaymentOrderView>()
                repeat(5) {
                    val failure = readFailure { cache.get(subtypeKey) } as StateViewUnavailableException
                    failure.key.assert().isEqualTo(subtypeKey)
                    failure.cause.assert().isInstanceOf(InvalidTypeIdException::class.java)
                }
            }
            coVerify(exactly = 1) { snapshots.state("sub-1") }

            // A compatible reader still reads the cached raw JSON without touching the owner.
            runtimeOn(backend).use { compatible ->
                val orders = StateViewCaches(CoCacheFactory(compatible)) { queryApiOf(snapshots) }.of<OrderView>()
                orders.get(enumKey).assert().isEqualTo(OrderView("book"))
                orders.get(subtypeKey).assert().isEqualTo(OrderView("book"))
            }
            coVerify(exactly = 1) { snapshots.state("enum-1") }
            coVerify(exactly = 1) { snapshots.state("sub-1") }
        }

    /** The caches of [backend], each with its policy changed by [policy]: what CoCache's settings would make it. */
    private fun cachesOf(backend: CoherenceBackend, policy: CachePolicy.Builder.() -> Unit): StateViewCaches {
        val runtime = CacheRuntime.builder().backend(backend).build().also { opened += it }
        val settings = object : CacheLayers {
            override fun <K : Any, V : Any> apply(
                spec: VersionedCacheSpec<K, V>,
                locks: Locks,
            ): Layered<VersionedCacheSpec<K, V>> =
                CacheLayers.NONE.apply(spec.toBuilder().policy(policy).build(), locks)
        }
        return StateViewCaches(CoCacheFactory(runtime, settings)) { queryApiOf(snapshots) }
    }

    private val opened = mutableListOf<CacheRuntime>()

    @AfterEach
    fun closeOpened() {
        opened.forEach { it.close() }
    }

    @Test
    fun `a read of the owner that does not answer in time should be unavailable`() {
        coEvery { snapshots.state("o-1") } coAnswers {
            delay(Duration.ofSeconds(5).toMillis())
            null
        }
        val cache = cachesOf(backend) { load = LoadPolicy(timeout = Duration.ofMillis(100)) }.of<OrderView>()
        (readFailure { cache.get(key) } as StateViewUnavailableException).cause.assert()
            .isInstanceOf(SourceLoadTimeoutException::class.java)
    }

    @Test
    fun `a read of the owner beyond the reads in flight should be unavailable`() = runBlocking<Unit> {
        val release = CompletableDeferred<Unit>()
        val loading = CompletableDeferred<Unit>()
        coEvery { snapshots.state("o-1") } coAnswers {
            loading.complete(Unit)
            release.await()
            null
        }
        val cache = cachesOf(backend) {
            load = LoadPolicy(maxConcurrent = 1, acquireTimeout = Duration.ofMillis(10))
        }.of<OrderView>()
        val first = async(Dispatchers.Default) { cache.get(key) }
        loading.await()
        val failure = readFailure { cache.get(StateKey("t", "o-2")) } as StateViewUnavailableException
        failure.cause.assert().isInstanceOf(SourceLoadRejectedException::class.java)
        release.complete(Unit)
        first.await().assert().isNull()
    }

    @Test
    fun `a read of the owner that cancels itself should be unavailable`() {
        coEvery { snapshots.state("o-1") } throws CancellationException("The owner's read gave up.")
        val failure = readFailure { caches.of<OrderView>().get(key) } as StateViewUnavailableException
        failure.cause.assert().isInstanceOf(SourceLoadCancelledException::class.java)
    }

    @Test
    fun `a backend whose reads fail should be unavailable`() {
        coEvery { snapshots.state(any<String>()) } returns null
        val down = HookedBackend(InMemoryBackend()).apply { failReads = true }
        val failure = readFailure {
            cachesOf(down) { readFailure = ReadFailureMode.THROW }.of<OrderView>().get(key)
        } as StateViewUnavailableException
        failure.cause.assert().isInstanceOf(CacheReadException::class.java)
    }

    private companion object {
        const val SERVICE_UNAVAILABLE = 503
        const val FORBIDDEN = 403
    }
}
