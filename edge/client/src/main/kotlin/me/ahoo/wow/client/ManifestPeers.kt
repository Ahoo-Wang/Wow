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

package me.ahoo.wow.client

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.decide.requireUse
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.PublicRoutes
import tools.jackson.core.JacksonException
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The peers described by their Manifest alone (`wow.peers.<context>.contract: manifest`):
 * the [contexts] a [NamedCommand] is sent to, each one's Manifest read from its `GET /wow/manifest` on the port
 * [transport]'s mode calls, as the caller of the command that needs it, and kept for [ttl]. A command it does not
 * declare is read again once, for a peer deployed since, before it is refused.
 */
internal class ManifestPeers(
    val contexts: Set<String>,
    private val transport: HttpTransport,
    private val ttl: Duration = DEFAULT_TTL,
    private val time: TimeSource = TimeSource.Monotonic,
) {
    private class Read(val manifest: Manifest, val at: TimeMark) {
        @Volatile
        var missed: Boolean = false
    }

    private val reads = ConcurrentHashMap<String, Read>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    /** Whether [context] is a peer described by its Manifest. */
    fun describes(context: String): Boolean = context in contexts

    /** The Manifest of [context], read as [caller] asserting [call] in service mode, or kept from a read before. */
    suspend fun manifestOf(context: String, caller: Caller, call: CallWire?): Manifest {
        requireUse(describes(context)) {
            "$context is not described by its Manifest: list it in wow.peers with contract: manifest."
        }
        return (reads[context]?.takeIf { it.at.elapsedNow() < ttl } ?: fetch(context, caller, call)).manifest
    }

    /**
     * The command [command] is, in the Manifest of the context of [type], the aggregate type it is sent to, read as
     * [caller] asserting [call] in service mode; an [IllegalArgumentException] when the Manifest does not declare it.
     * The exception of a Manifest its peer answers with a problem names [requestId], the one the command's request gave:
     * nothing was sent, but an attempt before may have been, under it (#10682).
     */
    suspend fun commandOf(
        command: NamedCommand,
        type: AggregateType,
        caller: Caller,
        call: CallWire?,
        requestId: String? = null,
    ): CommandManifest {
        requireUse(command.aggregateType == type.toString()) {
            "The named command ${command.type} is not one of $type, the aggregate it is sent to."
        }
        val context = type.context
        val fresh = reads[context]?.takeIf { it.at.elapsedNow() < ttl }
        val read = fresh ?: fetch(context, caller, call, requestId)
        declared(read.manifest, command, type)?.let { return it }
        // A Manifest kept from before may not know a command the peer was deployed with since: read it again at most
        // once per TTL window, sharing concurrent refreshes across callers (#7997).
        if (fresh != null && !fresh.missed) {
            val refreshed = fetch(context, caller, call, requestId, replacing = fresh)
            declared(refreshed.manifest, command, type)?.let { return it }
            refreshed.missed = true
        } else {
            read.missed = true
        }
        throw Misuse.Argument("The Manifest of $context does not declare the command ${command.name} of $type.")
    }

    private fun declared(manifest: Manifest, command: NamedCommand, type: AggregateType): CommandManifest? =
        manifest.contexts.firstOrNull { it.name == type.context }
            ?.aggregates?.firstOrNull { it.name == type.name }
            ?.commands?.firstOrNull { it.name == command.name || command.name in it.aliases || command.type in it.aliases }

    private suspend fun fetch(
        context: String,
        caller: Caller,
        call: CallWire?,
        requestId: String? = null,
        replacing: Read? = null,
    ): Read {
        val lock = locks.computeIfAbsent(context) { Mutex() }
        return lock.withLock {
            val current = reads[context]
            if (current != null && current !== replacing && current.at.elapsedNow() < ttl) {
                return@withLock current
            }
            val request = PeerRequest(context = context, path = MANIFEST_PATH, caller = caller, call = call)
            val manifest = when (val answer = transport.exchange(request, Exchange.QUERY)) {
                is Answer.Ok -> readManifest(context, answer.value, requestId)
                is Answer.Problem -> throw answer.problem.exception("The Manifest of $context", requestId)
            }
            Read(manifest, time.markNow()).also { reads[context] = it }
        }
    }

    /**
     * Reads [body], answered 200 for [context]'s Manifest, translating any parse or structure failure (such as a proxy
     * sign-in page, non-object JSON, `null`, or a newer Manifest format) into a catalog problem naming the peer and
     * [requestId], never echoing body values (#11022).
     */
    private fun readManifest(context: String, body: ByteArray, requestId: String?): Manifest = try {
        val raw = requireNotNull(ClientJson.mapper.readValue(body, Map::class.java)) {
            "The answer holds null, not a Manifest."
        }
        ManifestTree.read(raw, ManifestTree.ReadMode.Lenient { peersLogger.warn { "The Manifest of $context: $it" } })
    } catch (invalid: JacksonException) {
        throw unreadableManifest(context, invalid, requestId)
    } catch (invalid: IllegalArgumentException) {
        throw unreadableManifest(context, invalid, requestId)
    }

    private fun unreadableManifest(context: String, cause: Throwable, requestId: String?): RuntimeException =
        PeerProblem(
            status = PeerProblem.BAD_GATEWAY,
            code = FrameworkCodes.QUERY_FAILED,
            detail = "The answer is no Manifest this client reads (${cause.javaClass.name}): a proxy or a sign-in " +
                "page may have answered in the peer's place, or the peer is newer than this client.",
            result = null,
            retry = RetryAdvice.NONE,
            retryAfter = null,
            cause = cause,
        ).exception("The Manifest of $context", requestId)

    companion object {
        /** How long a peer's Manifest is kept: a minute. */
        val DEFAULT_TTL: Duration = 1.minutes

        /** Where a node serves its Manifest, on either port. */
        const val MANIFEST_PATH: String = PublicRoutes.MANIFEST
    }
}

private val peersLogger = KotlinLogging.logger {}
