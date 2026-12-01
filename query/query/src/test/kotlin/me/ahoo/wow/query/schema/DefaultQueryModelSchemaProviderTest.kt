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

package me.ahoo.wow.query.schema

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class DefaultQueryModelSchemaProviderTest {
    @Test
    fun `concurrent first callers should share one load and immutable schema`() {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val source = CountingSource()
            val adapter = CountingAdapter(beforeFacts = { gate.await() })
            val provider = provider(source, adapter)

            val first = async { provider.schema() }
            val second = async { provider.schema() }
            runCurrent()
            gate.complete(Unit)

            first.await().assert().isSameAs(second.await())
            provider.schema().assert().isSameAs(first.await())
            source.loads.get().assert().isEqualTo(1)
            adapter.resolves.get().assert().isEqualTo(1)
        }
    }

    @Test
    fun `a cancelled first caller does not fail the callers sharing its load`() {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val attempts = AtomicInteger()
            val source = CountingSource(beforeLoad = { if (attempts.getAndIncrement() == 0) gate.await() })
            val adapter = CountingAdapter()
            val provider = provider(source, adapter)

            val cancelled = async { provider.schema() }
            runCurrent()
            val shared = async { provider.schema() }
            runCurrent()
            cancelled.cancel()

            shared.await().assert().isNotNull()
            source.loads.get().assert().isEqualTo(2)
            adapter.resolves.get().assert().isEqualTo(1)
        }
    }

    @Test
    fun `failed first load should clear in-flight state and allow retry`() {
        runTest {
            val source = CountingSource(failLoads = AtomicInteger(1))
            val provider = provider(source, CountingAdapter())

            assertThrows<QuerySchemaUnavailableException> { provider.schema() }

            provider.schema().assert().isNotNull()
            source.loads.get().assert().isEqualTo(2)
        }
    }

    @Test
    fun `a storage that cannot be reached is unavailable, not a broken schema, and the next load asks again`() {
        runTest {
            // Finding F23: a backend wraps the connection failure of its schema read; the cause says the store is down.
            val down = AtomicBoolean(true)
            val adapter = object : QueryStorageAdapter {
                override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
                    if (down.get()) {
                        throw QuerySchemaUnavailableException(
                            "Failed to resolve the schema.",
                            StorageUnavailableException("The store is unavailable; retry later."),
                        )
                    }
                    return newFacts()
                }
            }
            val provider = provider(CountingSource(), adapter)
            val failure = assertThrows<QueryStorageUnavailableException> { provider.schema() }
            failure.errorCode.assert().isEqualTo(QueryErrors.STORAGE_UNAVAILABLE)
            assertThrows<QueryStorageUnavailableException> { provider.schema() }
            down.set(false)
            provider.schema().assert().isNotNull()
        }
    }

    @Test
    fun `a schema read that is cancelled stays cancelled`() {
        runTest {
            val adapter = object : QueryStorageAdapter {
                override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts =
                    throw CancellationException("The caller went away.")
            }
            assertThrows<CancellationException> { provider(CountingSource(), adapter).schema() }
        }
    }

    @Test
    fun `a schema read that fails for another reason stays the schema's failure`() {
        runTest {
            val adapter = CountingAdapter().also { it.failFacts.set(true) }
            assertThrows<QuerySchemaUnavailableException> { provider(CountingSource(), adapter).schema() }
        }
    }

    @Test
    fun `callers sharing a failed first load fail with it`() {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val adapter = CountingAdapter(beforeFacts = { gate.await() })
            adapter.failFacts.set(true)
            val provider = provider(CountingSource(), adapter)

            val first = async { runCatching { provider.schema() } }
            val second = async { runCatching { provider.schema() } }
            runCurrent()
            gate.complete(Unit)

            listOf(first.await(), second.await()).forEach { result ->
                result.exceptionOrNull().assert().isInstanceOf(QuerySchemaUnavailableException::class.java)
                    .hasMessage(adapter.factsFailure.message)
            }
            adapter.resolves.get().assert().isEqualTo(1)
        }
    }

    @Test
    fun `provider instances should never share final cache state`() {
        runTest {
            val source = CountingSource()
            val adapter = CountingAdapter()
            val first = provider(source, adapter).schema()
            val second = provider(source, adapter).schema()

            first.assert().isNotSameAs(second)
            source.loads.get().assert().isEqualTo(2)
        }
    }

    @Test
    fun `a model without a profile is unsupported`() {
        runTest {
            val provider = DefaultQueryModelSchemaProvider(
                QuerySchemaContext(AggregateType("test-context", "test-aggregate"), QueryModel("custom")),
                listOf(CountingSource()),
                CountingAdapter(),
            )

            assertThrows<QuerySchemaValidationException> { provider.schema() }
        }
    }

    @Test
    fun `the logical schema the adapter compiles merges the system fields and the sources`() {
        runTest {
            val compiled = mutableListOf<LogicalQuerySchema>()
            val adapter = object : QueryStorageAdapter {
                override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
                    compiled += logicalSchema
                    return newFacts()
                }
            }
            val source = BeanQuerySchemaSource(
                listOf(
                    querySchemaRegistration(CONTEXT.aggregateType, QueryModel.SNAPSHOT) {
                        field("state.name") { types(QueryValueType.STRING) }
                    },
                ),
            )
            val schema = DefaultQueryModelSchemaProvider(CONTEXT, listOf(source), adapter).schema()

            compiled.assert().hasSize(1)
            compiled.first().value(QueryField("state.name").toPathTemplate()).assert().isNotNull()
            compiled.first().value(QueryField("tenantId").toPathTemplate()).assert().isNotNull()
            schema.definition.assert().isSameAs(compiled.first())
            schema.profile.assert().isSameAs(SnapshotQueryModelProfile)
        }
    }

    @Test
    fun `a provisional schema is kept for its ttl, never published, and the storage is compiled again after it`() {
        runTest {
            val provisional = AtomicBoolean(true)
            val resolves = AtomicInteger()
            val now = AtomicLong()
            val adapter = object : QueryStorageAdapter {
                override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
                    resolves.incrementAndGet()
                    return QueryStorageFacts(bindings = emptyMap(), provisional = provisional.get())
                }
            }
            val ttl = Duration.ofSeconds(2)
            val provider = DefaultQueryModelSchemaProvider(
                context = CONTEXT,
                sources = listOf(CountingSource()),
                adapter = adapter,
                provisionalTtl = ttl,
                nanoTime = now::get,
            )

            val first = provider.schema()
            first.provisional.assert().isTrue()
            provider.schema().assert().isSameAs(first)
            resolves.get().assert().isEqualTo(1)

            now.addAndGet(ttl.toNanos())
            provider.schema().assert().isNotSameAs(first)
            resolves.get().assert().isEqualTo(2)

            // The storage now exists: once the provisional schema expires, its own schema is published.
            provisional.set(false)
            provider.schema().provisional.assert().isTrue()
            now.addAndGet(ttl.toNanos())
            val existing = provider.schema()
            existing.provisional.assert().isFalse()
            now.addAndGet(ttl.toNanos())
            provider.schema().assert().isSameAs(existing)
            resolves.get().assert().isEqualTo(3)

            // Once published, the schema is kept: the storage is not asked again, gone or not.
            provisional.set(true)
            now.addAndGet(ttl.toNanos())
            provider.schema().assert().isSameAs(existing)
            resolves.get().assert().isEqualTo(3)
            DefaultQueryModelSchemaProvider.DEFAULT_PROVISIONAL_TTL.assert().isEqualTo(Duration.ofSeconds(2))
        }
    }

    @Test
    fun `a caller that found nothing published as another's load published takes that schema without compiling it`() {
        val provisional = AtomicBoolean(true)
        val resolves = AtomicInteger()
        val adapter = object : QueryStorageAdapter {
            override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
                resolves.incrementAndGet()
                return QueryStorageFacts(bindings = emptyMap(), provisional = provisional.get())
            }
        }
        val ttl = Duration.ofSeconds(2)
        val now = AtomicLong()
        // The late caller's first look at the clock, past the published check, waits until the early one published.
        val late = AtomicReference<Thread>()
        val lateAtClock = CountDownLatch(1)
        val published = CountDownLatch(1)
        val held = AtomicBoolean()
        val provider = DefaultQueryModelSchemaProvider(
            context = CONTEXT,
            sources = listOf(CountingSource()),
            adapter = adapter,
            provisionalTtl = ttl,
            nanoTime = {
                if (Thread.currentThread() === late.get() && held.compareAndSet(false, true)) {
                    lateAtClock.countDown()
                    published.await(WAIT_SECONDS, TimeUnit.SECONDS).assert().isTrue()
                }
                now.get()
            },
        )
        runBlocking { provider.schema().provisional.assert().isTrue() }
        // The provisional schema expires, and the storage exists now.
        now.addAndGet(ttl.toNanos())
        provisional.set(false)

        var lateSchema: QueryModelSchema? = null
        val lateCaller = thread {
            late.set(Thread.currentThread())
            lateSchema = runBlocking { provider.schema() }
        }
        lateAtClock.await(WAIT_SECONDS, TimeUnit.SECONDS).assert().isTrue()
        val early = runBlocking { provider.schema() }
        published.countDown()
        lateCaller.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))

        early.provisional.assert().isFalse()
        lateSchema.assert().isSameAs(early)
        resolves.get().assert().isEqualTo(2)
    }

    @Test
    fun `a fixed provider answers its schema on every load`() {
        runTest {
            val schema = boundSchemaFixture(objectFixture("name" to scalarFixture()))
            val provider = FixedQueryModelSchemaProvider(schema)

            provider.schema().assert().isSameAs(schema)
            provider.schema().assert().isSameAs(schema)
        }
    }

    @Test
    fun `an unavailable provider fails every load with its message`() {
        runTest {
            val provider = UnavailableQueryModelSchemaProvider("No backend.")

            assertThrows<QuerySchemaUnavailableException> { provider.schema() }.message.assert().isEqualTo(
                "No backend."
            )
        }
    }

    private fun provider(
        source: QuerySchemaSource,
        adapter: QueryStorageAdapter,
    ) = DefaultQueryModelSchemaProvider(
        context = CONTEXT,
        sources = listOf(source),
        adapter = adapter,
    )

    private class CountingSource(
        private val failLoads: AtomicInteger = AtomicInteger(),
        private val beforeLoad: suspend () -> Unit = {},
    ) : QuerySchemaSource {
        override val priority: Int = QuerySchemaSourcePriority.MANIFEST
        val loads = AtomicInteger()

        override suspend fun load(context: QuerySchemaContext): List<QuerySchemaDeclaration> {
            loads.incrementAndGet()
            beforeLoad()
            if (failLoads.getAndUpdate { failures -> (failures - 1).coerceAtLeast(0) } > 0) {
                throw QuerySchemaUnavailableException("Load failed.")
            }
            return listOf(QuerySchemaDeclaration(emptyMap()))
        }
    }

    private class CountingAdapter(
        private val beforeFacts: suspend () -> Unit = {},
    ) : QueryStorageAdapter {
        val resolves = AtomicInteger()
        val failFacts = AtomicBoolean()
        val factsFailure = QuerySchemaUnavailableException("Load failed.")

        override suspend fun facts(logicalSchema: LogicalQuerySchema): QueryStorageFacts {
            resolves.incrementAndGet()
            beforeFacts()
            if (failFacts.get()) throw factsFailure
            return newFacts()
        }
    }

    companion object {
        private val CONTEXT = QuerySchemaContext(
            AggregateType("test-context", "test-aggregate"),
            QueryModel.SNAPSHOT,
        )

        private const val WAIT_SECONDS = 10L

        private fun newFacts() = QueryStorageFacts(emptyMap())
    }
}
