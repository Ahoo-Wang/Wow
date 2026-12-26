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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.cancelledByFatal
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.overflown
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

class ParkedNotifierTest {
    private val notice = ParkedNotice(
        ParkedNotice.Kind.PARKED,
        testGroup("group"),
        ParkedAggregate.of(SubscriptionId("shop", "sub"), cart("x"), 0, 1, "boom", 0),
        ParkedRetrySpec(),
        0,
    )

    @Test
    fun `notifiers are told in turn, one that fails not keeping the others from hearing`(): Unit = runBlocking {
        val heard = CopyOnWriteArrayList<String>()
        val notifier = ParkedNotifier.of(
            listOf(
                ParkedNotifier { heard += "first" },
                ParkedNotifier { error("down") },
                ParkedNotifier { heard += "third" },
            ),
        )
        notifier.notifyIsolated(notice)
        heard.assert().containsExactly("first", "third")
        ParkedNotifier.of(emptyList()).assert().isSameAs(ParkedNotifier.NONE)
        val single = ParkedNotifier { }
        ParkedNotifier.of(listOf(single)).assert().isSameAs(single)
        ParkedNotifier.NONE.notifyIsolated(notice)
        ParkedNotifier.NONE.notify(notice)
    }

    @Test
    fun `a notice should show what a notification says, from the ledger's entry and its retry spec`() {
        val entry = ParkedAggregate.of(
            SubscriptionId("shop", "CartSaga.onOrderCreated"),
            cart("x"),
            partition = 0,
            fromVersion = 3,
            reason = "boom",
            failedAt = 1_000,
            retries = 2,
        )
        val spec = ParkedRetrySpec(maxRetries = 5)
        val notice = ParkedNotice(ParkedNotice.Kind.EXHAUSTED, testGroup("group"), entry, spec, 2_000)
        listOf(notice.context, notice.subscription, notice.ref, notice.fromVersion, notice.reason, notice.failedAt)
            .assert().containsExactly("shop", "CartSaga.onOrderCreated", cart("x"), 3, "boom", 1_000L)
        listOf(notice.retries, notice.maxRetries, notice.at).assert().containsExactly(2, 5, 2_000L)
        notice.nextRetryAt.assert().isEqualTo(entry.nextRetryAt(spec)).isNotNull()
        notice.copyWith(spec = ParkedRetrySpec(maxRetries = 2)).nextRetryAt.assert().isNull()
    }

    @Test
    fun `a notifier whose own timeout expires while its caller is active gives no opinion, the others still told`():
        Unit = runBlocking {
        val heard = CopyOnWriteArrayList<String>()
        val timingOut = ParkedNotifier { withTimeout(1) { awaitCancellation() } }
        val notifier = ParkedNotifier.of(listOf(timingOut, ParkedNotifier { heard += "second" }))
        runCatching { notifier.notifyIsolated(notice) }.exceptionOrNull().assert().isNull()
        heard.assert().containsExactly("second")
    }

    @Test
    fun `the caller cancelled during the notification is rethrown`(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        var after = false
        val job = launch {
            ParkedNotifier {
                started.complete(Unit)
                awaitCancellation()
            }.notifyIsolated(notice)
            after = true
        }
        started.await()
        job.cancelAndJoin()
        job.isCancelled.assert().isTrue()
        after.assert().isFalse()
    }

    @Test
    fun `a notifier that throws an error should be swallowed, the others still told`(): Unit = runBlocking {
        listOf(NotImplementedError("TODO"), StackOverflowError("deep")).forEach { error ->
            val heard = CopyOnWriteArrayList<String>()
            val erring = ParkedNotifier { throw error }
            runCatching { erring.notifyIsolated(notice) }.exceptionOrNull().assert()
                .describedAs(error.javaClass.name).isNull()
            val notifier = ParkedNotifier.of(listOf(erring, ParkedNotifier { heard += "second" }))
            runCatching { notifier.notifyIsolated(notice) }.exceptionOrNull().assert()
                .describedAs(error.javaClass.name).isNull()
            heard.assert().describedAs(error.javaClass.name).containsExactly("second")
        }
    }

    @Test
    fun `a notifier's fatal error is thrown as it is`(): Unit = runBlocking {
        val fatal = OutOfMemoryError("heap")
        runCatching { ParkedNotifier { throw fatal }.notifyIsolated(notice) }.exceptionOrNull().assert().isSameAs(fatal)
    }

    @Test
    fun `a fatal error below what a notifier throws is thrown, any other failure swallowed`(): Unit = runBlocking {
        carrying(OutOfMemoryError("heap")).forEach { failure ->
            runCatching { ParkedNotifier { throw failure }.notifyIsolated(notice) }.exceptionOrNull().assert()
                .describedAs(failure.toString()).isInstanceOf(OutOfMemoryError::class.java).hasMessage("heap")
        }
        listOf(overflown(), cancelledByFatal()).forEach { failure ->
            runCatching { ParkedNotifier { throw failure }.notifyIsolated(notice) }.exceptionOrNull().assert()
                .describedAs(failure.toString()).isNull()
        }
    }

    @Test
    fun `a failing child launched on currentCoroutineContext in a notifier does not cancel its caller or sibling notifiers (#11061)`():
        Unit = runBlocking {
        var callerContinued = false
        val single = ParkedNotifier {
            CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                yield()
                throw IllegalStateException("single child boom")
            }
        }
        runCatching {
            coroutineScope {
                single.notifyIsolated(notice)
                yield()
                callerContinued = true
            }
        }.exceptionOrNull().assert().isNull()
        callerContinued.assert().isTrue()

        val heard = CopyOnWriteArrayList<String>()
        val chain = ParkedNotifier.of(
            listOf(
                ParkedNotifier {
                    CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                        yield()
                        throw IllegalStateException("chain child boom")
                    }
                },
                ParkedNotifier {
                    CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                        yield()
                        throw StackOverflowError("chain child soe")
                    }
                },
                ParkedNotifier {
                    yield()
                    heard += "third"
                },
            ),
        )
        runCatching { coroutineScope { chain.notifyIsolated(notice) } }.exceptionOrNull().assert().isNull()
        heard.assert().containsExactly("third")
    }

    @Test
    fun `a notifier cancelling its own context while the caller is active still lets sibling notifiers run (#11061)`():
        Unit = runBlocking {
        val heard = CopyOnWriteArrayList<String>()
        val chain = ParkedNotifier.of(
            listOf(
                ParkedNotifier { currentCoroutineContext().cancel() },
                ParkedNotifier {
                    yield()
                    heard += "second"
                },
            ),
        )
        runCatching { coroutineScope { chain.notifyIsolated(notice) } }.exceptionOrNull().assert().isNull()
        heard.assert().containsExactly("second")
    }

    @Test
    fun `a fatal error from a notifier child, direct or suppressed behind another failure, is thrown as the same instance (#11061)`():
        Unit = runBlocking {
        val directFatal = OutOfMemoryError("direct child oom")
        val direct = ParkedNotifier {
            CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                yield()
                throw directFatal
            }
        }
        runCatching { direct.notifyIsolated(notice) }.exceptionOrNull()
            .assert().isSameAs(directFatal)

        val suppressedFatal = OutOfMemoryError("suppressed child oom")
        val suppressed = ParkedNotifier {
            val armed = CompletableDeferred<Unit>()
            CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    armed.complete(Unit)
                    awaitCancellation()
                } catch (_: CancellationException) {
                    throw suppressedFatal
                }
            }
            CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                armed.await()
                throw IllegalStateException("first child failure")
            }
        }
        runCatching { suppressed.notifyIsolated(notice) }.exceptionOrNull()
            .assert().isSameAs(suppressedFatal)
    }
}
