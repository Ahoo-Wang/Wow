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

package me.ahoo.wow.client

import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.RequestWire
import me.ahoo.wow.api.wire.TargetWire

/**
 * The root a service-mode call of this caller asserts in `Wow-Call`, whose id is [commandId], its commands' and its
 * reads' alike, which is one of two kinds (#7692):
 *
 * - The service's own call, when this caller is the client's own [service] identity (`Caller.ofService(<its name>)`):
 *   its causation, a root of its own, and no request; the root's tenant and scope are where it acts, the [target]'s
 *   when it names one. The peer takes it as the service's own derived command, as a saga's call.
 * - Any other caller's request, the anonymous caller and another service's identity included: the caller as this
 *   service vouches for it (its tenant and scope, its subject as the operator, its application as `app_id`), no
 *   causation, and, apart, its request (#7509): whether it may act across scopes, whether it reaches its whole tenant
 *   ([Caller.tenantLevel]), and the [target] it names, null for none, its scope in full (the caller's own owner and
 *   space where it names none). The peer decides it as that
 *   caller's request by its own rules: where it may land, the aggregate's owner and space, its access policy, its
 *   authorizer and its public port's refusals. A read runs as that caller, the peer's scope and access policies
 *   restricting it.
 */
internal fun Caller.rootOf(commandId: String, target: TargetScope?, service: String?): CallWire {
    val own = this.service && service != null && subject == Caller.SERVICE_SUBJECT_PREFIX + service
    val facts = app?.let { mapOf(RequestFacts.APP_ID to it) }.orEmpty()
    val operator = toOperator(actedElsewhere = target?.elsewhereFor(this) != null)
    if (own) {
        val acts = target?.scopeFor(scope) ?: scope
        return CallWire(
            commandId = commandId,
            tenantId = target?.tenantId ?: tenantId,
            ownerId = acts.ownerId,
            spaceId = acts.spaceId,
            causation = Causation(commandId, commandId),
            operator = operator,
            facts = facts,
        )
    }
    return CallWire(
        commandId = commandId,
        tenantId = tenantId,
        ownerId = scope.ownerId,
        spaceId = scope.spaceId,
        operator = operator,
        facts = facts,
        request = RequestWire(
            crossScope = crossScope,
            target = target?.let { targetOf(it.tenantId, it.scopeFor(scope)) },
            tenantLevel = tenantLevel,
        ),
    )
}

/** A target on the wire: [tenantId] and [scope]. */
private fun targetOf(tenantId: String?, scope: Scope): TargetWire = TargetWire(tenantId, scope.ownerId, scope.spaceId)

/**
 * This root, its request marking the call's request id as one the framework derived ([RequestWire.frameworkRequestId])
 * when [derived]: a decide function's call that names no id of its own, which the peer then takes in the framework's
 * namespace (#7692). The service's own call needs no mark: the peer takes its id there whatever it is.
 */
internal fun CallWire.markingDerivedId(derived: Boolean): CallWire {
    val asked = request?.takeIf { derived } ?: return this
    return copy(request = asked.copy(frameworkRequestId = true))
}
