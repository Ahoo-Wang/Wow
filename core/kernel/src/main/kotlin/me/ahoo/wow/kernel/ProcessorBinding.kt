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
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.JobTicked
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.api.schedule.ScheduleTick
import me.ahoo.wow.api.schedule.TickOrigin
import me.ahoo.wow.api.subscribe.SagaContext
import me.ahoo.wow.api.subscribe.StateEvent
import me.ahoo.wow.api.subscribe.SubscriptionContext
import me.ahoo.wow.kernel.schedule.JobState
import me.ahoo.wow.kernel.schedule.ScheduleJob

/**
 * One handler of an annotated subscription processor, bound to its processor instance:
 * what the compiler generates for each `@OnEvent` function of a `@Projection`, `@Reactor` or `@Saga`, exposed
 * by its module's [ModelProvider.processors]. It knows no runtime: the runtime compiles each into one subscription
 * named [name], `processor.function`.
 *
 * - [stateType] is the state of the `StateEvent<S>` the handler takes: the subscription reads the aggregates of its
 *   context whose state is one, and hands each commit over with the state after it. Null for `StateEvent<*>`: every
 *   aggregate of the context. [nullableState] says the handler takes a null state, `StateEvent<S?>` or
 *   `StateEvent<*>`: what a stream another context publishes without its state needs.
 * - [aggregates] are those `@OnEvent(aggregates)` names, `context.aggregate`, all of one context. When
 *   they are of another context than the module's ([sourceContext]), the handler reads that context's published
 *   streams instead of the log: its state, if any, is decoded from the published state into
 *   [stateType], and its events are the published ones.
 * - [startFrom] is where the subscription starts in a partition it has no checkpoint in yet, as `@OnEvent(start)`
 *   declares it; null leaves it to [startIn]: a projection from the beginning, so it builds its read
 *   model from the whole history, and so does any handler of another context's stream, so a service that joins later
 *   still gets what that context published before; a reactor or a saga of its own context's log from its end
 *   (a new subscription chooses), so deploying one does not replay side effects or derive commands for the history.
 * - [blocking] (`@Blocking`) asks the runtime to run the call on virtual threads instead of inline.
 * - [retry] (`@Retry` on the handler or its processor) is the handler's own in-process retry budget,
 *   under what the host configures for its subscription and over the host's global one.
 * - [invoke] calls the handler directly and returns the commands a saga derives; a projection's or a reactor's none.
 * - [rejections] are a saga's `@OnRejected` handlers, the same for each handler of the saga:
 *   the runtime hands the rejection of a command this handler derived to the one [rejectionHandlerOf] its class.
 * - [commits] are a saga's `@OnCommitted` handlers, likewise: the runtime hands the success receipt of
 *   a command this handler derived to the one [committedHandlerOf] its class, and only such a command asks for one.
 *
 * - [job] is the job of a saga's `@OnSchedule` handler ([schedule]): its subscription reads the job's instances of
 *   the context's built-in job aggregate (`<context>.schedule`, [JobState]) and hands each of their ticks over as a
 *   [ScheduleTick].
 *
 * Built with [project], [react] or [saga], one per kind, or [schedule] for a saga's job.
 */
class ProcessorBinding<S> private constructor(
    /** The processor's name: its `@Name`, or its class's simple name. */
    val processor: String,
    /** The handler function's name. */
    val function: String,
    val kind: FunctionKind,
    val stateType: Class<S & Any>?,
    /** Where `@OnEvent(start)` says the subscription starts; null when it leaves that to [startIn]. */
    val startFrom: StartFrom?,
    val blocking: Boolean,
    val rejections: List<RejectionBinding<*>>,
    val aggregates: List<String>,
    val nullableState: Boolean,
    /** The handler's own in-process retry budget (`@Retry`); null when it gives none. */
    val retry: HandlerRetry?,
    val commits: List<CommittedBinding<*>>,
    /** The job of an `@OnSchedule` handler ([schedule]); null for an `@OnEvent` one. */
    val job: ScheduleJob? = null,
    /**
     * The event type a handler of each event of a type takes: a stream without one is acknowledged
     * without being handed over, nor its state decoded. Null for a handler of the whole stream.
     */
    val eventType: Class<*>? = null,
    /**
     * What a saga's handler declares it sends (`@Sends`, else its return type for what it derives): the only commands
     * its context lets it derive, schedule and call. None for any other handler.
     */
    @property:InternalWowApi
    val sends: SagaSends = SagaSends(),
    /**
     * The bounded context the handler is bound in, as the compiler that generated the binding knew it (`wow.context`,
     * else the module's `@BoundedContext`): an `@OnSchedule` handler's [job] runs in that context's job aggregate, and
     * the executions of every handler are named by it, as the runtime names them by the context it binds the handler
     * in. Null when the compiler knew none, or a binding written by hand names none.
     */
    val context: String? = null,
    /**
     * The member handlers of a shared ordered saga subscription (`@OnEvent(subscription = "…")`), in source order;
     * empty for a single-handler subscription.
     */
    val members: List<SagaMemberBinding<S, *>> = emptyList(),
    /**
     * The upgrades of the event classes of another context the handler takes, by class ([upgrading]): a published
     * record of one at an earlier revision than its contract's is upgraded and read as the class, rather than refused.
     */
    @property:InternalWowApi
    val upgrades: Map<Class<*>, PeerUpgrades> = emptyMap(),
    private val call: suspend (StateEvent<S>, SubscriptionContext) -> List<CommandRequest<*>>,
) {
    init {
        require(processor.isNotBlank()) { "A handler names its processor." }
        require(function.isNotBlank()) { "A handler names its function." }
        require(
            aggregates.all { AGGREGATE.matches(it) }
        ) { "$processor.$function reads $aggregates: each is context.aggregate." }
        require(aggregates.map { it.substringBefore('.') }.distinct().size <= 1) {
            "$processor.$function reads the aggregates of more than one context: $aggregates."
        }
        rejections.forEach {
            require(it.processor == processor) { "$it is not a handler of $processor." }
        }
        rejections.groupBy { it.commandType }.filterValues { it.size > 1 }.keys.forEach {
            throw IllegalArgumentException(
                "$processor has two @OnRejected handlers of the rejections of ${it?.name ?: "every command"}.",
            )
        }
        commits.forEach {
            require(it.processor == processor) { "$it is not a handler of $processor." }
        }
        commits.groupBy { it.commandType }.filterValues { it.size > 1 }.keys.forEach {
            throw IllegalArgumentException(
                "$processor has two @OnCommitted handlers of the receipts of ${it?.name ?: "every command"}.",
            )
        }
    }

    /**
     * The `@OnRejected` handler of the saga for the rejection of a command of [command] this handler derived
     * ([RejectionBinding.handlerOf]); null when the saga has none for it.
     */
    fun rejectionHandlerOf(command: Class<*>): RejectionBinding<*>? = RejectionBinding.handlerOf(rejections, command)

    /**
     * The `@OnCommitted` handler of the saga for the success receipt of a command of [command] this handler derived
     * ([CommittedBinding.handlerOf]); null when the saga has none for it, and the command asks for no receipt.
     */
    fun committedHandlerOf(command: Class<*>): CommittedBinding<*>? = CommittedBinding.handlerOf(commits, command)

    /** Whether this binding is a shared ordered saga subscription of multiple member handlers. */
    val isShared: Boolean get() = members.isNotEmpty()

    /** The event types this handler takes: all members' event types for a shared saga, else [eventType]. */
    val eventTypes: List<Class<*>>
        get() = if (members.isNotEmpty()) {
            members.map { it.eventType }
        } else {
            listOfNotNull(eventType)
        }

    /**
     * Whether [events], a stream's decoded events, hold none this handler takes: a handler of each event of an
     * [eventType] (or a shared saga of [members]) skips a stream without one.
     */
    fun skips(events: List<Any>): Boolean = when {
        members.isNotEmpty() -> events.none { event -> members.any { it.matches(event) } }
        eventType != null -> events.none { eventType.isInstance(it) }
        else -> false
    }

    /**
     * This handler reading [aggregates], `context.aggregate`: those of another context whose events it takes by type
     * without naming them, which the service's Manifest finds from the peer contracts.
     */
    @InternalWowApi
    fun reading(aggregates: List<String>): ProcessorBinding<S> = ProcessorBinding(
        processor, function, kind, stateType, startFrom, blocking, rejections, aggregates, nullableState, retry,
        commits, job, eventType, sends, context, members, upgrades, call,
    )

    /**
     * This handler reading the published records of [type], an event class of another context's api, at an earlier
     * revision than [revision], its contract's, through [upgrades], the upgrade from each revision the class carries
     * on itself (#7644): the compiler binds them for each event class a handler takes, and a binding written by hand
     * may too. A record below the chain's [PeerUpgrades.floor], or a class whose [revision] is not its contract's,
     * still fails the handling, as without it. A second call for [type] replaces the first.
     */
    fun upgrading(type: Class<*>, revision: Int, upgrades: Map<Int, EventUpgrade>): ProcessorBinding<S> =
        ProcessorBinding(
            processor, function, kind, stateType, startFrom, blocking, rejections, aggregates, nullableState, retry,
            commits, job, eventType, sends, context, members,
            this.upgrades + (type to PeerUpgrades(type, revision, upgrades)), call,
        )

    /** The subscription the handler is compiled into: `processor.function`. */
    val name: String = "$processor.$function"

    /** The context of the [aggregates] the handler names; null when it names none: its module's. */
    val sourceContext: String? get() = aggregates.firstOrNull()?.substringBefore('.')

    /** Whether the handler reads the published streams of a context other than [context], its module's. */
    fun isSourced(context: String): Boolean = sourceContext.let { it != null && it != context }

    /**
     * Where the subscription starts, in a partition it has no checkpoint in yet, when its module's context is
     * [context]: [startFrom] when the handler declares it; otherwise from the beginning for a projection, where the
     * service joins the stream for a reactor's or a saga's handler of another context's stream ([isSourced],
     * [StartFrom.JOIN]), from the end for a reactor or a saga of its own context's log.
     */
    fun startIn(context: String): StartFrom = startFrom ?: when {
        kind == FunctionKind.PROJECT -> StartFrom.BEGINNING
        isSourced(context) -> StartFrom.JOIN
        else -> StartFrom.END
    }

    /**
     * Calls the handler with [event], whose state is a [stateType], and the [context] of its kind ([contextOf]), in
     * the caller's coroutine: running a [blocking] one elsewhere is the runtime's. A saga's requests become the commands its
     * context's [Derivation] makes of them.
     */
    @Suppress("UNCHECKED_CAST") // The subscription reads only the aggregates whose state is a stateType.
    suspend fun invoke(event: StateEvent<*>, context: SubscriptionContext): List<Command<*>> {
        if (members.isNotEmpty()) {
            require(context is ExecutionSagaContext) {
                "$context derives no commands: a shared saga gets an ExecutionSagaContext."
            }
            return context.invokeShared(this, event)
        }
        val requests = call(event as StateEvent<S>, context)
        return if (kind == FunctionKind.SAGA) derivationOf(context).commandsOf(requests) else emptyList()
    }

    override fun toString(): String = "ProcessorBinding($name, $kind)"

    companion object {
        private val AGGREGATE = Regex("[^.\\s]+\\.[^.\\s]+")

        /**
         * A `@Projection`'s handler [function] of [processor], bound in [context] when the compiler knew it; of each
         * event of the [eventType] when it gives one ([eachEvent] calls the function per event).
         */
        @JvmStatic
        fun <S> project(
            processor: String,
            function: String,
            stateType: Class<S & Any>?,
            blocking: Boolean = false,
            startFrom: StartFrom? = null,
            aggregates: List<String> = emptyList(),
            nullableState: Boolean = stateType == null,
            retry: HandlerRetry? = null,
            context: String? = null,
            eventType: Class<*>? = null,
            handle: suspend (StateEvent<S>, SubscriptionContext) -> Unit,
        ): ProcessorBinding<S> =
            ProcessorBinding(
                processor,
                function,
                FunctionKind.PROJECT,
                stateType,
                startFrom,
                blocking,
                emptyList(),
                aggregates,
                nullableState,
                retry,
                emptyList(),
                context = context,
                eventType = eventType,
            ) { e, c ->
                handle(e, c)
                emptyList()
            }

        /**
         * A `@Reactor`'s handler [function] of [processor], bound in [context] when the compiler knew it; of each event
         * of the [eventType] when it gives one.
         */
        @JvmStatic
        fun <S> react(
            processor: String,
            function: String,
            stateType: Class<S & Any>?,
            blocking: Boolean = false,
            startFrom: StartFrom? = null,
            aggregates: List<String> = emptyList(),
            nullableState: Boolean = stateType == null,
            retry: HandlerRetry? = null,
            context: String? = null,
            eventType: Class<*>? = null,
            handle: suspend (StateEvent<S>, SubscriptionContext) -> Unit,
        ): ProcessorBinding<S> =
            ProcessorBinding(
                processor,
                function,
                FunctionKind.REACT,
                stateType,
                startFrom,
                blocking,
                emptyList(),
                aggregates,
                nullableState,
                retry,
                emptyList(),
                context = context,
                eventType = eventType,
            ) { e, c ->
                handle(e, c)
                emptyList()
            }

        /**
         * A `@Saga`'s handler [function] of [processor]: it returns the requests of the commands it derives ([requestsOf]); the saga's
         * `@OnRejected` handlers, the [rejections], take the rejections of those commands, and its `@OnCommitted`
         * handlers, the [commits], their success receipts. It derives only the commands of the classes [derives]
         * lists, schedules only those [schedules] lists and calls only those [calls] lists (`@Sends`). It is bound in
         * [context] when the compiler knew it, which names its executions and so every id it derives.
         */
        @JvmStatic
        fun <S> saga(
            processor: String,
            function: String,
            stateType: Class<S & Any>?,
            blocking: Boolean = false,
            startFrom: StartFrom? = null,
            rejections: List<RejectionBinding<*>> = emptyList(),
            aggregates: List<String> = emptyList(),
            nullableState: Boolean = stateType == null,
            retry: HandlerRetry? = null,
            commits: List<CommittedBinding<*>> = emptyList(),
            derives: List<Class<*>> = emptyList(),
            schedules: List<Class<*>> = emptyList(),
            calls: List<Class<*>> = emptyList(),
            context: String? = null,
            eventType: Class<*>? = null,
            handle: suspend (StateEvent<S>, SagaContext) -> List<CommandRequest<*>>,
        ): ProcessorBinding<S> =
            ProcessorBinding(
                processor,
                function,
                FunctionKind.SAGA,
                stateType,
                startFrom,
                blocking,
                rejections,
                aggregates,
                nullableState,
                retry,
                commits,
                sends = SagaSends(derives, schedules, calls),
                context = context,
                eventType = eventType,
            ) { e, c ->
                handle(e, c as SagaContext)
            }

        /**
         * A `@Saga`'s shared ordered subscription [subscription] of [processor], combining [members] (at least two)
         * into one subscription named `processor.subscription`. Each member handles its own event type in commit and
         * source order while keeping its own execution identity (`processor.member`).
         */
        @JvmStatic
        fun <S> sharedSaga(
            processor: String,
            subscription: String,
            stateType: Class<S & Any>?,
            members: List<SagaMemberBinding<S, *>>,
            startFrom: StartFrom? = null,
            rejections: List<RejectionBinding<*>> = emptyList(),
            aggregates: List<String> = emptyList(),
            nullableState: Boolean = stateType == null,
            retry: HandlerRetry? = null,
            commits: List<CommittedBinding<*>> = emptyList(),
            context: String? = null,
        ): ProcessorBinding<S> {
            require(members.size >= 2) {
                "$processor.$subscription is a shared saga subscription and requires at least two members, not ${members.size}."
            }
            members.forEach {
                require(it.processor == processor) { "$it is not a member of $processor." }
                require(it.function != subscription) {
                    "$processor.$subscription shares its name with member ${it.name}."
                }
            }
            members.groupBy { it.function }.filterValues { it.size > 1 }.keys.forEach {
                throw IllegalArgumentException("$processor.$subscription lists member $it more than once.")
            }
            val unionSends = SagaSends(
                derives = members.flatMap { it.sends.derives }.distinct(),
                schedules = members.flatMap { it.sends.schedules }.distinct(),
                calls = members.flatMap { it.sends.calls }.distinct(),
            )
            return ProcessorBinding(
                processor = processor,
                function = subscription,
                kind = FunctionKind.SAGA,
                stateType = stateType,
                startFrom = startFrom,
                blocking = members.any { it.blocking },
                rejections = rejections,
                aggregates = aggregates,
                nullableState = nullableState,
                retry = retry,
                commits = commits,
                sends = unionSends,
                context = context,
                members = members.toList(),
            ) { _, _ -> emptyList() }
        }

        /**
         * A `@Saga`'s `@OnSchedule` handler [function] of [processor], running [job]: a saga handler of
         * the context's job aggregate ([JobState]) that hands each `wow.schedule.JobTicked` of an instance of [job] to [handle] as
         * a [ScheduleTick], and returns the commands it derives. Its subscription reads [job]'s instances alone, by
         * their ids ([me.ahoo.wow.kernel.schedule.ScheduleJobModel.instanceIds]). [context] is the bounded context its
         * job runs in, as the compiler knew it. It sends what [derives], [schedules] and [calls] list, as a saga's
         * handler does.
         */
        @JvmStatic
        fun schedule(
            processor: String,
            function: String,
            job: ScheduleJob,
            blocking: Boolean = false,
            rejections: List<RejectionBinding<*>> = emptyList(),
            retry: HandlerRetry? = null,
            commits: List<CommittedBinding<*>> = emptyList(),
            context: String? = null,
            derives: List<Class<*>> = emptyList(),
            schedules: List<Class<*>> = emptyList(),
            calls: List<Class<*>> = emptyList(),
            handle: suspend (ScheduleTick, SagaContext) -> List<CommandRequest<*>>,
        ): ProcessorBinding<JobState> =
            ProcessorBinding(
                processor,
                function,
                FunctionKind.SAGA,
                JobState::class.java,
                null,
                blocking,
                rejections,
                emptyList(),
                false,
                retry,
                commits,
                job,
                sends = SagaSends(derives, schedules, calls),
                context = context,
            ) { event, subscription ->
                event.events.filterIsInstance<JobTicked>().flatMap { ticked ->
                    val tick = ScheduleTick(
                        tenantId = event.ref.tenantId,
                        job = job.name,
                        slot = ticked.slot,
                        due = ticked.due,
                        skipped = ticked.skipped,
                        partition = event.state.partition,
                        origin = tickOriginOf(event, ticked),
                        aggregateIds = aggregateIdsOf(event),
                    )
                    handle(tick, subscription as SagaContext)
                }
            }

        private fun tickOriginOf(event: StateEvent<JobState>, ticked: JobTicked): TickOrigin {
            val raw = event.headers[ScheduleJobs.TICK_ORIGIN]
            if (raw != null) {
                TickOrigin.entries.firstOrNull { it.name == raw }?.let { return it }
            }
            return if (ticked.timer.endsWith("@manual")) TickOrigin.MANUAL else TickOrigin.LIVE
        }

        /** The ids a manual run is scoped to; null for every other tick. */
        private fun aggregateIdsOf(event: StateEvent<JobState>): Set<String>? =
            event.headers[ScheduleJobs.AGGREGATE_IDS]?.let(ScheduleJobs::decodeAggregateIds)
    }
}

/**
 * Where a subscription without a checkpoint in a partition starts.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
 */
enum class StartFrom {
    /** From the first entry of the partition: a new projection, or a replay under a new name. */
    BEGINNING,

    /** After the entries already committed when the subscription first starts in the partition (its log head). */
    END,

    /**
     * From the first entry when the service joins the stream's topic with it, no other subscription of the service
     * having read it yet; otherwise [END], so a handler added later to a service that reads the stream does not act
     * on its history again: a reactor's or a saga's handler of another context's stream.
     */
    JOIN,
}
