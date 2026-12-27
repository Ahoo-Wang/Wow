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

package me.ahoo.wow.api.subscribe

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.id.Ids
import me.ahoo.wow.api.naming.Escapes
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.read.SubscriptionQueries
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleTick
import me.ahoo.wow.api.schedule.SetSchedule

/**
 * One execution of a subscription's handler for one commit: the subscription, by its bounded [context] and its
 * [subscription] name there (`processor.function`, unique within the context alone), the aggregate [ref] and the
 * committed [version]. It is deterministic: handling the same commit again, after a retry, a replay or a lease
 * handover, gives the same id. It is per stream: the idempotency key of an outside call is
 * [SubscriptionContext.invocationKey], which tells apart the calls of a handler for each event.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@Poko
class ExecutionId @InternalWowApi constructor(
    val context: String,
    val subscription: String,
    val ref: AggregateRef,
    val version: Int,
) {
    init {
        require(context.isNotBlank() && context.none { it in CONTEXT_RESERVED }) {
            "An execution names its context, which holds no '.', ':' or '%': $context"
        }
        require(subscription.isNotBlank()) { "An execution names its subscription." }
        require(version >= 1) { "A committed version starts at 1." }
    }

    /**
     * `context.subscription:ref@version`, such as `example.cart-projection.onEvent:example.cart/tenant/c-1@3`: the
     * context, which holds no `.`, `:` or `%`, the subscription with its `%` and `:` percent-escaped and the ref as its
     * own text writes it ([Escapes]), so no two executions share a text, even of two contexts' subscriptions of one
     * name.
     */
    override fun toString(): String = "$context.${Escapes.escaped(subscription, "%:")}:$ref@$version"

    /** This ExecutionId with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        context: String = this.context,
        subscription: String = this.subscription,
        ref: AggregateRef = this.ref,
        version: Int = this.version,
    ): ExecutionId = ExecutionId(context, subscription, ref, version)

    companion object {
        /** What a context never holds, so the text's first `.` ends it: a bounded context's name holds none of them. */
        private const val CONTEXT_RESERVED = ".:%"

        /** An ExecutionId of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(context: String, subscription: String, ref: AggregateRef, version: Int): ExecutionId =
            ExecutionId(context, subscription, ref, version)
    }
}

/**
 * What every subscription handler can ask of the runtime besides the [StateEvent] it handles: the context of a
 * [me.ahoo.wow.api.annotation.Projection]'s or a [me.ahoo.wow.api.annotation.Reactor]'s handler, and what every other
 * context adds to.
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface SubscriptionContext {
    /**
     * This execution: stable across every time the same commit is handled by the same subscription. It is per stream:
     * a handler called once per event of a type gets the same one for each of the stream's events, so
     * an outside call takes [invocationKey] as its idempotency key instead.
     */
    val executionId: ExecutionId

    /**
     * The idempotency key of this call of the handler, the one key an outside call takes: [executionId] for a handler
     * of the whole stream, `executionId:position` for a handler of one event of the stream, where `position` is the
     * event's 0-based position in the stored commit (counting retired events skipped when decoding, equal to
     * [StateTypedEvent.eventIndex] when none were retired). Stable across every time the same commit is handled again,
     * so a payment gateway, say, takes the same call once.
     */
    val invocationKey: String
        get() = executionId.toString()

    /**
     * The read side of the node: the snapshots, events and datasets of the tenant of the commit this
     * execution handles, the whole tenant; another tenant's only through [SubscriptionQueries.trusted]. Reads are not
     * part of the execution's determinism: handling the commit again reads the read side as it is then.
     *
     * @throws UnsupportedOperationException when the node gives its handlers no queries.
     */
    val queries: SubscriptionQueries
}

/**
 * The context of every handler of a [me.ahoo.wow.api.annotation.Saga]: its `@OnEvent` handlers, its `@OnRejected` and
 * `@OnCommitted` handlers of the receipts of the commands it derives ([CommandReceipt]), and its `@OnSchedule` jobs'
 * handlers. A handler returns the commands it derives as [CommandRequest]s, one, several (an `Iterable`, a `Sequence`,
 * a `Flow`) or none, and the subscription sends each, deterministic, so handling the same commit, receipt or tick
 * again derives the same requests, which their targets decide once:
 *
 * - its target is the request's: [CommandRequest.type], else the aggregate type the local Manifest and the peer
 *   contracts on the class path (each api jar's `META-INF/wow/contract.json`) assign the command's class; its tenant
 *   the tenant of [CommandRequest.targetScope], else this execution's (the commit's, the receipt's or the job
 *   instance's); its id
 *   [CommandRequest.aggregateId], else none: a creation whose id the target's admission gives, the id of the aggregate the
 *   request already created when it is handled again, so the target keeps the first one;
 * - its id and request id are name-based on [executionId] (and, for a receipt, the receipt's command), the target, the
 *   command's stable wire name (its first `@Alias` when declared, else its current name, or its system name) and, when
 *   the request gives a [CommandRequest.requestId], that business key: the order the handler builds them in, and
 *   renaming or moving the command class with `@Alias` or `@Name`, do not change it. A request without one is the only
 *   one of its command type to its target in this execution: a handler that sends several commands of one type to one
 *   target gives each a business key (the item it reserves), or the handler fails unrecoverable. A key tells apart the
 *   commands of one call of a handler of each event, of one handling otherwise: each call's commands also carry the
 *   event's 0-based position in the stored commit (counting any earlier retired events). A business key handled again
 *   with another body is the same request: its target answers it with the first one's commit;
 * - its scope is the scope of [CommandRequest.targetScope], else the commit's (the receipt's command's): a target that
 *   names only a tenant, as `to(ref)` does, keeps the commit's, so an aggregate it creates
 *   belongs to the owner the chain acts for; its operator is the commit's, and its causation links it to the commit
 *   (the receipt's command) and to the root of the chain; its [CommandRequest.expectedVersion] is kept;
 * - a request with a [CommandRequest.wait] or a [CommandRequest.timeout] fails the handler unrecoverable, so the
 *   aggregate parks at once: the subscription sends derived commands and waits for none.
 *
 * Derived commands are trusted: the target's scope guard does not check one it changes, so a wrong target is not
 * refused; test the targets in a saga spec. A command class no contract assigns, or several aggregates decide, fails
 * the handler with an [IllegalArgumentException] naming them: give the request its [CommandRequest.type].
 *
 * The handler of a receipt finds the aggregate whose commit derived the command in [CommandReceipt.source], and a
 * job's handler its tick in the [ScheduleTick] it takes.
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface SagaContext : SubscriptionContext {
    /**
     * The ids this execution takes: the node's generators, each aggregate type's the one the host
     * configures for it (`wow.aggregates.<ctx.agg>.id-generator`), sequential ids counted across a specification in
     * the test DSL.
     *
     * Handling the commit again (a retry, a replay) takes new ones from [Ids.next]. A derived command's request id
     * comes from its target, the target's id included, so a command whose target is named by an id drawn via
     * [Ids.next] would be another request each time, to another aggregate. The handling refuses it: a command it
     * returns, schedules, cancels or calls whose target's id was drawn via [Ids.next] in the same handling fails the
     * handler unrecoverable, as a [me.ahoo.wow.api.decide.Misuse.Argument] that says what to do instead. Name the
     * target by an id computed from what is handled (the source aggregate's id, a business key of the event, or
     * [Ids.deterministic]), or derive the creation without an id (its request id is the same every time, and the
     * target's admission gives it the aggregate its first attempt created) and send the commands that follow it from
     * the `@OnCommitted` handler of its receipt, which names the aggregate it created. An id drawn here into a
     * command's body is not refused: the command is the same request, and its target answers it with the first commit.
     */
    val ids: Ids

    /**
     * Schedules [request]'s command on its target under [key] as [rule] says: the execution derives the system
     * command `wow.schedule.SetSchedule` to that target with the commands the handler returns, after them, keyed as a
     * returned request is, so handling the commit again derives the same request. The handler declares the class of
     * the command in its `@Sends(schedules)`. The target must exist: otherwise
     * it rejects the command, which the saga's `@OnRejected` handler for [SetSchedule] gets.
     * [key] names the schedule among the target's: setting it again replaces it, and [cancelSchedule] cancels it. An
     * `after` rule counts from the commit that sets it on the target.
     *
     * A cron rule whose expression or time zone cannot be read, or that names no time that ever comes, is the
     * handler's mistake: its handling fails for good and parks. A rule from input is checked by the domain before it
     * is scheduled.
     *
     * The shorthand takes the command itself, its id and a block of the request's other fields
     * (`context.schedule(key, rule, CancelOrder(reason), orderId)`, `import me.ahoo.wow.api.subscribe.schedule`).
     */
    fun schedule(key: String, rule: ScheduleRule, request: CommandRequest<*>)

    /**
     * Cancels the schedule [key] of [target]: the execution derives the system command `wow.schedule.CancelSchedule` to it,
     * after the commands the handler returns; see [schedule].
     */
    fun cancelSchedule(key: String, target: AggregateRef)

    /**
     * Sends [request], to an aggregate of another bounded context, through that context's HTTP command gateway and
     * returns its result once it is committed there: the aggregate it acted on (the id the target
     * gave a creation without one), its version, `duplicate` when the target had already committed the
     * request. It becomes a command as a returned request does: its deterministic request id
     * makes every retry and replay of this execution the same request, which the target decides once and answers with
     * the same aggregate; its operator, scope and causation are the root command's, which the client asserts on the
     * target's internal port, naming its service, a port only the platform's own services reach.
     * A wait that follows the saga goes on with it: the target signals the next hops as for a derived command.
     *
     * The default is to derive the command (return it), which its context's command topic delivers. Call only
     * where the target being online is a precondition and the saga needs the result now; the target's address is the
     * host's configuration (`wow.peers.<context>.url`). The handler declares the class of the command in its
     * `@Sends(calls)`, which puts it in the Manifest; a command of a class it does not declare fails the handling,
     * which no retry changes, as every send it does not declare does ([me.ahoo.wow.api.annotation.Sends]).
     *
     * The shorthand takes the command itself, its id and a block of the request's other fields
     * (`context.call(SubmitOrder(items))`, `import me.ahoo.wow.api.subscribe.call`).
     *
     * @throws CommandRejectedException when the target refuses it, a business outcome that is not retried.
     * @throws WowProblemException when it reaches no result or fails there: the handler fails, is retried within its
     * subscription's budget, then parks its aggregate.
     */
    suspend fun call(request: CommandRequest<*>): CommandResult

    /**
     * Tells a manual run scoped to aggregate ids (`POST /wow/ops/schedules/run-job` with `aggregateIds`) that this
     * `@OnSchedule` handler has already applied [ScheduleTick.aggregateIds] to its source queries. The run then keeps
     * the commands the handler (and its in-process `@OnCommitted` / `@OnRejected` hooks) derives for other aggregates
     * (a creation without an id, a child aggregate of a deterministic id, a command to another context) instead of
     * dropping each whose target is not one of the ids.
     *
     * - The filter by tenant (`tenantId`) stays enforced on every command returned or scheduled by the handler and by
     *   its in-process `@OnCommitted` / `@OnRejected` hooks, whether the handler calls this or not. Cross-context
     *   commands are filtered by the tenant they name: a peer aggregate configured with a fixed tenant still resolves
     *   to that fixed tenant on the peer, and asynchronous receipts from cross-context sends run later on the receipts
     *   subscription outside the manual run's scope.
     * - A handler that does not call it keeps the default filter by target id on its returned, scheduled, and
     *   in-process receipt-hook commands. Call it only when the source queries are narrowed to the ids.
     * - Synchronous [call] invocations are not filtered by the run: narrow them by [ScheduleTick.aggregateIds] when it
     *   is not null. [ScheduleTick.tenantId] is the run's tenant only for a `TENANT` job or a manual run that names a
     *   `tenantId`, and otherwise the default tenant: a `SYSTEM` or `SHARDED` job that narrows by it skips the others.
     * - On a live or a replayed tick, in a run without `aggregateIds` and in any other handler of a saga, it does
     *   nothing.
     */
    fun aggregateIdsHandled() {}
}
