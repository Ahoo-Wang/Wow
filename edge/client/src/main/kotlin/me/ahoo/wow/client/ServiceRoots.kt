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
 * The root a service-mode request of this caller asserts in `Wow-Call`, a request of its own whose id is
 * [commandId], its commands' and its reads' alike: the caller as this service authenticated it (its tenant and scope,
 * its subject as the operator, its application as `app_id`) and, apart, its request (#7509): whether it may act across
 * scopes, and the [target] it names, null for none, its scope as `Wow-Scope` writes it (the caller's own where it names
 * none). The peer decides by its own rules whether this caller may send a command there and where it lands: a reserved
 * subject, whether the caller may name the target (its reach, or a target the peer reserves), a type's fixed tenant,
 * the platform tenant (#7509); it runs the command as this service's derived command, asking nothing of the caller of
 * the aggregate it changes (#7692). A read runs as this caller, the peer's scope and access policies restricting it.
 */
internal fun Caller.rootOf(commandId: String, target: TargetScope?): CallWire = CallWire(
    commandId = commandId,
    tenantId = tenantId,
    ownerId = scope.ownerId,
    spaceId = scope.spaceId,
    causation = Causation(commandId, commandId),
    operator = toOperator(actedElsewhere = target != null),
    facts = app?.let { mapOf(RequestFacts.APP_ID to it) }.orEmpty(),
    request = RequestWire(crossScope, target?.let { targetOf(it.tenantId, it.scopeFor(scope)) }),
)

/** A target on the wire: [tenantId] and [scope]. */
private fun targetOf(tenantId: String?, scope: Scope): TargetWire = TargetWire(tenantId, scope.ownerId, scope.spaceId)
