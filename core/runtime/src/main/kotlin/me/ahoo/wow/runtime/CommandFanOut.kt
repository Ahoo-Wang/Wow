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

package me.ahoo.wow.runtime

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.FunctionInfo
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.schedule.JobScope
import java.time.Clock

/**
 * A pre-fan-out refusal produced by [CommandFanOut.validate].
 *
 * [provable] states whether a server-owned refusal may be proven in the aggregate's lane (true for an invalid
 * single-instance address; false for a fanning-out command whose children commit under per-child refs and request ids).
 */
@InternalWowApi
class FanOutRefusal(
    val code: String,
    val message: String,
    val provable: Boolean,
)

/** An expanded fan-out execution produced by [CommandFanOut.expand]. */
@InternalWowApi
fun interface FanOutExecution {
    /** Runs all child commands through [execute] and aggregates their outcomes back onto the parent command's ref. */
    suspend fun run(
        function: FunctionInfo,
        clock: Clock,
        fallbackHop: Hop,
        execute: suspend (Command<*>) -> CommandResult,
    ): CommandResult
}

/**
 * Narrow boundary port for commands that fan out to multiple child instances under one public address (such as sharded
 * schedule jobs addressed by job name).
 *
 * Owned at the runtime root so `admission` never imports `schedule` or `ScheduleJobs`, while `schedule`'s
 * [me.ahoo.wow.runtime.schedule.ShardedJobs] supplies the implementation wired by the node composition root.
 */
@InternalWowApi
interface CommandFanOut {
    /**
     * Whether a command targeting [type] / [id] (optionally named [commandName]) fans out to child instances under
     * per-child refs and request ids, so parent-ref retry lookups and lane proofs do not apply.
     */
    fun fansOut(type: AggregateType, id: String, commandName: String? = null): Boolean = false

    /**
     * Validates a command before admission chooses a creation id or fans it out; returns a [FanOutRefusal] when
     * refused, or null when valid.
     */
    fun validate(ref: AggregateRef, commandName: String, body: Any, expectedVersion: Int?): FanOutRefusal? = null

    /**
     * Expands an admitted [parent] command into a [FanOutExecution], or returns null when [parent] executes directly on
     * its own ref.
     */
    fun expand(parent: Command<*>, commandName: String, nextId: () -> String): FanOutExecution? = null

    /** Whom the job [job] of [context] runs for, or null when none is known. */
    fun jobScopeOf(context: String, job: String): JobScope? = null

    @InternalWowApi
    companion object {
        /** No fan-out: every command targets its own single instance. */
        @JvmField
        val NONE: CommandFanOut = object : CommandFanOut {}
    }
}
