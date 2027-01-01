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

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.decide.requireUse
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.SubscriptionContext
import me.ahoo.wow.spi.id.DerivedIds
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The requests one execution of a saga's handler [handler] derives, keyed by what each asks: its target (type,
 * tenant, and id, [AggregateRef.UNASSIGNED] for a creation that leaves it to admission) and its command type, then the
 * request's business key ([CommandRequest.requestId]) when it gives one, else [ONLY]: a handler that derives more than
 * one command of a type to a target gives each a business key, or the handling fails as the saga's mistake
 * ([Misuse.Argument], unrecoverable).
 * So the key does not depend on the order the handler builds its commands in: a retry whose reads answer in another
 * order derives the same id for each request it derives again, so the kernel answers each as its own duplicate,
 * never one request as another's (#6794). A creation without an id takes the same request id again, so admission
 * gives it the aggregate its first attempt created.
 *
 * A handler of each event ([eachEvent]) is called once per event of its type, and each call is told apart from the
 * others by the index of its event in the stream, which is fixed: every request a call derives, keyed or not, carries
 * that index ([inEvent]). So the rule and the business keys hold within one call: a call that sends one command to a
 * target needs no key, however many such events the stream holds, and two calls that key their commands by one value
 * send two requests. This is the one place that says what the event adds; the other descriptions point here.
 *
 * Every derived identity is written by one encoder ([DerivedIds.encoded]): each field as its length, `:`,
 * and itself. Two different lists of fields never give one text, whatever characters the fields hold (a `/` or `#` in
 * a tenant, an id or a business key, the id `unassigned`), so two different requests never share an id. An unassigned
 * id needs no marker of its own: no assigned id is [AggregateRef.UNASSIGNED], which the gateway refuses as one.
 * An id is of the text's UTF-8, in which `?` stands for each unpaired UTF-16 surrogate, so a business key or a
 * schedule's key that holds one, which would give the id of another key, is refused as the saga's mistake ([keyed],
 * [scheduled]).
 */
internal class DerivedRequests(private val handler: String) {
    /** How many schedule requests each schedule key, target and type took without a business key. */
    private val occurrences = ConcurrentHashMap<String, AtomicInteger>()

    /** The requests derived to each target and command type: how many, and whether one gave no business key. */
    private val sent = ConcurrentHashMap<String, Sent>()

    /**
     * What tells the next request to [ref] of [commandType] in this execution from the others with both: its business
     * [requestId] when it gives one ([keyed]), else [ONLY], both within its event ([inEvent]) for the call of a handler
     * of each event for the [event]-th event of the stream. A [Misuse.Argument] when it is not the only one to [ref] of
     * [commandType] (in that call) and it, or one before it, gives no business key: their ids would hang on the order
     * the handler builds them in. So is a [requestId] that [keyed] refuses, and that request is not counted.
     */
    fun next(
        ref: AggregateRef,
        commandType: String,
        requestId: String? = null,
        event: Int? = null,
        commandLabel: String = commandType,
    ): String {
        val discriminator = discriminatorOf(requestId, event)
        val key = keyOf(ref, commandType).let { key -> event?.let { inEvent(it, key) } ?: key }
        val after = sent.compute(key) { _, before -> (before ?: Sent.NONE).and(keyed = requestId != null) }!!
        if (after.count > 1 && after.unkeyed) {
            val where = event?.let { " in its call for event $it" }.orEmpty()
            throw Misuse.Argument(
                "$handler derives more than one $commandLabel to $ref$where, not each with a request id of its own: " +
                    "their ids would hang on the order it builds them in, and handling the commit again could answer " +
                    "one with another's commit. Give each a CommandRequest.requestId, a business key such as the item " +
                    "it is about.",
            )
        }
        return discriminator
    }

    /** How many requests went to one target and command type, and whether one of them gave no business key. */
    private class Sent(val count: Int, val unkeyed: Boolean) {
        fun and(keyed: Boolean): Sent = Sent(count + 1, unkeyed || !keyed)

        companion object {
            val NONE = Sent(0, unkeyed = false)
        }
    }

    /**
     * What tells the next schedule request ([commandType] `wow.schedule.SetSchedule` or `wow.schedule.CancelSchedule`) to [ref] of
     * the schedule [key] from the others: the key, then the request's business [requestId] when it gives one, else its
     * occurrence among the requests of that key, type and target. Requests of two keys never take each other's id,
     * whatever order the handler makes them in. In the call of a handler of each event for the [event]-th event of the
     * stream, the occurrence is counted and the id told apart within that event ([inEvent]), as [next] does: null for a
     * handler of the whole stream, a receipt's or a job's. A [Misuse.Argument] when [scheduled] refuses [key], or
     * [keyed] refuses [requestId].
     */
    fun nextScheduled(
        ref: AggregateRef,
        commandType: String,
        key: String,
        event: Int?,
        requestId: String? = null,
    ): String {
        val within = requestId?.let(::keyed) ?: occurrence(
            occurrences.computeIfAbsent(
                inCall(event, DerivedIds.encoded(SCHEDULE, keyOf(ref, commandType), key)),
            ) { AtomicInteger() }.getAndIncrement(),
        )
        return scheduled(key, within, event)
    }

    companion object {
        private const val KEY = "key"
        private const val OCCURRENCE = "occurrence"
        private const val EVENT = "event"
        private const val SCHEDULE = "schedule"

        /** Why a business key is refused; it never quotes the key. */
        const val UNPAIRED_REQUEST_ID: String =
            "A CommandRequest.requestId holds an unpaired UTF-16 surrogate, which is not valid UTF-8."

        /** Why a schedule's key is refused; it never quotes the key. */
        const val UNPAIRED_KEY: String =
            "A schedule's key holds an unpaired UTF-16 surrogate, which is not valid UTF-8."

        /** Fails with a [Misuse.Argument] when the business key [requestId] holds an unpaired UTF-16 surrogate. */
        fun requireRequestId(requestId: String) =
            requireUse(!AggregateIds.hasLoneSurrogate(requestId)) { UNPAIRED_REQUEST_ID }

        /** Fails with a [Misuse.Argument] when the schedule's [key] holds an unpaired UTF-16 surrogate. */
        fun requireScheduleKey(key: String) = requireUse(!AggregateIds.hasLoneSurrogate(key)) { UNPAIRED_KEY }

        /** What a request asks: its target and its stable command type name. */
        fun keyOf(ref: AggregateRef, commandType: String): String =
            DerivedIds.encoded(ref.type.context, ref.type.name, ref.tenantId, ref.id, commandType)

        /**
         * What tells a request from the others of its target and type: its business key [requestId] ([keyed]), else
         * [ONLY], within its [event] ([inEvent]) for the call of a handler of each event. The one rule [next] and
         * [ExecutionSagaContext.derivedId] both follow.
         */
        fun discriminatorOf(requestId: String?, event: Int?): String {
            return inCall(event, requestId?.let(::keyed) ?: ONLY)
        }

        /** [text] within the [event] the call was for ([inEvent]); as it is for a handler of no one event. */
        private fun inCall(event: Int?, text: String): String = event?.let { inEvent(it, text) } ?: text

        /**
         * The discriminator of a request with the business key [requestId], never an occurrence's; fails for one
         * [requireRequestId] refuses.
         */
        fun keyed(requestId: String): String {
            requireRequestId(requestId)
            return DerivedIds.encoded(KEY, requestId)
        }

        /**
         * The discriminator of a schedule request of the schedule [key], told from that key's others by [within], and by
         * its [event] for the call of a handler of each event; fails for a key [requireScheduleKey] refuses.
         */
        fun scheduled(key: String, within: String, event: Int?): String {
            requireScheduleKey(key)
            return inCall(event, DerivedIds.encoded(SCHEDULE, key, within))
        }

        /**
         * The discriminator [within] ([keyed] or [ONLY]) of a request derived by the call of a handler of each event for
         * the [event]-th event of its stream: the stream's order, never the handler's.
         */
        fun inEvent(event: Int, within: String): String = DerivedIds.encoded(EVENT, event.toString(), within)

        /** The discriminator of the [occurrence]-th schedule request (from 0) of a key without a business key. */
        fun occurrence(occurrence: Int): String = DerivedIds.encoded(OCCURRENCE, occurrence.toString())

        /** The discriminator of the only request to a target of a type that gives no business key: occurrence 0. */
        val ONLY: String = occurrence(0)

        /** The fields of [execution]: its subscription's context and name, the commit's aggregate, and its version. */
        fun executionOf(execution: ExecutionId): String = DerivedIds.encoded(
            execution.context,
            execution.subscription,
            execution.ref.type.context,
            execution.ref.type.name,
            execution.ref.tenantId,
            execution.ref.id,
            execution.version.toString(),
        )
    }
}

/**
 * The execution of a handler that derives commands, as its context: it turns the requests the handler returned into
 * the commands the subscription sends, as [me.ahoo.wow.api.subscribe.SagaContext] describes, followed by those
 * the handler recorded through its context (a saga's schedules), in the order it recorded them.
 */
@InternalWowApi
fun interface Derivation {
    fun commandsOf(requests: List<CommandRequest<*>>): List<Command<*>>
}

/** [context] as the [Derivation] of its execution; it must be the kernel's context of a deriving handler. */
internal fun derivationOf(context: SubscriptionContext): Derivation = when (context) {
    is Derivation -> context
    // The saga's context is public; it derives through its execution without naming the internal interface.
    is ExecutionSagaContext -> Derivation(context::commandsOf)
    else -> throw Misuse.Argument(
        "$context derives no commands: a saga's handler gets the kernel's context of its kind (contextOf).",
    )
}

/**
 * The command requests a saga's handler returned: nothing (`null`, `Unit`, an empty `Mono`), one [CommandRequest], or
 * several, as an `Iterable` (such as the list a `Flux` was collected into), a `Sequence` or a `Flow`, collected in
 * order. Anything else is a handler that does not return command requests: an [InvalidDerivedRequestException].
 */
suspend fun requestsOf(result: Any?): List<CommandRequest<*>> = when (result) {
    null, Unit -> emptyList()
    is Iterable<*> -> result.map(::requestOf)
    is Sequence<*> -> result.map(::requestOf).toList()
    is Flow<*> -> result.toList().map(::requestOf)
    else -> listOf(requestOf(result))
}

private fun requestOf(element: Any?): CommandRequest<*> = when (element) {
    is CommandRequest<*> -> element
    is Command<*> -> throw InvalidDerivedRequestException(
        "A saga returns command requests, not the command ${element.id}: return body.toCommandRequest(id), " +
            "or body.toCommandRequest(to = ref).",
    )

    // Named by its class: a body returned in a request's place holds the command's write-only values.
    else -> throw InvalidDerivedRequestException(
        "A saga derives command requests, not ${element?.let { "a ${it.javaClass.name}" } ?: "null"}.",
    )
}

/**
 * A saga's handler derived what is no derived request: an element that is no [CommandRequest] (a [Command], another
 * object), or a request with a wait or a timeout, which the subscription that sends it waits for none of. A defect in
 * the saga, which no retry changes: the handling fails unrecoverable, so the aggregate parks at once.
 */
class InvalidDerivedRequestException(message: String) : IllegalStateException(message)
