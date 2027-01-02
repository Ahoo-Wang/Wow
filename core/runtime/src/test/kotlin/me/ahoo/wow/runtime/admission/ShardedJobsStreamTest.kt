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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.api.schedule.DisableJob
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobRule
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.RescheduleJob
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.cancelledByFatal
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.cluster.TopicRouter
import me.ahoo.wow.runtime.overflown
import me.ahoo.wow.runtime.schedule.ShardedJobs
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.runtime.wait.StreamedWait
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.TraceContext
import me.ahoo.wow.spi.observation.trace
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import kotlin.time.Duration.Companion.milliseconds

/**
 * Sharded job commands combine per-partition outcomes without hiding commits, unknown outcomes,
 * or throwing shards (#6817, #8556, #10419).
 */
class ShardedJobsStreamTest {
    private val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 */5 * * * *"), JobScope.SHARDED)

    private fun gateway(
        partitions: Int = 2,
        log: InMemoryEventLog = InMemoryEventLog(partitions = partitions),
        topicRouter: TopicRouter? = null,
        directory: SubscriptionDirectory = SubscriptionDirectory.NONE,
        router: CommandRouter = CommandRouter.LOCAL,
    ): CommandGateway {
        val registry = ModelRegistry(listOf(ScheduleJobModel.model("shop", listOf(sweep))))
        val waits = WaitRegistry()
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            waits,
            directory,
            LocalSignalSender("node-1", waits),
            Origin("shop-service", "node-1"),
            router = router,
            topicRouter = topicRouter,
        )
        return CommandGateway(
            registry,
            mapOf("shop" to coordinator),
            committed = CommittedRequests.of(log),
            policies = WritePolicies.NONE,
            fanOut = ShardedJobs.of(mapOf("shop" to listOf(sweep)), mapOf("shop" to partitions)),
        )
    }

    private fun request(
        command: String = ScheduleJobs.ENABLE_JOB,
        body: Any = EnableJob(sweep.name),
        requestId: String? = null,
        wait: WaitPlan = WaitPlan.DEFAULT,
        call: CallContext? = null,
        caller: Caller = Caller.of(Caller.DEFAULT_TENANT, subject = "operator"),
    ): ServerCommandRequest = ServerCommandRequest(
        context = "shop",
        aggregate = ScheduleJobs.AGGREGATE,
        command = command,
        body = CommandBody.Value(body),
        caller = caller,
        aggregateId = sweep.name,
        requestId = requestId,
        wait = wait,
        call = call,
    )

    private fun shardResult(
        shard: Command<*>,
        status: CommandResult.Status,
        code: String? = null,
        message: String? = null,
        hop: Hop = Hop.committed("shop"),
        version: Int? = null,
    ): CommandResult = CommandResult(
        commandId = shard.id,
        requestId = shard.requestId,
        correlationId = shard.id,
        ref = shard.ref,
        hop = hop,
        function = FunctionInfo(FunctionKind.COMMAND, "shop", ScheduleJobs.AGGREGATE, "EnableJob"),
        status = status,
        version = version,
        error = code?.let { ErrorInfo(it, message ?: it) },
        signalTime = 1L,
    )

    @Test
    fun `a streamed sharded job command whose shard throws after acceptance emits a failed result on the job ref`():
        Unit = runBlocking {
        listOf(
            { StorageUnavailableException("log unreachable") } to FrameworkCodes.STORAGE_UNAVAILABLE,
            { IllegalStateException("router failure") } to FrameworkCodes.COMMAND_UNKNOWN,
        ).forEach { (failure, expectedCode) ->
            var accepted = false
            val gw = gateway(router = CommandRouter { _, _, _, _ -> throw failure() })
            val results = withContext(StreamedWait { accepted = true }) {
                gw.send(request()).toList()
            }
            accepted.assert().isTrue()
            results.size.assert().isEqualTo(2)
            results[0].hop.stage.assert().isEqualTo(Stage.ACCEPTED)
            results[0].status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
            results[0].ref.id.assert().isEqualTo(sweep.name)
            results[1].hop.stage.assert().isEqualTo(Stage.COMMITTED)
            results[1].status.assert().isEqualTo(CommandResult.Status.FAILED)
            results[1].error?.code.assert().isEqualTo(expectedCode)
            results[1].ref.id.assert().isEqualTo(sweep.name)
        }
    }

    @Test
    fun `a shard that throws beside a committed shard answers command-unknown with counts on every path`():
        Unit = runBlocking {
        listOf(
            { StorageUnavailableException("log unreachable") },
            { IllegalStateException("router failure") },
        ).forEach { failure ->
            val shard0 = ScheduleJobModel.shardRef("shop", sweep.name, 0, 2)
            val router = CommandRouter { _, command, _, local ->
                if (command.ref == shard0) local() else throw failure()
            }
            // Non-streamed execute path
            val nonStreamed = gateway(router = router).execute(request())
            nonStreamed.status.assert().isEqualTo(CommandResult.Status.FAILED)
            nonStreamed.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            nonStreamed.error!!.extensions.assert().isEqualTo(mapOf("taken" to 1, "total" to 2))
            nonStreamed.error!!.message.assert().contains("1 of 2").doesNotContain("sweep~")

            // Streamed path
            val streamed = withContext(StreamedWait {}) {
                gateway(router = router).send(request()).toList()
            }
            streamed.size.assert().isEqualTo(2)
            val terminal = streamed[1]
            terminal.status.assert().isEqualTo(CommandResult.Status.FAILED)
            terminal.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            terminal.error!!.extensions.assert().isEqualTo(mapOf("taken" to 1, "total" to 2))
            terminal.error!!.message.assert().contains("1 of 2").doesNotContain("sweep~")

            // Internal call path
            val call = CallContext("call-1", Caller.DEFAULT_TENANT, Scope.NONE, Causation("root-1", "ops/default/r@1"))
            val called = gateway(router = router).execute(
                request(call = call, caller = Caller.ofService("ops-service")),
            )
            called.status.assert().isEqualTo(CommandResult.Status.FAILED)
            called.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            called.error!!.extensions.assert().isEqualTo(mapOf("taken" to 1, "total" to 2))
            called.error!!.message.assert().contains("1 of 2").doesNotContain("sweep~")
        }
    }

    @Test
    fun `a foreign CancellationException from one shard becomes that shard's failure and does not hide commits`():
        Unit = runBlocking {
        val shard0 = ScheduleJobModel.shardRef("shop", sweep.name, 0, 2)
        val gw = gateway(
            router = CommandRouter { _, command, _, local ->
                if (command.ref == shard0) local() else throw CancellationException("peer scope closed")
            },
        )
        val result = gw.execute(request())
        result.status.assert().isEqualTo(CommandResult.Status.FAILED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        result.error!!.extensions.assert().isEqualTo(mapOf("taken" to 1, "total" to 2))
        result.error!!.message.assert().contains("1 of 2").doesNotContain("sweep~")
    }

    @Test
    fun `caller cancellation and fatal errors still propagate out of shard execution`(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val cancelling = gateway(
            router = CommandRouter { _, _, _, _ ->
                entered.complete(Unit)
                CompletableDeferred<Settlement>().await()
            },
        )
        val job = async { cancelling.send(request()).toList() }
        entered.await()
        job.cancel()
        assertThrows<CancellationException> { job.await() }

        // Only one shard is fatal: a second one, its waiter already cancelled, would leak its error uncaught.
        val shard0 = ScheduleJobModel.shardRef("shop", sweep.name, 0, 2)
        val fatal = gateway(
            router = CommandRouter { _, command, _, local ->
                if (command.ref == shard0) throw OutOfMemoryError("fatal") else local()
            },
        )
        assertThrows<OutOfMemoryError> { fatal.send(request()).toList() }
    }

    @Test
    fun `a fatal error below what a shard threw propagates, any other failure that shard's result`(): Unit =
        runBlocking {
            val shards = (0 until 2).map { partition ->
                val ref = ScheduleJobModel.shardRef("shop", sweep.name, partition, 2)
                Command("c-$partition", "r-$partition", ref, EnableJob(sweep.name))
            }
            val function = FunctionInfo(FunctionKind.COMMAND, "shop", ScheduleJobs.AGGREGATE, "EnableJob")
            suspend fun firstFailing(failure: Throwable): List<CommandResult> =
                ShardedJobs.runShards(shards[0], shards, function, Clock.systemUTC()) { shard ->
                    if (shard === shards[0]) throw failure
                    shardResult(shard, CommandResult.Status.SUCCEEDED)
                }

            carrying(OutOfMemoryError("heap")).forEach { failure ->
                runCatching { firstFailing(failure) }.exceptionOrNull().assert().describedAs(failure.toString())
                    .isInstanceOf(OutOfMemoryError::class.java).hasMessage("heap")
            }
            listOf(overflown(), cancelledByFatal()).forEach { failure ->
                firstFailing(failure).map { it.status }.assert().describedAs(failure.toString())
                    .containsExactly(CommandResult.Status.FAILED, CommandResult.Status.SUCCEEDED)
            }
        }

    @Test
    fun `a partial commit beside a missing shard answers command-unknown with counts and sanitized reason`():
        Unit = runBlocking {
        val log = InMemoryEventLog(partitions = 4)
        val kernel = Kernel(log)
        val model = ScheduleJobModel.model("shop", listOf(sweep))
        // Enable shards 0, 1, 2 directly, leaving shard 3 missing.
        (0 until 3).forEach { partition ->
            val ref = ScheduleJobModel.shardRef("shop", sweep.name, partition, 4)
            kernel.execute(
                model,
                Command(
                    id = "seed-$partition",
                    requestId = "seed-req-$partition",
                    ref = ref,
                    body = EnableJob(sweep.name),
                    caller = Caller.of(Caller.DEFAULT_TENANT, subject = "operator"),
                ),
            )
        }
        val gw = gateway(partitions = 4, log = log)
        val result = gw.execute(
            request(
                command = ScheduleJobs.RESCHEDULE_JOB,
                body = RescheduleJob(JobRule(cron = "0 */10 * * * *")),
                requestId = "reschedule-1",
            ),
        )
        result.status.assert().isEqualTo(CommandResult.Status.FAILED)
        result.duplicate.assert().isFalse()
        result.ref.id.assert().isEqualTo(sweep.name)
        val error = result.error!!
        error.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        error.extensions.assert().isEqualTo(mapOf("taken" to 3, "total" to 4))
        error.message.assert()
            .contains("3 of 4")
            .contains("same request id")
            .contains(FrameworkCodes.AGGREGATE_NOT_FOUND)
            .doesNotContain("sweep~")
    }

    private suspend fun pairOutcome(
        first: (Command<*>) -> CommandResult,
        second: (Command<*>) -> CommandResult,
    ): CommandResult {
        val shard0 = ScheduleJobModel.shardRef("shop", sweep.name, 0, 2)
        return gateway(
            router = CommandRouter { _, command, _, _ ->
                Settlement(if (command.ref == shard0) first(command) else second(command))
            },
        ).execute(request())
    }

    @Test
    fun `when no shard took the command, unknown outcomes precede failures and failures precede rejections`(): Unit =
        runBlocking {
            val missing: (Command<*>) -> CommandResult = {
                shardResult(it, CommandResult.Status.REJECTED, FrameworkCodes.AGGREGATE_NOT_FOUND, "${it.ref} missing.")
            }
            val disabled: (Command<*>) -> CommandResult = {
                shardResult(it, CommandResult.Status.REJECTED, FrameworkCodes.SCHEDULE_JOB_INVALID, "Disabled.")
            }
            val unavailable: (Command<*>) -> CommandResult = {
                shardResult(it, CommandResult.Status.FAILED, FrameworkCodes.STORAGE_UNAVAILABLE, "Store down.")
            }
            val unknown: (Command<*>) -> CommandResult = {
                shardResult(it, CommandResult.Status.FAILED, FrameworkCodes.COMMAND_UNKNOWN, "Outcome unknown.")
            }
            val timedOut: (Command<*>) -> CommandResult = {
                shardResult(
                    it,
                    CommandResult.Status.FAILED,
                    FrameworkCodes.WAIT_TIMEOUT,
                    "Wait timed out.",
                    hop = Hop.accepted("shop"),
                )
            }
            val statusUnknown: (Command<*>) -> CommandResult = { shardResult(it, CommandResult.Status.UNKNOWN) }

            pairOutcome(missing, unknown).also {
                it.status.assert().isEqualTo(CommandResult.Status.FAILED)
                it.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
                it.error!!.extensions.assert().isEmpty()
            }
            pairOutcome(disabled, timedOut).also {
                it.status.assert().isEqualTo(CommandResult.Status.FAILED)
                it.error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
                it.error!!.extensions.assert().isEmpty()
            }
            pairOutcome(missing, statusUnknown).also {
                it.status.assert().isEqualTo(CommandResult.Status.UNKNOWN)
                it.error.assert().isNull()
            }
            pairOutcome(missing, unavailable).also {
                it.status.assert().isEqualTo(CommandResult.Status.FAILED)
                it.error!!.code.assert().isEqualTo(FrameworkCodes.STORAGE_UNAVAILABLE)
            }
            pairOutcome(unavailable, timedOut).also {
                it.status.assert().isEqualTo(CommandResult.Status.FAILED)
                it.error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
            }
        }

    @Test
    fun `a post-commit wait timeout beside successes counts as taken and answers wait-timeout without partial counts`():
        Unit = runBlocking {
        val shard0 = ScheduleJobModel.shardRef("shop", sweep.name, 0, 2)
        val snapshotHop = Hop.snapshot("shop")
        val withSnapshot = object : SubscriptionDirectory {
            override fun kindOf(context: String, subscription: String): FunctionKind? =
                FunctionKind.SYSTEM.takeIf { context == "shop" && subscription == snapshotHop.subscription }

            override suspend fun hasHandled(subscription: String, stream: EventStreamRecord): Boolean = false
        }
        val result = gateway(
            directory = withSnapshot,
            router = CommandRouter { _, command, _, local ->
                val settled = local()
                if (command.ref == shard0) {
                    settled.copy(
                        reached = listOf(
                            shardResult(command, CommandResult.Status.SUCCEEDED, hop = snapshotHop, version = 1),
                        ),
                    )
                } else {
                    settled
                }
            },
        ).execute(request(wait = WaitPlan.DEFAULT.within(100.milliseconds)))
        result.status.assert().isEqualTo(CommandResult.Status.FAILED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.WAIT_TIMEOUT)
        result.error!!.extensions.assert().isEmpty()
    }

    @Test
    fun `partial reasons sanitize shard request ids and command ids and deduplicate identical causes`(): Unit =
        runBlocking {
            val shard0 = ScheduleJobModel.shardRef("shop", sweep.name, 0, 4)
            val reused = gateway(
                partitions = 4,
                router = CommandRouter { _, command, _, local ->
                    if (command.ref == shard0) {
                        local()
                    } else {
                        Settlement(
                            shardResult(
                                command,
                                CommandResult.Status.REJECTED,
                                FrameworkCodes.COMMAND_REQUEST_ID_REUSED,
                                "Request ${command.requestId} (${command.id}) was already used on ${command.ref}.",
                            ),
                        )
                    }
                },
            ).execute(request(requestId = "parent-req-1"))
            val shard1ReqId = ShardedJobs.shardRequestId("parent-req-1", 1)
            val shard2ReqId = ShardedJobs.shardRequestId("parent-req-1", 2)
            val shard3ReqId = ShardedJobs.shardRequestId("parent-req-1", 3)
            reused.status.assert().isEqualTo(CommandResult.Status.FAILED)
            reused.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            reused.error!!.extensions.assert().isEqualTo(mapOf("taken" to 1, "total" to 4))
            reused.error!!.message.assert()
                .contains("1 of 4")
                .contains("${FrameworkCodes.COMMAND_REQUEST_ID_REUSED} (3):")
                .contains("parent-req-1")
                .doesNotContain(shard1ReqId)
                .doesNotContain(shard2ReqId)
                .doesNotContain(shard3ReqId)
                .doesNotContain("sweep~")
        }

    @Test
    fun `partial reasons rank unknown and failure causes before rejections when capping at three`(): Unit =
        runBlocking {
            val shards = (0 until 8).map { ScheduleJobModel.shardRef("shop", sweep.name, it, 8) }
            val capped = gateway(
                partitions = 8,
                router = CommandRouter { _, command, _, local ->
                    when (command.ref) {
                        shards[0], shards[1], shards[2], shards[3] -> local()
                        shards[4] -> Settlement(
                            shardResult(
                                command,
                                CommandResult.Status.REJECTED,
                                FrameworkCodes.AGGREGATE_NOT_FOUND,
                                "One.",
                            ),
                        )
                        shards[5] -> Settlement(
                            shardResult(
                                command,
                                CommandResult.Status.REJECTED,
                                FrameworkCodes.SCHEDULE_JOB_INVALID,
                                "Two.",
                            ),
                        )
                        shards[6] -> Settlement(
                            shardResult(
                                command,
                                CommandResult.Status.FAILED,
                                FrameworkCodes.STORAGE_UNAVAILABLE,
                                "Three.",
                            ),
                        )
                        else -> Settlement(shardResult(command, CommandResult.Status.UNKNOWN))
                    }
                },
            ).execute(request())
            capped.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            capped.error!!.extensions.assert().isEqualTo(mapOf("taken" to 4, "total" to 8))
            // Unknown (shards[7]) and failure (shards[6]) outrank rejections so they stay in the top 3; shards[5]
            // (the second rejection) moves into "and 1 more reason".
            capped.error!!.message.assert()
                .contains("4 of 8")
                .contains(FrameworkCodes.COMMAND_UNKNOWN)
                .contains(FrameworkCodes.STORAGE_UNAVAILABLE)
                .contains(FrameworkCodes.AGGREGATE_NOT_FOUND)
                .doesNotContain(FrameworkCodes.SCHEDULE_JOB_INVALID)
                .contains("and 1 more reason")
            val problem = InProcessCommandClient.problemOf(capped)
            problem.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            problem.message.assert().contains("4 of 8").doesNotContain("did not take the command")
        }

    @Test
    fun `failed and rejected results at a HANDLED hop count as taken rather than partial`(): Unit = runBlocking {
        val parent = Command(
            id = "parent-1",
            requestId = "req-1",
            ref = AggregateType("shop", ScheduleJobs.AGGREGATE).ref(Caller.DEFAULT_TENANT, sweep.name),
            body = EnableJob(sweep.name),
            caller = Caller.of(Caller.DEFAULT_TENANT, subject = "operator"),
        )
        val entry = ShardedJobs.of(mapOf("shop" to listOf(sweep)), mapOf("shop" to 2)).find("shop", sweep.name)!!
        val shards = ShardedJobs.shardCommands(parent, entry) { "cmd-${parent.id}" }
        val function = FunctionInfo(FunctionKind.COMMAND, "shop", ScheduleJobs.AGGREGATE, "EnableJob")
        val handledHop = Hop.handled("projection.run", "shop")

        val parked = ShardedJobs.aggregate(
            parent,
            shards,
            function,
            listOf(
                shardResult(shards[0], CommandResult.Status.SUCCEEDED, hop = handledHop, version = 1),
                shardResult(
                    shards[1],
                    CommandResult.Status.FAILED,
                    FrameworkCodes.SUBSCRIPTION_PARKED,
                    "Subscription parked.",
                    hop = handledHop,
                ),
            ),
            now = 1L,
        )
        parked.status.assert().isEqualTo(CommandResult.Status.FAILED)
        parked.error!!.code.assert().isEqualTo(FrameworkCodes.SUBSCRIPTION_PARKED)
        parked.error!!.extensions.assert().isEmpty()

        val handledRejected = ShardedJobs.aggregate(
            parent,
            shards,
            function,
            listOf(
                shardResult(shards[0], CommandResult.Status.SUCCEEDED, hop = handledHop, version = 1),
                shardResult(
                    shards[1],
                    CommandResult.Status.REJECTED,
                    "shop.downstream.refused",
                    "Downstream rejected.",
                    hop = handledHop,
                ),
            ),
            now = 1L,
        )
        handledRejected.status.assert().isEqualTo(CommandResult.Status.REJECTED)
        handledRejected.error!!.code.assert().isEqualTo("shop.downstream.refused")
        handledRejected.error!!.extensions.assert().isEmpty()
    }

    @Test
    fun `topic-routed accepted-only wait answers partial command-unknown at ACCEPTED when one shard fails`():
        Unit = runBlocking {
        val scheduleType = AggregateType("shop", ScheduleJobs.AGGREGATE)
        val topicRouter = TopicRouter(
            types = setOf(scheduleType),
            topic = "shop.commands",
            partitions = 2,
            producer = object : TopicProducer {
                override suspend fun send(topic: String, messages: List<TopicMessage>) {
                    if (messages.any { it.partition == 1 }) {
                        throw IllegalStateException("broker rejected partition 1")
                    }
                }
            },
        )
        val gw = gateway(partitions = 2, topicRouter = topicRouter)
        val result = gw.execute(
            request(
                command = ScheduleJobs.DISABLE_JOB,
                body = DisableJob(),
                wait = WaitPlan.ACCEPTED,
            ),
        )
        result.hop.stage.assert().isEqualTo(Stage.ACCEPTED)
        result.status.assert().isEqualTo(CommandResult.Status.FAILED)
        result.error!!.code.assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        result.error!!.extensions.assert().isEqualTo(mapOf("taken" to 1, "total" to 2))
        result.error!!.message.assert().contains("1 of 2").doesNotContain("sweep~")
    }

    @Test
    fun `derived shard commands preserve sourceAppendId, decidedAt, and caller metadata`() {
        val jobRef = AggregateType("shop", ScheduleJobs.AGGREGATE).ref(Caller.DEFAULT_TENANT, sweep.name)
        val entry = ShardedJobs.of(mapOf("shop" to listOf(sweep)), mapOf("shop" to 2)).find("shop", sweep.name)!!
        val scope = Scope(ownerId = "owner-1", spaceId = "space-1")
        val headers = mapOf("x-req" to "req-meta")
        val causation = Causation("root-cmd", "shop/default/order-1@2")
        val operator = Operator.of("op-1", Caller.DEFAULT_TENANT, actedElsewhere = true)
        val wait = WaitPlan.COMMITTED.within(500.milliseconds)

        var seq = 0
        val timedParent = Command(
            id = "parent-timed",
            requestId = "req-timed",
            ref = jobRef,
            body = EnableJob(sweep.name),
            expectedVersion = 3,
            scope = scope,
            headers = headers,
            causation = causation,
            operator = operator,
            wait = wait,
            assigned = true,
            decidedAt = 1_700_000_123_456L,
            sourceAppendId = "append-42",
        )
        val timedShards = ShardedJobs.shardCommands(timedParent, entry) { "shard-${++seq}" }
        timedShards.size.assert().isEqualTo(2)
        timedShards.forEachIndexed { partition, shard ->
            shard.id.assert().isEqualTo("shard-${partition + 1}")
            shard.requestId.assert().isEqualTo(ShardedJobs.shardRequestId("req-timed", partition))
            shard.ref.assert().isEqualTo(ScheduleJobModel.shardRef("shop", sweep.name, partition, 2))
            shard.body.assert().isEqualTo(timedParent.body)
            shard.expectedVersion.assert().isNull()
            shard.scope.assert().isEqualTo(scope)
            shard.headers.assert().isEqualTo(headers)
            shard.causation.assert().isEqualTo(causation)
            shard.operator.assert().isEqualTo(operator)
            shard.wait.assert().isEqualTo(wait)
            shard.caller.assert().isNull()
            shard.assigned.assert().isTrue()
            shard.decidedAt.assert().isEqualTo(1_700_000_123_456L)
            shard.sourceAppendId.assert().isEqualTo("append-42")
        }

        val caller = Caller.of(Caller.DEFAULT_TENANT, scope = scope, subject = "operator", roles = setOf("ops"))
        val callerParent = Command(
            id = "parent-caller",
            requestId = "req-caller",
            ref = jobRef,
            body = EnableJob(sweep.name),
            expectedVersion = 1,
            caller = caller,
            decidedAt = 1_700_000_999_000L,
        )
        ShardedJobs.shardCommands(callerParent, entry) { "caller-shard-${++seq}" }.forEach { shard ->
            shard.expectedVersion.assert().isNull()
            shard.caller.assert().isEqualTo(caller)
            shard.decidedAt.assert().isEqualTo(1_700_000_999_000L)
            shard.sourceAppendId.assert().isNull()
        }
    }

    @Test
    fun `sharded job dispatch propagates admission trace context to every shard`(): Unit = runBlocking {
        val traceFields = mapOf("traceparent" to "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
        val observedTraces = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
        val traceContext = object : TraceContext() {
            override val fields: Map<String, String> = traceFields
        }
        val observer = object : Observer {
            override fun admitting(
                context: String,
                aggregate: String,
                command: String,
                trace: Map<String, String>,
            ): Observation = object : Observation {
                override val context = traceContext
            }
        }
        val waits = WaitRegistry()
        val coordinator = WaitCoordinator(
            Executor(Kernel(InMemoryEventLog(partitions = 2))),
            waits,
            SubscriptionDirectory.NONE,
            LocalSignalSender("node-1", waits),
            Origin("shop-service", "node-1"),
            router = CommandRouter { _, command, _, local ->
                observedTraces += command.ref.id to kotlin.coroutines.coroutineContext.trace
                local()
            },
            observer = observer,
        )
        val gw = CommandGateway(
            ModelRegistry(listOf(ScheduleJobModel.model("shop", listOf(sweep)))),
            mapOf("shop" to coordinator),
            committed = CommittedRequests.NONE,
            policies = WritePolicies.NONE,
            observer = observer,
            fanOut = ShardedJobs.of(mapOf("shop" to listOf(sweep)), mapOf("shop" to 2)),
        )
        val dispatched = gw.execute(
            ServerCommandRequest(
                context = "shop",
                aggregate = ScheduleJobs.AGGREGATE,
                command = ScheduleJobs.ENABLE_JOB,
                body = CommandBody.Value(EnableJob(sweep.name)),
                caller = Caller.of(Caller.DEFAULT_TENANT, subject = "operator"),
                aggregateId = sweep.name,
                trace = traceFields,
            ),
        )
        dispatched.status.assert().isEqualTo(CommandResult.Status.SUCCEEDED)
        observedTraces.size.assert().isEqualTo(2)
        observedTraces.forEach { (_, shardTrace) -> shardTrace.assert().isEqualTo(traceFields) }
    }
}
