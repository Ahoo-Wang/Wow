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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.RescheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.wait.correlationId
import java.security.MessageDigest
import java.util.HexFormat

/**
 * The [JobScope.SHARDED] jobs of a node's contexts and the partition counts of their logs, so [CommandGateway] can map
 * a public job command addressed by the job's name to every partition's internal shard instance
 * ([ScheduleJobModel.shardRef]) without exposing partitions on the public surface.
 */
@InternalWowApi
class ShardedJobs private constructor(
    private val jobs: Map<Pair<String, String>, Entry>,
) {
    internal class Entry(val job: ScheduleJob, val partitions: Int)

    internal fun find(context: String, job: String): Entry? = jobs[context to job]

    @InternalWowApi
    companion object {
        /** No sharded jobs; every job command addresses a single instance. */
        @JvmField
        val NONE: ShardedJobs = ShardedJobs(emptyMap())

        /** The sharded jobs of each context, with the partition count of its default log. */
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
            return if (entries.isEmpty()) NONE else ShardedJobs(entries)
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
