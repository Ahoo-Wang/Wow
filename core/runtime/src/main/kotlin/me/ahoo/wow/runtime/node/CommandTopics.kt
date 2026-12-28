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

package me.ahoo.wow.runtime.node

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.runtime.command.IntakeIncarnation
import me.ahoo.wow.runtime.health.StartChecks
import me.ahoo.wow.runtime.health.launchLoop
import me.ahoo.wow.runtime.health.reportRound
import me.ahoo.wow.runtime.source.UnadoptedCheckpointsException
import me.ahoo.wow.spi.observation.CommandTopicMismatch
import me.ahoo.wow.spi.observation.NodeStepFailed
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.TopicAdmin
import java.time.Clock
import java.time.Instant

/**
 * The command topics the intakes of [node] read, and the one thing each must hold: **exactly** as many partitions as
 * its context's log. A sender picks a command's partition by the log's partitioner over the topic's partitions, and
 * the owners of the log's partitions read the command partitions of the same numbers, so at any other count commands go
 * where no owner of their aggregate reads them.
 *
 * - **At the node's start** ([running]) a context that takes commands is refused unless its topic is so. A context that
 *   takes the ledger's commands alone runs without them instead, with a warning, the failed check kept in [startChecks]
 *   and observed as a [NodeStepFailed].
 * - **While the node works** ([start]) each topic is read again every [SourceTopics.partitionRefreshInterval], when
 *   that is finite. A topic found with another count, 0 once it does not exist, is a [CommandTopic.mismatch] until its
 *   count is its log's again: an ERROR for each new count, a [CommandTopicMismatch] observed at every round, and the
 *   node's `topics` health `DEGRADED` ([me.ahoo.wow.runtime.health.TopicsHealth]). The intake reads on: the partitions
 *   the log has still serve their aggregates, so the node stays ready, and a restart would only meet the start's
 *   refusal. A read that fails, the broker away say, tells nothing of the topic: what was last known stands, and the
 *   loop's report ([reportRound]) logs one WARN an outage and surfaces it in `loops` health once it lasts.
 *
 * A node on standby is checked at its start, and watched once it is activated. It logs as the [ServiceNode].
 */
internal class CommandTopics(
    private val node: String,
    private val topics: SourceTopics?,
    private val takesCommands: (context: String) -> Boolean,
    private val observer: Observer,
    private val clock: Clock,
    private val startChecks: StartChecks = StartChecks(),
) {
    /** The command topics that run, as last seen: those [running] let through. */
    @Volatile
    var states: List<CommandTopic> = emptyList()
        private set

    /**
     * Those of the [intakes]' contexts whose intake runs: each that takes commands, its command topic checked, and each
     * whose ledger's topic is ready ([ledgerTopicReady]).
     */
    suspend fun running(intakes: Set<ContextNode>): Set<ContextNode> =
        intakes.filterTo(LinkedHashSet()) { context ->
            runs(context.context, context.backends.log.partitions) {
                context.intake?.shown()?.incarnation?.takeIf { it.isNotEmpty() }
            }
        }

    /**
     * Whether the intake of [context], whose log has [partitions] partitions, runs: its command topic is then one of
     * the [states], with [readingIncarnation] returning the topic incarnation its intake actually reads (null before
     * resolved or for a source that reports none). Fails for a context that takes commands and whose topic is not as
     * it must be.
     */
    suspend fun runs(
        context: String,
        partitions: Int,
        readingIncarnation: () -> String? = { null },
    ): Boolean {
        val sources = checkNotNull(topics) { "The intake of $context reads a topic." }
        val topic = sources.commandsOf(context)
        val check = suspend {
            // Use admin only when topic DDL checks are active so ddl: none keeps the source.partitions path.
            val admin = sources.admin.takeIf { sources.ddl.checks }
            checkPartitions(topic, sources.source, context, partitions, admin)
        }
        if (takesCommands(context)) {
            check()
        } else if (!ledgerTopicReady(context, topic, check)) {
            return false
        }
        states = states + CommandTopic(topic, context, partitions, readingIncarnation)
        return true
    }

    /**
     * Whether [context]'s command [topic] is as its ledger's commands need it, [check] says; when it is not, the node
     * runs without them, as it did before it took them, and warns: the operators' actions on its parked entries do not
     * reach it until the topic has its log's partitions. The failed check is kept in [startChecks] and observed, one the
     * broker's client ended with a cancellation of its own too; the start's own cancellation ends the start.
     */
    private suspend fun ledgerTopicReady(context: String, topic: String, check: suspend () -> Unit): Boolean = try {
        check()
        startChecks.clear(NodeStepFailed.Step.LEDGER_TOPIC, topic)
        true
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        recordUnready(context, topic, cancelled, FailureReasons.DEFAULT.reasonOf(cancelled))
        false
    } catch (unready: IllegalStateException) {
        recordUnready(context, topic, unready, unready.message)
        false
    }

    /** Keeps the check of [topic] that [failure] ended in [startChecks], tells [observer], and warns with its [reason]. */
    private fun recordUnready(context: String, topic: String, failure: Exception, reason: String?) {
        val event = NodeStepFailed.of(NodeStepFailed.Step.LEDGER_TOPIC, topic, failure)
        startChecks.record(event)
        observer.observed(event)
        logger.warn {
            "Node $node takes no ledger command of $context, so the operators' actions on its parked entries do not " +
                "reach it until the topic is ready and this node restarts (actions sent before the restart must be " +
                "repeated): $reason"
        }
    }

    /**
     * What asks of each of the [running] intakes, at the node's start, whether its checkpoints wait to be adopted
     * ([IntakeIncarnation.unadoptedAtStart]).
     */
    fun unadoptedAtStart(running: Set<ContextNode>): List<suspend () -> UnadoptedCheckpointsException?> {
        val sources = topics ?: return emptyList()
        return running.map { context ->
            suspend {
                IntakeIncarnation.unadoptedAtStart(
                    sources.source,
                    sources.commandsOf(context.context),
                    context.ownership.group,
                    context.backends.checkpoints,
                )
            }
        }
    }

    /** Watches the topics that run in [scope] until it is cancelled: each in a loop of its own, so none waits for another. */
    fun start(scope: CoroutineScope) {
        val sources = topics ?: return
        val interval = sources.partitionRefreshInterval
        if (!interval.isFinite()) {
            return
        }
        states.forEach { state ->
            scope.launchLoop("partition check of ${state.topic}") {
                delay(interval)
                reportRound("read the partitions of ${state.topic}") {
                    refresh(state, sources.source)
                }
            }
        }
    }

    /** One round of [state]'s topic, read from [source]. */
    private suspend fun refresh(state: CommandTopic, source: PartitionedSource) {
        val (partitions, recreated) = try {
            val count = source.partitions(state.topic).size
            val known = state.mismatch
            val recreated = when {
                count == 0 || count == state.expected -> false
                else -> isRecreated(state, source, known)
            }
            count to recreated
        } catch (cancelled: CancellationException) {
            // The node's stop ends the loop; a cancellation of the read's own is a read that failed.
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("Partition read of ${state.topic} was cancelled.", cancelled)
        }
        if (partitions == state.expected) matched(state) else mismatched(state, partitions, recreated)
    }

    /**
     * Whether [state]'s topic was recreated under the intake: when both the intake's resolved incarnation and the
     * broker's current incarnation are known, their comparison decides alone (so a transient 0-partition blip never
     * sticks once the IDs match); otherwise falls back to a transition from 0 partitions.
     */
    private suspend fun isRecreated(
        state: CommandTopic,
        source: PartitionedSource,
        known: CommandTopic.Mismatch?,
    ): Boolean {
        val reading = state.readingIncarnation()?.takeIf { it.isNotBlank() }
        val current = if (reading != null) source.incarnation(state.topic)?.takeIf { it.isNotBlank() } else null
        return when {
            reading != null && current != null -> current != reading
            else -> known?.partitions == 0 || known?.recreated == true
        }
    }

    private fun matched(state: CommandTopic) {
        val mended = state.mismatch ?: return
        state.mismatch = null
        logger.info {
            "The command topic ${state.topic} of context ${state.context} has the ${state.expected} partitions of its " +
                "log again, after ${mended.partitions}; if it was created again, this node reads it only after a " +
                "restart."
        }
    }

    private fun mismatched(state: CommandTopic, partitions: Int, recreated: Boolean) {
        val known = state.mismatch
        if (known?.partitions != partitions || known.recreated != recreated) {
            state.mismatch = CommandTopic.Mismatch(partitions, known?.since ?: clock.instant(), recreated)
            logger.error {
                "The command topic ${state.topic} of context ${state.context} ${found(partitions)}, and its log has " +
                    "${state.expected}: ${consequence(partitions, state.expected, recreated)}. Recover it as " +
                    "${NodeTopics.RECOVERY} says before any node of the service restarts."
            }
        }
        observer.observed(CommandTopicMismatch(state.topic, partitions, state.expected))
    }

    private fun consequence(partitions: Int, expected: Int, recreated: Boolean): String = when {
        partitions == 0 -> "no command reaches the context through it"
        partitions > expected && recreated ->
            "it was created again with more partitions, so this node reads none of its partitions until it restarts; " +
                "export every partition before recreating it with $expected"

        partitions > expected ->
            "a command topic cannot grow, and no node reads the commands sent to partitions $expected and up, while " +
                "those below $expected still run"

        else -> "it was created again with fewer, so commands no longer reach the owners of their aggregates through it"
    }

    companion object {
        /** The node's own log category, as before its command topics had a type of their own. */
        private val logger = KotlinLogging.logger(ServiceNode::class.java.name)

        /**
         * Fails unless [context]'s command topic in [source] has [partitions] partitions, its log's:
         * the producers pick a command's partition by the log's partitioner over the topic's partitions, so any other
         * count sends commands to partitions whose owner does not own their aggregates. One with more is not to be
         * created again before what it holds past the log's partitions is taken out of it.
         */
        internal suspend fun checkPartitions(
            topic: String,
            source: PartitionedSource,
            context: String,
            partitions: Int,
            admin: TopicAdmin? = null,
        ) {
            val count = admin?.partitions(setOf(topic))?.let { it[topic] ?: 0 } ?: source.partitions(topic).size
            check(count == partitions) {
                val remedy = if (count > partitions) "" else " Create it so before the service starts."
                "The command topic $topic of context $context ${found(count)}: it must have $partitions partitions, as " +
                    "many as the context's log${NodeTopics.autoCreateHint(count)}" +
                    "${NodeTopics.grownHint(count, partitions)}.$remedy"
            }
        }

        private fun found(count: Int): String = if (count == 0) "does not exist" else "has $count partitions"
    }
}

/**
 * The command [topic] of [context], which an intake of the node reads and which must have [expected] partitions.
 * [readingIncarnation] returns the topic incarnation the intake actually reads once resolved (null before resolved or
 * for a source that reports none).
 */
internal class CommandTopic(
    val topic: String,
    val context: String,
    val expected: Int,
    val readingIncarnation: () -> String? = { null },
) {
    /** What is wrong with it, as last read; null while it has its log's partitions. */
    @Volatile
    var mismatch: Mismatch? = null

    /**
     * The topic has [partitions] partitions, 0 when it does not exist, and another count than its log's [since] then;
     * [recreated] is true when the topic was deleted and created again (another incarnation, or back from 0).
     */
    class Mismatch(val partitions: Int, val since: Instant, val recreated: Boolean = false)
}
