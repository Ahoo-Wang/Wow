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

package me.ahoo.wow.runtime.subscription

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.spi.subscription.FailureClassifier
import me.ahoo.wow.spi.subscription.FailureDescriber
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

/**
 * #7537: an application's classifier or describer the worker consults about a handler's failure that throws anything
 * non-fatal, an exception or an error, gives no opinion: the entry is retried and parked as without it, and the lane,
 * the partition's other aggregates and the node's liveness go on. A fatal error still ends the node, as today.
 */
class ThrowingExtensionsTest {
    private val log = InMemoryEventLog(partitions = 1)
    private val appender = Appender(log)
    private val ledger = InMemoryFailureLedger()
    private val fatals = NodeFatals("node-1")
    private val id = SubscriptionId("shop", NAME)
    private val handled = ConcurrentHashMap.newKeySet<String>()

    /** The aggregates whose handler fails. */
    @Volatile
    private var failing: Set<String> = emptySet()

    /** What the application's classifier throws for every failure it is asked of; null while it has no opinion. */
    @Volatile
    private var classifierThrows: Throwable? = null

    /** What the application's describer throws for every failure it is asked of; null while it describes nothing. */
    @Volatile
    private var describerThrows: Throwable? = null

    private val subscription = Subscription(NAME, SubscriptionFilter("shop")) { entry ->
        if (entry.ref.id in failing) throw ArithmeticException("${entry.ref.id} fails")
        handled += entry.ref.id
    }

    private val runtime = SubscriptionRuntime(
        testGroup("group"),
        log,
        InMemoryCheckpointStore(),
        ledger,
        listOf(subscription),
        testOptions(maxAttempts = 2),
        classification = RuntimeFailures.of(
            listOf(FailureClassifier { classifierThrows?.let { throw it } }),
            listOf(FailureDescriber { describerThrows?.let { throw it } }),
        ),
        fatals = fatals,
    )

    @AfterEach
    fun stop(): Unit = runBlocking { runtime.stop() }

    /** Fails "a" with the extensions as set: parked, no loop ended, and "b" after it in the same partition handled. */
    private suspend fun parksAndGoesOn() {
        failing = setOf("a")
        runtime.start(setOf(0))
        appender.append("a")
        eventually { ledger.parked(id, cart("a")) != null || fatals.endedLoop != null }
        fatals.endedLoop.assert().isNull()
        appender.append("b")
        eventually { "b" in handled }
        ledger.parked(id, cart("a")).assert().isNotNull()
        fatals.endedLoop.assert().isNull()
        fatals.isFatal.assert().isFalse()
    }

    @Test
    fun `a classifier that throws an exception should be no opinion, the entry parked and the lane going on`(): Unit =
        runBlocking {
            classifierThrows = UnsupportedOperationException("the classifier is broken")
            parksAndGoesOn()
        }

    @Test
    fun `a classifier that throws an error should be no opinion, the entry parked and the lane going on`(): Unit =
        runBlocking {
            classifierThrows = NotImplementedError("TODO")
            parksAndGoesOn()
        }

    @Test
    fun `a classifier that overflows its stack should be no opinion, the entry parked and the lane going on`(): Unit =
        runBlocking {
            classifierThrows = StackOverflowError("deep")
            parksAndGoesOn()
        }

    @Test
    fun `a describer that throws an error at the park should describe nothing, the lane going on`(): Unit =
        runBlocking {
            describerThrows = NotImplementedError("TODO")
            parksAndGoesOn()
            ledger.parked(id, cart("a"))!!.reason.assert().isEqualTo("java.lang.ArithmeticException")
        }

    @Test
    fun `an operator's retry whose classifier throws an error should keep the aggregate parked, the lane going on`():
        Unit = runBlocking {
        parksAndGoesOn()
        classifierThrows = NotImplementedError("TODO")
        val outcome = runCatching { withTimeout(10.seconds) { runtime.retry(NAME, cart("a")) } }
        outcome.exceptionOrNull().assert().isNull()
        outcome.getOrNull().assert().isEqualTo(RetryOutcome.PARKED)
        ledger.parked(id, cart("a")).assert().isNotNull()
        appender.append("c")
        eventually { "c" in handled }
        fatals.endedLoop.assert().isNull()
    }

    @Test
    fun `an operator's retry whose describer throws an error at the repark should keep the aggregate parked`(): Unit =
        runBlocking {
            parksAndGoesOn()
            describerThrows = NotImplementedError("TODO")
            val outcome = runCatching { withTimeout(10.seconds) { runtime.retry(NAME, cart("a")) } }
            outcome.exceptionOrNull().assert().isNull()
            outcome.getOrNull().assert().isEqualTo(RetryOutcome.PARKED)
            ledger.parked(id, cart("a"))!!.reason.assert().isEqualTo("java.lang.ArithmeticException")
            appender.append("c")
            eventually { "c" in handled }
            fatals.endedLoop.assert().isNull()
        }

    @Test
    fun `a classifier's fatal error should still end the node`(): Unit = runBlocking {
        // Pinned: as on main.
        classifierThrows = OutOfMemoryError("not really")
        failing = setOf("a")
        runtime.start(setOf(0))
        appender.append("a")
        eventually { fatals.isFatal }
        fatals.first!!.error.assert().isEqualTo(OutOfMemoryError::class.java.name)
        ledger.parked(id, cart("a")).assert().isNull()
    }

    private companion object {
        const val NAME = "throwing"
    }
}
