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

package me.ahoo.wow.runtime.cluster

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.TransformedFrom
import tools.jackson.core.JsonParser
import tools.jackson.databind.exc.MismatchedInputException

/** The fields of a [CommandResult] as [ReplySignalCodec] reads them, and the result they [build] once all are read. */
internal class CommandResultBuilder {
    var format: Int = CommandResult.FORMAT
    var commandId: String? = null
    var requestId: String? = null
    var correlationId: String? = null
    var ref: AggregateRef? = null
    var hop: Hop? = null
    var function: FunctionInfo? = null
    var status: CommandResult.Status? = null
    var version: Int? = null
    var duplicate: Boolean = false
    var error: ErrorInfo? = null
    var results: Map<String, Any> = emptyMap()
    var derived: List<String> = emptyList()
    var signalTime: Long = 0L
    var hasSignalTime: Boolean = false
    var transformedFrom: TransformedFrom? = null
    var chainEnded: Boolean = false
    var pending: List<Hop> = emptyList()

    fun build(parser: JsonParser): CommandResult {
        val requiredCommandId = requireValue(parser, "commandId", commandId)
        val requiredRequestId = requireValue(parser, "requestId", requestId)
        val requiredCorrelationId = requireValue(parser, "correlationId", correlationId)
        val requiredRef = requireValue(parser, "ref", ref)
        val requiredHop = requireValue(parser, "hop", hop)
        val requiredFunction = requireValue(parser, "function", function)
        val requiredStatus = requireValue(parser, "status", status)
        if (!hasSignalTime) {
            throw missingField(parser, "signalTime")
        }
        return try {
            CommandResult(
                format = format,
                commandId = requiredCommandId,
                requestId = requiredRequestId,
                correlationId = requiredCorrelationId,
                ref = requiredRef,
                hop = requiredHop,
                function = requiredFunction,
                status = requiredStatus,
                version = version,
                duplicate = duplicate,
                error = error,
                results = results,
                derived = derived,
                signalTime = signalTime,
                transformedFrom = transformedFrom,
                chainEnded = chainEnded,
                pending = pending,
            )
        } catch (invalid: IllegalArgumentException) {
            throw MismatchedInputException.from(parser, CommandResult::class.java, invalid.message)
        }
    }

    private fun <T : Any> requireValue(parser: JsonParser, field: String, value: T?): T =
        value ?: throw missingField(parser, field)

    private fun missingField(parser: JsonParser, field: String): MismatchedInputException =
        MismatchedInputException.from(parser, CommandResult::class.java, "Missing required field $field.").apply {
            prependPath(CommandResult::class.java, field)
        }
}
