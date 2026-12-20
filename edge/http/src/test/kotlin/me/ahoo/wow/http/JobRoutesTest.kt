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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.CallPermits
import me.ahoo.wow.http.caller.CallerResolver
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.kernel.schedule.ScheduleJob
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import tools.jackson.databind.JsonNode
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The routes of a context's job commands (decision D198): a tenant-level caller enables a TENANT job's instance in its
 * own tenant, with its own time zone, reschedules and disables it; a context without jobs has no such routes. They
 * are system commands of a built-in aggregate: the public port refuses them on a node without an authorizer, never
 * allowing them by default (UI-50), and the node's authorizer decides them otherwise.
 */
class JobRoutesTest {
    private val report = ScheduleJob("report", ScheduleRule.Cron("0 0 9 * * *"), JobScope.TENANT)
    private val node = HttpNode(jobs = listOf(report), authorizer = operatorsOnly)
    private val tenantLevel = mapOf("X-Tenant-Level" to "true")

    /** An operator who may act across scopes, in the default tenant, where the jobs of the whole service are. */
    private val defaultTenant = tenantLevel + mapOf("X-Tenant" to Caller.DEFAULT_TENANT, "X-Admin" to "true")

    /** The three job commands of `report`: each route's path and body. */
    private val commands = listOf(
        "/shop/schedule/report/wow.schedule.enable-job" to """{"job":"report","rule":{"timeZone":"Asia/Shanghai"}}""",
        "/shop/schedule/report/wow.schedule.reschedule-job" to """{"rule":null}""",
        "/shop/schedule/report/wow.schedule.disable-job" to "{}",
    )

    @Test
    fun `an operator the authorizer allows enables, reschedules and disables the tenant's instance of a job`() {
        val enabled = node.post(commands[0].first, commands[0].second, user = OPERATOR, headers = tenantLevel)
        enabled.status.assert().withFailMessage { enabled.body.toString() }.isEqualTo(200)
        enabled.body!!["ref"]["tenantId"].asString().assert().isEqualTo(TENANT)
        node.post(commands[1].first, commands[1].second, user = OPERATOR, headers = tenantLevel)
            .status.assert().isEqualTo(200)
        node.post(commands[2].first, commands[2].second, user = OPERATOR, headers = tenantLevel)
            .status.assert().isEqualTo(200)
    }

    @Test
    fun `a job command takes no If-Match, whose version would be the job instance's, which no state read shows`() {
        // Each row: an If-Match an operator might send, every one refused before the command runs (#8636).
        listOf("\"1\"", "\"1-0123456789abcdef\"", "*", "W/\"1\"").forEach { ifMatch ->
            commands.forEach { (path, body) ->
                val refused =
                    node.post(path, body, user = OPERATOR, headers = tenantLevel + (WowHeaders.IF_MATCH to ifMatch))
                refused.status.assert().withFailMessage { refused.body.toString() }.isEqualTo(400)
                refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
                refused.body["detail"].asString().assert().contains("takes no If-Match")
            }
        }
        node.commands.assert().isEmpty()
    }

    @Test
    fun `the authorizer refuses a job command to a buyer and to a tenant-level caller who is no operator`() {
        commands.forEach { (path, body) ->
            val buyer = node.post(path, body, user = "alice")
            buyer.status.assert().withFailMessage { buyer.body.toString() }.isEqualTo(403)
            buyer.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            buyer.body!!["detail"].asString().assert().contains("Only an operator sends wow.schedule.")
            node.post(path, body, user = "bob", headers = tenantLevel).status.assert().isEqualTo(403)
        }
    }

    @Test
    fun `without an authorizer the public port refuses every job command to every caller`() {
        val bare = HttpNode(jobs = listOf(report))
        val anonymous = HttpNode(jobs = listOf(report), callers = CallerResolver.ANONYMOUS)
        commands.forEach { (path, body) ->
            val refusals = listOf(
                anonymous.post(path, body, user = null),
                bare.post(path, body, user = "alice"),
                bare.post(path, body, user = OPERATOR, headers = tenantLevel),
            )
            refusals.forEach { refused ->
                refused.status.assert().withFailMessage { refused.body.toString() }.isEqualTo(403)
                refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                refused.body!!["detail"].asString().assert().contains("no CommandAuthorizer of the service decides")
            }
        }
    }

    @Test
    fun `without an authorizer a service still sends a job command its permits list on the internal port`() {
        val bare = HttpNode(jobs = listOf(report))
        val call = CallHeaders.format(CallContext("call-1", TENANT, Scope.NONE, Causation("root-1", "ops/acme/r@1")))
        val enabled = WebTestClient
            .bindToRouterFunction(
                callRoutes(
                    bare.manifest,
                    bare.gateway,
                    DeclaredServices.resolver(TENANT),
                    permits = CallPermits(mapOf("ops-service" to ScheduleJobs.COMMANDS.keys.toList())),
                ),
            )
            .build()
            .post().uri("/shop/schedule/report/wow.schedule.enable-job")
            .header(WowHeaders.SERVICE, "ops-service")
            .header(WowHeaders.CALL, call)
            .header("Content-Type", "application/json")
            .bodyValue("""{"job":"report"}""")
            .answer()
        enabled.status.assert().withFailMessage { enabled.body.toString() }.isEqualTo(200)
        enabled.body!!["ref"]["id"].asString().assert().isEqualTo("report")
    }

    @Test
    fun `an unknown job is refused as an invalid job command`() {
        val answer = node.post(
            "/shop/schedule/other/wow.schedule.enable-job",
            """{"job":"other"}""",
            user = OPERATOR,
            headers = tenantLevel,
        )
        answer.status.assert().isEqualTo(400)
        answer.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.SCHEDULE_JOB_INVALID)
    }

    @Test
    fun `the former path of a job command is no route, answered as a path no route takes`() {
        val former = node.post(
            "/shop/wow.schedule/report/enable-job",
            commands[0].second,
            user = OPERATOR,
            headers = tenantLevel,
        )
        val unrouted = node.post("/shop/nothing/report/enable-job", commands[0].second, user = OPERATOR)
        former.status.assert().withFailMessage { former.body.toString() }.isEqualTo(404)
        former.contentType.assert().isEqualTo("application/problem+json")
        former.body!!["code"].assert().isNull()
        former.body!!["status"].asInt().assert().isEqualTo(404)
        former.body!!["type"].asString().assert().isEqualTo("about:blank")
        former.body!!["detail"].asString().assert().isEqualTo("No route POST /shop/wow.schedule/report/enable-job.")
        listOf(unrouted.status, unrouted.contentType).assert().isEqualTo(listOf(former.status, former.contentType))
        unrouted.body!!.propertyNames().assert().isEqualTo(former.body!!.propertyNames())
    }

    @Test
    fun `a context without jobs has no job routes`() {
        HttpNode().post("/shop/schedule/report/wow.schedule.enable-job", """{"job":"report"}""").status.assert()
            .isEqualTo(404)
    }

    @Test
    fun `a job that runs for every tenant takes no command from a caller confined to one`() {
        val asked = CopyOnWriteArrayList<CommandAction>()
        val allowing = CommandAuthorizer.operational { _, action ->
            asked += action
            Authorization.Allowed
        }
        val cron = ScheduleRule.Cron("0 0 9 * * *")
        val jobs = JobScope.entries.map { ScheduleJob(it.name.lowercase(), cron, it) }
        val edge = HttpNode(jobs = jobs, authorizer = allowing, partitions = 2)
        val confined = tenantLevel + ("X-Tenant" to Caller.DEFAULT_TENANT)
        val sent = listOf("enable" to "EnableJob", "reschedule" to "RescheduleJob", "disable" to "DisableJob")

        // A job of the whole service, and one the node does not know, whose instance may be one's.
        listOf("system", "sharded", "unknown").forEach { job ->
            sent.forEach { (path, command) ->
                val body = if (path == "enable") """{"job":"$job"}""" else "{}"
                val refused = edge.post("/shop/schedule/$job/wow.schedule.$path-job", body, OPERATOR, confined)
                refused.status.assert().withFailMessage { "$path $job: ${refused.body}" }.isEqualTo(403)
                refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                refused.body["detail"].asString().assert().isEqualTo(
                    "Caller confined to tenant '(0)' may not send wow.schedule.$command to job '$job', which concerns " +
                        "every tenant: it takes a caller that may act across scopes.",
                )
            }
        }
        asked.assert().isEmpty()

        // The same commands: to a tenant's own job by its operator, the default tenant's included, and to any job by
        // an operator who may act across scopes, in the tenant it is in or names.
        val elsewhere = tenantLevel + mapOf("X-Admin" to "true", WowHeaders.SCOPE to "tenant=\"(0)\", owner=?0")
        listOf(
            "tenant" to confined,
            "tenant" to tenantLevel,
            "system" to defaultTenant,
            "sharded" to defaultTenant,
            "system" to elsewhere,
        ).forEach { (job, headers) ->
            sent.forEach { (path, _) ->
                val body = if (path == "enable") """{"job":"$job"}""" else "{}"
                val answer = edge.post("/shop/schedule/$job/wow.schedule.$path-job", body, OPERATOR, headers)
                answer.status.assert().withFailMessage { "$path $job $headers: ${answer.body}" }.isEqualTo(200)
            }
        }
        // A confined caller that names the tenant the job is in, or another from there, acts in neither.
        listOf(tenantLevel to "(0)", confined to TENANT).forEach { (headers, tenant) ->
            val named = headers + (WowHeaders.SCOPE to "tenant=\"$tenant\"")
            val refused = edge.post("/shop/schedule/system/wow.schedule.disable-job", "{}", OPERATOR, named)
            refused.status.assert().describedAs(tenant).isEqualTo(403)
            refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
        // A caller confined to another tenant has no instance of such a job: refused by the job itself, as before.
        edge.post("/shop/schedule/system/wow.schedule.enable-job", """{"job":"system"}""", OPERATOR, tenantLevel)
            .body!!["code"].asString().assert().isEqualTo(FrameworkCodes.SCHEDULE_JOB_INVALID)
    }

    @Test
    fun `a caller's request made through a call commands no job that runs for every tenant, unless it reaches them`() {
        val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 0 9 * * *"), JobScope.SYSTEM)
        val edge = HttpNode(jobs = listOf(sweep), authorizer = operatorsOnly)
        val internal = WebTestClient.bindToRouterFunction(
            callRoutes(
                edge.manifest,
                edge.gateway,
                DeclaredServices.resolver(Caller.DEFAULT_TENANT),
                permits = CallPermits(mapOf("ops-service" to ScheduleJobs.COMMANDS.keys.toList())),
            ),
        ).build()
        fun enabled(tenant: String, request: CallRequest): Int {
            val operator = Operator(OPERATOR, tenant)
            val call = CallContext("call-$tenant", tenant, Scope.NONE, null, operator, request = request)
            return internal.post().uri("/shop/schedule/sweep/wow.schedule.enable-job")
                .header(WowHeaders.SERVICE, "ops-service")
                .header(WowHeaders.CALL, CallHeaders.format(call))
                .header("Content-Type", "application/json")
                .bodyValue("""{"job":"sweep"}""")
                .answer().status
        }
        enabled(Caller.DEFAULT_TENANT, CallRequest()).assert().isEqualTo(403)
        val named = TargetScope.of(Caller.DEFAULT_TENANT, Scope.NONE)
        enabled(TENANT, CallRequest(crossScope = true, target = named)).assert().isEqualTo(200)
    }

    @Test
    fun `a sharded job is enabled, rescheduled and disabled across every partition by its name alone`() {
        val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 */5 * * * *"), JobScope.SHARDED)
        val authorized = CopyOnWriteArrayList<CommandAction>()
        val authorizer = CommandAuthorizer.operational { caller, action ->
            authorized += action
            if (caller.subject == OPERATOR) Authorization.Allowed else Authorization.Denied.of("Denied.")
        }
        val sharded = HttpNode(jobs = listOf(sweep), authorizer = authorizer, partitions = 4)
        val shards = (0 until 4).map { ScheduleJobModel.shardRef(CONTEXT, sweep.name, it, 4) }
        fun shardStates(): List<JsonNode> = runBlocking {
            shards.map { ref -> sharded.reads.latest(ref)!!.state }
        }

        // Enable by job name: every partition instance is created and enabled, authorized once on schedule/sweep.
        val enabled = sharded.post(
            "/shop/schedule/sweep/wow.schedule.enable-job",
            """{"job":"sweep"}""",
            user = OPERATOR,
            headers = defaultTenant + (WowHeaders.REQUEST_ID to "enable-sweep-1"),
        )
        enabled.status.assert().withFailMessage { enabled.body.toString() }.isEqualTo(200)
        enabled.body!!["ref"]["id"].asString().assert().isEqualTo("sweep")
        enabled.body["ref"]["tenantId"].asString().assert().isEqualTo(Caller.DEFAULT_TENANT)
        enabled.body["duplicate"].asBoolean().assert().isFalse()
        shardStates().let { states ->
            states.map { it["enabled"].asBoolean() }.assert().containsExactly(true, true, true, true)
            states.map { it["partition"].asInt() }.assert().containsExactly(0, 1, 2, 3)
            states.map { it["rule"]["expression"].asString() }.distinct().assert().containsExactly("0 */5 * * * *")
        }

        // Retrying with the same request id deduplicates across every partition without committing again.
        val retried = sharded.post(
            "/shop/schedule/sweep/wow.schedule.enable-job",
            """{"job":"sweep"}""",
            user = OPERATOR,
            headers = defaultTenant + (WowHeaders.REQUEST_ID to "enable-sweep-1"),
        )
        retried.status.assert().isEqualTo(200)
        retried.body!!["duplicate"].asBoolean().assert().isTrue()
        runBlocking { shards.forEach { ref -> sharded.log.read(ref).toList().size.assert().isEqualTo(1) } }

        // Reschedule, disable and re-enable by job name: every partition instance follows.
        sharded.post(
            "/shop/schedule/sweep/wow.schedule.reschedule-job",
            """{"rule":{"cron":"0 */15 * * * *","timeZone":"Asia/Shanghai"}}""",
            user = OPERATOR,
            headers = defaultTenant,
        ).status.assert().isEqualTo(200)
        shardStates().map { it["rule"]["expression"].asString() to it["rule"]["timeZone"].asString() }.distinct()
            .assert().containsExactly("0 */15 * * * *" to "Asia/Shanghai")

        val disabled = sharded.post(
            "/shop/schedule/sweep/wow.schedule.disable-job",
            "{}",
            user = OPERATOR,
            headers = defaultTenant,
        )
        disabled.status.assert().isEqualTo(200)
        disabled.body!!["ref"]["id"].asString().assert().isEqualTo("sweep")
        shardStates().map { it["enabled"].asBoolean() to it["held"].asBoolean() }.assert()
            .containsExactly(false to true, false to true, false to true, false to true)

        sharded.post("/shop/schedule/sweep/wow.schedule.enable-job", """{"job":"sweep"}""", OPERATOR, defaultTenant)
            .status.assert().isEqualTo(200)
        shardStates().map { it["enabled"].asBoolean() to it["held"].asBoolean() }.assert()
            .containsExactly(true to false, true to false, true to false, true to false)
        // Each HTTP request authorized once on schedule/sweep, never on a shard id.
        authorized.map { it.ref.id }.distinct().assert().containsExactly("sweep")
    }

    @Test
    fun `a sharded job error never leaks a partition-derived id in problem details`() {
        val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 */5 * * * *"), JobScope.SHARDED)
        val sharded = HttpNode(jobs = listOf(sweep), authorizer = operatorsOnly, partitions = 4)

        val beforeEnable = sharded.post(
            "/shop/schedule/sweep/wow.schedule.disable-job",
            "{}",
            user = OPERATOR,
            headers = defaultTenant,
        )
        beforeEnable.status.assert().isEqualTo(404)
        beforeEnable.body!!["detail"].asString().assert().doesNotContain("sweep~")
        beforeEnable.body["result"]["ref"]["id"].asString().assert().isEqualTo("sweep")

        sharded.post("/shop/schedule/sweep/wow.schedule.enable-job", """{"job":"sweep"}""", OPERATOR, defaultTenant)
            .status.assert().isEqualTo(200)
        sharded.post("/shop/schedule/sweep/wow.schedule.disable-job", "{}", OPERATOR, defaultTenant)
            .status.assert().isEqualTo(200)

        val rescheduleDisabled = sharded.post(
            "/shop/schedule/sweep/wow.schedule.reschedule-job",
            """{"rule":null}""",
            user = OPERATOR,
            headers = defaultTenant,
        )
        rescheduleDisabled.status.assert().isEqualTo(400)
        rescheduleDisabled.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.SCHEDULE_JOB_INVALID)
        rescheduleDisabled.body["detail"].asString().assert().doesNotContain("sweep~")
    }

    @Test
    fun `a sharded job refuses partition-derived ids, non-default tenants and If-Match`() {
        val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 */5 * * * *"), JobScope.SHARDED)
        val sharded = HttpNode(jobs = listOf(sweep), authorizer = operatorsOnly, partitions = 4)
        val shardId = ScheduleJobModel.shardRef(CONTEXT, sweep.name, 0, 4).id

        listOf(
            "/shop/schedule/$shardId/wow.schedule.enable-job" to """{"job":"sweep"}""",
            "/shop/schedule/$shardId/wow.schedule.reschedule-job" to """{"rule":null}""",
            "/shop/schedule/$shardId/wow.schedule.disable-job" to "{}",
        ).forEach { (path, body) ->
            val refused = sharded.post(path, body, user = OPERATOR, headers = defaultTenant)
            refused.status.assert().withFailMessage { refused.body.toString() }.isEqualTo(400)
            refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.SCHEDULE_JOB_INVALID)
        }

        val wrongTenant = sharded.post(
            "/shop/schedule/sweep/wow.schedule.enable-job",
            """{"job":"sweep"}""",
            user = OPERATOR,
            headers = tenantLevel,
        )
        wrongTenant.status.assert().isEqualTo(400)
        wrongTenant.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.SCHEDULE_JOB_INVALID)

        val withVersion = sharded.post(
            "/shop/schedule/sweep/wow.schedule.enable-job",
            """{"job":"sweep"}""",
            user = OPERATOR,
            headers = defaultTenant + (WowHeaders.IF_MATCH to "\"1\""),
        )
        withVersion.status.assert().isEqualTo(400)
        withVersion.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.REQUEST_MALFORMED)
    }

    @Test
    fun `a sharded job refuses mismatched names, bad rules and invalid waits without touching any shard`() {
        val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 */5 * * * *"), JobScope.SHARDED)
        val sharded = HttpNode(jobs = listOf(sweep), authorizer = operatorsOnly, partitions = 4)

        listOf(
            Triple(
                "/shop/schedule/sweep/wow.schedule.enable-job",
                """{"job":"other"}""",
                FrameworkCodes.SCHEDULE_JOB_INVALID,
            ),
            Triple(
                "/shop/schedule/sweep/wow.schedule.enable-job",
                """{"job":"sweep","rule":{"timeZone":"Mars/Olympus"}}""",
                FrameworkCodes.SCHEDULE_JOB_INVALID,
            ),
            Triple(
                "/shop/schedule/sweep/wow.schedule.reschedule-job",
                """{"rule":{"cron":"0 0 0 30 2 *"}}""",
                FrameworkCodes.SCHEDULE_JOB_INVALID,
            ),
        ).forEach { (path, body, code) ->
            val refused = sharded.post(path, body, user = OPERATOR, headers = defaultTenant)
            refused.status.assert().isEqualTo(400)
            refused.body!!["code"].asString().assert().isEqualTo(code)
        }

        val badWait = sharded.post(
            "/shop/schedule/sweep/wow.schedule.enable-job",
            """{"job":"sweep"}""",
            user = OPERATOR,
            headers = defaultTenant + (WowHeaders.WAIT to "snapshot"),
        )
        badWait.status.assert().isEqualTo(400)
        badWait.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.WAIT_INVALID)
        runBlocking {
            (0 until 4).forEach { p ->
                sharded.reads.latest(ScheduleJobModel.shardRef(CONTEXT, sweep.name, p, 4)).assert().isNull()
            }
        }
    }

    @Test
    fun `a sharded job supports SSE streaming, accepted-only wait and internal-port calls by job name`() {
        val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 */5 * * * *"), JobScope.SHARDED)
        val sharded = HttpNode(jobs = listOf(sweep), authorizer = operatorsOnly, partitions = 2)

        // SSE stream emits accepted, committed (ref.id = "sweep") and end.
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
        sseBody.assert().contains("event:accepted").contains("event:committed").contains("event:end")
            .contains("\"id\":\"sweep\"").doesNotContain("sweep~")

        // Accepted-only wait answers 202 on the job's ref.
        val accepted = sharded.post(
            "/shop/schedule/sweep/wow.schedule.disable-job",
            "{}",
            user = OPERATOR,
            headers = defaultTenant + (WowHeaders.WAIT to "accepted"),
        )
        accepted.status.assert().isEqualTo(202)
        accepted.body!!["ref"]["id"].asString().assert().isEqualTo("sweep")

        // Internal-port service call enables all shards by job name.
        val call = CallHeaders.format(
            CallContext("call-sharded", Caller.DEFAULT_TENANT, Scope.NONE, Causation("root-1", "ops/default/r@1")),
        )
        val internalEnabled = WebTestClient
            .bindToRouterFunction(
                callRoutes(
                    sharded.manifest,
                    sharded.gateway,
                    DeclaredServices.resolver(Caller.DEFAULT_TENANT),
                    permits = CallPermits(mapOf("ops-service" to ScheduleJobs.COMMANDS.keys.toList())),
                ),
            )
            .build()
            .post().uri("/shop/schedule/sweep/wow.schedule.enable-job")
            .header(WowHeaders.SERVICE, "ops-service")
            .header(WowHeaders.CALL, call)
            .header("Content-Type", "application/json")
            .bodyValue("""{"job":"sweep"}""")
            .answer()
        internalEnabled.status.assert().withFailMessage { internalEnabled.body.toString() }.isEqualTo(200)
        internalEnabled.body!!["ref"]["id"].asString().assert().isEqualTo("sweep")
    }

    @Test
    fun `a streamed sharded job command that fails after acceptance emits a failed result and ends the stream`() {
        val sweep = ScheduleJob("sweep", ScheduleRule.Cron("0 */5 * * * *"), JobScope.SHARDED)
        val sharded = HttpNode(jobs = listOf(sweep), authorizer = operatorsOnly, partitions = 2)
        sharded.unavailable = true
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
            .contains("\"code\":\"${FrameworkCodes.STORAGE_UNAVAILABLE}\"")
            .contains("\"id\":\"sweep\"")
            .contains("event:end")
            .doesNotContain("sweep~")
    }
}
