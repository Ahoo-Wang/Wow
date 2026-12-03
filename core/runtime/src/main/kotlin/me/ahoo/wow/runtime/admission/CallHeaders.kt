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

import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.wire.CallWire
import me.ahoo.wow.api.wire.RequestWire
import me.ahoo.wow.api.wire.TargetWire
import me.ahoo.wow.spi.wait.Origin
import me.ahoo.wow.spi.wait.toContext
import me.ahoo.wow.spi.wait.toWire
import me.ahoo.wow.spi.wire.CallWires

/**
 * The reading and writing of the `Wow-Call` header, the call a service makes on another's internal port: a
 * [CallContext] as the header's value, its [CallWire] as `:spi`'s [CallWires] encodes it. Public for a caller that
 * plays a peer, such as a test that sends a service the call another service's saga would. A fact that does not
 * propagate is dropped as it is parsed ([CallContext.facts]).
 */
object CallHeaders {
    /** [call] as the header's value. */
    @JvmStatic
    fun format(call: CallContext): String = CallWires.encode(call.toWire())

    /**
     * The call [value] spells; an [IllegalArgumentException] when it does not parse, or when its wait's origin names no
     * host and port as its address ([Origin.isAddress]): the call's target would post the wait's signals there in its
     * own name (#7788).
     */
    @JvmStatic
    fun parse(value: String): CallContext = CallWires.decode(value).toContext()

    private fun CallContext.toWire(): CallWire = CallWire(
        commandId = commandId,
        tenantId = tenantId,
        ownerId = scope.ownerId,
        spaceId = scope.spaceId,
        causation = causation,
        operator = operator,
        wait = wait?.toWire(),
        facts = facts,
        actingTenant = actingTenant,
        request = request?.let { RequestWire(it.crossScope, it.target?.toWire(scope), it.frameworkRequestId) },
    )

    private fun CallWire.toContext(): CallContext = CallContext(
        commandId = commandId,
        tenantId = tenantId,
        scope = Scope(ownerId, spaceId),
        causation = causation,
        operator = operator,
        wait = wait?.also {
            require(Origin.isAddress(it.origin.address)) {
                "The wait's origin names its node's internal address as a host and a port, nothing else."
            }
        }?.toContext(),
        facts = facts,
        actingTenant = actingTenant,
        request = request?.let { CallRequest(it.crossScope, it.target?.toTarget(), it.frameworkRequestId) },
    )

    /** This target on the wire, its scope in full: the caller's own, [own], where it names none. */
    private fun TargetScope.toWire(own: Scope): TargetWire =
        scopeFor(own).let { TargetWire(tenantId, it.ownerId, it.spaceId) }

    private fun TargetWire.toTarget(): TargetScope = TargetScope(tenantId, Scope(ownerId, spaceId))
}
