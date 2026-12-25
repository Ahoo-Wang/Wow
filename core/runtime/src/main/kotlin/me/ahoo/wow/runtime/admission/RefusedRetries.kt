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

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.RetryCheckUnknownException
import me.ahoo.wow.runtime.health.NodeFatals
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup

/**
 * What admission finds of a command its validators refuse, before it answers the refusal (#10852): a request that
 * committed, or may commit still (#11058), is sent again, once a validator refuses its body: a rule of the time
 * (`@Future`), or one a release tightened. "Refused" is then false, or will be, and its sender acts on it: a saga's
 * `@OnRejected` handler undoes what stands, a client that takes a new request id commits twice. So [CommandGateway] (a request's command and a `context.call`'s) and
 * [ServiceCommandAdmission] (a command from the command topic, a saga's and a timer's) ask here, each once.
 *
 * 1. The request is looked up where an append of the command would meet its key: in the partition of the aggregate it
 *    names; for one that names none, where admission looks before it gives a creation its id ([CreationIds.find]).
 *    Nothing is claimed for it, and one that can be given no id ([AdmissionIdentity.unaddressed]) has nothing to look up.
 * 2. The kernel says whether it would answer the command as that commit's duplicate
 *    ([me.ahoo.wow.kernel.retries]): the same command, on the same aggregate or one admission chose, from a caller within
 *    the aggregate's scope and access policy. Only then may its sender learn that the request committed: the command
 *    goes on, to the aggregate its request created when it names none, and the kernel answers it. When the recorded
 *    command name is not known to this node's model (for instance, renamed with `@Alias` by a newer release), the
 *    kernel throws [RetryCheckUnknownException] so the refusal is not answered as final (#11246). Any other keeps the
 *    validators' refusal, word for word what an unused request id gets: it tells no caller of another's commit.
 * 3. A request that was voided is refused for good, as every attempt of it is ([CreationIds.voided]).
 * 4. One the log does not hold may be in flight still: the lookup reads the log outside the aggregate's lane. When this
 *    node admitted the very same command before and its outcome is not known ([WaitCoordinator.unsettled]), that
 *    command goes on, its body the one admitted then, not the one refused now. It waits in the lane behind the first
 *    attempt, whose duplicate it is, or commits what was admitted when that attempt committed nothing. Another
 *    sender's, or another command's, finds nothing there, and keeps the refusal, as in 2.
 *
 * A lookup that fails is thrown, never answered as the refusal: whether the request committed is not known. What is in
 * flight is known to the node that sent it alone, and for a time ([me.ahoo.wow.runtime.wait.UnsettledCommands]): a
 * retry on another node, or after a restart, is refused while the first attempt is in flight. Outside clients keep the
 * request id until `settlesCommand` is true; a saga, an intake and a timer whose partition moved between the two
 * attempts take that refusal as final. So does the saga of another service whose `context.call` was not answered in
 * time, where this service has several replicas: its next attempt goes to another of them, which knows nothing of the
 * first, and its `@OnRejected` handler runs though the first may commit still.
 *
 * Admission asks here for its validators' refusals alone; what a transformer makes of a request, a refusal too, is
 * [TransformedRetries]' to look up, which finds a request here that a transformer sent elsewhere before. What admission
 * refuses a caller for before that (its authorizer, a call permit, a platform role, a tenant) is looked up by neither,
 * and says nothing of what a caller who may no longer reach the aggregate once committed. What it refuses for its form
 * (a body it does not read, a type it does not have, an id too long, no aggregate) it looks up for the server's own
 * commands alone, which nobody else is told of ([ofForm], [UnreadRetry], #11059); a caller's is refused unread.
 */
internal class RefusedRetries(private val creations: CreationIds) {
    /**
     * What [command], of [model], which the validators refuse, is a retry of, [coordinator]'s kernel the one that would
     * answer it; null when the refusal stands.
     */
    suspend fun <C : Any> of(
        model: AggregateModel<*>,
        command: Command<C>,
        coordinator: WaitCoordinator,
    ): RefusedRetry<C>? {
        if (AdmissionIdentity.unaddressed(model, command) != null) {
            return null
        }
        val owned = !command.ref.isAssigned && model.idSource == AggregateIdSource.OWNER
        val sent = (if (owned) AdmissionIdentity.toItsOwners(command) else command) ?: return null
        // Before the log is read: an attempt that settles between the two is in the log by then.
        val unsettled = coordinator.unsettled.admitted(sent)
        return committed(model, sent, coordinator) { unsettled }
    }

    /**
     * What [command], of [model], refused for its form (its tenant, an id admission refuses, or no aggregate it can be
     * given), is a retry of, when the server itself made it ([isTheServersOwn], #11059); null when the refusal stands.
     * In-flight attempts are not looked up: form refusals check committed requests alone.
     */
    suspend fun <C : Any> ofForm(
        model: AggregateModel<*>,
        command: Command<C>,
        coordinator: WaitCoordinator,
    ): RefusedRetry<C>? {
        val ref = model.keyRefOf(command.ref, command.scope)
        if (!command.isTheServersOwn || !findable(ref, command.requestId)) {
            return null
        }
        return committed(model, command.copyWith(ref = ref), coordinator) { null }
    }

    /** What [sent]'s request committed or was voided as, or [inFlight], the attempt of it still running, if any. */
    private suspend inline fun <C : Any> committed(
        model: AggregateModel<*>,
        sent: Command<C>,
        coordinator: WaitCoordinator,
        inFlight: () -> Command<C>?,
    ): RefusedRetry<C>? = when (val held = findOrUnknown { creations.find(sent.ref, sent.requestId) }) {
        null -> inFlight()?.let { RefusedRetry.Admitted(it) }
        RequestLookup.Voided -> RefusedRetry.Voided(CreationIds.voided(sent.requestId))
        is EventStreamRecord -> {
            val retry = if (sent.ref.isAssigned) sent else sent.copyWith(ref = held.ref, assigned = true)
            if (coordinator.executor.retries(model, retry, held)) RefusedRetry.Admitted(retry) else null
        }
    }
}

/**
 * What [find], admission's lookup of a request it would otherwise refuse, answers. One that fails leaves unknown whether
 * the request committed, never refused: a store that is unavailable is thrown as it is, any other failure as a
 * [RetryCheckUnknownException].
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun findOrUnknown(find: suspend () -> RequestLookup?): RequestLookup? = try {
    find()
} catch (unavailable: StorageUnavailableException) {
    throw unavailable
} catch (failure: Throwable) {
    if (NodeFatals.isFatal(failure)) {
        throw failure
    }
    currentCoroutineContext().ensureActive()
    throw RetryCheckUnknownException(failure)
}

/** What a command its validators refuse is, when its request was used before ([RefusedRetries.of]). */
internal sealed interface RefusedRetry<out C : Any> {
    /**
     * The retry of a request that was admitted before: [command], for the kernel to answer, sent as it is, neither
     * validated nor given an id again. It goes to the aggregate its request committed on, or is the command admitted
     * then, whose outcome is not known.
     */
    class Admitted<C : Any>(val command: Command<C>) : RefusedRetry<C>

    /** An attempt of a request that was voided, refused with [error]. */
    class Voided(val error: ErrorInfo) : RefusedRetry<Nothing>
}
