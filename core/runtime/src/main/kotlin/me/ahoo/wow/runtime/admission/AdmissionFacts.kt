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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.result.TransformedFrom
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.runtime.FanOutExecution
import me.ahoo.wow.runtime.admission.CommandGateway.Companion.UNADDRESSED
import me.ahoo.wow.runtime.wait.CommandRelay
import me.ahoo.wow.runtime.wait.KnownAnswer
import me.ahoo.wow.runtime.wait.admissionRejected
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.tenant.TenantPolicy
import java.time.Clock

// What admission ([CommandGateway]) works with and ends in: the facts it decided about a request, the command it
// builds, and how it ends.

/** The command admission builds: a [body] of [type], decided by [model], with [headers]. */
internal class Resolved(
    val model: AggregateModel<*>,
    val type: CommandType,
    val body: Any,
    val headers: Map<String, String>,
) : Transformed

/** The facts decided so far about a request, to refuse it with. */
internal class Facts(
    private val request: ServerCommandRequest,
    val commandId: String,
    tenants: TenantPolicy,
    private val clock: Clock,
) {
    val type = AggregateType(request.context, request.aggregate)
    val requestId: String = request.requestId?.takeIf { it.isNotBlank() } ?: commandId

    /** The source commit the command is admitted with ([admittedSource]); null on any but a service's own call. */
    val sourceAppendId: String? = request.admittedSource(commandId, requestId)

    /**
     * Whether the request may have been sent before: under the request id it names, or as the call it is, whose id its
     * saga derived. Any other is new, under the id admission just gave it.
     */
    val sentBefore: Boolean get() = !request.requestId.isNullOrBlank() || request.call != null
    var ref: AggregateRef = type.ref(
        tenants.tenantOf(type, null, request.caller.tenantId),
        request.aggregateId?.takeIf { it.isNotBlank() } ?: UNADDRESSED,
    )
    private var resolved: FunctionInfo? = null

    /** The command's function: as the request names it until admission resolves it, built only when needed. */
    var function: FunctionInfo
        get() = resolved ?: FunctionInfo(
            FunctionKind.COMMAND,
            type.context,
            type.name,
            request.command.substringAfterLast('.').ifBlank { request.command },
        ).also { resolved = it }
        set(value) {
            resolved = value
        }
    var transformedFrom: TransformedFrom? = null

    /**
     * Whether the request committed on an aggregate its caller may not be told of ([TransformedRetries]): it goes on for
     * the aggregate its transformer finds now, to be refused as that one refuses it, and commits nothing there. False
     * when that is the aggregate it committed on and the kernel refuses the caller there itself.
     */
    var withheld: Boolean = false

    /**
     * The refusal of a [withheld] request nothing else refused: as the kernel answers whom it keeps from [ref], or, for
     * a creation admission was to name, as one nothing is found for, since no id is there to name.
     *
     * It is a refusal at ACCEPTED, as every one of admission's, where the kernel's is at COMMITTED. One who may not
     * reach [ref] either, or whose plan ends at ACCEPTED, can tell by that that the request id was used, as any caller
     * can from the refusal on an aggregate it may reach, and learns nothing of the commit. In return it settles nothing:
     * the sender whose own request it was, and who lost its right to the aggregate since, keeps the request id. At
     * COMMITTED it would send the command again under a new one, and commit a second time on [ref].
     */
    fun refuseWithheld(): Admission.Refused = refuse(
        FrameworkCodes.AGGREGATE_NOT_FOUND,
        if (ref.isAssigned) "$ref does not exist." else "No ${ref.type} is found for ${function.name}.",
    )

    /** The aggregate the authorizer allowed the request on (step 3); null before it was asked. */
    var authorized: AggregateRef? = null

    fun refuse(denied: Authorization.Denied): Admission.Refused = refuse(denied.code, denied.message)

    /**
     * [refusal], of the request's form: its body, ids or command type, never whom it comes from. A service's own call
     * whose request committed is not refused with it ([CallRetries], #11059); any other request is, looked up nowhere.
     */
    fun form(refusal: Admission.Refused): Admission.Refused = Admission.Refused(refusal.result, form = true)

    /** The request refused for its form ([form]) as [FrameworkCodes.COMMAND_MALFORMED], with [message]. */
    fun malformed(message: String): Admission.Refused = form(refuse(FrameworkCodes.COMMAND_MALFORMED, message))

    fun refuse(
        code: String,
        message: String,
        status: CommandResult.Status = CommandResult.Status.REJECTED,
        violations: List<Violation> = emptyList(),
        extensions: Map<String, Any?> = emptyMap(),
    ): Admission.Refused {
        val rejected = admissionRejected(
            commandId = commandId,
            requestId = requestId,
            correlationId = commandId,
            ref = ref,
            function = function,
            error = ErrorInfo(code, message, violations, extensions),
            now = clock.millis(),
        )
        return Admission.Refused(rejected.copyWith(status = status, transformedFrom = transformedFrom))
    }
}

internal sealed interface Admission {
    class Admitted(
        val model: AggregateModel<*>,
        val command: Command<*>,
        val transformedFrom: TransformedFrom?,
        /** The synchronous call the command came with, from a service identity. */
        val call: CallContext? = null,
        /** Expanded fan-out execution when [command] fans out through [me.ahoo.wow.runtime.CommandFanOut]; null otherwise. */
        val fanOut: FanOutExecution? = null,
        /** The answer to [command], which then does not run: its request committed before ([TransformedRetries]). */
        val known: KnownAnswer? = null,
    ) : Admission, Transformed

    class Refused(
        val result: CommandResult,
        /** Whether it refuses the request's form ([Facts.form]). */
        val form: Boolean = false,
    ) : Admission, Transformed

    /** A peer context's command, sent to its command topic through [relay]. */
    data class Relayed(
        val command: Command<*>,
        val function: FunctionInfo,
        val relay: CommandRelay,
    ) : Admission

    /** How the admission ended, as its observation names it. */
    val observedName: ObservedOutcome
        get() = if (this is Refused) ObservedOutcome.REFUSED else ObservedOutcome.ADMITTED
}

internal val CommandType.shortName: String get() = name.substringAfterLast('.')

internal fun functionOf(type: AggregateType, command: CommandType): FunctionInfo =
    FunctionInfo(FunctionKind.COMMAND, type.context, type.name, command.shortName)
