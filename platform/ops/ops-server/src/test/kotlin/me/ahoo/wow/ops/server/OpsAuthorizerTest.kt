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

package me.ahoo.wow.ops.server

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.ExperimentalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.index.QueryIndexes
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.RetryParked
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.ops.api.parked.ApplyRetrySpec
import me.ahoo.wow.ops.api.parked.MarkRecoverable
import me.ahoo.wow.ops.api.parked.RecordParked
import me.ahoo.wow.ops.api.parked.Retry
import me.ahoo.wow.ops.api.parked.Skip
import me.ahoo.wow.ops.api.topology.RemoveTopology
import me.ahoo.wow.ops.api.topology.SyncTopology
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.RouteAction
import me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test

class OpsAuthorizerTest {
    private val parked = AggregateType("ops", "parked").ref(Caller.PLATFORM_TENANT, "svc:Saga.on:shop.payment:(0):p-1")
    private val operator = Caller.of(
        subject = "alice",
        roles = listOf(OpsRoles.OPERATOR),
    )
    private val viewer = Caller.of(
        subject = "victor",
        roles = listOf(OpsRoles.VIEWER),
    )

    private fun action(name: String, type: Class<*>): CommandAction =
        CommandAction.of(CommandType.of(name, type), parked, Scope.NONE, Creation.NONE)

    @Test
    fun `an operator's actions and the system commands should draw no objection, a record a refusal`() {
        val authorizer = OpsAuthorizer()
        listOf(
            "ops.parked.Retry" to Retry::class.java,
            "ops.parked.Skip" to Skip::class.java,
            "ops.parked.MarkRecoverable" to MarkRecoverable::class.java,
            "ops.parked.ApplyRetrySpec" to ApplyRetrySpec::class.java,
            "ops.topology.RemoveTopology" to RemoveTopology::class.java,
            Ledger.RETRY_PARKED to RetryParked::class.java,
        ).forEach { (name, type) ->
            // Who may act is the operators' authorizer's to say: this one objects to none of them, a viewer's either.
            runBlocking { authorizer.authorize(viewer, action(name, type)) }.assert().isEqualTo(Authorization.Allowed)
        }
        val serviceCaller = Caller.ofService("eshop-ordering-service", Caller.DEFAULT_TENANT)
        val syncAction = action("ops.topology.SyncTopology", SyncTopology::class.java)
        runBlocking { authorizer.authorize(serviceCaller, syncAction) }.assert().isEqualTo(Authorization.Allowed)
        (runBlocking { authorizer.authorize(operator, syncAction) } as Authorization.Denied).message.assert()
            .contains("ops.topology.SyncTopology")
        listOf("ops.parked.RecordParked", "ops.parked.RecordResolved", "ops.parked.RecordActionRefused").forEach {
            val denied = runBlocking { authorizer.authorize(operator, action(it, RecordParked::class.java)) }
            (denied as Authorization.Denied).message.assert().contains(it)
        }
    }

    @Test
    fun `the operator role should decide, and name who lacks it`() {
        val role: CommandAuthorizer = OperatorRole()
        val skip = action(Ledger.SKIP_PARKED, RetryParked::class.java)
        val sync = action("ops.topology.SyncTopology", SyncTopology::class.java)
        val serviceCaller = Caller.ofService("eshop-ordering-service", Caller.DEFAULT_TENANT)
        runBlocking { role.authorize(operator, skip) }.assert().isEqualTo(Authorization.Allowed)
        runBlocking { role.authorize(serviceCaller, sync) }.assert().isEqualTo(Authorization.Allowed)
        (runBlocking { role.authorize(serviceCaller, skip) } as Authorization.Denied).message.assert()
            .contains(OpsRoles.OPERATOR)
        (runBlocking { role.authorize(viewer, skip) } as Authorization.Denied).message.assert()
            .startsWith("victor may not ${Ledger.SKIP_PARKED}")
        (runBlocking { role.authorize(Caller.of(subject = "alice", roles = null), skip) } as Authorization.Denied)
            .message.assert().startsWith("alice may not ${Ledger.SKIP_PARKED}")
        (runBlocking { role.authorize(Caller.ANONYMOUS, skip) } as Authorization.Denied).message.assert()
            .startsWith("An anonymous caller may not")
    }

    @Test
    @OptIn(ExperimentalWowApi::class) // the whole-service actions' names
    fun `the whole-service actions should be the operator's alone, though a viewer acts across scopes too`() {
        val role: CommandAuthorizer = OperatorRole()
        val crossScopeViewer = Caller.of(subject = "victor", crossScope = true, roles = listOf(OpsRoles.VIEWER))
        listOf(QueryIndexes.DROP_UNPLANNED, ScheduleJobs.RUN_JOB, Schedules.FIRE_TIMER).forEach { name ->
            val wholeService = action(name, RetryParked::class.java)
            runBlocking { role.authorize(operator, wholeService) }.assert().isEqualTo(Authorization.Allowed)
            (runBlocking { role.authorize(crossScopeViewer, wholeService) } as Authorization.Denied).message.assert()
                .isEqualTo("victor may not $name: it needs ${OpsRoles.OPERATOR}.")
        }
    }

    @Test
    fun `the reader roles should decide who reads ops aggregates, anyone else refused as forbidden (UI-1)`(): Unit =
        runBlocking {
            val role = ReaderRole()
            val stranger = Caller.of(
                subject = "sam",
                roles = listOf("someone.else"),
            )
            val unknownRoles = Caller.of(subject = "uri", roles = null)
            listOf(AggregateType("ops", "parked"), AggregateType("ops", "topology")).forEach { type ->
                val read = ReadAction.of(
                    QueryModelRef.Snapshot(type),
                    QueryType.LIST,
                    QueryEntry.HTTP
                )
                role.authorize(operator, read).assert().isEqualTo(Authorization.Allowed)
                role.authorize(viewer, read).assert().isEqualTo(Authorization.Allowed)
                listOf(Caller.of(subject = "nora"), stranger, unknownRoles).forEach { reader ->
                    val refused = role.authorize(reader, read) as Authorization.Denied
                    refused.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                    refused.message.assert().isEqualTo(
                        "${reader.subject} may not read $type: it needs ${OpsRoles.VIEWER} or ${OpsRoles.OPERATOR}.",
                    )
                }
                // A caller without a subject, which the edge answers 401 before it reads, is named as anonymous.
                (role.authorize(Caller.ANONYMOUS, read) as Authorization.Denied)
                    .message.assert().isEqualTo(
                        "An anonymous caller may not read $type: it needs ${OpsRoles.VIEWER} or ${OpsRoles.OPERATOR}.",
                    )
            }
        }

    @Test
    fun `OpsRouteAuthorizer guards every service route this service serves, including wow ops subscriptions`(): Unit =
        runBlocking {
            val authorizer = OpsRouteAuthorizer()
            val opsRoute = RouteAction.of(
                context = "ops",
                name = "topologyReads",
                method = "GET",
                path = "/ops/topology-reads",
                tenantId = Caller.PLATFORM_TENANT,
                scope = Scope.NONE,
            )
            val wowRoute = RouteAction.of(
                context = "wow",
                name = "ops.subscriptions",
                method = "GET",
                path = "/wow/ops/subscriptions",
                tenantId = Caller.PLATFORM_TENANT,
                scope = Scope.NONE,
            )
            val roleless = Caller.of(subject = "nora", tenantId = Caller.PLATFORM_TENANT)
            val stranger = Caller.of(
                subject = "sam",
                tenantId = Caller.PLATFORM_TENANT,
                roles = listOf("someone.else"),
            )
            val unknownRoles = Caller.of(
                subject = "uri",
                tenantId = Caller.PLATFORM_TENANT,
                roles = null,
            )

            // Both ops context routes and /wow/ops/subscriptions require ops.viewer or ops.operator.
            listOf(opsRoute, wowRoute).forEach { route ->
                authorizer.authorize(viewer, route).assert().isEqualTo(Authorization.Allowed)
                authorizer.authorize(operator, route).assert().isEqualTo(Authorization.Allowed)
                listOf(roleless, stranger, unknownRoles).forEach { caller ->
                    val denied = authorizer.authorize(caller, route) as Authorization.Denied
                    denied.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
                    denied.message.assert().isEqualTo(
                        "${caller.subject} may not call ${route.context}.${route.name}: it needs " +
                            "${OpsRoles.VIEWER} or ${OpsRoles.OPERATOR}.",
                    )
                }
                (authorizer.authorize(Caller.ANONYMOUS, route) as Authorization.Denied).message.assert().isEqualTo(
                    "An anonymous caller may not call ${route.context}.${route.name}: it needs " +
                        "${OpsRoles.VIEWER} or ${OpsRoles.OPERATOR}.",
                )
            }

            // Even beside an allowing CoSec authorizer, a non-ops caller is still refused.
            val combined = ServiceRouteAuthorizer.allOf(listOf(ServiceRouteAuthorizer.ALLOW_ALL, authorizer))
            combined.authorize(stranger, wowRoute).assert().isInstanceOf(Authorization.Denied::class.java)
            combined.authorize(viewer, wowRoute).assert().isEqualTo(Authorization.Allowed)
        }
}
