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

package me.ahoo.wow.runtime.schedule

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.schedule.DisableJob
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobRule
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.kernel.schedule.ScheduleSlots
import me.ahoo.wow.runtime.command.failureOf
import me.ahoo.wow.runtime.health.LoopReport
import me.ahoo.wow.runtime.health.RoundFailure
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.checkStalledAfter
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.config.configCheck
import me.ahoo.wow.spi.json.CommandTexts
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.subscription.SubscriptionId
import kotlin.time.Duration

/**
 * The host's settings of a job, `wow.schedules.<job>.*`, the only place a job is configured: its rule ([cron],
 * [timeZone], [misfire]), each part null to keep the annotation's; [enabled] false disables a [JobScope.SYSTEM] or a
 * [JobScope.SHARDED] job's instances as a node acquires their partitions, and fails the node's start for a name only
 * [JobScope.TENANT] jobs have, whose instances are each tenant's to enable or disable; the in-process [retry] and the
 * [parked] retries of the subscriptions that run it, null to keep the handler's `@Retry` and the global parked
 * retries; and how long one of its runs goes before its partition is reported stalled ([stalledAfter]), null to keep
 * `wow.subscription.stalled-after`.
 *
 * Fields may be added: Wow builds it from the host's configuration, so the constructor is internal
 * to Wow.
 */
@InternalWowApi
@Poko
class JobOptions @InternalWowApi constructor(
    val cron: String? = null,
    val timeZone: String? = null,
    val misfire: Misfire? = null,
    val enabled: Boolean = true,
    val retry: HandlerRetry? = null,
    val parked: ParkedRetrySpec? = null,
    val stalledAfter: Duration? = null,
) {
    init {
        stalledAfter?.let(::checkStalledAfter)
    }

    /** The parts it overrides, as a rule over the annotation's. */
    val rule: JobRule get() = JobRule(cron, timeZone, misfire)
}

/**
 * The jobs of a node: each context's jobs from its `@OnSchedule` handlers, their default rule the
 * annotation's under the host's [JobOptions]; and the commands that bring the [JobScope.SYSTEM] and [JobScope.SHARDED]
 * ones in line, which [PartitionJobs] sends as the node acquires each instance's partition.
 */
internal object ScheduleJobRuntime {
    private val logger = KotlinLogging.logger {}

    /**
     * The jobs of each context of [declared], their defaults overridden by [options] (by job name): a job named twice
     * in a context, an option of a job no context has, or a false `enabled` that no job of the name obeys
     * ([requireObeyed]), fails. A job whose rule names no time that ever comes
     * (`0 0 0 30 2 *`) never runs, as a way of turning it off some configurations use: it is warned about once, with
     * the way to turn a job off, and starts as it did.
     */
    @JvmStatic
    fun configured(
        declared: Map<String, List<ScheduleJob>>,
        options: Map<String, JobOptions>,
    ): Map<String, List<ScheduleJob>> {
        val names = declared.values.flatten().mapTo(HashSet()) { it.name }
        options.keys.filterNot { it in names }.forEach {
            throw WowConfigurationException(
                "wow.schedules.$it",
                null,
                "The options of the job $it configure a job no @OnSchedule handler of the node runs: ${names.sorted()}.",
                "Name one of the node's jobs.",
            )
        }
        options.filterValues { !it.enabled }.keys.forEach { requireObeyed(it, declared.values.flatten()) }
        return declared.filterValues { it.isNotEmpty() }.mapValues { (context, jobs) ->
            jobs.distinct().also { distinct ->
                distinct.groupBy { it.name }.filterValues { it.size > 1 }.keys.forEach {
                    throw IllegalArgumentException("Context $context has two jobs named $it with different rules.")
                }
            }.map { job ->
                val override = options[job.name] ?: return@map job
                job.copyWith(rule = override.rule.over(job.rule))
            }.onEach { job -> warnUnlessFires(job, options[job.name]) }
        }
    }

    /**
     * Refuses `enabled: false` for the job [name] when every one of [jobs] of that name is a [JobScope.TENANT] job:
     * [startup] sends such a job's instances nothing, so the job would go on running in each tenant that enabled it.
     */
    private fun requireObeyed(name: String, jobs: List<ScheduleJob>) {
        configCheck(
            jobs.any { it.name == name && it.scope != JobScope.TENANT },
            "wow.schedules.$name.enabled",
            false,
            "Remove the setting, and send wow.schedule.DisableJob to the job's instance in each tenant.",
        ) {
            "The job $name is a TENANT job, whose instances each tenant enables and disables: the configuration turns " +
                "none of them off."
        }
    }

    private fun warnUnlessFires(job: ScheduleJob, options: JobOptions?) {
        if (options?.enabled == false) return
        runCatching { ScheduleSlots.requireFires(job.rule) }.onFailure {
            logger.warn {
                "The job ${job.name} never runs: its rule ${it.message} To turn a job off, set " +
                    "wow.schedules.${job.name}.enabled=false (a TENANT job: send wow.schedule.DisableJob to its " +
                    "instances)."
            }
        }
    }

    /**
     * [subscription] with each job's own settings in [options] (`wow.schedules.<job>.retry.*`, `.parked.*` and
     * `.stalled-after`) as
     * those of the subscriptions that run it: [declared] are the jobs of each context, by the name of the subscription
     * that runs each. A job is configured under its name alone: its subscription configured under
     * `wow.subscriptions.[<context>.<name>]` fails.
     */
    @JvmStatic
    fun subscriptionOptions(
        subscription: SubscriptionOptions,
        options: Map<String, JobOptions>,
        declared: Map<String, Map<String, ScheduleJob>>,
    ): SubscriptionOptions {
        val jobs = declared.flatMap { (context, jobs) ->
            jobs.map { (name, job) -> SubscriptionId(context, name) to job.name }
        }.toMap()
        val configured = subscription.starts.keys + subscription.retries.keys + subscription.parked.specs.keys +
            subscription.stalledAfters.keys
        configured.firstOrNull { it in jobs }?.let {
            val job = jobs.getValue(it)
            throw WowConfigurationException(
                "wow.subscriptions.[$it]",
                null,
                "The subscription $it runs the job $job, which is configured under wow.schedules.$job alone.",
                "Move its settings to wow.schedules.$job.retry.*, wow.schedules.$job.parked.* and " +
                    "wow.schedules.$job.stalled-after.",
            )
        }
        val retries = jobs.mapNotNull { (id, job) -> options[job]?.retry?.let { id to it } }.toMap()
        val specs = jobs.mapNotNull { (id, job) -> options[job]?.parked?.let { id to it } }.toMap()
        val stalls = jobs.mapNotNull { (id, job) -> options[job]?.stalledAfter?.let { id to it } }.toMap()
        if (retries.isEmpty() && specs.isEmpty() && stalls.isEmpty()) {
            return subscription
        }
        return subscription.copyWith(
            retries = subscription.retries + retries,
            parked = subscription.parked.copyWith(specs = subscription.parked.specs + specs),
            stalledAfters = subscription.stalledAfters + stalls,
        )
    }

    /**
     * The commands that bring the [JobScope.SYSTEM] and [JobScope.SHARDED] [jobs] of [context] in line with the host's
     * configuration, each sent by the node that acquires its instance's partition ([PartitionJobs]):
     * `wow.schedule.EnableJob` of each instance (one per partition of [partitions] for a
     * SHARDED job) when the job is enabled, which its instance decides as a no-op when nothing changed or an operator's
     * disable holds it, and reschedules when its default did; `wow.schedule.DisableJob` otherwise, which is not held.
     * They are sent as the schedule component ([send]), which is how the instance tells them from an operator's.
     */
    @JvmStatic
    fun startup(
        context: String,
        jobs: List<ScheduleJob>,
        options: Map<String, JobOptions>,
        partitions: Int,
    ): List<Pair<AggregateRef, Any>> = jobs.filter { it.scope != JobScope.TENANT }.flatMap { job ->
        val enabled = options[job.name]?.enabled ?: true
        val instances = if (job.scope == JobScope.SHARDED) {
            (0 until partitions).map { ScheduleJobModel.shardRef(context, job.name, it, partitions) }
        } else {
            listOf(ScheduleJobModel.refOf(context, job.name))
        }
        instances.map { ref -> ref to (if (enabled) EnableJob(job.name) else DisableJob()) }
    }

    /**
     * Sends each of [commands] through [forward] as `system:schedule` concurrently, retrying a technical failure of an
     * instance by [retry] until it settles without holding up the others: committed, unchanged or rejected (a disabled
     * job without an instance is not found). Ids come from [ids].
     */
    suspend fun send(
        model: AggregateModel<*>,
        commands: List<Pair<AggregateRef, Any>>,
        retry: RetryPolicy,
        ids: () -> String,
        forward: suspend (AggregateModel<*>, Command<*>) -> Settlement,
    ): Unit = coroutineScope {
        commands.forEach { (ref, body) ->
            launch {
                val job = "job ${ref.type.context}.${ScheduleJobModel.jobOf(ref.id)}"
                val report = LoopReport.open(currentCoroutineContext(), job)
                try {
                    var attempt = 0
                    while (true) {
                        attempt++
                        val id = ids()
                        val command = Command(id, id, ref, body, operator = Operator.system(ScheduleJobs.COMPONENT))
                        if (report.attempt("bring the instance $ref in line") { settle(model, command, forward) } != null) {
                            break
                        }
                        delay(retry.backoff(minOf(attempt, retry.maxAttempts)))
                    }
                } finally {
                    // Settled, or handed off with the partition: its next owner brings it in line, and tells how that goes.
                    report.clear()
                }
            }
        }
    }

    /** Sends [command] once: it returns once the instance settled it, and fails while a technical failure left it open. */
    private suspend fun settle(
        model: AggregateModel<*>,
        command: Command<*>,
        forward: suspend (AggregateModel<*>, Command<*>) -> Settlement,
    ) {
        val settlement = forward(model, command)
        if (settlement.failed) {
            val committed = settlement.committed
            throw RoundFailure(
                committed.error?.code ?: committed.status.name,
                failureOf(command.id, command.ref, settlement),
            )
        }
        settlement.rejection?.let {
            logger.info {
                "The job instance ${command.ref} refused ${CommandTexts.describe(
                    command.body
                )}: ${it.code} ${it.message}"
            }
        }
    }
}
