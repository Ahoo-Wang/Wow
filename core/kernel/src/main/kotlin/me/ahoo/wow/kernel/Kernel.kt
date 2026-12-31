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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.firstOrNull
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.DecideScope
import me.ahoo.wow.api.id.Ids
import me.ahoo.wow.api.lifecycle.RestoreAggregate
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.call.DecidingCommand
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.ExecutionLease
import me.ahoo.wow.spi.log.SnapshotTailReader
import me.ahoo.wow.spi.log.Transport
import me.ahoo.wow.spi.observation.Observation
import me.ahoo.wow.spi.observation.ObservedOutcome
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.observation.SnapshotRejected
import me.ahoo.wow.spi.observation.observe
import me.ahoo.wow.spi.reservation.ReservationStore
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import me.ahoo.wow.spi.snapshot.SnapshotStore
import me.ahoo.wow.spi.wait.WaitContext
import tools.jackson.databind.node.ObjectNode
import java.time.Instant
import kotlin.coroutines.CoroutineContext

/**
 * The write kernel: turns one admitted command into at most one committed event stream
 * (documentation/designs/02-write-path.md §1).
 *
 * 1. **Deduplicate before deciding**: a request id already committed in the tenant is never decided again; a
 *    command of another type reusing it is rejected. Commands are told apart by their model name only, not by a hash
 *    of their body: a same-type command reusing a request id is taken for a retry, by the caller's contract.
 *    A duplicate is answered only within the scope that sent it (see [duplicate]). Each loaded aggregate carries the
 *    [KernelOptions.recentRequests] it committed last, derived from the log: a request they hold is answered from
 *    its stream, and on a miss most commands skip looking the request id up; see [RequestCheck] for when they still
 *    do. The append's request key stays the backstop of "committed at most once". [KernelOptions.recentRequests] 0 looks every
 *    request id up before deciding.
 * 2. **Load** the committed state, **decide** (the command's function, then its after hooks), **evolve** a
 *    fresh state with the events, **append** once.
 * 3. A version conflict decides again on the newer state, up to [KernelOptions.maxAttempts]; an unknown append outcome
 *    is settled by reading the version slot, and so is one the log threw from: a throw does not say what was written.
 * 4. A rejection or an unchanged outcome decided on a cached state stands only once one read of the log, from the next
 *    version on, finds nothing. If it finds the next version, the state is reloaded and the command decided again (not
 *    counted as an attempt); if it finds a later one, the command fails, its aggregate's history being incomplete.
 *    Another node of the service may have appended, and only an append meets the version-unique key.
 *
 * An attempt whose events are surely not appended (rejected, conflicting, failing before its append, or one the log
 * said it did not append) runs the compensations its decide functions registered ([DecideScope.onAppendFailure]); a
 * committed one runs their after-append actions. Once an append commits, the rest of the attempt does not observe
 * cancellation: a caller giving up must not tear what is already a fact.
 *
 * [KernelOptions.verifyDecidePurity] fails a command whose decide function or after hook changed the state
 * ([Preparation]).
 *
 * [states] keeps states between commands; see [StateCache] for when a state is kept or dropped, and [StateSourcing]
 * for where a state comes from on a miss.
 *
 * [reservations] backs [DecideScope.reserve] and [DecideScope.release]; a hold of a key is live for
 * [KernelOptions.reservationTtl]. Each attempt reserves by a hold of its own, so one surely not appended abandons only
 * that. The keys an attempt reserved by it, held already or not, and those it released are part of the stream it
 * appends ([EventStreamRecord.keyChanges]), from which the `reservation` subscription alone confirms the keys, and
 * releases them when the after-append actions never ran; one it reserved, then released again is in neither, its
 * hold abandoned. A rejection that commits events gives its keys up as one that writes nothing does: it names none.
 *
 * Every stream carries the aggregate's scope after it: the creating command's scope, carried forward by every
 * later command and changed only by the lifecycle commands transferring the owner or the space (see [Preparation.metadataAfter]).
 * The kernel keeps the deleted mark beside the state too, evolved by the lifecycle events: a deleted
 * aggregate refuses every command but [RestoreAggregate] ([FrameworkCodes.AGGREGATE_DELETED]).
 *
 * The aggregate's scope also guards it, by the default rule ([me.ahoo.wow.api.access.ScopeAccess]) on the command's
 * scope ([admissible]): an existing aggregate whose owner or space is another than the one the command's scope names
 * is out of the caller's reach, and is answered as one that does not exist ([FrameworkCodes.AGGREGATE_NOT_FOUND]), or
 * [FrameworkCodes.AGGREGATE_FORBIDDEN] for a command that may create it. An absent space is not checked; an ownerless
 * command reaches an owned aggregate only when [reachesWholeTenant] holds (tenant-level, service, or cross-scope).
 * Creating an aggregate gives it the creating command's scope, checked again on the aggregate it creates ([creatable]).
 * An aggregate that belongs to its tenant ([AggregateModel.ownership]) neither records nor checks an owner: only the
 * space of a command counts. An aggregate whose id is its owner's ([AggregateModel.idSource]) records its id as its
 * owner, whoever creates it, so a caller of another owner neither creates nor changes it.
 * A transfer of the owner or the space is guarded like any other command before deciding: its scope is the caller's,
 * so the current owner (or a member of the current space) transfers, and the new owner or space is in its body. It
 * is not checked after: it gives the aggregate away on purpose.
 *
 * A derived command ([isDerived]: a saga's, an `@OnRejected` compensation, a timer's, one another context sent
 * through its command topic) is not guarded: the server's own code made it, there is no caller to
 * check, and what it may do to whom is the domain's to decide, such as A's transfer crediting B's account. The root
 * command was authorized when it was admitted. The scope it inherits from the root only gives an aggregate it creates
 * its ownership and is recorded for the audit; a retry of one is answered whatever the aggregate's scope.
 *
 * A decide function's schedules ([DecideScope.schedule], [DecideScope.cancelSchedule]) are the
 * system events `wow.schedule.ScheduleSet` and `wow.schedule.ScheduleCancelled` after its events in the stream it commits, the last
 * change of each key: they commit with its events, or not at all, and a decision that only schedules commits them
 * alone (on an aggregate that exists). The command a schedule sends is stored by its type name and JSON
 * ([AttemptScopes]). Every aggregate also decides the
 * system commands `wow.schedule.SetSchedule` and `wow.schedule.CancelSchedule` a saga derives ([KernelLifecycle]); the kernel keeps
 * the rules of the schedules an aggregate holds beside its state ([CachedState.schedules]).
 *
 * A command a schedule sent ([Command.schedule]) is not decided before the time its slot was due by this kernel's
 * [clock]: a node whose clock is behind the firing node's waits until then, so a schedule never fires
 * early. It waits at most [KernelOptions.maxEarlyWait], holding the aggregate's queue meanwhile: a command due later than that fails
 * at once with [ScheduleNotDueException], and its firing runner sends it again later.
 *
 * A decide function takes its ids from [ids] ([AttemptScopes]).
 * A decide function or after hook marked `@Blocking` runs on [blocking] ([Decisions]).
 *
 * [observer] sees each execution, decision and append; what an append carries for delivery holds the
 * append's trace ([Transport.trace]), so the subscriptions that handle it continue the command's trace.
 */
@InternalWowApi
class Kernel(
    private val log: EventLog,
    private val codec: EventCodec = EventCodec(),
    private val clock: () -> Long = System::currentTimeMillis,
    reservations: ReservationStore? = null,
    private val states: StateCache = StateCache.None,
    snapshots: SnapshotStore? = null,
    commandTypes: CommandTypes = CommandTypes.NONE,
    ids: Ids = IdGenerators.DEFAULT,
    private val observer: Observer = Observer.NONE,
    blocking: CoroutineContext = BlockingDispatcher.dispatcher,
    /** The kernel's tuning: attempts, purity check, reservations, early waits, recent requests, replays. */
    private val options: KernelOptions = KernelOptions(),
    /** One-round-trip snapshot+tail reader per aggregate type; null reads them separately. */
    snapshotTailReaders: (AggregateType) -> SnapshotTailReader? = { null },
    /** Access policy per aggregate type; defaults to [me.ahoo.wow.api.access.ScopeAccess]. */
    policies: WritePolicies = WritePolicies.NONE,
    /** Told each aggregate whose snapshot a read gave up, with why if it was rejected; it neither waits nor throws. */
    discarded: (AggregateRef, SnapshotRejected.Reason?) -> Unit = { _, _ -> },
    /** Current access claim epoch per aggregate type this node owns; 0 when none is held. */
    accessEpochs: (AggregateType) -> Int = { 0 },
) {
    /** The log with its command and `/state` reads bounded by [KernelOptions.logReadTimeout] (#8923). */
    internal val boundedLog: EventLog = BoundedEventLog(log, options.logReadTimeout)

    /** Where a state comes from on a cache miss, and how streams fold into it. */
    internal val source =
        StateSourcing(boundedLog, codec, observer, snapshots, snapshotTailReaders, options, discarded)

    /** The reads of a committed state at a version or a time, and of its history. */
    internal val history = StateHistory(source, boundedLog, codec)

    /** The append of a decided stream, and what its outcome means for the command. */
    private val appends = Appends(boundedLog, observer)

    /** A decision on a loaded state, turned into what it commits. */
    private val preparation = Preparation(codec, observer, options, Decisions(blocking), accessEpochs)

    /** How a scheduled command waits for its slot. */
    private val slots = SlotWaits(clock, options.maxEarlyWait)

    /** How each attempt's scope is opened. */
    private val scopes = AttemptScopes(ids, clock, reservations, boundedLog, options, commandTypes, codec, observer)

    /** Each command's reach and request check, set up alike alone and in a batch. */
    internal val checks = RequestChecks(boundedLog, states, options, policies, codec, history, commandTypes)

    /** A batch of an aggregate's commands: the ones it takes, and their streams committed together. */
    private val batching = Batching(boundedLog, states, checks, source, preparation, appends, scopes, observer, codec)

    private val maxAttempts: Int get() = options.maxAttempts
    private val recentRequests: Int get() = options.recentRequests

    /**
     * Executes [admitted] on [model]'s aggregate, its scope narrowed to what the model's ownership keeps
     * ([me.ahoo.wow.api.aggregate.Ownership.scopeOf]), and its body as its JSON reads ([EventCodec.settledCommand]).
     *
     * [wait] is the wait context the runtime built for the command's wait plan, if any: when it still has hops to
     * reach after COMMITTED, it is appended with the stream as transport, so the subscription its next
     * hop names signals the waiting node. The kernel only carries it; registering the wait and the signals are the
     * runtime's.
     *
     * [appending], when given, is called with each stream the kernel is about to append and the state after it, before
     * the append starts: the runtime keeps that state as the view a local subscription reads if
     * the log hands it the commit before [execute] returns. It is called once per attempt, so a stream
     * it was given may never commit; it must not throw.
     *
     * [bound], the executor's lane of the aggregate, bounds each decision of a command that is not pure: its decide
     * function and after hooks run in the lane's slot ([DecideBound.slot], [AttemptWatch.watched]), and once the lane's
     * watch ends them for running past [DecideSlot.timeout], the command fails with [DecideTimeoutException] having
     * appended nothing (#8484). With no bound they run in a slot nothing sweeps (#11165). The append, the after-append
     * actions and the compensations run past it: never cut, so a command is never answered timed out once it
     * committed. A pure command's decision, which does no I/O and no cancellation could end, is not bounded.
     */
    suspend fun <S : Any> execute(
        model: AggregateModel<S>,
        admitted: Command<*>,
        wait: WaitContext? = null,
        bound: DecideBound? = null,
        appending: ((EventStreamRecord, CachedState) -> Unit)? = null,
    ): CommandOutcome {
        requireExecutable(model, admitted)
        val executing = observer.executing(admitted, observedTypeOf(model, admitted))
        return executeObserved(model, admitted, wait, appending, executing, bound)
    }

    private fun requireExecutable(model: AggregateModel<*>, admitted: Command<*>) {
        require(admitted.ref.type == model.type) { "${admitted.ref} is not a ${model.type}." }
        require(admitted.ref.isAssigned) { "${admitted.ref} names no aggregate: admission assigns its id." }
    }

    /** The type [command]'s execution is observed as: its model's name of it, or one made of its class's name. */
    private fun observedTypeOf(model: AggregateModel<*>, command: Command<*>): String =
        (command.body as? RefusedCommand)?.type ?: model.findCommandType(command.body.javaClass)?.name
            ?: "${model.type.context}.${model.type.name}.${command.body.javaClass.simpleName}"

    /**
     * [execute]s [admitted] in [executing], the observation of its execution, which it ends: [execute]'s own, or the
     * one [executeBatch] started for its first command.
     */
    private suspend fun <S : Any> executeObserved(
        model: AggregateModel<S>,
        admitted: Command<*>,
        wait: WaitContext?,
        appending: ((EventStreamRecord, CachedState) -> Unit)?,
        executing: Observation,
        bound: DecideBound?,
    ): CommandOutcome {
        var committed: CommandOutcome.Committed? = null
        return try {
            executing.observe {
                executeAdmitted(model, admitted, wait, appending, bound).also {
                    committed = it as? CommandOutcome.Committed
                    executing.outcome(it.observedName)
                }
            }
        } catch (cancelled: CancellationException) {
            // An observation's context returns through a cancellable switch: a commit that switch
            // dropped for a caller cancelled meanwhile is still answered, so its shared state is recorded.
            committed ?: throw cancelled
        }
    }

    /**
     * Executes [queued], commands of one aggregate in arrival order, deciding each on the state the ones before it left
     * and appending their streams with one [EventLog.appendAll]: the aggregate's commands are
     * committed together instead of one append each. Each command's outcome is what [execute] would have given it.
     *
     * The first command always runs, alone through [execute] when it cannot start a batch. A batch takes the commands
     * after it while each one is pure (its decide function and after hooks do no I/O, so deciding it again costs
     * nothing), is not sent for a schedule, is not among the aggregate's recent requests or the batch's own, and
     * appends a stream; it ends before the first that is not, which is [BatchOutcome.Again]: the lane runs it next,
     * alone if need be. It ends after a command whose decide function registers an after-append action, which reads
     * the state that command was decided on once its stream commits: no later command of the batch evolves it first.
     * The streams commit as a prefix ([EventLog.appendAll]); the first that does not commit is settled as [execute]
     * settles an append, and the commands after it, compensated, are [BatchOutcome.Again]: their streams were decided
     * on a state that did not commit. When it stays unknown, a command after it whose own outcome is unknown may have
     * committed with it, and is answered unknown, uncompensated, as [execute] answers it. The aggregate's state is then
     * dropped from the cache, as a later stream evolved it. A batch abandoned before its append (its lane cancelled
     * between two decisions) compensates every command it decided, unless a fatal error of the JVM abandoned it. What
     * a command's compensations meet joins its own answer when that answer is its alone, and is logged otherwise: never
     * another command's answer.
     *
     * A state may be evolved in place: a member's [CommandOutcome.Committed.state] is the instance the later members of
     * its batch evolved further, as the next command's [execute] evolves it. The state each stream committed is the
     * one [appending] is given for it, before the next member is decided.
     *
     * [observer] sees each command the batch settles as [execute] shows it a command: its execution, from the start of
     * its decision to its outcome (the first command's from the start of the batch), its decision and its stream's
     * append, in the trace of its caller ([QueuedCommand.trace]); what its stream carries for delivery holds its own
     * append's trace. A command the batch hands back is observed by the run that settles it ([Batching]).
     *
     * A batch's members are pure, so [bound] bounds only a command that runs alone, as [execute] bounds it.
     */
    suspend fun <S : Any> executeBatch(
        model: AggregateModel<S>,
        queued: List<QueuedCommand>,
        bound: DecideBound? = null,
        appending: ((EventStreamRecord, CachedState) -> Unit)? = null,
    ): List<BatchOutcome> {
        require(queued.isNotEmpty()) { "A batch holds at least one command." }
        val first = queued.first()
        val ref = first.command.ref
        require(queued.all { it.command.ref == ref }) { "A batch holds the commands of one aggregate." }
        requireExecutable(model, first.command)
        // The first command's execution, observed from here to its outcome, whether the batch settles it or it runs
        // alone.
        val leading = batching.executing(first, observedTypeOf(model, first.command))
        val members = BatchMembers()
        try {
            // Without recent requests every request id is looked up first: each command runs alone.
            if (recentRequests > 0) batching.membersOf(model, queued, appending, leading, members)
        } catch (
            @Suppress("TooGenericExceptionCaught") // The first command fails with it, as execute fails it; rethrown.
            failure: Throwable,
        ) {
            // Abandoned before its append: every command it decided is compensated first.
            try {
                batching.abandon(members, failure)
            } finally {
                leading.ended(failure)
            }
            throw failure
        }
        if (members.streams.isEmpty()) {
            return listOf(alone(model, first, appending, leading, bound)) + List(queued.size - 1) { BatchOutcome.Again }
        }
        val outcomes = batching.commitBatch(members) + List(queued.size - members.streams.size) { BatchOutcome.Again }
        // The first stream did not commit and is decided again: alone, within execute's attempts, so the lane always
        // makes progress.
        // A command that failed deciding may have evolved the state part way: it is dropped, and reloaded.
        if (members.tainted) states.take(ref)
        return if (outcomes.first() is BatchOutcome.Again) {
            listOf(alone(model, first, appending, leading, bound)) + outcomes.drop(1)
        } else {
            outcomes
        }
    }

    /** [entry] executed alone, as [execute] executes it, in [executing]: its outcome, or its failure. */
    private suspend fun <S : Any> alone(
        model: AggregateModel<S>,
        entry: QueuedCommand,
        appending: ((EventStreamRecord, CachedState) -> Unit)?,
        executing: Observation,
        bound: DecideBound?,
    ): BatchOutcome = try {
        BatchOutcome.Done(executeObserved(model, entry.command, entry.wait, appending, executing, bound))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") // A command's failure is its own, as execute throws it.
        failure: Exception,
    ) {
        me.ahoo.wow.spi.Fatals.fatalIn(failure)?.let { throw it }
        BatchOutcome.Failed(failure)
    }

    private suspend fun <S : Any> executeAdmitted(
        model: AggregateModel<S>,
        admitted: Command<*>,
        wait: WaitContext?,
        appending: ((EventStreamRecord, CachedState) -> Unit)?,
        bound: DecideBound?,
    ): CommandOutcome {
        val lease = currentCoroutineContext()[ExecutionLease]
        (admitted.body as? RefusedCommand)?.let {
            return checks.proveRefusal(model, admitted.narrowedTo(model), it, lease)
        }
        val command = codec.settledCommand(admitted.narrowedTo(model))
        val decider = model.decider(command.body.javaClass)
            ?: return rejected(FrameworkCodes.COMMAND_UNHANDLED, "${model.type} does not handle ${command.body.javaClass.name}.")
        val commandType = model.commandType(command.body.javaClass)
        val requests = checks.of(model, decider, command, commandType, lease)
        command.schedule?.let { schedule -> slots.awaitSlot(command, schedule.due, requests)?.let { return it } }
        // A pure decision does no I/O, and nothing would end it: it is not bounded, and asks for no slot.
        val bounding = if (requests.pure) null else bound?.slot() ?: DecideSlot()
        return runAdmitted(model, decider, command, commandType, requests, wait, appending, bounding)
    }

    // One loop of attempts: each branch is an exit with its own outcome, or the next attempt; split, each attempt would
    // carry a step object on the hot path.
    @Suppress("CyclomaticComplexMethod")
    private suspend fun <S : Any> runAdmitted(
        model: AggregateModel<S>,
        decider: DecideFunction<S>,
        command: Command<*>,
        commandType: CommandType,
        requests: RequestCheck,
        wait: WaitContext?,
        appending: ((EventStreamRecord, CachedState) -> Unit)?,
        bound: DecideSlot?,
    ): CommandOutcome {
        val reach = requests.reach
        val waitBeyondCommitted = wait.beyondCommitted()
        val encode = scopes.encoder(model)
        // Every attempt's: the calls a decision sends while deciding are the same requests in each attempt.
        val deciding = DecidingCommand(command.ref, command.requestId)
        var attempts = 0
        while (attempts < maxAttempts) {
            val loaded = try {
                source.load(model, requests)
            } catch (unavailable: StorageUnavailableException) {
                throw unavailable
            } catch (
                @Suppress("TooGenericExceptionCaught") // Thrown unless the request is already committed.
                failure: Throwable,
            ) {
                return requests.loadFailed(failure)
            }
            val cached = requests.loadedFromCache
            // Checked after every load: a reload may hold the request another node committed meanwhile.
            requests.beforeDeciding(loaded)?.let { return it }
            val refused = try {
                admissible(decider, command, loaded, reach)
            } catch (
                @Suppress("TooGenericExceptionCaught") // Thrown unless the request is already committed (#8163).
                failure: Throwable,
            ) {
                return requests.failed(failure)
            }
            refused?.let {
                return requests.standing(loaded, cached, it) ?: continue
            }
            // Null once it waited for its slot: decided again on a reloaded state, its request checked again.
            val attempt = try {
                val occurredAt = declaredTimeOf(model, command, loaded)
                attemptOn(command, loaded, waitBeyondCommitted, encode, occurredAt, commandType.name)
            } catch (notDue: ScheduleNotDueException) {
                // Its late wait would hold the queue too long: answered as a failure, unless the request is committed.
                return requests.failed(notDue)
            } ?: continue
            val prepared = try {
                preparation.prepare(model, decider, attempt, loaded, command, commandType.name, reach, deciding, bound)
            } catch (
                @Suppress("TooGenericExceptionCaught") // Compensated, then thrown unless committed.
                failure: Throwable,
            ) {
                attempt.compensate(failure)
                return requests.failed(failure)
            }
            if (prepared is Prepared.Done) {
                attempt.compensate(prepared.compensationReason())
                return unappended(prepared, requests, loaded, cached) ?: continue
            }
            val append = prepared as Prepared.Append
            appending?.invoke(append.stream, append.evolved)
            appends.appendSettled(append.stream, append.evolved, attempt, commandType, requests)?.let { return it }
            attempts++
        }
        return CommandOutcome.Contended(maxAttempts)
    }

    /** The time [command] declares it occurred (`@OccurredAt`) when it creates its aggregate, [loaded]; else null. */
    private fun declaredTimeOf(model: AggregateModel<*>, command: Command<*>, loaded: CachedState): Long? =
        if (loaded.version == 0) model.occurredAtOf(command.body) else null

    /**
     * The answer to [prepared], a decision on [loaded] that appends nothing, as [requests] gives it
     * ([RequestCheck.standing]), [loaded] dropped rather than cached again when the refused decision evolved it
     * ([Prepared.Done.evolved]); null to decide again on a reloaded state.
     */
    private suspend fun unappended(
        prepared: Prepared.Done,
        requests: RequestCheck,
        loaded: CachedState,
        cached: Boolean,
    ): CommandOutcome? = if (prepared.evolved) {
        requests.dropping(loaded, cached, prepared.outcome)
    } else {
        requests.standing(loaded, cached, prepared.outcome)
    }

    /**
     * Opens an attempt of [command] on [loaded] ([AttemptScopes.openDue]), or waits for a late schedule slot
     * ([SlotWaits.awaitLate]) and returns null. Inlined so unscheduled commands allocate no coroutine call.
     */
    @Suppress("NOTHING_TO_INLINE")
    private suspend inline fun attemptOn(
        command: Command<*>,
        loaded: CachedState,
        wait: WaitContext?,
        noinline encode: (AggregateRef, Any) -> Pair<String, ObjectNode>,
        occurredAt: Long?,
        commandType: String,
    ): AttemptScope? = scopes.openDue(command, loaded, wait, encode, occurredAt, commandType)
        ?: slots.awaitLate(command)

    /**
     * The committed state of [ref] at [version], read-only (the state a subscription hands over when
     * the commit's shared state is gone, on a replay or after an ownership change): [snapshot] evolved with the log's
     * streams after it up to [version] when it fits, as on a cache miss, else the log replayed up to [version]. A
     * snapshot past [version], of another aggregate or not fitting is passed over. The state cache is not touched.
     *
     * The log is folded as it is read, never held whole, and at most [maxReplay] streams are folded: a read that needs
     * more, counted from the snapshot when it fits, else from version 1, is refused before it reads the log.
     *
     * @return the state at [version] with the metadata the kernel keeps beside it (scope, deleted mark, schedules); null
     *   when the log does not hold [version].
     * @throws ReplayLimitExceededException when the state at [version] is more than [maxReplay] streams away.
     */
    suspend fun <S : Any> stateAt(
        model: AggregateModel<S>,
        ref: AggregateRef,
        version: Int,
        snapshot: SnapshotRecord? = null,
        maxReplay: Int = options.maxReplay,
    ): CachedState? =
        history.stateAt(model, ref, version, snapshot, maxReplay)

    /**
     * The state [snapshot] holds, as a base to evolve with the log's streams after it (the [stateAt] that takes a
     * base), or null when it does not fit [model]: of another aggregate type, written at another state revision or for
     * another state schema, or not decodable. Nothing is read; each call decodes a fresh copy.
     */
    fun <S : Any> snapshotState(model: AggregateModel<S>, snapshot: SnapshotRecord): CachedState? =
        source.stateOf(model, snapshot)

    /**
     * Whether [snapshot] matches [stream], the stream the log holds at its version: the same aggregate, version,
     * commit time, scope and operator. A snapshot of a history the log lost disagrees with the stream the new history
     * committed at its version.
     */
    fun snapshotMatches(snapshot: SnapshotRecord, stream: EventStreamRecord): Boolean =
        StateSourcing.matches(snapshot, stream)

    /**
     * [restored], the state [snapshot] holds ([snapshotState]), verified against its own stream in the log and evolved
     * with the log's tail up to [until]; null when the snapshot is beyond its log, disagrees with the stream at its
     * version, the log does not hold [until], or the tail is not contiguous. The state cache is not touched.
     */
    suspend fun <S : Any> fromSnapshot(
        model: AggregateModel<S>,
        snapshot: SnapshotRecord,
        restored: CachedState,
        until: Int,
    ): CachedState? =
        history.fromSnapshot(model, snapshot, restored, until)

    /**
     * [store] as a cache-miss load reads it: a snapshot that fails to load, or gives no answer within
     * [KernelOptions.snapshotLoadTimeout], is none, so the state is replayed from the log; each failure is counted
     * (`wow.store.fallbacks`), the first logged as a warning. [modelOf] tells a snapshot this node discards from a hit.
     */
    fun tolerant(store: SnapshotStore, modelOf: (AggregateType) -> AggregateModel<*>?): SnapshotStore =
        TolerantSnapshots(store, observer, options.snapshotLoadTimeout) { snapshot ->
            modelOf(snapshot.ref.type)?.let { codec.misfitOf(it, snapshot) } != null
        }

    /** The declared access attributes of [state], a state of [model], in their stored form ([EventCodec.accessOf]). */
    fun accessOf(model: AggregateModel<*>, state: Any): Map<String, Any?> = codec.accessOf(model, state)

    /**
     * The stream of [ref] at [version] as the log holds it, or null when it holds none: what a state read tells
     * beside a replayed state, the time and the operator of a commit. The state cache is not touched.
     */
    suspend fun streamAt(ref: AggregateRef, version: Int): EventStreamRecord? {
        require(version >= 1) { "A stream has a version from 1." }
        return boundedLog.read(ref, version, version).firstOrNull()
    }

    /**
     * The committed state of [ref] after [streams], its streams from version 1 in version order as the log holds them,
     * replayed without a snapshot; null when [streams] is empty. Throws an [IllegalStateException] naming [ref] and
     * both versions when [streams] is non-empty and not contiguous from version 1. The state cache is not touched.
     */
    fun <S : Any> replay(
        model: AggregateModel<S>,
        ref: AggregateRef,
        streams: List<EventStreamRecord>,
    ): CachedState? =
        history.replay(model, ref, streams)

    /**
     * The committed state of [ref] after [streams], its streams from version 1 in version order as the log holds them,
     * replayed without a snapshot (a snapshot rebuilt from the log, in place of one that does not fit).
     * The state cache is not touched.
     *
     * @return the state with the metadata the kernel keeps beside it; null when [streams] do not start at version 1
     *   or skip a version.
     */
    fun <S : Any> replayed(
        model: AggregateModel<S>,
        ref: AggregateRef,
        streams: List<EventStreamRecord>
    ): CachedState? =
        history.replayed(model, ref, streams)

    /**
     * The committed state after [stream], evolved from [base], the state of its aggregate at the version right before
     * it (a copy the caller hands over, which may be mutated; version 0 for the initial state), without reading the
     * log: the caller already holds [stream] as the log holds it, such as a subscription's entry.
     * The state cache is not touched.
     *
     * @return the state after [stream] with the metadata the kernel keeps beside it; null when [stream] is not the
     *   version right after [base]'s.
     */
    fun <S : Any> evolved(model: AggregateModel<S>, base: CachedState, stream: EventStreamRecord): CachedState? =
        history.evolved(model, base, stream)

    /**
     * The committed state of [ref] at [version], evolved from [base], its state at an earlier version that the caller
     * hands over to be evolved (it may be mutated: a copy, never a live instance), with the log's streams after it up
     * to [version] (a subscription behind the snapshot evolves the state it read for the previous
     * commit, instead of replaying the log from version 1). The state cache is not touched.
     *
     * @return the state at [version] with the metadata the kernel keeps beside it; null when the log does not hold
     *   every version after [base]'s up to [version].
     */
    suspend fun <S : Any> stateAt(
        model: AggregateModel<S>,
        ref: AggregateRef,
        version: Int,
        base: CachedState,
    ): CachedState? =
        history.stateAt(model, ref, version, base)

    /**
     * The committed state of [ref] as of [at], read-only: the state after the last stream
     * committed at or before [at] by its commit time. Commit times are epoch milliseconds, so [at] counts to its
     * millisecond. The log is read in version order and the first stream committed after [at] ends it: commit times
     * are taken to rise with the versions, which only a clock stepping back between two owners of the aggregate
     * breaks, and only by that step.
     *
     * [snapshot] serves as for a version (see the other [stateAt]) when its last stream committed at or before [at]:
     * it is evolved with the tail up to [at], so the log is not replayed from version 1. A snapshot committed after
     * [at], of another aggregate or not fitting is passed over. Every event is read as the model's current schema,
     * upgraded from the revision it was written in. The state cache is not touched.
     *
     * The log is folded as it is read, never held whole, and at most [maxReplay] streams are folded:
     * the read is refused as soon as it would fold one more.
     *
     * @return the state with the metadata the kernel keeps beside it (scope, deleted mark, schedules); null when no stream
     *   of [ref] had committed by [at].
     * @throws ReplayLimitExceededException when the state as of [at] is more than [maxReplay] streams away.
     */
    suspend fun <S : Any> stateAt(
        model: AggregateModel<S>,
        ref: AggregateRef,
        at: Instant,
        snapshot: SnapshotRecord? = null,
        maxReplay: Int = options.maxReplay,
    ): CachedState? =
        history.stateAt(model, ref, at, snapshot, maxReplay)

    /**
     * The commits of [ref] from version [fromVersion] up to [toVersion], at most [limit] of them, in version order,
     * read-only: each stream with its events, read as the model's current schema as the log holds them (never the
     * objects the state evolved with, which a later event may change), and the state and metadata after it. The state before [fromVersion] is the one [stateAt] gives for its version,
     * from [snapshot] and the tail when it fits, so the log is not replayed from version 1 then; reaching it folds at
     * most [maxReplay] streams. The state cache is not touched.
     *
     * @return the commits, empty when the log holds no version from [fromVersion] up to [toVersion].
     * @throws ReplayLimitExceededException when the state before [fromVersion] is more than [maxReplay] streams away.
     */
    suspend fun <S : Any> trace(
        model: AggregateModel<S>,
        ref: AggregateRef,
        fromVersion: Int,
        toVersion: Int,
        limit: Int,
        snapshot: SnapshotRecord? = null,
        maxReplay: Int = options.maxReplay,
    ): List<CommitTrace> =
        history.trace(model, ref, fromVersion, toVersion, limit, snapshot, maxReplay)

    @InternalWowApi
    companion object {
        /**
         * The requests kept per cached aggregate by default: at most 384 bytes each. A full ring of 256 took 3 KB, and
         * on a node that served sustained traffic the rings crowded the states out of the cache by its bytes.
         */
        const val DEFAULT_RECENT_REQUESTS: Int = 32
    }
}

/** How an execution ended, as its observation names it, and a timer whose command it was records it. */
@InternalWowApi
val CommandOutcome.observedName: ObservedOutcome
    get() = when (this) {
        is CommandOutcome.Committed -> if (rejection == null) ObservedOutcome.COMMITTED else ObservedOutcome.REJECTED
        is CommandOutcome.AlreadyCommitted -> ObservedOutcome.DUPLICATE
        is CommandOutcome.Unchanged -> ObservedOutcome.UNCHANGED
        is CommandOutcome.Rejected -> ObservedOutcome.REJECTED
        is CommandOutcome.Contended -> ObservedOutcome.CONTENDED
        is CommandOutcome.Unknown -> ObservedOutcome.UNKNOWN
    }
