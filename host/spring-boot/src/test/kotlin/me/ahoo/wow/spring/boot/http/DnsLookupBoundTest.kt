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

package me.ahoo.wow.spring.boot.http

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * The rule of a peer's SRV lookup ([DnsPeerTargets]): it never runs on the caller's thread, a server's event loop
 * for a route's peer call, and a resolver that does not answer costs a lookup's caller the lookup's bound at most,
 * whether or not the lookup stops, the peer answering what was last found, as a lookup that fails does (#7516). A
 * lookup left running is waited for, not started again. A resolver that answers is used as before.
 */
class DnsLookupBoundTest {
    /** What one lookup answers. */
    sealed interface Answer {
        /** A resolver that answers [records]. */
        data class Found(val records: List<SrvRecord>) : Answer

        /** A resolver that does not answer: the lookup blocks until the test ends, or [HANG] at most. */
        data object Silent : Answer

        /** As [Silent], with a lookup that does not stop when it is interrupted. */
        data object Deaf : Answer
    }

    /**
     * One step of a row: a request for the peer's targets, one that waits for no lookup (it answers within
     * [LOOKUP_BOUND]), the records growing stale, or every target failing.
     */
    enum class Step { ASK, CACHED, AGE, UNREACHABLE }

    /**
     * A row: the peer's lookups answer [answers] in order, [steps] run on the caller's single thread, every request
     * answering within [BOUND] while a neighbour coroutine runs; the last request answers [targets], after [lookups]
     * lookups.
     */
    class Row(
        private val name: String,
        val answers: List<Answer>,
        val steps: List<Step>,
        val targets: List<URI>,
        val lookups: Int,
    ) {
        override fun toString(): String = name
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a lookup should run off the caller's thread, its caller leaving it after its bound`(row: Row) {
        val release = CountDownLatch(1)
        val lookups = AtomicInteger()
        val threads = ConcurrentLinkedQueue<String>()
        val lookup = SrvLookup {
            threads += Thread.currentThread().name
            when (val answer = row.answers[lookups.getAndIncrement()]) {
                is Answer.Found -> answer.records
                Answer.Silent -> emptyList<SrvRecord>().also { silent(release) }
                Answer.Deaf -> emptyList<SrvRecord>().also { deaf(release) }
            }
        }
        val clock = TestTimeSource()
        val targets = targetsOf(lookup, clock)
        try {
            onCaller { caller ->
                var answered: List<URI> = emptyList()
                for (step in row.steps) {
                    when (step) {
                        Step.ASK -> answered = asked(caller, targets)
                        Step.CACHED -> answered = asked(caller, targets, LOOKUP_BOUND)
                        Step.AGE -> clock += DnsPeerTargets.REFRESH
                        Step.UNREACHABLE -> targets.unreachable(SERVICE, SERVICE)
                    }
                }
                answered.assert().containsExactlyElementsOf(row.targets)
            }
        } finally {
            release.countDown()
        }
        lookups.get().assert().describedAs("the lookups").isEqualTo(row.lookups)
        threads.assert().describedAs("the lookups' threads").doesNotContain(CALLER)
    }

    @Test
    fun `a lookup of the JDK's provider against a resolver that does not answer should cost its caller the bound`() {
        DatagramSocket(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).use { resolver ->
            val lookup = JndiSrvLookup(Path.of("absent-resolv.conf")) {
                JndiSrvLookup.records(it, mapOf("java.naming.provider.url" to "dns://127.0.0.1:${resolver.localPort}"))
            }
            val targets = targetsOf(lookup, TestTimeSource())
            onCaller { caller -> asked(caller, targets).assert().isEmpty() }
        }
    }

    companion object {
        private const val SERVICE = "eshop-ordering"
        private const val CALLER = "caller"
        private val LOOKUP_BOUND = 300.milliseconds

        /** What a caller waits at most: the lookup's bound, with room for a slow machine. */
        private val BOUND = 2_000.milliseconds

        /** How long a lookup that does not answer blocks: past [BOUND], so a caller that waits for it shows. */
        private val HANG = 4_000.milliseconds

        private val NODE = SrvRecord(0, 100, 9093, "192-168-0-1.eshop-ordering-cluster.default.svc.cluster.local.")
        private val NODE_URI = URI.create("http://192-168-0-1.eshop-ordering-cluster.default.svc.cluster.local:9093")
        private val MOVED = SrvRecord(0, 100, 9093, "192-168-0-2.eshop-ordering-cluster.default.svc.cluster.local.")
        private val MOVED_URI = URI.create("http://192-168-0-2.eshop-ordering-cluster.default.svc.cluster.local:9093")

        private fun targetsOf(lookup: SrvLookup, clock: TestTimeSource): DnsPeerTargets = DnsPeerTargets(
            DnsPeerDiscovery.DEFAULT_NAME_TEMPLATE,
            lookup,
            namespace = "default",
            clock = clock,
            lookupTimeout = LOOKUP_BOUND,
        )

        /** Runs [block] on the caller's single thread, as a server's event loop runs a route. */
        @OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
        private fun onCaller(block: suspend CoroutineScope.(ExecutorCoroutineDispatcher) -> Unit) =
            newSingleThreadContext(CALLER).use { caller -> runBlocking(caller) { block(caller) } }

        /**
         * The peer's targets, asked on [caller], which serves a neighbour coroutine meanwhile: the neighbour within
         * [BOUND], the answer [within].
         */
        private suspend fun CoroutineScope.asked(
            caller: ExecutorCoroutineDispatcher,
            targets: DnsPeerTargets,
            within: Duration = BOUND,
        ): List<URI> {
            val started = TimeSource.Monotonic.markNow()
            var neighbour: TimeSource.Monotonic.ValueTimeMark? = null
            val answered = async(caller) { targets.targetsOf(SERVICE, SERVICE) }
            launch(caller) { neighbour = TimeSource.Monotonic.markNow() }
            val answer = answered.await()
            val took = started.elapsedNow()
            // The caller's thread served its neighbour while the lookup ran, not after it.
            (neighbour!! - started).assert().describedAs("the neighbour's wait").isLessThan(BOUND)
            took.assert().describedAs("the caller's wait").isLessThan(within)
            return answer
        }

        /** Blocks until [release], or [HANG] at most. */
        private fun silent(release: CountDownLatch) {
            release.await(HANG.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        }

        /** Blocks until [release], or [HANG] at most, through every interrupt. */
        private fun deaf(release: CountDownLatch) {
            val until = TimeSource.Monotonic.markNow() + HANG
            while (release.count > 0 && until.hasNotPassedNow()) {
                try {
                    release.await(until.elapsedNow().absoluteValue.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    // A lookup that does not stop when it is given up.
                }
            }
        }

        private fun found(vararg records: SrvRecord) = Answer.Found(records.toList())

        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row(
                "#7516 a resolver that does not answer, nothing found before",
                listOf(Answer.Silent),
                listOf(Step.ASK),
                emptyList(),
                1,
            ),
            Row(
                "#7516 a lookup that does not stop when given up costs its caller the bound only",
                listOf(Answer.Deaf),
                listOf(Step.ASK),
                emptyList(),
                1,
            ),
            Row(
                "#7516 a resolver that stops answering answers what was last found",
                listOf(found(NODE), Answer.Silent),
                listOf(Step.ASK, Step.AGE, Step.ASK),
                listOf(NODE_URI),
                2,
            ),
            Row(
                "#7516 a peer not reached while its lookup runs is not looked up again at once",
                listOf(Answer.Silent, Answer.Silent),
                listOf(Step.ASK, Step.UNREACHABLE, Step.CACHED),
                emptyList(),
                1,
            ),
            Row(
                "#7516 a lookup left running is waited for, not started again",
                listOf(Answer.Silent, found(NODE)),
                listOf(Step.ASK, Step.AGE, Step.ASK),
                emptyList(),
                1,
            ),
            Row(
                "a lookup that did not answer is not tried again before its records are stale",
                listOf(Answer.Silent, found(NODE)),
                listOf(Step.ASK, Step.CACHED),
                emptyList(),
                1,
            ),
            Row("a resolver that answers", listOf(found(NODE)), listOf(Step.ASK), listOf(NODE_URI), 1),
            Row(
                "a resolver that answers again, with the nodes moved",
                listOf(found(NODE), found(MOVED)),
                listOf(Step.ASK, Step.AGE, Step.ASK),
                listOf(MOVED_URI),
                2,
            ),
        )
    }
}
