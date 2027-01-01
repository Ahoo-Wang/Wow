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

package me.ahoo.wow.kernel

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.log.ExecutionLease

/**
 * A command admission refused for a server-owned request, routed through its aggregate's lane so the kernel can prove
 * the refusal against the log after any earlier in-flight attempt in that lane has finished (#11185, #11059).
 *
 * No aggregate model registers a decider for [RefusedCommand], so it cannot commit on any node (including older
 * releases during a rolling upgrade, which refuse its wire type [WIRE_TYPE] as unknown and let the sender answer
 * unknown under [ExecutionLease.NOT_HELD]).
 */
@InternalWowApi
data class RefusedCommand(
    /** The wire name of the original command that admission refused (e.g. `shop.cart.AddItems`). */
    val type: String,
    /** The admission refusal to return once proven against the aggregate's log. */
    val refusal: ErrorInfo,
) {
    /** The kernel [Rejection] corresponding to [refusal]. */
    @InternalWowApi
    fun toRejection(): Rejection = Rejection(refusal.code, refusal.message, refusal.extensions)

    @InternalWowApi
    companion object {
        /** Reserved cluster-forward wire type for [RefusedCommand]; never resolved at public gateways or topic intake. */
        const val WIRE_TYPE: String = "wow.admission.Refused"
    }
}

/**
 * Thrown inside [CommandOutcome.Unknown] when proving an admission refusal runs under [ExecutionLease.NOT_HELD]:
 * the node does not hold the partition lease, so it cannot prove no earlier attempt is still in flight on the owner.
 */
@InternalWowApi
class UnleasedRefusalException(val ref: AggregateRef, val commandId: String) :
    RuntimeException("Cannot prove refusal of command $commandId on $ref without the partition lease.")

/**
 * Proves [refused] for [command] inside [model]'s aggregate lane:
 *
 * - For an id-less creation whose aggregate id admission chose (`command.assigned`), attempts may sit in different
 *   lanes, so `log.voidRequest(ref, requestId, sourceAppendId)` atomically voids the request under the command's own
 *   source (or returns an earlier winning commit).
 * - For any addressed command, looks up the request id inside the lane via [RequestCheck.lookUp]:
 *   - earlier commit of this command -> duplicate or committed rejection;
 *   - earlier commit of another command, or a void -> original [refused] rejection (preserving code/violations);
 *   - nothing found under [ExecutionLease.NOT_HELD] -> [CommandOutcome.Unknown];
 *   - nothing found with lease held (or `null` under `Routing.LOCAL`) -> [refused] rejection at `COMMITTED`;
 *   - undecidable command name or non-fatal store failure -> [CommandOutcome.Unknown] (rethrows cancellation,
 *     `StorageUnavailableException`, and fatal errors);
 *   - earlier commit or void of another source commit -> [SourceCommitConflictException], thrown.
 */
internal suspend fun RequestChecks.proveRefusal(
    model: AggregateModel<*>,
    command: Command<*>,
    refused: RefusedCommand,
    lease: ExecutionLease?,
): CommandOutcome {
    val type = model.findCommandType(refused.type) ?: CommandType(refused.type, RefusedCommand::class.java)
    val check = of(model, decider = null, command, type, lease)
    val refusalOutcome = CommandOutcome.Rejected(refused.toRejection())
    return when (val looked = check.lookUp(void = command.assigned)) {
        null -> if (lease == ExecutionLease.NOT_HELD) {
            CommandOutcome.Unknown(UnleasedRefusalException(command.ref, command.id))
        } else {
            refusalOutcome
        }

        else -> answerOrRefuse(looked, refusalOutcome)
    }
}

private fun answerOrRefuse(found: CommandOutcome, refusalOutcome: CommandOutcome.Rejected): CommandOutcome =
    when (found) {
        is CommandOutcome.AlreadyCommitted -> found
        is CommandOutcome.Unknown -> found
        is CommandOutcome.Rejected -> when {
            found.duplicate -> found
            found.rejection.code == FrameworkCodes.AGGREGATE_NOT_FOUND ->
                CommandOutcome.Unknown(IllegalStateException("Existing commit cannot be disclosed for refusal proof."))

            else -> refusalOutcome
        }

        else -> refusalOutcome
    }
