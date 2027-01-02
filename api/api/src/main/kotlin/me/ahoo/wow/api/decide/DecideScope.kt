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

package me.ahoo.wow.api.decide

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.id.Ids
import me.ahoo.wow.api.schedule.ScheduleContext
import me.ahoo.wow.api.schedule.ScheduleRule

/**
 * What a decide function (or an after hook) can ask of the kernel besides returning its decision.
 *
 * A decide function may act on other systems, such as reserving a unique key. [onAppendFailure] undoes such an act
 * when the command's events are surely not appended: the decision rejects, the version conflicts and the command is
 * decided again, or deciding fails. It does not run when whether the append committed is unknown, and it cannot run
 * if the process dies; an act that must not leak then needs its own expiry. Reserved keys ([reserve], [release]) are
 * unique within the aggregate's type and tenant unless reserved with [ReservationTenancy.SYSTEM].
 *
 * A decide function may also schedule a command for later: [schedule] and [cancelSchedule] add
 * the system events `wow.schedule.ScheduleSet` and `wow.schedule.ScheduleCancelled` to the events the command commits, atomically with
 * them, and the runtime sends the command each time it is due. A decision that only schedules commits those events.
 *
 * Parallel child coroutines launched inside a suspending decision may call members of [DecideScope] concurrently; all
 * reservations of an attempt share one hold. Once the decision has ended, [reserve], [release], [schedule], and
 * [cancelSchedule] fail with [Misuse.State]; once the attempt has settled (its hooks have finished draining or its
 * outcome closed without running hooks), [onAppendFailure], [afterAppend], and [putResult] fail with [Misuse.State].
 *
 * Wow implements it and an application calls it: implementing it needs an opt-in to [InternalWowApi], which an
 * application does not give, so members may be added in a minor release.
 */
@SubclassOptInRequired(InternalWowApi::class)
interface DecideScope {
    /** The command being decided, with what admission learned about its request. */
    val command: Command<*>

    /**
     * The time of this decision, epoch milliseconds, from the node's clock: normally the commit time its events are
     * recorded at, which a sourcing function reads back as `EventStream.commitTime`. A decision computes a deadline or
     * an expiry from it, not from the system clock, so a test sets it: the test DSL's time starts at its `start` and
     * moves with `advanceTime`. A decision decided again, after a version conflict, reads the clock anew.
     *
     * A creation command that declares when what it records occurred (`@OccurredAt`) is decided, and committed, at
     * that time instead. When an operational `run-job` or `fire-timer` trigger passes an explicit `now`, [now] reads
     * that simulated instant while the stream still commits at the node's clock (or `@OccurredAt`), so domain state
     * that needs the decision time should carry it on the event.
     */
    val now: Long

    /**
     * The ids this decision takes: the node's global and aggregate id generators, fixed ids in the
     * test DSL. A decision decided again, after a version conflict, takes new ones.
     */
    val ids: Ids

    /**
     * Adds [value] under [key] to what the caller is answered once the events are appended. [value] is captured at the
     * call as an immutable JSON value so later caller mutation cannot alter the recorded result; readers (including
     * in-process callers) observe JSON types rather than the original object, and a value that cannot be serialized or
     * serializes to JSON `null` fails the call. Fails with [Misuse.State] once the attempt has settled.
     */
    fun putResult(key: String, value: Any)

    /**
     * Refuses the command with the rejection [code] and [message], as returning
     * `Decision.reject(code, message)` does: it throws a [RejectedException], which the kernel answers as that
     * rejection. [message] is shown to the caller. The same as the top-level `reject(code, message)`, which a decide
     * function without a scope calls.
     */
    fun reject(code: String, message: String): Nothing = me.ahoo.wow.api.decide.reject(code, message)

    /**
     * Refuses the command with the rejection [code], [message] and structured [extensions], appending [events] with
     * it; see the top-level `reject`.
     */
    fun reject(
        code: String,
        message: String,
        events: List<Any> = emptyList(),
        extensions: Map<String, Any?> = emptyMap(),
    ): Nothing = me.ahoo.wow.api.decide.reject(code, message, events, extensions)

    /**
     * Registers [compensation] to run when this attempt's events are surely not appended, latest first: one that a
     * running compensation registers runs next; one registered from [afterAppend] does not run. Each compensation is
     * tried once; a failure is counted, and a non-fatal one either joins the failure the compensation undoes or is
     * logged (naming the command id, command type, aggregate and reason) without stopping the remaining compensations.
     * Fails with [Misuse.State] once the attempt has settled.
     *
     * An act it undoes is keyed on this attempt alone: a Wow call sent with `requestId = attemptKey()`, a third-party
     * call with [attemptKey] as its idempotency key. A call keyed on the command, as a Wow client keys a call it sends
     * from a decide function by default, is the same request in the next attempt and in a caller's retry, and its
     * target would answer that one with the commit this compensation undid.
     */
    fun onAppendFailure(compensation: suspend () -> Unit)

    /**
     * A key of this attempt alone, which no other call, attempt or execution takes, new at every invocation: the key
     * of an act this attempt undoes in [onAppendFailure], a Wow call's `requestId` or a third party's idempotency key,
     * which the next attempt makes again under a key of its own.
     *
     * An act that stands takes none: it is keyed on the command (a Wow client keys a call so by default), so a
     * decision decided again sends it as the same request, which its target answers as a repeat rather than running it
     * twice; a call that stands must then be the same call in every attempt. An undone act whose attempt is lost before
     * its compensation runs (the node stops, or the append's outcome is unknown) is made again by the retry under
     * another key, and the first one stays made: such an act needs a clean-up of its own besides, an expiry in the
     * system it reaches or a reconciliation.
     */
    fun attemptKey(): String

    /**
     * Registers [action] to run once this attempt's events are appended, in the order registered: one that a running
     * action registers runs after those already registered; one registered from [onAppendFailure] does not run. Each
     * action is tried once; a failure is counted, and a non-fatal one is logged (naming the command id, command type
     * and aggregate), not raised. Fails with [Misuse.State] once the attempt has settled (or during append when the
     * decision registered no after-append action).
     */
    fun afterAppend(action: suspend () -> Unit)

    /**
     * Reserves [key] in [namespace] for this command's aggregate, such as a unique user name; false
     * when another aggregate holds it. The key is unique among the aggregates of this aggregate's type, as [tenancy]
     * says: within its tenant by default ([ReservationTenancy.TENANT]), where another tenant may hold the same key, or
     * across the type's tenants ([ReservationTenancy.SYSTEM]). An aggregate of another type may hold the same key
     * (a type's reservations live with its log). A key unique across types, such as an e-mail address
     * that users and organizations share, is modelled as an aggregate of its own that holds the keys, which the other
     * aggregates claim through it.
     *
     * This attempt holds the key, with an expiry, until its events are appended: they name the hold, so the key is the
     * aggregate's from then on, whatever expires, and the built-in `wow.reservation` subscription confirms it. When
     * they are surely not appended this attempt gives its hold up, without touching another attempt's of the same
     * aggregate, and if the process dies first the hold expires. A key the aggregate already holds stays held, whether
     * this attempt commits or not. A rename reserves the new key and [release]s the old one in one decision; when the
     * two are one key, the aggregate keeps it.
     *
     * [key] itself is stored nowhere: the log and the reservations hold a digest of it alone, as it is often an e-mail
     * address or a user name and the log is never erased. A key that is empty, or no well-formed text (half of a
     * surrogate pair), fails the command. Calling [reserve] after the decision has ended (during append, on an unknown
     * or fatal append, or from [afterAppend] / [onAppendFailure]) fails with [Misuse.State].
     */
    suspend fun reserve(
        namespace: String,
        key: String,
        tenancy: ReservationTenancy = ReservationTenancy.TENANT,
    ): Boolean

    /**
     * Releases [key] in [namespace], which this command's aggregate holds as [tenancy] reserved it, once the events
     * are appended: another aggregate may then reserve it. The release commits with the events: it is recorded with
     * them and applied again after a crash; nothing is released when they are not appended, or by a decision that
     * appends no event. A key the aggregate does not hold stays as it is.
     *
     * A key this decision [reserve]s as well is not released: one the aggregate held before the decision stays held,
     * whichever of the two is called first. One this decision itself reserved first, and releases after, is given up,
     * as if it had never been reserved.
     *
     * Deleting an aggregate releases none of its keys, so a restored aggregate still holds them: its delete command
     * releases the keys it should give up. Calling [release] after the decision has ended (during append, on an unknown
     * or fatal append, or from [afterAppend] / [onAppendFailure]) fails with [Misuse.State].
     */
    fun release(namespace: String, key: String, tenancy: ReservationTenancy = ReservationTenancy.TENANT)

    /**
     * Schedules [command] to be sent to [target], this aggregate by default, as [rule] says: at an
     * instant, after a delay counted from this commit, or by a cron expression. [key] names the schedule within this
     * aggregate: scheduling a key again replaces it (a reschedule, or a new rule), and [cancelSchedule] cancels it.
     * Within one decision the last call for a key wins.
     *
     * The schedule commits with this command's events (as the system event `wow.schedule.ScheduleSet`), or not at all. Each
     * time it is due the command is sent at least once, not before its time, possibly a little later (after a handover
     * or a backlog), and decided once: its request id is derived, and is the same for every send of one occurrence
     * (which one, the target reads from [Command.schedule], a [ScheduleContext]). The target decides it on its state
     * then; a rejection is a normal guard, not a failure. Its scope is this commit's, its causation this commit. A
     * target of another context needs its context's Manifest.
     *
     * [target] names its tenant too: a ref of another tenant's aggregate schedules the command into that tenant, as a
     * saga's request names its `targetTenant`, but for a type of a fixed tenant, which refuses another. Which tenants a
     * schedule may reach is the domain's to decide: build [target] from what the aggregate holds, or check one that
     * comes from the command before it is scheduled.
     *
     * A cron rule whose expression or time zone cannot be read, or that names no time that ever comes (`0 0 0 30 2 *`),
     * is the code's mistake: the command fails and commits nothing. A rule from input is checked by the domain
     * before it is scheduled, so that its decide function rejects it with a rejection of its own. Calling [schedule]
     * after the decision has ended (during append, on an unknown or fatal append, or from [afterAppend] /
     * [onAppendFailure]) fails with [Misuse.State].
     */
    fun schedule(key: String, rule: ScheduleRule, command: Any, target: AggregateRef)

    /** Schedules [command] for this aggregate under [key] as [rule] says; see [schedule] of a target. */
    fun schedule(key: String, rule: ScheduleRule, command: Any) = schedule(key, rule, command, this.command.ref)

    /**
     * Cancels the schedule this aggregate keeps under [key], scheduled by an earlier command or this one (the system
     * event `wow.schedule.ScheduleCancelled`); nothing when there is none. A command already sent is not recalled: its target's state guards it.
     * Calling [cancelSchedule] after the decision has ended (during append, on an unknown or fatal append, or from
     * [afterAppend] / [onAppendFailure]) fails with [Misuse.State].
     */
    fun cancelSchedule(key: String)
}
