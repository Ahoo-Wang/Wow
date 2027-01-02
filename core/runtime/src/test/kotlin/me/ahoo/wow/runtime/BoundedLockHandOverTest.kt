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

package me.ahoo.wow.runtime

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.kernel.memory.InMemoryLeaseStore
import me.ahoo.wow.kernel.memory.InMemoryTopics
import me.ahoo.wow.runtime.binding.SHOP
import me.ahoo.wow.runtime.binding.SHOP_SERVICE
import me.ahoo.wow.runtime.binding.cartModel
import me.ahoo.wow.runtime.binding.orderModel
import me.ahoo.wow.runtime.binding.shopManifest
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.PartitionOwnership
import me.ahoo.wow.runtime.cluster.fastOptions
import me.ahoo.wow.runtime.health.NodeFatal
import me.ahoo.wow.runtime.node.BackendFactory
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.NodeAssembly
import me.ahoo.wow.runtime.node.NodeLifecycle
import me.ahoo.wow.runtime.node.fastNodeOptions
import me.ahoo.wow.runtime.source.TopicSubscriptions
import me.ahoo.wow.runtime.state.ReplayGate
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.testOptions
import me.ahoo.wow.runtime.wait.WaitDeadlines
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.subscription.CheckpointGroup
import me.ahoo.wow.spi.subscription.LeaseGroup
import me.ahoo.wow.spi.subscription.LeaseStore
import me.ahoo.wow.spi.subscription.Member
import org.junit.jupiter.api.Test
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Deterministic handover tests for bounded `Mutex` acquisitions in `core/runtime` (#7620):
 * when `withTimeoutOrNull`'s timer or a caller's cancellation lands after `Mutex.lock()` has handed over the lock and
 * before the block completes, the lock is released rather than leaked forever.
 */
class BoundedLockHandOverTest {
    @OptIn(InternalCoroutinesApi::class)
    private class HandOver :
        AbstractCoroutineContextElement(ContinuationInterceptor),
        ContinuationInterceptor,
        Delay {
        private val timers = ArrayDeque<Runnable>()
        var atHandOver: (() -> Unit)? = null

        fun timeOut() = timers.last().run()

        fun timeOutEnclosing() = timers.first().run()

        override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> =
            object : Continuation<T> {
                override val context: CoroutineContext get() = continuation.context

                override fun resumeWith(result: Result<T>) {
                    atHandOver?.let { landing ->
                        atHandOver = null
                        landing()
                    }
                    continuation.resumeWith(result)
                }
            }

        override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
            timers.addLast(block)
            return DisposableHandle { timers.remove(block) }
        }

        override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) =
            error("Unexpected delay.")
    }

    @Test
    fun `tryLockWithin and withBoundedLock handle fast-path, zero bound, and timeout at handover`(): Unit =
        runBlocking {
            val mutex = Mutex()
            // Fast path when free, even with a zero bound.
            mutex.withBoundedLock(Duration.ZERO) { locked ->
                locked.assert().isTrue()
                mutex.isLocked.assert().isTrue()
            }
            mutex.isLocked.assert().isFalse()

            // Zero bound when contended returns false without suspending or unlocking the holder.
            mutex.lock()
            mutex.withBoundedLock(Duration.ZERO) { locked -> locked.assert().isFalse() }
            mutex.isLocked.assert().isTrue()

            // Timeout before handover returns false and leaves the holder's lock intact.
            val timeoutBefore = HandOver()
            var beforeResult: Boolean? = null
            val waiterBefore = launch(timeoutBefore, start = CoroutineStart.UNDISPATCHED) {
                beforeResult = mutex.withBoundedLock(5.seconds) { it }
            }
            timeoutBefore.timeOut()
            waiterBefore.join()
            beforeResult.assert().isEqualTo(false)
            mutex.isLocked.assert().isTrue()

            // Timeout right at handover: waiter owns the lock and withBoundedLock unlocks it in finally.
            val timeoutAt = HandOver()
            var atResult: Boolean? = null
            val waiterAt = launch(timeoutAt, start = CoroutineStart.UNDISPATCHED) {
                atResult = mutex.withBoundedLock(5.seconds) { locked ->
                    mutex.isLocked.assert().isTrue()
                    locked
                }
            }
            timeoutAt.atHandOver = { timeoutAt.timeOut() }
            mutex.unlock()
            waiterAt.join()
            atResult.assert().isEqualTo(true)
            mutex.isLocked.assert().isFalse()
        }

    @Test
    fun `tryLockWithin unlocks on cancellation and enclosing timeout at handover`(): Unit = runBlocking {
        val mutex = Mutex()
        // Cancellation right at handover: lock is unlocked before CancellationException propagates.
        mutex.lock()
        val cancelAt = HandOver()
        var caught: Throwable? = null
        val waiterCancel = launch(cancelAt, start = CoroutineStart.UNDISPATCHED) {
            try {
                mutex.withBoundedLock(5.seconds) { error("must not run after cancellation") }
            } catch (e: CancellationException) {
                caught = e
                throw e
            }
        }
        cancelAt.atHandOver = { waiterCancel.cancel() }
        mutex.unlock()
        waiterCancel.join()
        caught.assert().isNotNull()
        mutex.isLocked.assert().isFalse()

        // Enclosing timeout right at handover: lock is unlocked before TimeoutCancellationException propagates.
        mutex.lock()
        val enclosing = HandOver()
        var enclosingCaught: Throwable? = null
        val waiterEnclosing = launch(enclosing, start = CoroutineStart.UNDISPATCHED) {
            try {
                withTimeout(10.seconds) {
                    mutex.withBoundedLock(5.seconds) { error("must not run after enclosing timeout") }
                }
            } catch (e: CancellationException) {
                enclosingCaught = e
                throw e
            }
        }
        enclosing.atHandOver = { enclosing.timeOutEnclosing() }
        mutex.unlock()
        waiterEnclosing.join()
        enclosingCaught.assert().isNotNull()
        mutex.isLocked.assert().isFalse()

        // Cancellation before handover: does not unlock the holder's lock.
        mutex.lock()
        val cancelBefore = HandOver()
        val waiterCancelBefore = launch(cancelBefore, start = CoroutineStart.UNDISPATCHED) {
            mutex.tryLockWithin(5.seconds)
        }
        waiterCancelBefore.cancel()
        waiterCancelBefore.join()
        mutex.isLocked.assert().isTrue()
        mutex.unlock()
    }

    @Test
    fun `PartitionOwnership stepOut releases lifecycle mutex when timeout lands at lock handover`(): Unit = runBlocking {
        val inner = InMemoryLeaseStore()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gatedLeases = object : LeaseStore by inner {
            override suspend fun heartbeat(
                service: String,
                node: String,
                address: String,
                ttl: Duration,
                groups: Set<String>,
                membership: String,
            ): Member {
                if (entered.complete(Unit)) {
                    release.await()
                }
                return inner.heartbeat(service, node, address, ttl, groups, membership)
            }
        }
        val group = LeaseGroup(SHOP_SERVICE, SHOP)
        val runtime = SubscriptionRuntime(
            CheckpointGroup.of(group),
            InMemoryEventLog(partitions = 1),
            InMemoryCheckpointStore(),
            InMemoryFailureLedger(),
            emptyList(),
        )
        val ownership = PartitionOwnership(
            group,
            "node-1",
            { "node-1.internal:9090" },
            1,
            gatedLeases,
            fastOptions(),
            runtime,
        )
        val starting = launch { runCatching { ownership.start() } }
        entered.await()

        val handOver = HandOver()
        val stepping = launch(handOver, start = CoroutineStart.UNDISPATCHED) {
            ownership.stepOut(5.seconds)
        }
        handOver.atHandOver = { handOver.timeOut() }
        release.complete(Unit)
        starting.join()
        stepping.join()

        withTimeout(2.seconds) { ownership.stop() }
        ownership.isSteppedOut.assert().isTrue()
    }

    @Test
    fun `TopicSubscriptions stepOut releases lifecycle mutex when timeout lands at lock handover`(): Unit = runBlocking {
        val inner = InMemoryLeaseStore()
        val leaving = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gatedLeases = object : LeaseStore by inner {
            override suspend fun leave(service: String, node: String, membership: String) {
                if (leaving.complete(Unit)) {
                    release.await()
                }
                inner.leave(service, node, membership)
            }
        }
        val topics = InMemoryTopics(partitions = 1)
        val subscription = Subscription("board", SubscriptionFilter("sales", setOf("order"))) {}
        val subscriptions = TopicSubscriptions(
            service = SHOP_SERVICE,
            topic = "wow.sales.order.state",
            node = "node-1",
            addressOf = { "node-1.internal:9090" },
            source = topics,
            checkpoints = InMemoryCheckpointStore(),
            leases = gatedLeases,
            ledger = InMemoryFailureLedger(),
            subscriptions = listOf(subscription),
            options = testOptions(),
            cluster = fastOptions(),
        )
        subscriptions.start()
        subscriptions.awaitStarted()

        val stopping = launch { subscriptions.stop() }
        leaving.await()

        val handOver = HandOver()
        val stepping = launch(handOver, start = CoroutineStart.UNDISPATCHED) {
            subscriptions.stepOut(5.seconds)
        }
        handOver.atHandOver = { handOver.timeOut() }
        release.complete(Unit)
        stopping.join()
        stepping.join()

        withTimeout(2.seconds) { subscriptions.stop() }
    }

    @Test
    fun `NodeLifecycle stepOut releases lock mutex when timeout lands at lock handover`(): Unit = runBlocking {
        val base = InMemoryBackends(partitions = 1)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val gatedFactory = BackendFactory { context ->
            val opened = base.backends(context)
            val inner = opened.leases
            opened.copyWith(
                leases = object : LeaseStore by inner {
                    override suspend fun heartbeat(
                        service: String,
                        node: String,
                        address: String,
                        ttl: Duration,
                        groups: Set<String>,
                        membership: String,
                    ): Member {
                        if (entered.complete(Unit)) {
                            release.await()
                        }
                        return inner.heartbeat(service, node, address, ttl, groups, membership)
                    }
                },
            )
        }
        val assembly = NodeAssembly(
            service = SHOP_SERVICE,
            node = "node-1",
            address = "node-1.internal:9090",
            models = listOf(orderModel(), cartModel()),
            manifest = shopManifest(),
            backends = gatedFactory,
            channel = LoopbackClusterChannel(),
            configured = fastNodeOptions(),
            codec = EventCodec(),
            replayGate = ReplayGate.OPEN,
            deadlines = WaitDeadlines.SHARDED,
        )
        val lifecycle = NodeLifecycle(assembly) {}
        val starting = launch { runCatching { lifecycle.start(standby = false) } }
        entered.await()

        val handOver = HandOver()
        val fatal = NodeFatal(Component.NODE, "test", partition = null, error = "OutOfMemoryError", at = 1_000L)
        val stepping = launch(handOver, start = CoroutineStart.UNDISPATCHED) {
            lifecycle.stepOut(fatal)
        }
        handOver.atHandOver = { handOver.timeOut() }
        release.complete(Unit)
        starting.join()
        stepping.join()

        withTimeout(2.seconds) { lifecycle.stop() }
    }
}
