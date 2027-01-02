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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.schedule.DisableJob
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.LoggedEvents
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.subscription.eventually
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.Partitioner
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds

/**
 * #7351: a context's SYSTEM and SHARDED job instances are brought in line by the node that acquires their partition,
 * each partition sending its own instances' commands, and its hand-off cancelling what it has not sent.
 */
class PartitionJobsTest {
    private val nightly = ScheduleJob("nightly", ScheduleRule.Cron("0 0 3 * * *"))
    private val report = ScheduleJob("report", ScheduleRule.Cron("0 0 4 * * *"), JobScope.TENANT)
    private val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 0 5 * * *"), JobScope.SHARDED)
    private val jobs = listOf(nightly, report, sweep)
    private val model = ScheduleJobModel.model("shop", jobs)
    private val sent = CopyOnWriteArrayList<Pair<AggregateRef, Any>>()

    private fun of(
        jobs: List<ScheduleJob> = this.jobs,
        options: ServiceNodeOptions = ServiceNodeOptions(),
        forward: suspend (Command<*>) -> Settlement = { settled(it) },
    ): PartitionJobs? = PartitionJobs.of(
        "node-1",
        "shop",
        jobs,
        listOf(model),
        options,
        PARTITIONS,
        GlobalIdGenerator.UUID_V7,
        Dispatchers.Default,
    )?.also { it.forward = { _, command -> forward(command) } }

    private fun settled(command: Command<*>): Settlement {
        sent += command.ref to command.body
        return Settlement(
            CommandResult(
                commandId = command.id,
                requestId = command.requestId,
                correlationId = command.id,
                ref = command.ref,
                hop = Hop.committed("shop"),
                function = FunctionInfo(FunctionKind.COMMAND, "shop", ScheduleJobs.AGGREGATE, ScheduleJobs.ENABLE_JOB),
                status = CommandResult.Status.SUCCEEDED,
                signalTime = 0,
            ),
        )
    }

    private fun committed(command: Command<*>): CommandOutcome = CommandOutcome.Committed(
        EventStreamRecord(
            command.ref,
            1,
            command.id,
            command.requestId,
            ScheduleJobs.ENABLE_JOB,
            0L,
            listOf(EventRecord("JobEnabled", 1, "{}")),
            Scope.NONE,
            appendId = "append-${command.requestId}",
        ),
        LogPosition(0, 1),
        Any(),
    )

    @Test
    fun `each partition sends the commands of its own instances, a SHARDED job's in each`(): Unit =
        runBlocking {
            val inLine = checkNotNull(of())
            val system = ScheduleJobModel.refOf("shop", "nightly")
            val home = Partitioner.partitionOf(system, PARTITIONS)
            val other = (home + 1) % PARTITIONS
            inLine.startPartition(home)
            inLine.startPartition(other)
            eventually { sent.size == 3 }
            inLine.stop()
            // Each instance in a partition runs in its own coroutine; a TENANT job's instances are its tenants'.
            sent.filter { it.first == system }.assert().containsExactly(system to EnableJob("nightly"))
            sent.map { it.first.id }.toSet().assert().containsExactlyInAnyOrder(
                "nightly",
                ScheduleJobModel.shardRef("shop", "sweep", home, PARTITIONS).id,
                ScheduleJobModel.shardRef("shop", "sweep", other, PARTITIONS).id,
            )
            sent.filter { it.first.id.startsWith("sweep~$other~") }.single().second
                .assert().isEqualTo(EnableJob("sweep"))
            inLine.partitions.assert().isEmpty()
        }

    @Test
    fun `an instance brought in line is logged with its definition as Wow's JSON writes it`(): Unit = runBlocking {
        LoggedEvents.of<PartitionJobs>().use { logged ->
            val home = Partitioner.partitionOf(ScheduleJobModel.refOf("shop", "nightly"), PARTITIONS)
            // Only a commit is logged: an instance already in line is not.
            val inLine = checkNotNull(of(listOf(nightly)) { settled(it).copy(outcome = committed(it)) })
            inLine.startPartition(home)
            eventually { logged.messages.isNotEmpty() }
            inLine.stop()
            val definition = """EnableJob {"job":"nightly","rule":null}"""
            logged.messages.single().assert().endsWith("acquired partition $home of shop: $definition.")
        }
    }

    @Test
    fun `a job the configuration disables is sent DisableJob, and TENANT jobs alone send nothing`(): Unit =
        runBlocking {
            val options = ServiceNodeOptions(schedules = mapOf("nightly" to JobOptions(enabled = false)))
            val home = Partitioner.partitionOf(ScheduleJobModel.refOf("shop", "nightly"), PARTITIONS)
            val inLine = checkNotNull(of(listOf(nightly), options)).also { it.startPartition(home) }
            eventually { sent.isNotEmpty() }
            inLine.stop()
            sent.assert().containsExactly(ScheduleJobModel.refOf("shop", "nightly") to DisableJob())
            of(listOf(report)).assert().isNull()
        }

    @Test
    fun `a hand-off cancels in-flight sends in the partition, and a second start sends nothing more`(): Unit =
        runBlocking {
            val system = ScheduleJobModel.refOf("shop", "nightly")
            val home = Partitioner.partitionOf(system, PARTITIONS)
            val shard = ScheduleJobModel.shardRef("shop", "sweep", home, PARTITIONS)
            val cancelled = AtomicInteger()
            val held = checkNotNull(
                of { command ->
                    sent += command.ref to command.body
                    try {
                        awaitCancellation()
                    } catch (stopped: CancellationException) {
                        cancelled.incrementAndGet()
                        throw stopped
                    }
                },
            )
            held.startPartition(home)
            // Bounded, so that a sender that sends nothing fails the test instead of hanging it.
            withTimeout(10.seconds) { eventually { sent.size == 2 } }
            held.startPartition(home)
            held.partitions.assert().containsExactly(home)
            held.stopPartition(home)
            // Both instances' in-flight sends were cancelled, and the second startPartition launched no duplicate send.
            cancelled.get().assert().isEqualTo(2)
            sent.assert().containsExactlyInAnyOrder(
                system to EnableJob("nightly"),
                shard to EnableJob("sweep"),
            )
            held.partitions.assert().isEmpty()
        }

    private companion object {
        const val PARTITIONS = 4
    }
}
