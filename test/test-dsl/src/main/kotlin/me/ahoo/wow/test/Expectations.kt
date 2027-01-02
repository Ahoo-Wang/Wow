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

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleCancelled
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.ScheduleSet
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.RejectionCodes
import me.ahoo.wow.kernel.UndeclaredEventException
import kotlin.reflect.KClass

/**
 * The checks of a command's outcome, or of the exception its decide function threw ([expectError]). [version] is
 * the aggregate's version after the command and [stateAt] reads its committed state at a version: [expectState]
 * reads the state the aggregate is in after a command that committed nothing.
 *
 * The event checks ([expectEvents], [expectEventTypes], [expectEvent]) read the events the decision committed beside
 * its schedules: the system events `wow.schedule.ScheduleSet` and `wow.schedule.ScheduleCancelled` are checked by
 * [expectScheduled] and [expectScheduleCancelled].
 *
 * A rejection is a value, not an exception, so a scenario that does not look at it would pass whatever the command
 * did: a rejected command fails the scenario unless [expectRejected] checks it. A rejection with events commits them
 * as any decision does, so [expectRejected] composes with the event, version and state checks:
 *
 * ```kotlin
 * whenCommand(Unlock("0000")) {
 *     expectRejected("wrong-code")
 *     expectEventTypes(AttemptFailed::class)
 *     expectState { failures.assert().isEqualTo(1) }
 * }
 * ```
 *
 * A creation rejected with events fails the scenario, naming the command: its aggregate does not exist, so the events
 * could never be committed.
 *
 * What the decide function put for the caller ([me.ahoo.wow.api.decide.DecideScope.putResult]) is checked by
 * [expectResult], or read from [results].
 */
@WowTestDsl
class Expectations<S : Any> @InternalWowApi constructor(
    private val model: AggregateModel<S>,
    private val codec: EventCodec,
    private val result: Result<CommandOutcome>,
    private val version: Int,
    private val stateAt: (Int) -> S,
    private val forker: (String, AggregateModel<S>?, AggregateSpec<S>.() -> Unit) -> Unit,
    private val verifyEvent: (Any) -> Unit = {},
    /** How many times the kernel ran the command's decide function (1 normally; more after version conflicts). */
    val attempts: Int = 0,
    /** How many times the command's append hit a version conflict before settling. */
    val conflicts: Int = 0,
    /** How many attempts ran the kernel's `onAppendFailure` compensation path. */
    private val compensatedAttempts: Int = 0,
) {
    private var errorChecked = false
    private var outcomeChecked = false

    /**
     * The kernel's outcome of the command (`Committed`, `Unchanged`, `Rejected`, …), for Wow's own tests; a failure
     * when its decide function threw. A domain's scenario checks it through the `expect*` functions and [results].
     */
    @InternalWowApi
    val outcome: CommandOutcome
        get() = decidedOutcome.also { outcomeChecked = true }

    private val decidedOutcome: CommandOutcome
        get() = result.getOrElse { thrown ->
            // An event the function does not declare fails as a node answers it, naming the code and the line to add.
            val failure = if (thrown is UndeclaredEventException) {
                "the command failed with ${FrameworkCodes.COMMAND_UNDECLARED_EVENT}, as a node answers it: " +
                    thrown.message
            } else {
                "the command threw $thrown."
            }
            throw AssertionError("Expected an outcome but $failure", thrown)
        }

    /**
     * What the command's decide function put for the caller ([me.ahoo.wow.api.decide.DecideScope.putResult]), by key;
     * a failure when the command committed nothing, since only a committed command answers with results.
     */
    val results: Map<String, Any>
        get() = committed().results

    /**
     * The command committed and its decide function put [value] for the caller under [key], compared by its JSON value
     * as Wow writes command results (so write-only fields are excluded from both sides).
     */
    fun expectResult(key: String, value: Any) {
        val results = results
        val expected = runCatching { codec.resultValue(value) }.getOrElse { value }
        if (key !in results || results[key] != expected) {
            // Named as Wow's JSON writes them, as a node answers them: never a write-only value.
            val got = StructuralDiff.json(results[key])
            throw AssertionError(
                "Expected the result $key = ${StructuralDiff.json(value)} but got $got " +
                    "(results: ${StructuralDiff.json(results)}).",
            )
        }
    }

    /** What the command's decide function threw; null when it returned a decision. */
    val error: Throwable? get() = result.exceptionOrNull()

    /**
     * Runs [block] on a copy of the aggregate as this command left it, as [AggregateSpec.fork] does,
     * so that the scenarios after a command branch from its checks, as 9.x's `VerifiedStage.fork` did:
     *
     * ```kotlin
     * whenCommand(PlaceOrder(...)) {
     *     expectEventTypes(OrderPlaced::class)
     *     fork("paid") { whenCommand(PayOrder(...)) { expectEventTypes(OrderPaid::class) } }
     *     fork("cancelled") { whenCommand(CancelOrder(...)) { expectEventTypes(OrderCancelled::class) } }
     * }
     * ```
     *
     * A check that fails before it ends the block, so the forks after it do not run.
     */
    fun fork(name: String = "", block: AggregateSpec<S>.() -> Unit) {
        forker(name, null, block)
    }

    /**
     * Runs [block] on a copy of the aggregate as this command left it, as [fork] does, with [model] deciding from
     * there on: the same aggregate built with other services ([AggregateSpec.fork] of a model).
     */
    fun fork(name: String = "", model: AggregateModel<S>, block: AggregateSpec<S>.() -> Unit) {
        forker(name, model, block)
    }

    /** The command committed exactly [events], in order; a mismatch lists each difference by its path. */
    fun expectEvents(vararg events: Any) {
        val differences = StructuralDiff.of(events.toList(), decided())
        if (differences.isNotEmpty()) {
            throw AssertionError("The committed events differ:${StructuralDiff.lines(differences)}")
        }
        events.forEach(verifyEvent)
    }

    /** The command committed exactly [count] events, its schedules' system events aside. */
    fun expectEventCount(count: Int) {
        val committed = decided()
        if (committed.size != count) {
            val events = StructuralDiff.texts(committed)
            throw AssertionError("Expected $count events but got ${committed.size}: $events.")
        }
    }

    /** The command committed events of exactly these types, in order. */
    fun expectEventTypes(vararg types: KClass<*>) = expectEventTypes(*types.map { it.java }.toTypedArray())

    /** The command committed events of exactly these types, in order. */
    fun expectEventTypes(vararg types: Class<*>) {
        val committed = decided().map { it.javaClass }
        if (committed != types.toList()) {
            throw AssertionError(
                "Expected event types ${types.map { it.simpleName }} but got ${committed.map { it.simpleName }}.",
            )
        }
    }

    /** The command committed exactly one event, an [E], which [check] checks. */
    inline fun <reified E : Any> expectEvent(noinline check: E.() -> Unit = {}): E = expectEvent(E::class, check)

    /** The command committed exactly one event, of [type], which [check] checks. */
    fun <E : Any> expectEvent(type: KClass<E>, check: E.() -> Unit = {}): E {
        val committed = decided()
        val event = committed.singleOrNull()
            ?: throw AssertionError("Expected one ${type.simpleName} but got ${StructuralDiff.texts(committed)}.")
        if (!type.isInstance(event)) {
            throw AssertionError("Expected a ${type.simpleName} but got ${StructuralDiff.text(event)}.")
        }
        @Suppress("UNCHECKED_CAST")
        return (event as E).apply(check)
    }

    /**
     * The command committed exactly one event, an [E], which [check] checks with its envelope: the stream's aggregate,
     * version, command and request ids, request facts, operator and commit time beside the event itself ([EventEnvelope.body]).
     */
    inline fun <reified E : Any> expectEventEnvelope(
        noinline check: EventEnvelope<E>.() -> Unit = {}
    ): EventEnvelope<E> =
        expectEventEnvelope(E::class, check)

    /** The command committed exactly one event, of [type], which [check] checks with its envelope. */
    fun <E : Any> expectEventEnvelope(type: KClass<E>, check: EventEnvelope<E>.() -> Unit = {}): EventEnvelope<E> {
        val body = expectEvent(type)
        val stream = committed().stream
        return EventEnvelope(
            body,
            stream.ref,
            stream.version,
            stream.commandId,
            stream.requestId,
            stream.headers,
            stream.operator,
            stream.commitTime,
        ).apply(check)
    }

    /**
     * The aggregate is at [version] after the command: the committed stream's, or the version it was at when the command
     * appended nothing (changed nothing, or was rejected), as 9.x's `expectStateAggregate { version }` read it.
     */
    fun expectVersion(version: Int) {
        if (this.version != version) {
            throw AssertionError("Expected the aggregate at version $version but it is at ${this.version}.")
        }
    }

    /** The command committed the aggregate's deletion, as 9.x's `expectStateAggregate { deleted }` read it. */
    fun expectDeleted() {
        val outcome = decidedOutcome
        if (outcome !is CommandOutcome.Committed || !outcome.deleted) {
            throw AssertionError("Expected the command to delete the aggregate but it was ${describe(outcome)}.")
        }
    }

    /** The command was accepted and changed nothing. */
    fun expectUnchanged() {
        val outcome = decidedOutcome
        if (outcome !is CommandOutcome.Unchanged) {
            throw AssertionError("Expected no change but it was ${describe(outcome)}.")
        }
    }

    /** The decide function threw nothing and the command was neither rejected nor contended. */
    fun expectNoError() {
        error?.let { throw AssertionError("Expected no error but the command threw $it.", it) }
        val outcome = decidedOutcome
        if (rejectionOf(outcome) != null || outcome is CommandOutcome.Contended) {
            throw AssertionError("Expected no error but it was ${describe(outcome)}.")
        }
    }

    /**
     * At least one attempt of the command failed to append or wrote nothing (a version conflict, rejection, no-op, or
     * decide failure), so the kernel ran its [me.ahoo.wow.api.decide.DecideScope.onAppendFailure] compensations
     * ([times] times when given, at least once otherwise); [check] verifies the compensation's side effects.
     */
    fun expectCompensated(times: Int? = null, check: () -> Unit = {}) {
        require(times == null || times >= 1) { "Expected compensation count must be at least 1, not $times." }
        if (times == null) {
            if (compensatedAttempts < 1) {
                throw AssertionError(
                    "Expected at least one compensated attempt (onAppendFailure) but got 0 " +
                        "(attempts: $attempts, conflicts: $conflicts, outcome: ${describeResult()}).",
                )
            }
        } else if (compensatedAttempts != times) {
            throw AssertionError(
                "Expected $times compensated attempt(s) (onAppendFailure) but got $compensatedAttempts " +
                    "(attempts: $attempts, conflicts: $conflicts, outcome: ${describeResult()}).",
            )
        }
        check()
    }

    /**
     * Every attempt of the command hit a version conflict and exhausted the kernel's retry limit
     * ([CommandOutcome.Contended]), after [attempts] attempts when given.
     */
    fun expectContended(attempts: Int? = null) {
        require(attempts == null || attempts >= 1) { "Expected attempts must be at least 1, not $attempts." }
        val outcome = decidedOutcome
        outcomeChecked = true
        if (outcome !is CommandOutcome.Contended) {
            throw AssertionError("Expected contention but it was ${describe(outcome)}.")
        }
        if (attempts != null && outcome.attempts != attempts) {
            throw AssertionError("Expected contention after $attempts attempt(s) but it was ${outcome.attempts}.")
        }
    }

    /**
     * The command was rejected with [code]: a full code, or the local name of a code of the aggregate, as its decide
     * function writes it, which the kernel qualifies with the aggregate's type; [check] checks the
     * rejection, its message say. The events a rejection carried are checked as any committed ones.
     */
    fun expectRejected(code: String, check: Rejection.() -> Unit = {}) {
        val outcome = decidedOutcome
        outcomeChecked = true
        val rejection = rejectionOf(outcome)
            ?: throw AssertionError("Expected a rejection but it was ${describe(outcome)}.")
        val expected = RejectionCodes.qualify(code, model.type)
        if (rejection.code != expected) {
            throw AssertionError("Expected the rejection $expected but it was ${describe(outcome)}.")
        }
        rejection.check()
    }

    /**
     * The command's decide function threw a [T] (9.x's `expectError`), which [check] checks: nothing was written.
     * A rejection is not an error: [expectRejected] checks it.
     */
    inline fun <reified T : Throwable> expectError(noinline check: T.() -> Unit = {}): T = expectError(T::class, check)

    /** The command's decide function threw a [type], which [check] checks. */
    fun <T : Throwable> expectError(type: KClass<T>, check: T.() -> Unit = {}): T {
        errorChecked = true
        val thrown = error ?: throw AssertionError("Expected a ${type.simpleName} but it was ${describe(decidedOutcome)}.")
        if (!type.isInstance(thrown)) {
            throw AssertionError("Expected a ${type.simpleName} but the command threw $thrown.", thrown)
        }
        @Suppress("UNCHECKED_CAST")
        return (thrown as T).apply(check)
    }

    /**
     * The command scheduled [command] under [key], for [target] (the aggregate itself by default), due
     * as [rule] says when it is given: it committed `wow.schedule.ScheduleSet`. The command is compared as its target
     * reads it: a mismatch lists each difference by its path, a write-only one without its value.
     */
    @Suppress("ThrowsCount")
    fun expectScheduled(key: String, command: Any, rule: ScheduleRule? = null, target: AggregateRef? = null) {
        val stream = committed().stream
        val schedules = scheduleEvents()
        val set = schedules.filterIsInstance<ScheduleSet>().firstOrNull { it.key == key }
            ?: throw AssertionError("Expected a schedule $key but got ${StructuralDiff.texts(schedules)}.")
        val expectedTarget = target ?: stream.ref
        if (set.target != expectedTarget) {
            throw AssertionError("Expected $key for $expectedTarget but it is for ${set.target}.")
        }
        val expectedType = ClassPathCommandTypes.of().withModels { listOf(model) }
            .nameOf(expectedTarget.type, command.javaClass)
        if (set.commandType != expectedType) {
            val expected = expectedType ?: command.javaClass.name
            throw AssertionError("Expected $key to schedule $expected but it scheduled ${set.commandType}.")
        }
        val scheduled = codec.decodeTree(set.command, command.javaClass)
        // Compared as its target reads it, and named without its write-only values ([StructuralDiff.ofCommands]).
        val differences = StructuralDiff.ofCommands(command, scheduled, "command")
        if (differences.isNotEmpty()) {
            throw AssertionError("The schedule $key differs:${StructuralDiff.lines(differences)}")
        }
        if (rule != null && set.rule != rule) {
            throw AssertionError("Expected $key due as $rule but it is due as ${set.rule}.")
        }
    }

    /** The command cancelled the schedule [key]: it committed `wow.schedule.ScheduleCancelled`. */
    fun expectScheduleCancelled(key: String) {
        val schedules = scheduleEvents()
        if (ScheduleCancelled(key) !in schedules) {
            throw AssertionError("Expected the schedule $key cancelled but got ${StructuralDiff.texts(schedules)}.")
        }
    }

    /** The events the command committed beside its schedules. */
    private fun decided(): List<Any> =
        committed().stream.events.filter { it.name !in Schedules.EVENTS }.map { codec.decode(model, it) }

    /** The schedule events the command committed. */
    private fun scheduleEvents(): List<Any> =
        committed().stream.events.filter { it.name in Schedules.EVENTS }.map { codec.decode(model, it) }

    /** The committed stream leaves the aggregate in [scope]. */
    fun expectScope(scope: Scope) {
        val committed = committed().stream.scope
        if (committed != scope) {
            throw AssertionError("Expected scope $scope but got $committed.")
        }
    }

    /**
     * The aggregate's state after the command is [expected], field by field as Wow writes it to JSON: a mismatch lists
     * each difference by its path. As [expectState] of a check, after a command that committed nothing the state is
     * the one the aggregate is in.
     */
    fun expectState(expected: S) {
        var actual: S? = null
        expectState { actual = this }
        val differences = StructuralDiff.of(expected, actual)
        if (differences.isNotEmpty()) {
            throw AssertionError("The state differs:${StructuralDiff.lines(differences)}")
        }
    }

    /**
     * Checks the state after the committed events; after a command that committed nothing (it changed nothing, was
     * rejected, or its decide function threw), the state the aggregate is in.
     */
    fun expectState(check: S.() -> Unit) {
        currentState().check()
    }

    /**
     * The aggregate's access attributes (`@Access`) are exactly [expected] after the committed events, or, after a
     * command that committed nothing, in the state the aggregate is in: each declared attribute by name, a single one's
     * value or null, a multiple one's values in any order ([AggregateModel.accessOf]).
     */
    fun expectAccess(expected: Map<String, Any?>) {
        val actual = model.accessOf(currentState())
        val normalized = expected.mapValues { (_, value) -> if (value is Collection<*>) value.toSet() else value }
        if (normalized != actual) {
            throw AssertionError("The access attributes differ: expected $normalized, but were $actual.")
        }
    }

    /** The state after the committed events, or the one the aggregate is in after a command that committed nothing. */
    private fun currentState(): S {
        val committed = result.getOrNull() as? CommandOutcome.Committed

        @Suppress("UNCHECKED_CAST")
        return if (committed != null) committed.state as S else stateAt(version)
    }

    /**
     * Fails, before any check, a creation rejected with events ([CommandOutcome.Rejected.droppedEvents]): its aggregate
     * does not exist, so they were dropped and could never be committed, whatever the scenario expects.
     */
    internal fun refuseDroppedEvents() {
        val rejected = result.getOrNull() as? CommandOutcome.Rejected ?: return
        if (rejected.droppedEvents > 0) {
            throw AssertionError(
                "The creation was ${describe(rejected)}: its aggregate does not exist, so they can never be " +
                    "committed. Reject a creation without events.",
            )
        }
    }

    /**
     * Fails with what the decide function threw when no [expectError] checked it, and on a rejection that neither
     * [expectRejected] checked nor Wow's own test read from [outcome].
     */
    internal fun verify() {
        val thrown = error
        if (thrown != null && !errorChecked) {
            throw thrown
        }
        val outcome = result.getOrNull() ?: return
        if (outcomeChecked) return
        val hint = when {
            rejectionOf(outcome) != null -> "expectRejected checks a rejection."
            outcome is CommandOutcome.Contended -> "expectContended checks contention."
            else -> return
        }
        throw AssertionError("The command was ${describe(outcome)}, which the scenario does not check: $hint")
    }

    private fun describeResult(): String = result.fold(
        onSuccess = { describe(it) },
        onFailure = { "threw $it" },
    )

    private fun describe(outcome: CommandOutcome): String = describe(outcome, model, codec)

    /** The rejection of [outcome]: one that committed nothing, or one whose events were committed with it. */
    private fun rejectionOf(outcome: CommandOutcome): Rejection? = when (outcome) {
        is CommandOutcome.Rejected -> outcome.rejection
        is CommandOutcome.Committed -> outcome.rejection
        else -> null
    }

    private fun committed(): CommandOutcome.Committed {
        val outcome = decidedOutcome
        return outcome as? CommandOutcome.Committed
            ?: throw AssertionError("Expected committed events but it was ${describe(outcome)}.")
    }
}
