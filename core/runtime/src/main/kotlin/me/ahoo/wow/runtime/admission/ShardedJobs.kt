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

package me.ahoo.wow.runtime.admission

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.RescheduleJob
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.StreamedWait
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.admissionRejected
import me.ahoo.wow.runtime.wait.commandFunction
import me.ahoo.wow.runtime.wait.correlationId
import me.ahoo.wow.runtime.wait.failedAfterAcceptance
import me.ahoo.wow.runtime.wait.reachedResult
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import java.security.MessageDigest
import java.time.Clock
import java.util.HexFormat

/**
 * The [JobScope.SHARDED] jobs of a node's contexts and the partition counts of their logs, so [CommandGateway] can map
 * a public job command addressed by the job's name to every partition's internal shard instance
 * ([ScheduleJobModel.shardRef]) without exposing partitions on the public surface; and the scope of every job of those
 * contexts ([scopeOf]), so that a port tells a job of the whole service from a tenant's own.
 */
@InternalWowApi
class ShardedJobs private constructor(
    private val jobs: Map<Pair<String, String>, Entry>,
    private val scopes: Map<Pair<String, String>, JobScope>,
) {
    internal class Entry(val job: ScheduleJob, val partitions: Int)

    internal fun find(context: String, job: String): Entry? = jobs[context to job]

    /** Whom [job] of [context] runs for, or null for a name none of the context's jobs has. */
    internal fun scopeOf(context: String, job: String): JobScope? = scopes[context to job]

    @InternalWowApi
    companion object {
        private val logger = KotlinLogging.logger {}

        /** No sharded jobs; every job command addresses a single instance. */
        @JvmField
        val NONE: ShardedJobs = ShardedJobs(emptyMap(), emptyMap())

        /** The [jobs] of each context, the sharded ones with the partition count of its default log. */
        @JvmStatic
        fun of(jobs: Map<String, List<ScheduleJob>>, partitions: Map<String, Int>): ShardedJobs {
            val entries = buildMap {
                jobs.forEach { (context, contextJobs) ->
                    val count = partitions[context] ?: return@forEach
                    require(count > 0) { "Context $context has $count partitions." }
                    contextJobs.filter { it.scope == JobScope.SHARDED }.forEach { job ->
                        put(context to job.name, Entry(job, count))
                    }
                }
            }
            val scopes = jobs.flatMap { (context, contextJobs) -> contextJobs.map { (context to it.name) to it.scope } }
            return ShardedJobs(entries, scopes.toMap())
        }

        /**
         * Why a public job command cannot act on the sharded job [entry] before fanning out; null when it can.
         * Checking up front keeps an invalid tenant, expected version, job name or rule from partially changing shards.
         */
        internal fun problemOf(
            ref: AggregateRef,
            body: Any,
            expectedVersion: Int?,
            entry: Entry,
        ): Pair<String, String>? {
            if (ref.tenantId != Caller.DEFAULT_TENANT) {
                return FrameworkCodes.SCHEDULE_JOB_INVALID to
                    "Job ${entry.job.name} is a ${entry.job.scope} job: its instance is in the default tenant, not ${ref.tenantId}."
            }
            if (expectedVersion != null) {
                return FrameworkCodes.COMMAND_MALFORMED to
                    "Job ${entry.job.name} is SHARDED and has one instance per partition: it takes no expected version."
            }
            if (body is EnableJob && body.job != entry.job.name) {
                return FrameworkCodes.SCHEDULE_JOB_INVALID to
                    "Job ${entry.job.name} cannot be enabled as ${body.job}."
            }
            val override = when (body) {
                is EnableJob -> body.rule
                is RescheduleJob -> body.rule
                else -> null
            }
            if (override != null) {
                ScheduleJobModel.ruleError(entry.job, override)?.let { reason ->
                    return FrameworkCodes.SCHEDULE_JOB_INVALID to
                        "Job ${entry.job.name} cannot run by $override: $reason"
                }
            }
            return null
        }

        /**
         * One command per partition of [entry] derived from [parent], each with its shard ref and a deterministic
         * request id so retrying [parent] with the same request id deduplicates per shard.
         */
        internal fun shardCommands(parent: Command<*>, entry: Entry, nextId: () -> String): List<Command<*>> =
            (0 until entry.partitions).map { partition ->
                Command(
                    id = nextId(),
                    requestId = shardRequestId(parent.requestId, partition),
                    ref = ScheduleJobModel.shardRef(
                        parent.ref.type.context,
                        entry.job.name,
                        partition,
                        entry.partitions,
                    ),
                    body = parent.body,
                    expectedVersion = null,
                    scope = parent.scope,
                    headers = parent.headers,
                    causation = parent.causation,
                    operator = parent.operator,
                    wait = parent.wait,
                    caller = parent.caller,
                )
            }

        /** Deterministic request id of [partition] derived from [requestId], 64 ASCII hex chars. */
        internal fun shardRequestId(requestId: String, partition: Int): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$requestId\u0000$partition".toByteArray(Charsets.UTF_8))
            return HexFormat.of().formatHex(digest)
        }

        /**
         * Combines the per-partition [results] of [parent] back onto [parent]'s job ref so no partition-derived id,
         * command id or request id appears in the outward result or problem detail.
         *
         * Precedence when shards disagree: if some took the command and others did not, the answer is FAILED with
         * [FrameworkCodes.COMMAND_UNKNOWN] (503, retry with the same request id) carrying the `taken` and `total`
         * counts in the error's extensions and sanitized reasons in its message; otherwise (none took, or all took
         * while a later wait failed) unknown outcomes precede failures, and failures precede rejections (#10419).
         */
        @Suppress("LongParameterList")
        internal fun aggregate(
            parent: Command<*>,
            shards: List<Command<*>>,
            function: FunctionInfo,
            results: List<CommandResult>,
            now: Long,
            fallbackHop: Hop = Hop.committed(parent.ref.type.context),
        ): CommandResult {
            require(shards.size == results.size) { "Expected ${shards.size} shard results, got ${results.size}." }
            val entries = shards.zip(results)
            val taken = results.count { it.took }
            val total = results.size
            return when {
                results.all { it.status == CommandResult.Status.SUCCEEDED } -> CommandResult(
                    commandId = parent.id,
                    requestId = parent.requestId,
                    correlationId = parent.correlationId,
                    ref = parent.ref,
                    hop = results.first().hop,
                    function = function,
                    status = CommandResult.Status.SUCCEEDED,
                    duplicate = results.all { it.duplicate },
                    signalTime = now,
                )

                taken in 1 until total -> CommandResult(
                    commandId = parent.id,
                    requestId = parent.requestId,
                    correlationId = parent.correlationId,
                    ref = parent.ref,
                    hop = fallbackHop,
                    function = function,
                    status = CommandResult.Status.FAILED,
                    error = ErrorInfo(
                        code = FrameworkCodes.COMMAND_UNKNOWN,
                        message = partialMessage(parent, entries, taken, total),
                        extensions = mapOf(TAKEN_EXTENSION to taken, TOTAL_EXTENSION to total),
                    ),
                    duplicate = false,
                    signalTime = now,
                )

                else -> {
                    val (shard, winner) = entries
                        .filter { (_, result) -> result.status != CommandResult.Status.SUCCEEDED }
                        .minBy { (_, result) -> result.rank }
                    CommandResult(
                        commandId = parent.id,
                        requestId = parent.requestId,
                        correlationId = parent.correlationId,
                        ref = parent.ref,
                        hop = winner.hop,
                        function = function,
                        status = winner.status,
                        error = winner.error?.let { sanitizeError(it, parent, shard, winner.ref) },
                        duplicate = winner.duplicate,
                        signalTime = now,
                    )
                }
            }
        }

        /**
         * Dispatches [admission], a sharded job command addressed by the job's name, to all its per-partition shard
         * instances through [execute] and emits the aggregated result back on the job's ref. Any non-fatal failure
         * from a shard becomes that shard's FAILED result before results are combined (#6817, #10419).
         */
        @Suppress("LongParameterList")
        internal suspend fun dispatch(
            coordinator: WaitCoordinator,
            admission: Admission.Admitted,
            accepted: CommandResult?,
            streaming: Boolean,
            observer: Observer,
            clock: Clock,
            execute: suspend (Command<*>) -> CommandResult,
            emit: suspend (CommandResult) -> Unit,
        ) {
            val parent = admission.command
            val function = commandFunction(admission.model, parent)
            if (accepted != null) {
                emit(accepted)
                return
            }
            if (admission.call != null) {
                val results = runShards(parent, admission.shards, function, clock, execute = execute)
                emit(aggregate(parent, admission.shards, function, results, clock.millis()))
                return
            }
            coordinator.validatePlan(parent)?.let { reason ->
                observer.observed(ObservedEvent.Refused(parent.ref.type, ResultCodes.WAIT_INVALID))
                emit(admissionRejected(parent, function, ResultCodes.WAIT_INVALID, reason, clock.millis()))
                return
            }
            if (streaming) {
                currentCoroutineContext()[StreamedWait]?.accepted?.invoke()
                emit(reachedResult(parent, function, Hop.accepted(parent.ref.type.context), clock.millis()))
            }
            val results = runShards(parent, admission.shards, function, clock, execute = execute)
            emit(aggregate(parent, admission.shards, function, results, clock.millis()))
        }

        /**
         * Runs [execute] for every shard of [parent] concurrently, turning any non-fatal shard throw (foreign
         * cancellations included, while propagating the caller's own cancellation and fatal errors) into that shard's
         * FAILED result at [fallbackHop] so sibling commits stay visible (#6817, #10419).
         */
        @Suppress("LongParameterList", "TooGenericExceptionCaught")
        internal suspend fun runShards(
            parent: Command<*>,
            shards: List<Command<*>>,
            function: FunctionInfo,
            clock: Clock,
            fallbackHop: Hop = Hop.committed(parent.ref.type.context),
            execute: suspend (Command<*>) -> CommandResult,
        ): List<CommandResult> = coroutineScope {
            shards.map { shard ->
                async {
                    try {
                        execute(shard)
                    } catch (failure: Throwable) {
                        Fatals.fatalIn(failure)?.let { throw it }
                        currentCoroutineContext().ensureActive()
                        logger.warn(FailureReasons.DEFAULT.forLog(failure)) {
                            "Sharded job command ${parent.id} on ${parent.ref} failed on shard ${shard.ref}: " +
                                "${FailureReasons.DEFAULT.reasonOf(failure)}."
                        }
                        val failed = failedAfterAcceptance(shard, function, failure, clock.millis())
                        if (failed.hop == fallbackHop) failed else failed.copyWith(hop = fallbackHop)
                    }
                }
            }.awaitAll()
        }

        private val CommandResult.took: Boolean
            get() = when (status) {
                CommandResult.Status.SUCCEEDED -> true
                CommandResult.Status.FAILED -> hop.stage == Stage.HANDLED || version != null
                CommandResult.Status.REJECTED -> hop.stage == Stage.HANDLED
                else -> false
            }

        private val CommandResult.rank: Int
            get() = when {
                status == CommandResult.Status.UNKNOWN -> UNKNOWN_RANK
                status == CommandResult.Status.FAILED &&
                    (error?.code == FrameworkCodes.COMMAND_UNKNOWN || error?.code == FrameworkCodes.WAIT_TIMEOUT) ->
                    UNKNOWN_RANK
                status == CommandResult.Status.FAILED -> FAILURE_RANK
                else -> REJECTION_RANK
            }

        private fun partialMessage(
            parent: Command<*>,
            entries: List<Pair<Command<*>, CommandResult>>,
            taken: Int,
            total: Int,
        ): String {
            val grouped = LinkedHashMap<Pair<String, String>, Pair<Int, Int>>()
            entries.filterNot { (_, result) -> result.took }.forEach { (shard, result) ->
                val reason = reasonOf(parent, shard, result)
                val existing = grouped[reason]
                grouped[reason] = if (existing == null) {
                    result.rank to 1
                } else {
                    minOf(existing.first, result.rank) to (existing.second + 1)
                }
            }
            val reasons = grouped.entries.sortedBy { it.value.first }
            val shown = reasons.take(MAX_PARTIAL_REASONS).joinToString("; ") { (reason, info) ->
                "${reason.first} (${info.second}): ${reason.second.trimEnd('.')}"
            }
            val hidden = reasons.size - MAX_PARTIAL_REASONS
            val suffix = if (hidden > 0) {
                val noun = if (hidden == 1) "reason" else "reasons"
                "; and $hidden more $noun."
            } else {
                "."
            }
            return "$taken of $total instances took the command. Retrying it with the same request id is safe, " +
                "but an instance that refused it answers the same until its reason is dealt with. " +
                "The others: $shown$suffix"
        }

        private fun reasonOf(parent: Command<*>, shard: Command<*>, result: CommandResult): Pair<String, String> =
            if (result.status == CommandResult.Status.UNKNOWN) {
                FrameworkCodes.COMMAND_UNKNOWN to UNKNOWN_STATUS_REASON
            } else {
                val error = checkNotNull(result.error) { "A result that did not succeed has an error." }
                error.code to sanitizeText(error.message, parent, shard, result.ref)
            }

        private fun sanitizeError(
            error: ErrorInfo,
            parent: Command<*>,
            shard: Command<*>,
            resultRef: AggregateRef,
        ): ErrorInfo {
            val sanitized = sanitizeText(error.message, parent, shard, resultRef)
            return if (sanitized == error.message) {
                error
            } else {
                ErrorInfo(error.code, sanitized, error.violations, error.extensions)
            }
        }

        private fun sanitizeText(
            text: String,
            parent: Command<*>,
            shard: Command<*>,
            resultRef: AggregateRef,
        ): String = text
            .replace(resultRef.toString(), parent.ref.toString())
            .replace(shard.ref.toString(), parent.ref.toString())
            .replace(resultRef.id, parent.ref.id)
            .replace(shard.ref.id, parent.ref.id)
            .replace(shard.requestId, parent.requestId)
            .replace(shard.id, parent.id)

        private const val UNKNOWN_RANK = 0
        private const val FAILURE_RANK = 1
        private const val REJECTION_RANK = 2
        private const val MAX_PARTIAL_REASONS = 3
        private const val TAKEN_EXTENSION = "taken"
        private const val TOTAL_EXTENSION = "total"
        private const val UNKNOWN_STATUS_REASON =
            "answered with a status this node does not know; a peer is newer, so upgrade it."
    }
}
