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

package me.ahoo.wow.runtime.wait

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.runtime.cluster.CommandRouter
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap

/**
 * The commands this coordinator sent whose outcome is not known yet, as they were admitted (#11058): one running here
 * or on the owner of its partition, whether or not anyone still waits for it, one the node tries again
 * ([AcceptedCommands]), and one whose answer was lost. The log holds none of them, so what refuses a retry of a request
 * by its body ([me.ahoo.wow.runtime.admission.RefusedRetries]) asks here too: "refused" may be false a moment later.
 * The retry is then run as the command admitted before, which waits in its aggregate's lane behind the first attempt
 * and is its duplicate, or commits what was admitted when that attempt ended without a commit.
 *
 * - **Whose** ([Key]): only the sender of the very command finds it. The whole of what tells senders and commands apart
 *   is the key, not a check on what was found, so another's command under the same request id neither finds this one nor
 *   takes its place.
 * - **How long**: until none of its attempts runs and none is in doubt ([End]). An attempt that settles ends the doubt
 *   about those before it: the kernel looked the request id up. One that failed for sure (busy, contended, closing)
 *   says so of itself alone.
 * - **How many**: those running are bounded by what the node runs at once. Of those in doubt the last [capacity] are
 *   kept, whose senders may never ask again; the oldest is forgotten first, with a WARN line, at most one a minute.
 *
 * It is this node's memory: a retry on another node, or after a restart, does not find the command, nor one sent
 * through a command topic, whose intake runs it. That retry is refused, as it was before.
 */
internal class UnsettledCommands(
    private val clock: Clock = Clock.systemUTC(),
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    private val sent = ConcurrentHashMap<Key, Sent>()

    /** Those of [sent] in doubt, the oldest first; its own lock, never taken while an entry of [sent] is computed. */
    private val doubts = LinkedHashSet<Sent>()
    private var forgotten = 0L
    private var warnedAt: Long? = null

    /** The commands remembered now. */
    val size: Int get() = sent.size

    /** [router], each command it routes remembered until its outcome is known. */
    fun remembering(router: CommandRouter): CommandRouter = CommandRouter { model, command, wait, local ->
        during(command, ::endOf) { router.route(model, command, wait, local) }
    }

    /**
     * Runs [block], which tries [command] any number of times through a [remembering] router: it is remembered between
     * two attempts as well, however the first one ended.
     */
    suspend fun retrying(command: Command<*>, block: suspend () -> Unit) = during(command, { End.NOTHING }, block)

    /**
     * What was admitted of [retry]'s request before and may commit still, null when nothing is known of it, or when it
     * is another's: [retry] with the body, the aggregate and the facts that command was admitted with, and its own
     * command id and wait plan, since its sender waits for this attempt.
     */
    fun <C : Any> admitted(retry: Command<C>): Command<C>? {
        val key = Key(retry)
        val command = sent[key]?.command
            // A retry may name the aggregate admission chose, which the first attempt's answer told its sender.
            ?: sent[Key(retry, named = null)]?.command?.takeIf { it.ref == retry.ref }
            ?: return null
        @Suppress("UNCHECKED_CAST") // The key holds the body's class.
        return (command as Command<C>).copyWith(id = retry.id, wait = retry.wait)
    }

    private suspend fun <T> during(command: Command<*>, endOf: (T) -> End, block: suspend () -> T): T {
        val entry = sent.compute(Key(command)) { key, known ->
            (known ?: Sent(key, command)).also { it.running++ }
        }!!
        var end = End.IN_DOUBT
        try {
            return block().also { end = endOf(it) }
        } finally {
            ended(entry, end)
        }
    }

    private fun ended(entry: Sent, end: End) {
        var doubted = false
        sent.computeIfPresent(entry.key) { _, _ ->
            doubted = entry.inDoubt
            entry.running--
            when (end) {
                End.SETTLED -> entry.inDoubt = false
                End.IN_DOUBT -> entry.inDoubt = true
                End.NOTHING -> Unit
            }
            entry.takeIf { it.running > 0 || it.inDoubt }
        }
        if (doubted || end == End.IN_DOUBT) {
            bound(entry)
        }
    }

    /** Counts [entry] among the [doubts] if it is one by now, and forgets the oldest past [capacity]. */
    private fun bound(entry: Sent) = synchronized(doubts) {
        // By what it is now, not by what its caller made it: whoever changes it next comes here after this.
        if (!entry.inDoubt) {
            doubts.remove(entry)
        } else if (doubts.add(entry) && doubts.size > capacity) {
            forget(doubts.removeFirst())
        }
    }

    private fun forget(oldest: Sent) {
        sent.computeIfPresent(oldest.key) { _, now ->
            if (now === oldest) {
                oldest.inDoubt = false
                oldest.takeIf { it.running > 0 }
            } else {
                // It settled a moment ago, and its request was sent anew.
                now
            }
        }
        forgotten++
        val time = clock.millis()
        if (warnedAt.let { it == null || time - it >= WARN_INTERVAL_MILLIS }) {
            warnedAt = time
            logger.warn {
                "The outcome of more than $capacity commands sent by this node is not known; it has forgotten " +
                    "$forgotten of them, the oldest first, now command ${oldest.command.id} (request " +
                    "${oldest.command.requestId}) on ${oldest.command.ref}. A retry of one that its validators " +
                    "refuse by now is answered as refused, though the command may commit still."
            }
        }
    }

    /** What an attempt says of its request once it ended. */
    private enum class End {
        /** The request is decided: committed, unchanged, or rejected by its aggregate. */
        SETTLED,

        /** The attempt may have committed, or may commit still. */
        IN_DOUBT,

        /** The attempt did nothing, and does not know what an earlier one did. */
        NOTHING,
    }

    /** One request's command, as it was first admitted; its fields change only while its entry is computed. */
    private class Sent(val key: Key, val command: Command<*>) {
        var running = 0

        /** Read outside it too ([bound]). */
        @Volatile
        var inDoubt = false
    }

    /**
     * What makes two commands attempts of one request by one sender: the request id in its type and tenant, the kind of
     * command, the aggregate it [named] (null when admission chose it), and everything known of who sent it. A caller
     * alone would not do: moved to its target, a caller of one tenant equals the same subject's of another, whom only
     * the operator tells apart, and a command a service made has no caller but a causation.
     */
    private class Key(
        private val command: Command<*>,
        private val named: String? = command.ref.id.takeIf { command.ref.isAssigned && !command.assigned },
    ) {
        override fun hashCode(): Int = command.requestId.hashCode()

        override fun equals(other: Any?): Boolean = this === other || other is Key && isOf(other)

        private fun isOf(other: Key): Boolean = command.requestId == other.command.requestId &&
            named == other.named &&
            command.ref.type == other.command.ref.type &&
            command.ref.tenantId == other.command.ref.tenantId &&
            command.body.javaClass == other.command.body.javaClass &&
            command.scope == other.command.scope &&
            command.caller == other.command.caller &&
            command.operator == other.command.operator &&
            command.causation == other.command.causation
    }

    companion object {
        /** As many as a node runs at once by default ([me.ahoo.wow.runtime.ExecutorOptions.maxInFlight]). */
        const val DEFAULT_CAPACITY: Int = 4_096
        private const val WARN_INTERVAL_MILLIS = 60_000L
        private val logger = KotlinLogging.logger {}

        private fun endOf(settlement: Settlement): End {
            val result = settlement.committed
            return when (result.status) {
                CommandResult.Status.UNKNOWN -> End.IN_DOUBT
                CommandResult.Status.FAILED -> when (result.error?.code) {
                    ResultCodes.UNKNOWN -> End.IN_DOUBT
                    else -> End.NOTHING
                }
                // A body its owner does not read is refused at ACCEPTED: no request id was looked up (#10749).
                else -> if (result.hop.stage == Stage.ACCEPTED) End.NOTHING else End.SETTLED
            }
        }
    }
}
