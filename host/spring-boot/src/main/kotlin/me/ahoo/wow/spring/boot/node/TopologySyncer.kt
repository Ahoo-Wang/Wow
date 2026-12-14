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

package me.ahoo.wow.spring.boot.node

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.wire.CallHeader
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.internal.BoundedHttpExchange
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.truncateUtf16
import org.springframework.context.SmartLifecycle
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Clock
import java.time.Duration
import kotlin.time.toKotlinDuration

/**
 * Syncs each context of this node's [Manifest] to the ops service over its internal HTTP port on startup,
 * asynchronously and without blocking node readiness. Transient failures are retried with exponential backoff until
 * synced or the node stops; non-retryable 4xx responses are logged once and not retried.
 */
@InternalWowApi
class TopologySyncer(
    private val service: String,
    private val manifest: Manifest,
    private val enabled: Boolean,
    private val automatic: Boolean,
    private val resolveTargets: suspend () -> List<URI>,
    private val markUnreachable: () -> Unit = {},
    private val opsContext: String,
    private val httpClient: HttpClient,
    private val timeout: Duration,
    private val initialBackoff: Duration,
    private val maxBackoff: Duration,
    private val clock: Clock = Clock.systemUTC(),
    private val ids: GlobalIdGenerator = GlobalIdGenerator.UUID_V7,
) : SmartLifecycle {
    @Volatile
    private var running = false

    @Volatile
    private var scope: CoroutineScope? = null

    override fun start() {
        if (!enabled) return
        val payloads = TopologyPayload.buildAll(manifest, service, clock.millis())
        if (payloads.isEmpty()) return
        val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = syncScope
        running = true
        payloads.forEach { payload ->
            syncScope.launch { syncWithRetry(payload) }
        }
    }

    override fun stop() {
        running = false
        scope?.cancel("TopologySyncer stopped.")
        scope = null
    }

    override fun isRunning(): Boolean = running

    override fun getPhase(): Int = WowLifecycles.NODE_PHASE + PHASE_OFFSET

    private suspend fun syncWithRetry(payload: ContextSyncPayload) {
        val requestId = ids.next()
        var backoffMs = initialBackoff.toMillis()
        val maxBackoffMs = maxBackoff.toMillis()
        while (running) {
            when (val lookup = lookupTargets(payload.contextName)) {
                Lookup.Stop -> return
                is Lookup.Retry -> {
                    logger.debug {
                        "Static topology sync of context '${payload.contextName}' deferred " +
                            "(${lookup.reason}); retrying in ${backoffMs}ms."
                    }
                }

                is Lookup.Ready -> {
                    when (val attempt = tryTargets(lookup.targets, payload, requestId)) {
                        Attempt.Done -> return
                        is Attempt.Retry -> {
                            markUnreachable()
                            logger.debug {
                                "Static topology sync of context '${payload.contextName}' failed " +
                                    "(${attempt.reason}); retrying in ${backoffMs}ms."
                            }
                        }
                    }
                }
            }
            delay(backoffMs)
            backoffMs = minOf(backoffMs * 2, maxBackoffMs)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun lookupTargets(contextName: String): Lookup = try {
        val targets = resolveTargets()
        if (targets.isEmpty()) Lookup.Retry("no ops endpoint discovered yet") else Lookup.Ready(targets)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (misconfigured: IllegalStateException) {
        if (automatic) {
            logger.debug {
                "Skipping static topology sync of context '$contextName': ${misconfigured.message}"
            }
        } else {
            logger.warn {
                "Cannot resolve ops endpoint for static topology sync of context '$contextName': " +
                    "${misconfigured.message}"
            }
        }
        Lookup.Stop
    } catch (failure: Exception) {
        Lookup.Retry(failure.message ?: failure.javaClass.simpleName)
    }

    private suspend fun tryTargets(targets: List<URI>, payload: ContextSyncPayload, requestId: String): Attempt {
        var lastReason = "no reachable target"
        for (baseUrl in targets) {
            if (!running) return Attempt.Done
            val endpoint = endpointOf(baseUrl, opsContext, payload.contextName)
            val shown = shownEndpoint(endpoint)
            when (val outcome = sendOnce(endpoint, payload, requestId)) {
                Outcome.Synced -> {
                    logger.info {
                        "Synced static topology of context '${payload.contextName}' " +
                            "(digest=${payload.digest.take(12)}) to $shown."
                    }
                    return Attempt.Done
                }

                is Outcome.Rejected -> {
                    logger.warn {
                        "Ops rejected static topology sync of context '${payload.contextName}' at $shown " +
                            "(status=${outcome.status}): ${outcome.body}"
                    }
                    return Attempt.Done
                }

                is Outcome.Retryable -> {
                    lastReason = "$shown (${outcome.reason})"
                }
            }
        }
        return Attempt.Retry(lastReason)
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun sendOnce(endpoint: URI, payload: ContextSyncPayload, requestId: String): Outcome = try {
        val commandId = ids.next()
        val callWire = CallWire(
            commandId = commandId,
            tenantId = Caller.PLATFORM_TENANT,
            causation = Causation(commandId, commandId),
            operator = Caller.ofService(service, Caller.PLATFORM_TENANT).toOperator(),
        )
        val callHeader = CallHeader.encode(WowJson.mapper.writeValueAsBytes(callWire))
        val request = HttpRequest.newBuilder(endpoint)
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .header(WowHeaders.SERVICE, service)
            .header(WowHeaders.CALL, callHeader)
            .header(WowHeaders.REQUEST_ID, requestId)
            .header(WowHeaders.WAIT, "snapshot")
            .POST(HttpRequest.BodyPublishers.ofByteArray(payload.body))
            .build()
        val response = BoundedHttpExchange.sendString(
            client = httpClient,
            request = request,
            timeout = timeout.toKotlinDuration(),
            maxBytes = MAX_RESPONSE_BYTES,
        ) { "Ops topology sync to ${shownEndpoint(endpoint)} timed out after $timeout." }
        val status = response.statusCode()
        when {
            status in HTTP_OK_MIN..HTTP_OK_MAX -> Outcome.Synced
            status == HTTP_REQUEST_TIMEOUT || status == HTTP_TOO_MANY_REQUESTS || status >= HTTP_SERVER_ERROR ->
                Outcome.Retryable("HTTP $status")

            else -> Outcome.Rejected(status, response.body().truncateUtf16(MAX_ERROR_BODY))
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Outcome.Retryable(failure.message ?: failure.javaClass.simpleName)
    }

    private sealed interface Lookup {
        data class Ready(val targets: List<URI>) : Lookup
        data class Retry(val reason: String) : Lookup
        data object Stop : Lookup
    }

    private sealed interface Attempt {
        data object Done : Attempt
        data class Retry(val reason: String) : Attempt
    }

    private sealed interface Outcome {
        data object Synced : Outcome
        data class Rejected(val status: Int, val body: String) : Outcome
        data class Retryable(val reason: String) : Outcome
    }

    internal companion object {
        private const val PHASE_OFFSET = 512
        private const val HTTP_OK_MIN = 200
        private const val HTTP_OK_MAX = 299
        private const val HTTP_REQUEST_TIMEOUT = 408
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_SERVER_ERROR = 500
        private const val MAX_ERROR_BODY = 256
        private const val MAX_RESPONSE_BYTES = 4 * 1024
        private val logger = KotlinLogging.logger {}

        /**
         * [uri] without any user info in its authority: the JDK HTTP client ignores user info, so requests on the wire
         * are unchanged while runtime logs never carry credentials written into `wow.ops.topology.url` (#9298).
         * Inspects [URI.getRawAuthority] for `@` rather than [URI.getRawUserInfo] alone, because a registry-style
         * authority (such as a host with an underscore) leaves `rawUserInfo` null while keeping `user:pass@` in
         * `rawAuthority`.
         */
        internal fun stripUserInfo(uri: URI): URI {
            val authority = uri.rawAuthority ?: return uri
            if ('@' !in authority) return uri
            val stripped = buildString {
                uri.scheme?.let { append(it).append(':') }
                append("//").append(authority.substringAfterLast('@'))
                uri.rawPath?.let(::append)
                uri.rawQuery?.let { append('?').append(it) }
                uri.rawFragment?.let { append('#').append(it) }
            }
            return URI.create(stripped)
        }

        /** [uri] as text without any user info, query or fragment, safe for runtime logs (#9298). */
        internal fun shownEndpoint(uri: URI): String {
            val authority = uri.rawAuthority
                ?: return uri.toString().substringBefore('?').substringBefore('#')
            return buildString {
                uri.scheme?.let { append(it).append(':') }
                append("//").append(authority.substringAfterLast('@'))
                uri.rawPath?.let(::append)
            }
        }

        internal fun endpointOf(baseUrl: URI, opsContext: String, contextName: String): URI {
            val base = shownEndpoint(baseUrl).trimEnd('/')
            return URI.create("$base/$opsContext/topology/$contextName/sync-topology")
        }
    }
}
