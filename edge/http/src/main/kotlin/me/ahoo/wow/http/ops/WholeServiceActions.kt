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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.http.command.CommandTarget
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.ProblemException
import me.ahoo.wow.kernel.schedule.ScheduleJobModel
import me.ahoo.wow.runtime.admission.CommandGateway
import me.ahoo.wow.spi.tenant.TenantPolicy

/**
 * Refuses [action], an operator's action that concerns every tenant of the service, to a [caller] confined to one
 * ([TenantPolicy.confinedTo]): 403 `wow.auth.forbidden`, naming the reach it lacks, before an authorizer is asked. The
 * one rule of every such action on the public port: the read of the node's subscriptions, the drop of unplanned query
 * indexes, any run of a job of the whole service, and the timer, the commands and the parked entries of such a job
 * ([runsForEveryTenant]). A run that names the caller's own tenant is one of them: the job's handlers run whole, and
 * the tenant only keeps the commands they return to it. [action] reads after "may not", such as `run job 'report'`;
 * [context] is the one it is in.
 */
internal fun ErrorStatuses.refuseConfined(caller: Caller, action: String, context: String? = null) {
    val tenant = TenantPolicy.confinedTo(caller) ?: return
    val detail = "Caller confined to tenant '$tenant' may not $action, which concerns every tenant: it takes a caller " +
        "that may act across scopes."
    throw ProblemException(problemOf(FrameworkCodes.AUTH_FORBIDDEN, detail, context))
}

/**
 * Whether a job instance in [tenantId], whose job is of [scope], runs for every tenant rather than for its own: those
 * of the [JobScope.SYSTEM] and [JobScope.SHARDED] jobs, which are in the default tenant as a [JobScope.TENANT] job's
 * instance of that tenant is. An instance there of no job the node knows ([scope] null: a shard instance's own id, a
 * job it no longer runs) is taken as one of them.
 */
private fun runsForEveryTenant(tenantId: String, scope: JobScope?): Boolean =
    tenantId == Caller.DEFAULT_TENANT && scope != JobScope.TENANT

/**
 * Whether [ref] is the instance of a job that runs for every tenant: [scopeOf] tells whom a job of a context runs for,
 * null for a name it does not know. The id of a manual run is its job's ([ScheduleJobModel.jobOf]).
 */
internal fun runsForEveryTenant(ref: AggregateRef, scopeOf: (context: String, job: String) -> JobScope?): Boolean =
    ref.type.name == ScheduleJobs.AGGREGATE &&
        runsForEveryTenant(ref.tenantId, scopeOf(ref.type.context, ScheduleJobModel.jobOf(ref.id)))

/**
 * Refuses the job command [target] names, sent to [job] by [caller], when the job runs for every tenant and the caller
 * is confined to one ([refuseConfined]). Its tenant is the caller's: a confined caller that names another is refused by
 * the command's admission. Any other command is not this rule's.
 */
internal fun ErrorStatuses.refuseConfinedJobCommand(
    gateway: CommandGateway,
    target: CommandTarget,
    job: String?,
    caller: Caller,
) {
    if (target.command !in ScheduleJobs.COMMANDS) return
    if (runsForEveryTenant(caller.tenantId, gateway.jobScopeOf(target.context, job.orEmpty()))) {
        refuseConfined(caller, "send ${target.command} to job '$job'", target.context)
    }
}
