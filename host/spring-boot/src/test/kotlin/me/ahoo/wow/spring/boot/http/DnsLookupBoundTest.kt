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

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

/**
 * The rule of a peer's SRV lookup ([DnsPeerTargets]): it never runs on the caller's thread, a server's event loop
 * for a route's peer call, and a resolver that does not answer costs the caller the lookup's bound at most, the peer
 * answering what was last found, as a lookup that fails does (#7516). A resolver that answers is used as before.
 */
class DnsLookupBoundTest {
    /**
     * A row: the peer's first lookup answers [first] (none: it does not answer), and, when [second] is given, the next
     * one, once the records are stale, answers it (none: it does not answer). The caller's single thread runs a
     * neighbour coroutine meanwhile; the peer answers [answers], within [BOUND] of a lookup that does not answer.
     */
    class Row(
        private val name: String,
        val first: List<SrvRecord>?,
        val second: List<SrvRecord>?,
        val stale: Boolean,
        val answers: List<URI>,
    ) {
        override fun toString(): String = name
    }

    @OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class)
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a lookup runs off the caller's thread, within its bound`(row: Row) {
        val release = CountDownLatch(1)
        var lookups = 0
        val lookup = SrvLookup {
            val answer = if (lookups++ == 0) row.first else row.second
            // A resolver that does not answer: the lookup blocks until the test ends, or HANG at most.
            answer ?: emptyList<SrvRecord>().also { release.await(HANG.inWholeMilliseconds, TimeUnit.MILLISECONDS) }
        }
        val clock = TestTimeSource()
        val targets = targetsOf(lookup, clock)
        newSingleThreadContext("caller").use { caller ->
            try {
                runBlocking(caller) {
                    if (row.stale) {
                        targets.targetsOf(SERVICE, SERVICE)
                        clock += DnsPeerTargets.REFRESH
                    }
                    val started = TimeSource.Monotonic.markNow()
                    var neighbour: TimeSource.Monotonic.ValueTimeMark? = null
                    val answered = async { targets.targetsOf(SERVICE, SERVICE) }
                    launch { neighbour = TimeSource.Monotonic.markNow() }
                    val answer = answered.await()
                    val took = started.elapsedNow()
                    // The caller's thread served its neighbour while the lookup ran, not after it.
                    (neighbour!! - started).assert().describedAs("the neighbour's wait").isLessThan(BOUND)
                    took.assert().describedAs("the caller's wait").isLessThan(BOUND)
                    answer.assert().containsExactlyElementsOf(row.answers)
                }
            } finally {
                release.countDown()
            }
        }
    }

    companion object {
        private const val SERVICE = "eshop-ordering"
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

        @JvmStatic
        fun rows(): List<Row> = listOf(
            Row("#7516 a resolver that does not answer, nothing found before", null, null, false, emptyList()),
            Row(
                "#7516 a resolver that stops answering answers what was last found",
                listOf(NODE),
                null,
                true,
                listOf(NODE_URI),
            ),
            Row("a resolver that answers", listOf(NODE), null, false, listOf(NODE_URI)),
            Row(
                "a resolver that answers again, with the nodes moved",
                listOf(NODE),
                listOf(MOVED),
                true,
                listOf(MOVED_URI)
            ),
        )
    }
}
