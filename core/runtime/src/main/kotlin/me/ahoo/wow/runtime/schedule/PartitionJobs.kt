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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.runtime.cluster.PartitionWork
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.runtime.subscription.RetryPolicy
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.spi.id.GlobalIdGenerator
import me.ahoo.wow.spi.json.CommandTexts
import me.ahoo.wow.spi.log.Partitioner
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext

/**
 * The bringing-in-line of a context's [JobScope.SYSTEM] and [JobScope.SHARDED] jobs, partition by partition (#7351):
 * as the node acquires a partition, it sends each job instance that lies in it the command the host's configuration
 * asks for ([ScheduleJobRuntime.startup]), each retried until it settles ([ScheduleJobRuntime.send]); the partition's
 * hand-off cancels what it has not sent yet before its lease is released, so a node never sends as the owner of a
 * partition it handed off. A partition whose gate a fence or a renewal closed before its start ended starts no send, or
 * cancels the one it started once the start ends. A loss of the lease cancels it at the reconcile the loss wakes, as
 * [PartitionWork] says: what it sends until then is forwarded, the partition's gate being closed, to its next owner,
 * which decides it by its own definition.
 *
 * So the node that owns an instance's partition brings it in line by its own definition of the job: a job a release
 * adds is enabled once a node of that release acquires the partition, and a changed default applies then. A node of an
 * earlier release that acquires it during a roll decides by its definition, as it did at its start, and the last
 * owner's applies once the roll is over. An unchanged instance decides a NoOp: one load of its state, no event and no
 * snapshot write. What an operator did to an instance survives (a held disable, its own rule). A node on standby
 * acquires no partition, so it sends nothing.
 */
internal class PartitionJobs(
    private val node: String,
    private val context: String,
    private val model: AggregateModel<*>,
    /** The commands of each partition: those of the job instances that lie in it. */
    private val commands: Map<Int, List<Pair<AggregateRef, Any>>>,
    private val retry: RetryPolicy,
    private val ids: () -> String,
    private val scope: CoroutineScope,
) : PartitionWork {
    /** How a command reaches its instance: the context's coordinator, set once it is built, after the ownership. */
    @Volatile
    lateinit var forward: suspend (AggregateModel<*>, Command<*>) -> Settlement

    private val sending = ConcurrentHashMap<Int, Job>()

    /** The partitions it sends the commands of, or sent them, since their acquisition. */
    val partitions: Set<Int> get() = sending.keys.toSortedSet()

    override suspend fun startPartition(partition: Int) {
        val due = commands[partition] ?: return
        sending.computeIfAbsent(partition) {
            scope.launch {
                ScheduleJobRuntime.send(model, due, retry, ids) { target, command ->
                    forward(target, command).also { logged(partition, command, it) }
                }
            }
        }
    }

    override suspend fun stopPartition(partition: Int) {
        sending.remove(partition)?.cancelAndJoin()
    }

    override suspend fun stop() {
        ArrayList(sending.keys).forEach { stopPartition(it) }
    }

    /** An instance this acquisition changed is logged, with the definition it applied: the release's own. */
    private fun logged(partition: Int, command: Command<*>, settlement: Settlement) {
        if (settlement.outcome is CommandOutcome.Committed) {
            logger.info {
                "$node brought the job instance ${command.ref} in line by its own definition of the job as it " +
                    "acquired partition $partition of $context: ${CommandTexts.describe(command.body)}."
            }
        }
    }

    internal companion object {
        private val logger = KotlinLogging.logger {}

        /**
         * The bringing-in-line of [context]'s [jobs] under the node's [options] (`wow.schedules.<job>.*`, the timers'
         * retry), over a log of [partitions], its job aggregate among [models], none when no job is SYSTEM or SHARDED:
         * the commands of each partition are those of the instances that lie in it, a SHARDED job's one per partition.
         * Its sends run in [coroutines], ids from [ids].
         */
        @Suppress("LongParameterList") // What the node has: its name, its models, its options and its ids.
        fun of(
            node: String,
            context: String,
            jobs: List<ScheduleJob>,
            models: List<AggregateModel<*>>,
            options: ServiceNodeOptions,
            partitions: Int,
            ids: GlobalIdGenerator,
            coroutines: CoroutineContext,
        ): PartitionJobs? {
            val model = models.firstOrNull { it.type == ScheduleJobs.typeOf(context) } ?: return null
            val all = ScheduleJobRuntime.startup(context, jobs, options.schedules, partitions)
            if (all.isEmpty()) {
                return null
            }
            val commands = all.groupBy { (ref, _) -> Partitioner.partitionOf(ref, partitions) }
            val scope = CoroutineScope(SupervisorJob() + coroutines)
            return PartitionJobs(node, context, model, commands, options.timers.retry, ids::next, scope)
        }
    }
}
