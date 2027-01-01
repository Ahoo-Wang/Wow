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

package me.ahoo.wow.http.ops

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.http.answer
import me.ahoo.wow.http.cartManifest
import me.ahoo.wow.http.headerCallers
import me.ahoo.wow.kernel.memory.InMemoryCheckpointStore
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.subscription.SubscriptionFilter
import me.ahoo.wow.runtime.subscription.SubscriptionRuntime
import me.ahoo.wow.runtime.subscription.testGroup
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.CopyOnWriteArrayList

/** The parked entries of a context's jobs: whose a job's entry is, and who may act on it. */
class ParkedJobEntriesTest {
    private val ledger = InMemoryFailureLedger()
    private val failing = Subscription(NAME, SubscriptionFilter("shop")) { error("${it.ref.id} is broken") }

    /** A node that runs no partition: its actions are requests to the owner. */
    private val node = SubscriptionRuntime(
        GROUP,
        InMemoryEventLog(partitions = 2),
        InMemoryCheckpointStore(),
        ledger,
        listOf(failing),
    )
    private val actions = CopyOnWriteArrayList<CommandAction>()
    private val authorizer = CommandAuthorizer.operational { _, action ->
        actions += action
        Authorization.Allowed
    }

    @Test
    fun `an action on the entry of a job that runs for every tenant is refused to a confined caller, its reads are not`(): Unit =
        runBlocking {
            val scopes = JobScope.entries.associateBy { it.name.lowercase() }
            val web = WebTestClient.bindToRouterFunction(
                parkedRoutes(
                    ParkedOps.of(listOf(node)),
                    cartManifest(),
                    authorizer,
                    headerCallers,
                ) { _, job -> scopes[job] },
            ).build()
            // A shard instance's own id, and the entry of a manual run, whose id is its job's with the run's own.
            val jobs = scopes.keys + listOf("sharded~0~0", "system@manual-1", "tenant@manual-1")
            val schedules = ScheduleJobs.typeOf("shop")
            jobs.forEach { job ->
                val ref = schedules.ref(Caller.DEFAULT_TENANT, job)
                val id = SubscriptionId("shop", NAME)
                ledger.replace(
                    null,
                    ParkedAggregate.of(id, ref, 0, 1, "$job failed", FAILED_AT, parkingId = PARKING_ID),
                )
            }
            fun post(action: String, job: String, members: String, crossScope: Boolean = false) =
                web.post().uri("${OpsPaths.PARKED}/$action").headers {
                    it.set("X-User", "alice")
                    it.set("X-Tenant", Caller.DEFAULT_TENANT)
                    if (crossScope) it.set("X-Admin", "true")
                    it.set("Content-Type", "application/json")
                }.bodyValue(
                    """{"subscription":"$KEY","context":"shop","aggregate":"schedule","tenantId":"(0)","id":"$job"$members}""",
                ).answer()
            val acts = listOf(
                OpsPaths.MARK_RECOVERABLE to ""","recoverable":"unrecoverable"""",
                OpsPaths.APPLY_RETRY_SPEC to ""","maxRetries":0""",
                OpsPaths.RETRY to ""","parkingId":"$PARKING_ID"""",
                OpsPaths.SKIP to ""","parkingId":"$PARKING_ID"""",
            )
            (jobs - setOf("tenant", "tenant@manual-1")).forEach { job ->
                acts.forEach { (action, members) ->
                    val refused = post(action, job, members)
                    refused.status.assert().describedAs("$action $job").isEqualTo(403)
                    refused.body!!["code"].asString().assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                    refused.body["detail"].asString().assert().isEqualTo(
                        "Caller confined to tenant '(0)' may not act on the parked entry of job '$job', which concerns " +
                            "every tenant: it takes a caller that may act across scopes.",
                    )
                }
                val entry = ledger.parked(SubscriptionId("shop", NAME), schedules.ref(Caller.DEFAULT_TENANT, job))!!
                listOf(entry.request, entry.retrySpec).assert().containsOnlyNulls()
                entry.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
            }
            actions.assert().isEmpty()

            // As before: the reads, the entry of a job the tenant runs itself, and any entry for a caller across scopes.
            jobs.forEach { post(OpsPaths.ENTRY, it, "").status.assert().describedAs(it).isEqualTo(200) }
            listOf(
                Triple("tenant", false, acts),
                Triple("tenant@manual-1", false, acts),
                Triple("system", true, acts),
            ).forEach { (job, crossScope, sent) ->
                sent.forEach { (action, members) ->
                    post(action, job, members, crossScope).status.assert().describedAs("$action $job").isIn(200, 202)
                }
            }
        }

    private companion object {
        const val NAME = "CartProjector.onAdded"
        const val KEY = "shop.$NAME"
        const val FAILED_AT = 1_700_000_000_000L

        /** The parking of each entry: a parking is told apart within its entry. */
        const val PARKING_ID = "park-1"
        val GROUP = testGroup("group")
    }
}
