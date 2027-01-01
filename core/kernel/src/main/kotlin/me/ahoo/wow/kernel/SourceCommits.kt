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
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup

/**
 * The one comparison of a command's source commit ([Command.sourceAppendId]) with the one its request key is held
 * under. A timer derives its command's request id from the request that set its schedule, so the same request committed
 * again after the log lost the first commit sends the same id for another history: answered as a retry, its command
 * would never run and nobody would know. Whoever finds what holds the request key of a command asks here before it
 * answers from it: the kernel, and admission where it answers before the kernel sees the command.
 */
@InternalWowApi
object SourceCommits {
    /**
     * Returns when [command] may be answered from [held], what its request key holds: it names no source, so nothing is
     * compared, as before; or the stream or the void holds the same one, so it is a repeat. Else throws a
     * [SourceCommitConflictException]: [held] is of another source, or records none, which says no more.
     */
    fun check(command: Command<*>, held: RequestLookup) {
        val sent = command.sourceAppendId ?: return
        val stored = when (held) {
            is EventStreamRecord -> held.sourceAppendId
            is RequestLookup.Voided -> held.sourceAppendId
        }
        if (stored != command.sourceAppendId) {
            throw SourceCommitConflictException(command.ref, command.requestId, sent, stored)
        }
    }

    /**
     * Whether [failure], which a request's lookup failed with, says something of the store, and so of the lookups after
     * it: not a conflict of the one command looked up, nor a fatal error, which is the node's.
     */
    fun isOfTheStore(failure: Throwable): Boolean =
        failure !is SourceCommitConflictException && Fatals.fatalIn(failure) == null
}

/**
 * The command of [requestId] to [ref] was sent from the source commit [sent], but its target holds the request from
 * [stored], null when it records none ([SourceCommits]). Nothing of the command ran, and no retry changes that: what
 * sent it parks at once, for an operator to look at. It names the two commits, and nothing the command holds.
 */
@InternalWowApi
class SourceCommitConflictException(
    val ref: AggregateRef,
    val requestId: String,
    val sent: String,
    val stored: String?,
) : IllegalStateException(
    "Request $requestId to $ref was sent from source commit $sent, but its target holds the request " +
        (stored?.let { "from source commit $it." } ?: "with no source commit stored."),
)
