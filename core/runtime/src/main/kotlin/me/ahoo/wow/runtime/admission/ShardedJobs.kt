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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.RescheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.StreamedWait
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.admissionRejected
import me.ahoo.wow.runtime.wait.commandFunction
import me.ahoo.wow.runtime.wait.correlationId
import me.ahoo.wow.runtime.wait.failedAfterAcceptance
import me.ahoo.wow.runtime.wait.reachedResult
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
    internal fun scopeOf(context: String, job: String?): JobScope? = scopes[context to job]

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
         * Combines the per-partition [results] of [parent] back onto [parent]'s job ref so no partition-derived id
         * appears in the outward result or problem detail.
         */
        internal fun aggregate(
            parent: Command<*>,
            function: FunctionInfo,
            results: List<CommandResult>,
            now: Long,
        ): CommandResult {
            val failed = results.firstOrNull { it.status != CommandResult.Status.SUCCEEDED }
            if (failed == null) {
                return CommandResult(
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
            }
            return CommandResult(
                commandId = parent.id,
                requestId = parent.requestId,
                correlationId = parent.correlationId,
                ref = parent.ref,
                hop = failed.hop,
                function = function,
                status = failed.status,
                error = failed.error?.let { sanitizeError(it, failed.ref, parent.ref) },
                duplicate = failed.duplicate,
                signalTime = now,
            )
        }

        /**
         * Dispatches [admission], a sharded job command addressed by the job's name, to all its per-partition shard
         * instances through [execute] and emits the aggregated result back on the job's ref. For a streamed wait
         * ([streaming]), any non-fatal failure after acceptance becomes a FAILED result on the job's ref (#6817).
         */
        @Suppress("LongParameterList", "TooGenericExceptionCaught")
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
                emit(aggregate(parent, function, runShards(admission.shards, execute), clock.millis()))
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
                val result = try {
                    aggregate(parent, function, runShards(admission.shards, execute), clock.millis())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    if (NodeFatals.isFatal(failure)) throw failure
                    logger.warn(failure) {
                        "Sharded job command ${parent.id} on ${parent.ref} failed after it was accepted."
                    }
                    failedAfterAcceptance(parent, function, failure, clock.millis())
                }
                emit(result)
                return
            }
            emit(aggregate(parent, function, runShards(admission.shards, execute), clock.millis()))
        }

        private suspend fun runShards(
            shards: List<Command<*>>,
            execute: suspend (Command<*>) -> CommandResult,
        ): List<CommandResult> = coroutineScope {
            shards.map { shard -> async { execute(shard) } }.awaitAll()
        }

        private fun sanitizeError(error: ErrorInfo, shard: AggregateRef, job: AggregateRef): ErrorInfo {
            val sanitized = error.message
                .replace(shard.toString(), job.toString())
                .replace(shard.id, job.id)
            return if (sanitized == error.message) {
                error
            } else {
                ErrorInfo(error.code, sanitized, error.violations, error.extensions)
            }
        }
    }
}
