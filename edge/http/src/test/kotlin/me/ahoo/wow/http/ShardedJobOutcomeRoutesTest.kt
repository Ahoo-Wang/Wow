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

package me.ahoo.wow.http

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.DisableJob
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.cluster.CommandRouter
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType

/**
 * HTTP problem and SSE answers for sharded job commands whose shards disagree or throw (#10419).
 */
class ShardedJobOutcomeRoutesTest {
    private val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 */5 * * * *"), JobScope.SHARDED)
    private val defaultTenant = mapOf(
        "X-Tenant-Level" to "true",
        "X-Tenant" to Caller.DEFAULT_TENANT,
        "X-Admin" to "true",
    )

    private fun seedShard(sharded: HttpNode, partition: Int, body: Any, id: String) = runBlocking {
        sharded.kernel.execute(
            ScheduleJobModel.model(CONTEXT, listOf(sweep)),
            Command(
                id = id,
                requestId = "req-$id",
                ref = ScheduleJobModel.shardRef(CONTEXT, sweep.name, partition, 4),
                body = body,
                caller = Caller.of(Caller.DEFAULT_TENANT, subject = OPERATOR),
            ),
        )
    }

    @Test
    fun `rescheduling a sharded job with one missing shard answers 503 command-unknown with counts and retries safely`() {
        val sharded = HttpNode(jobs = listOf(sweep), authorizer = operatorsOnly, partitions = 4)
        // Seed only partitions 0..2, leaving partition 3 without an instance yet.
        (0 until 3).forEach { p -> seedShard(sharded, p, EnableJob(sweep.name), "enable-$p") }

        val requestId = "reschedule-partial-1"
        val partial = sharded.post(
            "/shop/schedule/sweep/wow.schedule.reschedule-job",
            """{"rule":{"cron":"0 */15 * * * *","timeZone":"Asia/Shanghai"}}""",
            user = OPERATOR,
            headers = defaultTenant + (WowHeaders.REQUEST_ID to requestId),
        )
        partial.status.assert().withFailMessage { partial.body.toString() }.isEqualTo(503)
        partial.contentType.assert().isEqualTo("application/problem+json")
        partial.headers.getFirst("Retry-After").assert().isEqualTo("1")
        val body = partial.body!!
        body["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        body["retry"].asString().assert().isEqualTo("same-request")
        body["taken"].asInt().assert().isEqualTo(3)
        body["total"].asInt().assert().isEqualTo(4)
        body["detail"].asString().assert()
            .contains("3 of 4")
            .contains("same request id")
            .contains(FrameworkCodes.AGGREGATE_NOT_FOUND)
            .doesNotContain("sweep~")
        body.toString().assert().doesNotContain("sweep~")

        // Once the missing shard exists, retrying with the same request id finishes cleanly without duplicating 0..2.
        seedShard(sharded, 3, EnableJob(sweep.name), "enable-3")
        val retried = sharded.post(
            "/shop/schedule/sweep/wow.schedule.reschedule-job",
            """{"rule":{"cron":"0 */15 * * * *","timeZone":"Asia/Shanghai"}}""",
            user = OPERATOR,
            headers = defaultTenant + (WowHeaders.REQUEST_ID to requestId),
        )
        retried.status.assert().withFailMessage { retried.body.toString() }.isEqualTo(200)
        retried.body!!["duplicate"].asBoolean().assert().isFalse()
        runBlocking {
            (0 until 4).forEach { p ->
                val ref = ScheduleJobModel.shardRef(CONTEXT, sweep.name, p, 4)
                val state = sharded.reads.latest(ref)!!.state
                state["rule"]["expression"].asString().assert().isEqualTo("0 */15 * * * *")
                // Shards 0..2 deduplicated the retry (enable + first reschedule = 2 streams); shard 3 committed once.
                sharded.log.read(ref).toList().size.assert().isEqualTo(2)
            }
        }
    }

    @Test
    fun `rescheduling a sharded job with one disabled shard answers 503 command-unknown naming why the other refused`() {
        val sharded = HttpNode(jobs = listOf(sweep), authorizer = operatorsOnly, partitions = 4)
        sharded.post("/shop/schedule/sweep/wow.schedule.enable-job", """{"job":"sweep"}""", OPERATOR, defaultTenant)
            .status.assert().isEqualTo(200)
        // Disable shard 3 alone.
        val model = ScheduleJobModel.model(CONTEXT, listOf(sweep))
        runBlocking {
            sharded.kernel.execute(
                model,
                Command(
                    id = "disable-3",
                    requestId = "disable-req-3",
                    ref = ScheduleJobModel.shardRef(CONTEXT, sweep.name, 3, 4),
                    body = DisableJob(),
                    caller = Caller.of(Caller.DEFAULT_TENANT, subject = OPERATOR),
                ),
            )
        }

        val partial = sharded.post(
            "/shop/schedule/sweep/wow.schedule.reschedule-job",
            """{"rule":{"cron":"0 */20 * * * *"}}""",
            user = OPERATOR,
            headers = defaultTenant,
        )
        partial.status.assert().withFailMessage { partial.body.toString() }.isEqualTo(503)
        val body = partial.body!!
        body["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
        body["taken"].asInt().assert().isEqualTo(3)
        body["total"].asInt().assert().isEqualTo(4)
        body["detail"].asString().assert()
            .contains("3 of 4")
            .contains(FrameworkCodes.SCHEDULE_JOB_INVALID)
            .doesNotContain("sweep~")
    }

    @Test
    fun `a shard that throws beside a committed shard answers 503 command-unknown over JSON and SSE`() {
        val shard0 = ScheduleJobModel.shardRef(CONTEXT, sweep.name, 0, 2)
        listOf(
            { StorageUnavailableException("log down") },
            { IllegalStateException("unexpected shard failure") },
        ).forEach { failure ->
            val sharded = HttpNode(
                jobs = listOf(sweep),
                authorizer = operatorsOnly,
                partitions = 2,
                router = CommandRouter { _, command, _, local ->
                    if (command.ref == shard0) local() else throw failure()
                },
            )
            // Non-streamed JSON
            val jsonAnswer = sharded.post(
                "/shop/schedule/sweep/wow.schedule.enable-job",
                """{"job":"sweep"}""",
                user = OPERATOR,
                headers = defaultTenant,
            )
            jsonAnswer.status.assert().withFailMessage { jsonAnswer.body.toString() }.isEqualTo(503)
            jsonAnswer.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.COMMAND_UNKNOWN)
            jsonAnswer.body["taken"].asInt().assert().isEqualTo(1)
            jsonAnswer.body["total"].asInt().assert().isEqualTo(2)
            jsonAnswer.body["detail"].asString().assert().contains("1 of 2").doesNotContain("sweep~")

            // Streamed SSE
            val sseBody = sharded.client.post().uri("/shop/schedule/sweep/wow.schedule.enable-job")
                .header("X-User", OPERATOR)
                .header("X-Tenant", Caller.DEFAULT_TENANT)
                .header("X-Tenant-Level", "true")
                .header("X-Admin", "true")
                .header("Content-Type", "application/json")
                .accept(MediaType.TEXT_EVENT_STREAM)
                .bodyValue("""{"job":"sweep"}""")
                .exchange()
                .expectStatus().isOk
                .expectBody(String::class.java)
                .returnResult()
                .responseBody!!
            sseBody.assert()
                .contains("event:accepted")
                .contains("event:committed")
                .contains("\"status\":\"failed\"")
                .contains("\"code\":\"${FrameworkCodes.COMMAND_UNKNOWN}\"")
                .contains("\"taken\":1")
                .contains("\"total\":2")
                .contains("event:end")
                .doesNotContain("sweep~")
        }
    }
}
