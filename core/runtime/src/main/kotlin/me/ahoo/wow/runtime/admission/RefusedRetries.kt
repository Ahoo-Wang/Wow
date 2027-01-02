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

import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.spi.log.EventStreamRecord

/**
 * What admission finds of an external command its validators refuse, before it answers the refusal (#10852): a request
 * that already committed is answered by its commit instead of as invalid, while one not yet in the log stays refused at
 * `ACCEPTED` (external clients treat `ACCEPTED` as unsettled since #10749). Server-owned commands (sagas, timers,
 * command-topic intake, and own `context.call`) prove their refusals inside the aggregate's lane via [RefusalProofs]
 * instead (#11185, #11059).
 */
internal class RefusedRetries(private val resolver: RefusalResolver) {
    /**
     * What [command], of [model], which the validators refuse, is a retry of, [coordinator]'s kernel the one that would
     * answer it; null when the refusal stands. [allowVoidConflict] and [allowCommitted] gate disclosure when a lookup
     * may discover a record on an aggregate or void not yet authorized by the caller.
     */
    suspend fun <C : Any> of(
        model: AggregateModel<*>,
        command: Command<C>,
        coordinator: WaitCoordinator,
        allowVoidConflict: Boolean = true,
        allowCommitted: suspend (EventStreamRecord) -> Boolean = { true },
    ): RefusedRetry<C>? {
        if (AdmissionIdentity.unaddressed(model, command) != null) {
            return null
        }
        val owned = !command.ref.isAssigned && model.idSource == AggregateIdSource.OWNER
        val sent = (if (owned) AdmissionIdentity.toItsOwners(command) else command) ?: return null
        val answer = resolver.lookup(sent.ref, sent.requestId, sent.sourceAppendId)
        val resolved = resolver.resolve(
            ref = sent.ref,
            requestId = sent.requestId,
            answer = answer,
            allowVoid = true,
            allowVoidConflict = allowVoidConflict,
            allowCommitted = allowCommitted,
        )
        return when (resolved) {
            RefusalResolver.Resolution.Free, RefusalResolver.Resolution.Withheld -> null
            RefusalResolver.Resolution.Voided -> RefusedRetry.Voided(CreationIds.voided(sent.requestId))
            is RefusalResolver.Resolution.Committed -> {
                val stream = resolved.stream
                val retry = if (sent.ref.isAssigned) sent else sent.copyWith(ref = stream.ref, assigned = true)
                if (coordinator.executor.retries(model, retry, stream)) RefusedRetry.Admitted(retry) else null
            }
        }
    }
}

/** What a command its validators refuse is, when its request was used before ([RefusedRetries.of]). */
internal sealed interface RefusedRetry<out C : Any> {
    /**
     * The retry of a request that committed before: [command], for the kernel to answer, sent as it is, neither
     * validated nor given an id again. It goes to the aggregate its request committed on.
     */
    class Admitted<C : Any>(val command: Command<C>) : RefusedRetry<C>

    /** An attempt of a request that was voided, refused with [error]. */
    class Voided(val error: ErrorInfo) : RefusedRetry<Nothing>
}
