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

package me.ahoo.wow.query.dataset

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

class ExpiringSingleFlightTest {
    @Test
    fun `caches within ttl, reloads after expiry or invalidate, and never caches failures`() = runTest {
        var now = 0L
        val loads = AtomicInteger(0)
        val cache = ExpiringSingleFlight(Duration.ofSeconds(10), clock = { now }) {
            when (val n = loads.incrementAndGet()) {
                2 -> error("transient load failure")
                else -> "v$n"
            }
        }
        assertThrows<IllegalStateException> { cache.current() }

        cache.get().assert().isEqualTo("v1")
        cache.current().assert().isEqualTo("v1")
        cache.get().assert().isEqualTo("v1")
        loads.get().assert().isEqualTo(1)

        // Invalidate keeps current() readable while forcing the next get() to reload.
        cache.invalidate()
        cache.current().assert().isEqualTo("v1")
        assertThrows<IllegalStateException> { cache.get() }
        // Failed load is not cached; next call reloads immediately.
        cache.get().assert().isEqualTo("v3")
        loads.get().assert().isEqualTo(3)

        // TTL expiration triggers a reload.
        now += Duration.ofSeconds(11).toNanos()
        cache.get().assert().isEqualTo("v4")
        loads.get().assert().isEqualTo(4)
    }

    @Test
    fun `leader cancellation hands off cleanly to waiting callers without poisoning shared flight`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val attempts = AtomicInteger(0)
        val cache = ExpiringSingleFlight(Duration.ofMinutes(1)) {
            if (attempts.incrementAndGet() == 1) {
                entered.complete(Unit)
                gate.await()
            }
            "fresh"
        }

        val leader = launch { cache.get() }
        entered.await()
        val waiter1 = async { cache.get() }
        val waiter2 = async { cache.get() }
        testScheduler.runCurrent()

        leader.cancel(CancellationException("leader cancelled"))
        waiter1.await().assert().isEqualTo("fresh")
        waiter2.await().assert().isEqualTo("fresh")
        attempts.get().assert().isEqualTo(2)
    }

    @Test
    fun `waiter cancellation does not affect leader or sibling waiters`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val attempts = AtomicInteger(0)
        val cache = ExpiringSingleFlight(Duration.ofMinutes(1)) {
            attempts.incrementAndGet()
            entered.complete(Unit)
            gate.await()
            "ok"
        }

        val leader = async { cache.get() }
        entered.await()
        val cancelledWaiter = launch { cache.get() }
        val survivingWaiter = async { cache.get() }
        testScheduler.runCurrent()

        cancelledWaiter.cancel(CancellationException("waiter cancelled"))
        gate.complete(Unit)
        leader.await().assert().isEqualTo("ok")
        survivingWaiter.await().assert().isEqualTo("ok")
        attempts.get().assert().isEqualTo(1)
    }

    @Test
    fun `invalidation during in-flight load prevents caching stale result for subsequent callers`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val attempts = AtomicInteger(0)
        val cache = ExpiringSingleFlight(Duration.ofMinutes(1)) {
            val n = attempts.incrementAndGet()
            if (n == 1) {
                entered.complete(Unit)
                gate.await()
            }
            "v$n"
        }

        val inFlight = async { cache.get() }
        entered.await()
        cache.invalidate()
        gate.complete(Unit)
        inFlight.await().assert().isEqualTo("v1")
        // Next get() sees the entry was invalidated during the in-flight load and reloads v2.
        cache.get().assert().isEqualTo("v2")
        attempts.get().assert().isEqualTo(2)
    }

    @Test
    fun `post-invalidation get starts a fresh load immediately instead of joining stale in-flight load`() = runTest {
        val staleGate = CompletableDeferred<Unit>()
        val staleEntered = CompletableDeferred<Unit>()
        val attempts = AtomicInteger(0)
        val cache = ExpiringSingleFlight(Duration.ofMinutes(1)) {
            val n = attempts.incrementAndGet()
            if (n == 1) {
                staleEntered.complete(Unit)
                staleGate.await()
            }
            "v$n"
        }

        val stale = async { cache.get() }
        staleEntered.await()

        // Invalidate while load 1 is still suspended: load 2 must run immediately without waiting for staleGate.
        cache.invalidate()
        cache.get().assert().isEqualTo("v2")
        cache.current().assert().isEqualTo("v2")
        attempts.get().assert().isEqualTo(2)

        // When the superseded load 1 eventually completes, it must not overwrite the fresher cached v2.
        staleGate.complete(Unit)
        stale.await().assert().isEqualTo("v1")
        cache.current().assert().isEqualTo("v2")
        cache.get().assert().isEqualTo("v2")
        attempts.get().assert().isEqualTo(2)
    }
}
