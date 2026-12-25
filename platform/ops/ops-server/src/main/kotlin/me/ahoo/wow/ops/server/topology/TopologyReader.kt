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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.ops.api.topology.SyncTopology
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.Status
import org.springframework.context.SmartLifecycle
import tools.jackson.core.JacksonException
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Periodically reads each configured peer context's Manifest (from `wow.peers.<context>` with `contract: manifest`),
 * together with the ops node's own local [Manifest], maps each context to [SyncTopology], and records it on the
 * `ops.topology` aggregate in process.
 *
 * Each healthy context is read every [interval] (5 minutes by default); a context that fails or has not been read yet
 * is retried every [retryInterval] (1 minute by default). Per-context freshness is kept in memory for [reads] and
 * [health] (`opsTopology`): a failed read preserves the last recorded topology, reports `DEGRADED` naming the failing
 * context(s) without affecting readiness, and clears as soon as the context reads cleanly again.
 */
class TopologyReader(
    private val ownManifest: () -> Manifest?,
    private val peerContexts: () -> Set<String>,
    private val readPeer: suspend (context: String) -> Manifest,
    private val sync: suspend (context: String, command: SyncTopology) -> Unit,
    private val launch: (loop: String, round: suspend () -> Boolean) -> Job,
    private val standby: () -> Boolean = { false },
    private val interval: Duration = DEFAULT_INTERVAL,
    private val retryInterval: Duration = DEFAULT_RETRY_INTERVAL,
    private val clock: Clock = Clock.systemUTC(),
    private val time: TimeSource = TimeSource.Monotonic,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : SmartLifecycle {
    private data class ContextState(
        val lastReadAt: Long? = null,
        val failure: String? = null,
        val nextDue: TimeMark? = null,
    )

    private val states = ConcurrentHashMap<String, ContextState>()

    @Volatile
    private var ownContexts: Set<String> = emptySet()

    @Volatile
    private var trackedContexts: List<String> = emptyList()

    @Volatile
    private var attempted = false

    @Volatile
    private var running = false

    @Volatile
    private var job: Job? = null

    override fun start() {
        if (running) return
        val local = ownManifest()?.contexts?.map { it.name }?.toSet().orEmpty()
        ownContexts = local
        val peers = peerContexts().filterNot { it in local }
        trackedContexts = (local + peers).sorted()
        trackedContexts.forEach { context -> states.putIfAbsent(context, ContextState()) }
        if (trackedContexts.isEmpty()) {
            attempted = true
            running = true
            return
        }
        running = true
        job = launch(LOOP_NAME) {
            runRound()
            if (!running) return@launch false
            delay(nextDelay())
            running
        }
    }

    override fun stop() {
        running = false
        job?.cancel()
        job = null
    }

    override fun isRunning(): Boolean = running

    override fun getPhase(): Int = SmartLifecycle.DEFAULT_PHASE

    /** Returns every tracked context's in-memory read freshness and active failure code. */
    fun reads(): TopologyReads = TopologyReads(
        trackedContexts.map { context ->
            val state = states[context]
            TopologyRead(
                context = context,
                lastReadAt = state?.lastReadAt,
                failure = state?.failure,
            )
        },
    )

    /** Health of the ops topology reader (`opsTopology`): `UNKNOWN` before first pass or in standby, `UP` when all succeed, else `DEGRADED`. */
    fun health(): Health {
        if (standby()) {
            return Health.unknown()
                .withDetail("reason", "node is in standby")
                .build()
        }
        val contexts = trackedContexts
        val failing = contexts.filter { states[it]?.failure != null }
        if (failing.isNotEmpty()) {
            return Health.status(DEGRADED)
                .withDetail("contexts", contexts.size)
                .withDetail("failing", failing)
                .build()
        }
        if (!attempted) {
            return Health.unknown()
                .withDetail("reason", "first topology read has not completed yet")
                .build()
        }
        return Health.up().withDetail("contexts", contexts.size).build()
    }

    internal suspend fun runRound() {
        if (standby()) return
        withContext(io) {
            val contexts = trackedContexts
            val localDue = mutableListOf<Pair<String, ContextState>>()
            val peerDue = mutableListOf<Pair<String, ContextState>>()
            for (context in contexts) {
                val current = states[context] ?: ContextState()
                val due = current.nextDue
                if (due == null || due.hasPassedNow()) {
                    if (context in ownContexts) {
                        localDue += context to current
                    } else {
                        peerDue += context to current
                    }
                }
            }
            for ((context, state) in localDue) {
                if (!running) return@withContext
                pollContext(context, state)
            }
            if (peerDue.isNotEmpty() && running) {
                val permits = Semaphore(MAX_CONCURRENCY)
                coroutineScope {
                    peerDue.map { (context, state) ->
                        async {
                            permits.withPermit {
                                if (running) {
                                    pollContext(context, state)
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
            attempted = true
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun pollContext(context: String, previous: ContextState) {
        val manifest = if (context in ownContexts) {
            ownManifest() ?: return
        } else {
            try {
                readPeer(context)
            } catch (timeout: TimeoutCancellationException) {
                recordFailure(context, previous, TopologyReadFailure.UNREACHABLE, reasonOf(timeout))
                return
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                recordFailure(context, previous, TopologyReadFailure.UNREACHABLE, reasonOf(cancelled))
                return
            } catch (failure: Exception) {
                recordFailure(context, previous, readFailureCode(failure), reasonOf(failure))
                return
            }
        }

        val now = clock.millis()
        val command = TopologyContexts.syncCommand(manifest, context, now)
        if (command == null) {
            recordFailure(
                context,
                previous,
                TopologyReadFailure.NOT_SERVED,
                "Manifest does not declare context '$context'",
            )
            return
        }

        try {
            sync(context, command)
        } catch (timeout: TimeoutCancellationException) {
            recordFailure(context, previous, TopologyReadFailure.NOT_RECORDED, reasonOf(timeout))
            return
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            recordFailure(context, previous, TopologyReadFailure.NOT_RECORDED, reasonOf(cancelled))
            return
        } catch (failure: Exception) {
            recordFailure(context, previous, TopologyReadFailure.NOT_RECORDED, reasonOf(failure))
            return
        }

        val shortDigest = command.digest.take(DIGEST_SHOWN)
        if (previous.failure != null) {
            logger.info { "Topology read of context '$context' recovered (digest=$shortDigest)." }
        } else if (previous.lastReadAt == null) {
            logger.info { "Synced static topology of context '$context' (digest=$shortDigest)." }
        }
        states[context] = ContextState(
            lastReadAt = now,
            failure = null,
            nextDue = time.markNow() + interval,
        )
    }

    private fun recordFailure(context: String, previous: ContextState, code: String, reason: String) {
        if (previous.failure != code) {
            logger.warn { "Topology read of context '$context' failed ($code): $reason." }
        } else {
            logger.debug { "Topology read of context '$context' still failing ($code): $reason." }
        }
        states[context] = ContextState(
            lastReadAt = previous.lastReadAt,
            failure = code,
            nextDue = time.markNow() + retryInterval,
        )
    }

    private fun nextDelay(): Duration {
        val remaining = trackedContexts.mapNotNull { context ->
            states[context]?.nextDue?.let { due -> -due.elapsedNow() }
        }.minOrNull() ?: retryInterval
        return remaining.coerceAtLeast(MIN_WAIT)
    }

    private fun readFailureCode(failure: Exception): String = when {
        failure is WowProblemException &&
            failure.retry == RetryAdvice.NONE &&
            failure.status in HTTP_CLIENT_MIN..HTTP_CLIENT_MAX ->
            TopologyReadFailure.REFUSED

        failure is WowProblemException &&
            failure.retry == RetryAdvice.NONE &&
            failure.status == HTTP_BAD_GATEWAY ->
            TopologyReadFailure.INVALID

        failure is JacksonException ||
            failure is IllegalArgumentException ||
            failure is NullPointerException ->
            TopologyReadFailure.INVALID

        else -> TopologyReadFailure.UNREACHABLE
    }

    private fun reasonOf(failure: Throwable): String {
        val text = failure.message ?: failure.javaClass.simpleName
        if (text.length <= MAX_REASON) return text
        val end = if (Character.isHighSurrogate(text[MAX_REASON - 1])) MAX_REASON - 1 else MAX_REASON
        return text.substring(0, end)
    }

    companion object {
        const val LOOP_NAME: String = "ops topology"
        val DEFAULT_INTERVAL: Duration = 5.minutes
        val DEFAULT_RETRY_INTERVAL: Duration = 1.minutes
        val DEGRADED: Status = Status("DEGRADED")

        private val MIN_WAIT: Duration = 10.milliseconds
        private const val MAX_CONCURRENCY = 8
        private const val MAX_REASON = 256
        private const val DIGEST_SHOWN = 12
        private const val HTTP_CLIENT_MIN = 400
        private const val HTTP_CLIENT_MAX = 499
        private const val HTTP_BAD_GATEWAY = 502
        private val logger = KotlinLogging.logger {}
    }
}
