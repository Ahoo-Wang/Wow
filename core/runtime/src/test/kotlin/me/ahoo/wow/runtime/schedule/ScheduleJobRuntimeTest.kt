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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.schedule.DisableJob
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobRule
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.HandlerRetry
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.health.failingLoopNames
import me.ahoo.wow.runtime.subscription.ParkedRetryOptions
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.subscription.SubscriptionOptions
import me.ahoo.wow.runtime.subscription.SubscriptionStart
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spi.ledger.ParkedRetrySpec
import me.ahoo.wow.spi.observation.ObservedEvent.Fatal.Component
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The startup of the SYSTEM jobs (decision D198): each instance's command sent until it settles. */
class ScheduleJobRuntimeTest {
    private val job = ScheduleJob("nightly", ScheduleRule.Cron("0 0 3 * * *"))
    private val model = ScheduleJobModel.model("shop", listOf(job))
    private val ref = ScheduleJobModel.refOf("shop", "nightly")
    private val retry = RetryPolicy(maxAttempts = 2, initialBackoff = 1.milliseconds, maxBackoff = 2.milliseconds)

    private fun settlement(status: CommandResult.Status, code: String? = null) = Settlement(
        CommandResult(
            commandId = "c",
            requestId = "r",
            correlationId = "c",
            ref = ref,
            hop = Hop.committed("shop"),
            function = FunctionInfo(FunctionKind.COMMAND, "shop", ScheduleJobs.AGGREGATE, ScheduleJobs.ENABLE_JOB),
            status = status,
            error = code?.let { ErrorInfo(it, it) },
            signalTime = 0,
        ),
    )

    @Test
    fun `a command is sent again after a technical failure, and stops at a settlement or a rejection`(): Unit =
        runBlocking {
            val sent = CopyOnWriteArrayList<Command<*>>()
            val enableAttempts = AtomicInteger()
            val ids = AtomicInteger()
            ScheduleJobRuntime.send(
                model,
                listOf(ref to EnableJob("nightly"), ref to DisableJob()),
                retry,
                { "id-${ids.incrementAndGet()}" },
            ) { _, command ->
                sent += command
                if (command.body is EnableJob) {
                    when (enableAttempts.incrementAndGet()) {
                        1 -> throw IllegalStateException("down")
                        2 -> settlement(CommandResult.Status.FAILED, "wow.command.unknown")
                        else -> settlement(CommandResult.Status.SUCCEEDED)
                    }
                } else {
                    settlement(CommandResult.Status.REJECTED, "wow.aggregate.not-found")
                }
            }
            sent.count { it.body == EnableJob("nightly") }.assert().isEqualTo(3)
            sent.count { it.body == DisableJob() }.assert().isEqualTo(1)
            sent.map { it.id }.distinct().size.assert().isEqualTo(4)
            sent.forEach { it.operator.assert().isEqualTo(Operator.system(ScheduleJobs.COMPONENT)) }
        }

    @Test
    fun `an instance that stays out of line should be named, until it settles or its partition is handed off`(): Unit =
        runBlocking {
            val fatals = NodeFatals("node-1")
            val scope = CoroutineScope(
                Dispatchers.Default + SupervisorJob() + fatals.contextOf(Component.TIMER, "jobs:shop")
            )
            val down = AtomicBoolean(true)
            val named = listOf("timer/jobs:shop/job shop.nightly")
            fun sending() = scope.launch {
                ScheduleJobRuntime.send(model, listOf(ref to EnableJob("nightly")), retry, { "id" }) { _, _ ->
                    if (down.get()) {
                        settlement(CommandResult.Status.FAILED, "wow.storage.unavailable")
                    } else {
                        settlement(CommandResult.Status.SUCCEEDED)
                    }
                }
            }
            try {
                val settling = sending()
                eventually { fatals.failingLoopNames() == named }
                down.set(false)
                withTimeout(5.seconds) { settling.join() }
                fatals.failingLoops.assert().isEmpty()

                // The partition's next owner tells how it goes there.
                down.set(true)
                val handedOff = sending()
                eventually { fatals.failingLoopNames() == named }
                handedOff.cancelAndJoin()
                fatals.failingLoops.assert().isEmpty()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a permanently failing job in a partition does not block healthy sibling jobs, and stopPartition leaves no coroutine`():
        Unit = runBlocking {
        val broken = ScheduleJob("broken", ScheduleRule.Cron("0 0 2 * * *"))
        val healthy = ScheduleJob("healthy", ScheduleRule.Cron("0 0 3 * * *"))
        val multiModel = ScheduleJobModel.model("shop", listOf(broken, healthy))
        val brokenRef = ScheduleJobModel.refOf("shop", broken.name)
        val healthyRef = ScheduleJobModel.refOf("shop", healthy.name)
        val fatals = NodeFatals("node-1")
        val scope = CoroutineScope(
            Dispatchers.Default + SupervisorJob() + fatals.contextOf(Component.TIMER, "jobs:shop"),
        )
        val settled = CopyOnWriteArrayList<Command<*>>()
        val brokenAttempts = AtomicInteger()
        val ids = AtomicInteger()
        val partitionJobs = PartitionJobs(
            node = "node-1",
            context = "shop",
            model = multiModel,
            commands = mapOf(0 to listOf(brokenRef to EnableJob(broken.name), healthyRef to EnableJob(healthy.name))),
            retry = retry,
            ids = { "id-${ids.incrementAndGet()}" },
            scope = scope,
        )
        partitionJobs.forward = { _, command ->
            if (command.ref == brokenRef) {
                brokenAttempts.incrementAndGet()
                settlement(CommandResult.Status.FAILED, "wow.storage.unavailable")
            } else {
                settled += command
                settlement(CommandResult.Status.SUCCEEDED)
            }
        }
        try {
            partitionJobs.startPartition(0)
            eventually(timeout = 2.seconds) {
                settled.size == 1 &&
                    brokenAttempts.get() >= 2 &&
                    fatals.failingLoopNames() == listOf("timer/jobs:shop/job shop.broken")
            }
            settled.single().ref.assert().isEqualTo(healthyRef)
            settled.single().body.assert().isEqualTo(EnableJob(healthy.name))

            withTimeout(5.seconds) { partitionJobs.stopPartition(0) }
            scope.coroutineContext.job.children.count().assert().isZero()
            fatals.failingLoops.assert().isEmpty()
            partitionJobs.partitions.assert().isEmpty()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `the host's options override the parts of a job's rule they set`() {
        val configured = ScheduleJobRuntime.configured(
            mapOf("shop" to listOf(job)),
            mapOf("nightly" to JobOptions(timeZone = "Asia/Tokyo", misfire = Misfire.CATCH_UP)),
        )
        configured.getValue("shop").single().rule.assert()
            .isEqualTo(ScheduleRule.Cron("0 0 3 * * *", "Asia/Tokyo", Misfire.CATCH_UP))
        JobOptions(cron = "0 0 4 * * *").rule.assert().isEqualTo(JobRule("0 0 4 * * *"))
        ScheduleJobRuntime.startup("shop", listOf(job), mapOf("nightly" to JobOptions(enabled = false)), 1)
            .assert().containsExactly(ref to DisableJob())
    }

    @Test
    fun `turning off a name only TENANT jobs have should be refused by its key, as nothing would obey it`() {
        // The scopes of the jobs of one name, each in a context of its own, and whether `enabled: false` is refused.
        listOf(
            listOf(JobScope.TENANT) to true,
            listOf(JobScope.TENANT, JobScope.TENANT) to true,
            listOf(JobScope.SYSTEM) to false,
            listOf(JobScope.SHARDED) to false,
            listOf(JobScope.TENANT, JobScope.SYSTEM) to false,
            listOf(JobScope.TENANT, JobScope.SHARDED) to false,
        ).forEach { (scopes, refused) ->
            val declared = scopes.mapIndexed { index, scope -> "context-$index" to listOf(job.copyWith(scope = scope)) }
                .toMap()
            val failure = runCatching {
                ScheduleJobRuntime.configured(declared, mapOf("nightly" to JobOptions(enabled = false)))
            }.exceptionOrNull() as WowConfigurationException?
            val expected = "wow.schedules.nightly.enabled".takeIf { refused }
            failure?.key.assert().describedAs("$scopes").isEqualTo(expected)
            failure?.value.assert().describedAs("$scopes").isEqualTo(false.takeIf { refused })
            if (failure != null) {
                failure.reason.assert().contains("nightly", "TENANT")
                failure.fix.assert().contains("wow.schedule.DisableJob", "each tenant")
            }
            // Its other settings reach a TENANT job as they do any job.
            ScheduleJobRuntime.configured(declared, mapOf("nightly" to JobOptions(cron = "0 0 4 * * *")))
                .values.flatten().map { it.rule.expression }.distinct().assert().containsExactly("0 0 4 * * *")
        }
    }

    @Test
    fun `a job whose rule never runs starts, warned about once with the way to turn it off`() {
        val logger = LoggerFactory.getLogger(ScheduleJobRuntime::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            val configured = ScheduleJobRuntime.configured(
                mapOf("shop" to listOf(job, ScheduleJob("audit", ScheduleRule.Cron("0 0 0 30 2 *")))),
                mapOf("nightly" to JobOptions(cron = "0 0 0 31 4 *")),
            )
            configured.getValue(
                "shop"
            ).map { it.rule.expression }.assert().containsExactly("0 0 0 31 4 *", "0 0 0 30 2 *")
            // A job turned off is not warned about.
            ScheduleJobRuntime.configured(
                mapOf("shop" to listOf(ScheduleJob("off", ScheduleRule.Cron("0 0 0 30 2 *")))),
                mapOf("off" to JobOptions(enabled = false)),
            )
            val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
            warnings.assert().containsExactly(
                "The job nightly never runs: its rule \"0 0 0 31 4 *\" in UTC names no time that ever comes. To turn " +
                    "a job off, set wow.schedules.nightly.enabled=false (a TENANT job: send wow.schedule.DisableJob " +
                    "to its instances).",
                "The job audit never runs: its rule \"0 0 0 30 2 *\" in UTC names no time that ever comes. To turn " +
                    "a job off, set wow.schedules.audit.enabled=false (a TENANT job: send wow.schedule.DisableJob " +
                    "to its instances).",
            )
        } finally {
            logger.detachAppender(appender)
        }
    }

    @Test
    fun `a job's retries should be those of the subscriptions that run it`() {
        val declared = mapOf("shop" to mapOf("Billing.onNightly" to job, "Audit.onNightly" to job))
        val budget = HandlerRetry(maxAttempts = 1)
        val spec = ParkedRetrySpec(maxRetries = 0)
        val subscription = SubscriptionOptions(retries = mapOf(SubscriptionId("shop", "Board.onOrder") to budget))
        val options = ScheduleJobRuntime.subscriptionOptions(
            subscription,
            mapOf("nightly" to JobOptions(retry = budget, parked = spec)),
            declared,
        )
        options.retries.assert().isEqualTo(
            mapOf(
                SubscriptionId("shop", "Board.onOrder") to budget,
                SubscriptionId("shop", "Billing.onNightly") to budget,
                SubscriptionId("shop", "Audit.onNightly") to budget,
            ),
        )
        options.parked.specOf(SubscriptionId("shop", "Billing.onNightly")).assert().isEqualTo(spec)
        options.parked.specOf(SubscriptionId("shop", "Board.onOrder")).assert().isEqualTo(subscription.parked.spec)
        // A job's own stalled-after is its subscriptions', over the global one.
        val stalls = ScheduleJobRuntime.subscriptionOptions(
            subscription,
            mapOf("nightly" to JobOptions(stalledAfter = 20.minutes)),
            declared,
        )
        stalls.stalledAfterOf(SubscriptionId("shop", "Billing.onNightly")).assert().isEqualTo(20.minutes)
        stalls.stalledAfterOf(SubscriptionId("shop", "Board.onOrder")).assert().isEqualTo(subscription.stalledAfter)
        // A job without retries of its own leaves the options as they are.
        ScheduleJobRuntime.subscriptionOptions(subscription, mapOf("nightly" to JobOptions()), declared)
            .assert().isSameAs(subscription)
    }

    @Test
    fun `a job's subscription configured under its subscription's name should fail`() {
        val declared = mapOf("shop" to mapOf("Billing.onNightly" to job))
        val id = SubscriptionId("shop", "Billing.onNightly")
        listOf(
            SubscriptionOptions(starts = mapOf(id to SubscriptionStart.Beginning)),
            SubscriptionOptions(retries = mapOf(id to HandlerRetry(maxAttempts = 1))),
            SubscriptionOptions(parked = ParkedRetryOptions(specs = mapOf(id to ParkedRetrySpec(maxRetries = 0)))),
            SubscriptionOptions(stalledAfters = mapOf(id to 20.minutes)),
        ).forEach { subscription ->
            assertThrownBy<WowConfigurationException> {
                ScheduleJobRuntime.subscriptionOptions(subscription, emptyMap(), declared)
            }.isInstanceOfSatisfying(WowConfigurationException::class.java) {
                it.key.assert().isEqualTo("wow.subscriptions.[shop.Billing.onNightly]")
            }
        }
    }
}
