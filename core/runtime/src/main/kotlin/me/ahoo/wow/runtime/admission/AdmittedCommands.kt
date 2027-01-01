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
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.WaitPlan
import me.ahoo.wow.runtime.wait.WaitOptions
import me.ahoo.wow.spi.id.DerivedIds

/**
 * The command [request] becomes: [resolved], with the ids and the ref admission decided ([facts]), in [scope], recording
 * [operator] and [caller]. A creation that names no aggregate names none yet: the gateway gives it its id last, or finds
 * the one its request created ([RefusedRetries]).
 */
internal fun commandOf(
    request: ServerCommandRequest,
    facts: Facts,
    resolved: Resolved,
    scope: Scope,
    operator: Operator?,
    caller: Caller?,
    options: WaitOptions,
): Command<*> {
    return Command(
        id = facts.commandId,
        requestId = facts.requestId,
        ref = facts.ref,
        body = resolved.body,
        expectedVersion = request.expectedVersion,
        scope = scope,
        headers = resolved.headers,
        causation = request.call?.causation,
        operator = operator,
        wait = planOf(request, options),
        caller = caller,
        sourceAppendId = facts.sourceAppendId,
    )
}

/**
 * The source commit this request's command, [commandId] under [requestId], is admitted with
 * ([Command.sourceAppendId]): the one its service's own call names, under a request id only the framework gives, which
 * is its command's id too, as a saga derives both. Any other request loses it: a caller's, whose command records that
 * caller, a service's under an id its code chose, and one whose sender is no service, which is given a command id of its
 * own. So no caller chooses what its command is compared with.
 */
internal fun ServerCommandRequest.admittedSource(commandId: String, requestId: String): String? =
    call?.takeIf { it.isOwn && commandId == requestId && DerivedIds.isFrameworkRequestId(requestId) }?.sourceAppendId

/**
 * The wait of [request]'s command: the request's plan, or the default one, within [options]. A synchronous call waits
 * for COMMITTED, within what its caller states, which waits that long and a grace for the answer (#7787).
 */
internal fun planOf(request: ServerCommandRequest, options: WaitOptions): WaitPlan {
    val plan = if (request.call != null) {
        WaitPlan.COMMITTED.within(request.wait?.timeout ?: options.defaultTimeout)
    } else {
        request.wait ?: WaitPlan.DEFAULT.within(options.defaultTimeout)
    }
    return plan.within(minOf(plan.timeout, options.maxTimeout))
}
