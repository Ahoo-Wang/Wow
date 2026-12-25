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

package me.ahoo.wow.ops.server.topology

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.ops.api.topology.SyncTopology
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.health.contributor.Status
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

/** Unit tests for [TopologyReader]: polling cadence, health transitions, failure codes, and fatal error propagation. */
@OptIn(InternalWowApi::class)
class TopologyReaderTest {
    private val ownManifest = Manifest(
        service = ServiceInfo("ops-service", "1.0.0"),
        contexts = listOf(ContextManifest(name = "ops")),
    )

    private fun peerManifest(context: String, version: String = "1.0.0") = Manifest(
        service = ServiceInfo("$context-service", version),
        contexts = listOf(ContextManifest(name = context)),
    )

    private fun mutableClock(nowMillis: AtomicLong): Clock = object : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId) = this
        override fun instant() = Instant.ofEpochMilli(nowMillis.get())
    }

    @Test
    fun `reports UNKNOWN before first round, UP once all contexts succeed, DEGRADED on failure, and recovers`() =
        runBlocking {
            val nowMillis = AtomicLong(1_700_000_000_000L)
            val time = TestTimeSource()
            val synced = CopyOnWriteArrayList<Pair<String, SyncTopology>>()
            var orderingResult: () -> Manifest = { peerManifest("eshop-ordering", "1.0.0") }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val reader = TopologyReader(
                ownManifest = { ownManifest },
                peerContexts = { setOf("eshop-ordering") },
                readPeer = { orderingResult() },
                sync = { ctx, cmd -> synced += ctx to cmd },
                launch = { _, _ -> scope.launch { } },
                interval = 5.minutes,
                retryInterval = 1.minutes,
                clock = mutableClock(nowMillis),
                time = time,
                io = Dispatchers.Unconfined,
            )

            // Before start / first pass: UNKNOWN, lastReadAt is null.
            reader.health().status.assert().isEqualTo(Status.UNKNOWN)
            reader.start()
            reader.health().status.assert().isEqualTo(Status.UNKNOWN)
            reader.reads().contexts.assert().containsExactly(
                TopologyRead("eshop-ordering", null, null),
                TopologyRead("ops", null, null),
            )

            // Round 1: both succeed -> UP, both lastReadAt recorded.
            reader.runRound()
            reader.health().status.assert().isEqualTo(Status.UP)
            reader.reads().contexts.assert().containsExactly(
                TopologyRead("eshop-ordering", 1_700_000_000_000L, null),
                TopologyRead("ops", 1_700_000_000_000L, null),
            )
            synced.map { it.first }.assert().containsExactly("eshop-ordering", "ops")

            // Before 5 minutes pass: neither context is due yet.
            time += 4.minutes
            reader.runRound()
            synced.assert().hasSize(2)

            // After 5 minutes: peer fails with IOException -> DEGRADED naming eshop-ordering, lastReadAt preserved.
            time += 1.minutes
            nowMillis.addAndGet(300_000L)
            orderingResult = { throw IOException("Connection refused") }
            reader.runRound()
            val degraded = reader.health()
            degraded.status.assert().isEqualTo(TopologyReader.DEGRADED)
            degraded.details["failing"].assert().isEqualTo(listOf("eshop-ordering"))
            reader.reads().contexts.assert().containsExactly(
                TopologyRead("eshop-ordering", 1_700_000_000_000L, TopologyReadFailure.UNREACHABLE),
                TopologyRead("ops", 1_700_000_300_000L, null),
            )

            // Failed peer retries after 1 minute (not 5) and recovers -> UP, failure clears, lastReadAt advances.
            time += 1.minutes
            nowMillis.addAndGet(60_000L)
            orderingResult = { peerManifest("eshop-ordering", "2.0.0") }
            reader.runRound()
            reader.health().status.assert().isEqualTo(Status.UP)
            reader.reads().contexts.assert().containsExactly(
                TopologyRead("eshop-ordering", 1_700_000_360_000L, null),
                TopologyRead("ops", 1_700_000_300_000L, null),
            )
            synced.last().second.version.assert().isEqualTo("2.0.0")

            reader.stop()
            scope.cancel()
        }

    @Test
    fun `classifies refused, not-served, not-recorded, and timeout failures cleanly without advancing lastReadAt`() =
        runBlocking {
            val time = TestTimeSource()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            var failSync = false
            val reader = TopologyReader(
                ownManifest = { Manifest(contexts = emptyList()) },
                peerContexts = { setOf("a-refused", "b-wrong", "c-timeout", "d-sync") },
                readPeer = { ctx ->
                    when (ctx) {
                        "a-refused" -> throw WowProblemException(
                            code = "wow.auth.forbidden",
                            status = 403,
                            retry = RetryAdvice.NONE,
                            retryAfter = null,
                            message = "Forbidden",
                        )

                        "b-wrong" -> peerManifest("someone-else")
                        "c-timeout" -> withTimeout(1.milliseconds) { CompletableDeferred<Manifest>().await() }
                        "d-sync" -> peerManifest("d-sync")
                        else -> error("unexpected $ctx")
                    }
                },
                sync = { ctx, _ ->
                    if (failSync && ctx == "d-sync") throw IllegalStateException("store down")
                },
                launch = { _, _ -> scope.launch { } },
                interval = 5.minutes,
                retryInterval = 1.minutes,
                time = time,
                io = Dispatchers.Unconfined,
            )

            failSync = true
            reader.start()
            reader.runRound()
            reader.health().status.assert().isEqualTo(TopologyReader.DEGRADED)
            reader.reads().contexts.assert().containsExactly(
                TopologyRead("a-refused", null, TopologyReadFailure.REFUSED),
                TopologyRead("b-wrong", null, TopologyReadFailure.NOT_SERVED),
                TopologyRead("c-timeout", null, TopologyReadFailure.UNREACHABLE),
                TopologyRead("d-sync", null, TopologyReadFailure.NOT_RECORDED),
            )
            reader.stop()
            scope.cancel()
        }

    @Test
    fun `propagates fatal Error out of runRound so ServiceNode launchWorker marks liveness DOWN`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val reader = TopologyReader(
            ownManifest = { Manifest(contexts = emptyList()) },
            peerContexts = { setOf("eshop-ordering") },
            readPeer = { throw LinkageError("simulated fatal error") },
            sync = { _, _ -> },
            launch = { _, _ -> scope.launch { } },
            io = Dispatchers.Unconfined,
        )
        reader.start()
        assertThrows<LinkageError> { runBlocking { reader.runRound() } }
        reader.stop()
        scope.cancel()
    }
}
