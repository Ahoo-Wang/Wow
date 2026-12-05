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

package me.ahoo.wow.test

import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec

/**
 * [outcome] as a failing check names it, with the events decoded as the model's classes: `committed
 * [ItemAdded {…}] at v3`, `unchanged at v2`, `rejected <code>: <message>`, and a rejection with events `rejected
 * <code>: <message>, committing [AttemptFailed {…}] at v3`.
 */
internal fun describe(outcome: CommandOutcome, model: AggregateModel<*>, codec: EventCodec): String = when (outcome) {
    is CommandOutcome.Committed -> {
        val events = codec.decodeEvents(model, outcome.stream.events)
        val deleted = if (outcome.deleted) ", deleting the aggregate" else ""
        val rejection = outcome.rejection
        if (rejection == null) {
            "committed ${StructuralDiff.texts(events)} at v${outcome.stream.version}$deleted"
        } else {
            "rejected ${rejection.code}: ${rejection.message.removeSuffix(".")}, committing ${StructuralDiff.texts(events)} at " +
                "v${outcome.stream.version}$deleted"
        }
    }
    is CommandOutcome.AlreadyCommitted -> "a retry of the request committed at v${outcome.stream.version}"
    is CommandOutcome.Unchanged -> "unchanged at v${outcome.version}"
    // The sentence the outcome ends goes on, so the message ends without its full stop.
    is CommandOutcome.Rejected -> {
        val dropped = when (outcome.droppedEvents) {
            0 -> ""
            1 -> ", dropping the event it carried"
            else -> ", dropping the ${outcome.droppedEvents} events it carried"
        }
        "rejected ${outcome.rejection.code}: ${outcome.rejection.message.removeSuffix(".")}$dropped"
    }
    is CommandOutcome.Contended -> "contended after ${outcome.attempts} attempts"
    is CommandOutcome.Unknown -> "an unknown outcome: ${outcome.cause}"
}
