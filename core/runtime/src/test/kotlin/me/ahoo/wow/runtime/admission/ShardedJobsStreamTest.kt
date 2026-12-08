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

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.Executor
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.runtime.wait.LocalSignalSender
import me.ahoo.wow.runtime.wait.StreamedWait
import me.ahoo.wow.runtime.wait.SubscriptionDirectory
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.WaitRegistry
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.wait.Origin
import org.junit.jupiter.api.Test

/** Streamed sharded job commands turn non-fatal post-acceptance failures into FAILED results (#6817, #8556). */
class ShardedJobsStreamTest {
    private val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 */5 * * * *"), JobScope.SHARDED)

    private fun gateway(failure: () -> Throwable): CommandGateway {
        val log = InMemoryEventLog(partitions = 2)
        val registry = ModelRegistry(listOf(ScheduleJobModel.model("shop", listOf(sweep))))
        val waits = WaitRegistry()
        val coordinator = WaitCoordinator(
            Executor(Kernel(log)),
            waits,
            SubscriptionDirectory.NONE,
            LocalSignalSender("node-1", waits),
            Origin("shop-service", "node-1", "127.0.0.1:9090"),
            router = CommandRouter { _, _, _, _ -> throw failure() },
        )
        return CommandGateway(
            registry,
            mapOf("shop" to coordinator),
            committed = CommittedRequests.of(log),
            policies = WritePolicies.NONE,
            shardedJobs = ShardedJobs.of(mapOf("shop" to listOf(sweep)), mapOf("shop" to 2)),
        )
    }

    @Test
    fun `a streamed sharded job command whose shard throws after acceptance emits a failed result on the job ref`():
        Unit = runBlocking {
        listOf(
            { StorageUnavailableException("log unreachable") } to FrameworkCodes.STORAGE_UNAVAILABLE,
            { IllegalStateException("router failure") } to FrameworkCodes.COMMAND_UNKNOWN,
        ).forEach { (failure, expectedCode) ->
            var accepted = false
            val request = ServerCommandRequest(
                context = "shop",
                aggregate = ScheduleJobs.AGGREGATE,
                command = ScheduleJobs.ENABLE_JOB,
                body = CommandBody.Value(EnableJob(sweep.name)),
                caller = Caller.of(Caller.DEFAULT_TENANT, subject = "operator"),
                aggregateId = sweep.name,
            )
            val results = withContext(StreamedWait { accepted = true }) {
                gateway(failure).send(request).toList()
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
}
