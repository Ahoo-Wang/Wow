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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.id.Ids
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.SagaContext
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.api.subscribe.StateTypedEvent

/**
 * One `@OnEvent(subscription = "…")` member handler of a shared ordered saga subscription
 * ([ProcessorBinding.sharedSaga]): it handles each event of [eventType] in a commit, in source order alongside the
 * other members of the shared subscription, keeping its own execution identity
 * (`ExecutionId(context, "$processor.$function", ref, version)`), so every command id it derives is the one it would
 * derive alone.
 *
 * Built with [of].
 */
class SagaMemberBinding<S, E : Any> private constructor(
    /** The saga's name: its `@Name`, or its class's simple name. */
    val processor: String,
    /** The member handler's own name: its `@Name`, else its function's name. */
    val function: String,
    /** The event class this member handles. */
    val eventType: Class<E>,
    /** Whether this member is annotated `@Blocking`. */
    val blocking: Boolean,
    /** What this member declares it sends (`@Sends`, else its return type for what it derives). */
    @property:InternalWowApi
    val sends: SagaSends,
    private val call: suspend (StateTypedEvent<S, E>, SagaContext) -> List<CommandRequest<*>>,
) {
    init {
        require(processor.isNotBlank()) { "A member names its processor." }
        require(function.isNotBlank()) { "A member names its function." }
    }

    /** The member's own handler name, `processor.function`, as its executions and receipts name it. */
    val name: String = "$processor.$function"

    /** Whether [event] is an instance of [eventType]. */
    fun matches(event: Any): Boolean = eventType.isInstance(event)

    @Suppress("UNCHECKED_CAST") // Dispatched only for events matching eventType and streams of state S.
    internal suspend fun invokeRequests(
        event: StateTypedEvent<*, *>,
        context: SagaContext,
    ): List<CommandRequest<*>> = call(event as StateTypedEvent<S, E>, context)

    override fun toString(): String = "SagaMemberBinding($name, ${eventType.name})"

    companion object {
        /** A member handler [function] of [processor], handling each event of [eventType] in a shared saga. */
        @JvmStatic
        fun <S, E : Any> of(
            processor: String,
            function: String,
            eventType: Class<E>,
            blocking: Boolean = false,
            derives: List<Class<*>> = emptyList(),
            schedules: List<Class<*>> = emptyList(),
            calls: List<Class<*>> = emptyList(),
            handle: suspend (StateTypedEvent<S, E>, SagaContext) -> List<CommandRequest<*>>,
        ): SagaMemberBinding<S, E> =
            SagaMemberBinding(processor, function, eventType, blocking, SagaSends(derives, schedules, calls), handle)
    }
}

/**
 * A derived [command] paired with the [executionId] of the member handler that derived it: receipts and cross-context
 * replies carry that member's execution identity.
 */
@InternalWowApi
class DerivedCommand(
    val command: Command<*>,
    val executionId: ExecutionId,
)

/**
 * A synchronous `SagaContext.call` inside a shared saga member whose [executionId] let [rejected] escape: carries the
 * member's execution identity so the runtime hands the rejection to the saga's `@OnRejected` handler under that member.
 */
@InternalWowApi
class MemberCallRejectedException(
    val executionId: ExecutionId,
    val rejected: CommandRejectedException,
) : RuntimeException(rejected)

/**
 * Dispatches [event] through every member of this shared saga [ProcessorBinding]: events in commit order, and for each
 * event every matching member in source order. Each member runs with its own [ExecutionSagaContext] keyed by
 * `ExecutionId(contextName, member.name, event.ref, event.version)`, so every derived command id, schedule id and
 * synchronous call id matches what the member would derive alone. Returned commands come first in dispatch order,
 * followed by scheduled commands in dispatch order.
 */
@InternalWowApi
suspend fun ProcessorBinding<*>.invokeShared(
    contextName: String,
    event: StateEvent<*>,
    ids: Ids,
    commandTypes: CommandTypes,
    codec: EventCodec = EventCodec(),
    calls: (ExecutionId) -> CommandCalls = { CommandCalls.NONE },
    queries: ContextQueries = ContextQueries.NONE,
    dispatchBlocking: Boolean = true,
): List<DerivedCommand> {
    require(members.isNotEmpty()) { "$name is not a shared saga subscription." }
    val contexts = LinkedHashMap<String, ExecutionSagaContext>()
    val returned = ArrayList<DerivedCommand>()
    val scheduled = ArrayList<DerivedCommand>()
    event.events.forEachIndexed { eventIndex, element ->
        members.forEach { member ->
            if (!member.matches(element)) return@forEach
            val memberContext = contexts.getOrPut(member.name) {
                val memberExecution = ExecutionId(contextName, member.name, event.ref, event.version)
                ExecutionSagaContext(
                    memberExecution,
                    event,
                    ids,
                    commandTypes,
                    codec,
                    calls(memberExecution),
                    queries,
                    member.sends,
                )
            }
            val typed = StateTypedEvent.of<Any?, Any>(event, eventIndex)
            val position = event.positionOf(eventIndex)
            val invocation = invocationOf<SagaContext>(memberContext, position)
            val requests = try {
                if (dispatchBlocking && member.blocking) {
                    BlockingDispatcher.interruptible { member.invokeRequests(typed, invocation) }
                } else {
                    member.invokeRequests(typed, invocation)
                }
            } catch (rejected: CommandRejectedException) {
                throw MemberCallRejectedException(memberContext.executionId, rejected)
            }
            memberContext.returned(requests, position)
            memberContext.deriveReturned(requests).forEach { command ->
                returned += DerivedCommand(command, memberContext.executionId)
            }
            memberContext.takeRecorded().forEach { command ->
                scheduled += DerivedCommand(command, memberContext.executionId)
            }
        }
    }
    return returned + scheduled
}
