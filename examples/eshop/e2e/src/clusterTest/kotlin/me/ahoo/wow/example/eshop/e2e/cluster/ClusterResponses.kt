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

package me.ahoo.wow.example.eshop.e2e.cluster

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper

/**
 * Typed readers of the Wow HTTP answers in the cluster suite that are not served by [me.ahoo.wow.api.read.QueryApi]:
 * command responses ([CommandResult]) and state trace pages ([TracePage]). Both read through Wow's own wire
 * [JsonMapper] ([WowJson.readerBuilder]), so a change in the response contract fails at compile time or in unit tests
 * on the pull request rather than in the nightly cluster run (#8655).
 */
object ClusterResponses {
    private val mapper: JsonMapper = WowJson.readerBuilder().build()

    /** Reads [body] as a Wow [CommandResult], checking its wire [CommandResult.FORMAT]. */
    fun commandResult(body: String): CommandResult =
        mapper.readValue(body, CommandResult::class.java).also {
            require(it.format == CommandResult.FORMAT) {
                "Unsupported CommandResult format ${it.format}; expected ${CommandResult.FORMAT}."
            }
        }

    /** Reads [body] as a Wow [CommandResult], or null when [body] is not a valid result (e.g. a gateway error page). */
    fun commandResultOrNull(body: String): CommandResult? = try {
        commandResult(body)
    } catch (_: JacksonException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** Reads [body] as one page of `GET /{context}/{aggregate}/{id}/state/trace`. */
    fun tracePage(body: String): TracePage = mapper.readValue(body, TracePage::class.java)

    /** One event inside a traced commit (`StateHandler.trace`). */
    data class TraceEvent(val name: String, val revision: Int = 1) {
        /** The event's local name without its `<context>.<aggregate>.` prefix. */
        val simpleName: String get() = name.substringAfterLast('.')
    }

    /** One commit inside a traced page (`CommitView.toRecord`). */
    data class TraceCommit(
        val version: Int,
        val requestId: String,
        val events: List<TraceEvent> = emptyList(),
    )

    /** One page returned by `GET /{context}/{aggregate}/{id}/state/trace`. */
    data class TracePage(
        val ref: AggregateRef,
        val commits: List<TraceCommit> = emptyList(),
        val next: Int? = null,
    )
}
