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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.runtime.cluster.CommandRouter
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.function.BiFunction
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * The commands this coordinator sent whose outcome is not known yet, as they were admitted (#11058): one running here
 * or on the owner of its partition, whether or not anyone still waits for it, one the node tries again
 * ([AcceptedCommands]), and one whose answer was lost. The log holds none of them, so what refuses a retry of a request
 * by its body ([me.ahoo.wow.runtime.admission.RefusedRetries]) asks here too: "refused" may be false a moment later.
 * The retry is then run as the command admitted before, which waits in its aggregate's lane behind the first attempt
 * and is its duplicate, or commits what was admitted when that attempt ended without a commit.
 *
 * - **Whose** ([Key]): only the sender of the very command finds it. The whole of what tells senders and commands
 *   apart is the key, not a check on what was found, so another's command under the same request id neither finds this
 *   one nor takes its place. Anonymous callers of one tenant and scope are equal, so one that sends the same command
 *   under the same request id is taken for the other, as it is once that command committed: the kernel answers a
 *   duplicate to whoever the scope and the access policy let reach the aggregate, and no policy tells equal callers
 *   apart.
 * - **How long**: until none of its attempts runs and none is in doubt ([End]). An attempt that settles ends the doubt
 *   about those before it: the kernel looked the request id up. One that failed for sure (busy, contended, closing)
 *   says so of itself alone. A doubt no attempt settles lapses [doubtTtl] after the last attempt that left one, never
 *   while an attempt runs: from then on a retry its validators refuse is refused, not run with a body of long ago.
 * - **How many**: those running are bounded by what the node runs at once. Of those in doubt the last [capacity] are
 *   kept; the oldest is forgotten first, with a WARN line, at most one a minute. What lapsed goes without a word, as
 *   the next commands are sent.
 *
 * It is this node's memory: a retry on another node, or after a restart, does not find the command, nor one sent
 * through a command topic, whose intake runs it. That holds for the `context.call` of another service's saga too: where
 * this service has several replicas, the caller goes through them in turn and passes over the one that did not answer
 * in time, so its retry mostly comes to a replica that knows nothing of the first attempt. Such a retry is refused, as
 * it was before, and a saga takes that for a rejection though the first attempt may commit still.
 */
internal class UnsettledCommands(
    private val clock: Clock = Clock.systemUTC(),
    private val capacity: Int = DEFAULT_CAPACITY,
    private val doubtTtl: Duration = DEFAULT_DOUBT_TTL,
) {
    /** Each command under itself, as its [Key]. */
    private val sent = ConcurrentHashMap<Key, Sent>()

    /** The doubts about them, the oldest first; its own lock, never taken while an entry of [sent] is computed. */
    private val doubts = LinkedHashSet<Doubt>()

    /** When the first of [doubts] lapses: all a command reads of them, so while there is none, no lock and no clock. */
    @Volatile
    private var firstLapse = NEVER
    private var forgotten = 0L
    private var warnedAt: Long? = null

    /** The commands remembered now. */
    val size: Int get() = sent.size

    /** [router], each command it routes remembered until its outcome is known. */
    fun remembering(router: CommandRouter): CommandRouter = CommandRouter { model, command, wait, local ->
        val entry = began(command)
        var end = End.IN_DOUBT
        try {
            router.route(model, command, wait, local).also { end = endOf(it) }
        } finally {
            ended(entry, end)
        }
    }

    /**
     * Launches [block] in [scope], which tries [command] any number of times through a [remembering] router: from before
     * this returns, the command is remembered until [block] ended, between two attempts as well, however one ended. A
     * [block] that never runs, its scope cancelled or its dispatcher refusing it, leaves nothing.
     */
    fun launchRetrying(
        command: Command<*>,
        scope: CoroutineScope,
        context: CoroutineContext,
        block: suspend CoroutineScope.() -> Unit,
    ) {
        val entry = began(command)
        // Started once it is watched: a coroutine that never runs has no finally of its own.
        val job = scope.launch(context, CoroutineStart.LAZY, block)
        job.invokeOnCompletion { ended(entry, End.NOTHING) }
        job.start()
    }

    /**
     * What was admitted of [retry]'s request before and may commit still, null when nothing is known of it, or when it
     * is another's: [retry] with the body, the aggregate and the facts that command was admitted with, and its own
     * command id and wait plan, since its sender waits for this attempt.
     */
    fun <C : Any> admitted(retry: Command<C>): Command<C>? {
        val command = known(Key(retry))
            // A retry may name the aggregate admission chose, which the first attempt's answer told its sender.
            ?: known(Key(retry, named = null))?.takeIf { it.ref == retry.ref }
            ?: return null
        @Suppress("UNCHECKED_CAST") // The key holds the body's class.
        return (command as Command<C>).copyWith(id = retry.id, wait = retry.wait)
    }

    private fun known(request: Key): Command<*>? {
        lapse(sent[request] ?: return null)
        return sent[request]?.command
    }

    /** An attempt of [command] begins: its entry, that of the attempts before it when there is one. */
    private fun began(command: Command<*>): Sent {
        if (firstLapse != NEVER && firstLapse <= clock.millis()) {
            synchronized(doubts) { prune() }
        }
        val fresh = Sent(command)
        lapse(sent.putIfAbsent(fresh, fresh) ?: return fresh)
        return sent.compute(fresh) { _, entry -> entry?.apply { running++ } ?: fresh }!!
    }

    private fun ended(entry: Sent, end: End) {
        when (end) {
            // Nearly every command ends in one of these two: they capture nothing, and are given as the BiFunction
            // they are, since Kotlin allocates an adapter for a lambda.
            End.SETTLED -> sent.computeIfPresent(entry, BiFunction { _, held -> held.settled() })
            End.NOTHING -> sent.computeIfPresent(entry, BiFunction { _, held -> held.left() })
            End.IN_DOUBT -> {
                val doubt = Doubt(entry, clock.millis() + doubtTtl.inWholeMilliseconds)
                var before: Doubt? = null
                sent.computeIfPresent(entry) { _, held ->
                    before = held.doubt
                    held.doubted(doubt)
                }
                before?.let(::count)
            }
        }
        entry.doubt?.let(::count)
    }

    /** Counts [doubt] among [doubts] while it is not over. */
    private fun count(doubt: Doubt) = synchronized(doubts) {
        // By what it is now, not by what its caller made it: whoever ends it, or replaces it, comes here after this.
        if (doubt.over) doubts.remove(doubt) else doubts.add(doubt)
        prune()
    }

    /** Ends the doubt about [entry] if it lapsed, wherever it stands: a clock set back puts one behind a later one. */
    private fun lapse(entry: Sent) {
        val doubt = entry.doubt ?: return
        if (doubt.lapsesAt <= clock.millis()) {
            forget(doubt)
            count(doubt)
        }
    }

    /** Forgets those of [doubts], whose lock is held, that lapsed, then the oldest past [capacity]. */
    private fun prune() {
        val now = clock.millis()
        while (doubts.isNotEmpty() && doubts.first().lapsesAt <= now) {
            forget(doubts.removeFirst())
        }
        if (doubts.size > capacity) {
            val oldest = doubts.removeFirst()
            forget(oldest)
            warnForgotten(oldest.about.command, now)
        }
        firstLapse = doubts.firstOrNull()?.lapsesAt ?: NEVER
    }

    /** Ends [doubt], and forgets its command unless an attempt of it runs. */
    private fun forget(doubt: Doubt) {
        sent.computeIfPresent(doubt.about) { _, entry ->
            doubt.over = true
            // Another entry, which stays, when the one in doubt settled a moment ago and its request was sent anew.
            entry.remembered()
        }
    }

    private fun warnForgotten(oldest: Command<*>, now: Long) {
        forgotten++
        if (warnedAt.let { it == null || now - it >= WARN_INTERVAL_MILLIS }) {
            warnedAt = now
            logger.warn {
                "The outcome of more than $capacity commands sent by this node is not known; it has forgotten " +
                    "$forgotten of them, the oldest first, now command ${oldest.id} (request " +
                    "${oldest.requestId}) on ${oldest.ref}. A retry of one that its validators " +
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

    /** That an attempt of [about] may have committed, or may commit still, until [lapsesAt] or it is [over]. */
    private class Doubt(val about: Sent, val lapsesAt: Long) {
        /** Settled, lapsed, forgotten or followed by a later one: set once, while its entry is computed. */
        @Volatile
        var over = false
    }

    /**
     * What makes two commands attempts of one request by one sender: the request id in its type and tenant, the kind of
     * command, the aggregate it [named] (null when admission chose it), and everything known of who sent it. A caller
     * alone would not do: moved to its target, a caller of one tenant equals the same subject's of another, whom only
     * the operator tells apart, and a command a service made has no caller but a causation.
     */
    private open class Key(
        val command: Command<*>,
        private val named: String? = command.ref.id.takeIf { command.ref.isAssigned && !command.assigned },
    ) {
        final override fun hashCode(): Int = command.requestId.hashCode()

        final override fun equals(other: Any?): Boolean = this === other || other is Key && isOf(other)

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

    /**
     * One request's command, as it was first admitted, and what became of its attempts, which changes only while its
     * entry is computed. It is its own key, so that a command allocates one object here, not two.
     */
    private class Sent(command: Command<*>) : Key(command) {
        /** The attempts of it that run, the one it was made for the first. */
        var running = 1

        /** The last doubt an attempt left, over or not; read outside too ([count]). */
        @Volatile
        var doubt: Doubt? = null

        /** This entry while an attempt of it runs or is in doubt, else null: it is forgotten. */
        fun remembered(): Sent? = takeIf { running > 0 || doubt?.over == false }

        fun left(): Sent? {
            running--
            return remembered()
        }

        fun settled(): Sent? {
            doubt?.over = true
            return left()
        }

        fun doubted(doubt: Doubt): Sent? {
            this.doubt?.over = true
            this.doubt = doubt
            return left()
        }
    }

    companion object {
        /** As many as a node runs at once by default ([me.ahoo.wow.runtime.ExecutorOptions.maxInFlight]). */
        const val DEFAULT_CAPACITY: Int = 4_096

        /**
         * How long an attempt whose answer was lost may commit still, by the defaults, with time to spare: it waits in
         * its owner's lane until its wait ends (a minute at most, [WaitOptions.DEFAULT_MAX_TIMEOUT]), then decides (two
         * minutes at most, [me.ahoo.wow.runtime.Executor.DEFAULT_DECIDE_TIMEOUT]) and appends. Shorter, and a refusal
         * could be false again; longer, and a request nothing came of would run with a body no validator takes any
         * more. One that takes longer all the same (a longer bound configured, a command without a wait in a long lane)
         * has its retry refused, as before #11058.
         */
        val DEFAULT_DOUBT_TTL: Duration = 5.minutes
        private const val NEVER = Long.MAX_VALUE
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
