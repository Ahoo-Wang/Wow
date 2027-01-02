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

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.ExecutionLease
import me.ahoo.wow.spi.log.RequestLookup

/**
 * How one execution makes sure its request is not committed already: from the
 * aggregate's recent requests where they answer, else by looking the request id up: at most once per state loaded, and
 * once before a scheduled command waits for its slot.
 *
 * - A request the loaded state's recent requests hold is confirmed by reading its stream at the version they name
 *   (a hash may collide) and answered as a duplicate.
 * - On a miss, only a pure decide ([DecideFunction.Sync] with only [AfterFunction.Sync] after hooks) goes on
 *   without a lookup: deciding again costs nothing outside the log, and an append meets the request key, the
 *   permanent backstop. A decide that does I/O always looks the request id up: the recent requests are those of the
 *   state loaded, and holding the partition's lease ([ExecutionLease.HELD]) does not make this node the aggregate's
 *   only writer (another node commits without it, [StateCache]), so only the log tells that the request is not
 *   committed.
 * - An outcome that appends nothing (an admission refusal, a rejection, an unchanged one, a failure: a load or a
 *   decision that threw, a late slot wait refused, an append the log said wrote nothing) never meets the request key,
 *   so the request id is looked up before it is answered: a retry is answered as a duplicate, as before ([failed]),
 *   and a voided request ([voided]) as voided.
 * - A lookup speaks for the states loaded before it, never for one loaded after it: another node may commit the
 *   request in between, and the state then loaded holds it (#8507). Each load is checked anew ([beforeDeciding]),
 *   whatever was looked up before it: before a scheduled command waited for its slot, by a refusal on a state since
 *   reloaded, by an attempt that met a conflict.
 * - A state a lookup proves behind the log (the request it found committed after the state's version) is not cached
 *   again ([answered]).
 */
internal class RequestCheck(
    private val log: EventLog,
    private val states: StateCache,
    /** The requests kept per cached aggregate; 0 keeps none, and every request id is looked up after each load. */
    private val recentRequests: Int,
    private val model: AggregateModel<*>,
    /** Null for a check that only answers a duplicate, which decides nothing ([Kernel.retries]). */
    decider: DecideFunction<*>?,
    private val command: Command<*>,
    lease: ExecutionLease?,
    /** Who the command may reach: a duplicate is answered within it ([duplicate]). */
    val reach: CommandReach,
    private val commandType: CommandType,
    private val codec: EventCodec,
    /** Where the state before a transferring stream is replayed from, at most [maxReplay] streams ([stateBefore]). */
    private val history: StateHistory,
    private val maxReplay: Int,
    private val commandTypes: CommandTypes = CommandTypes.NONE,
) {
    /** Whether the decide function and its after hooks do no I/O ([DecideFunction.Sync], [AfterFunction.Sync]). */
    val pure = decider is DecideFunction.Sync &&
        model.afterFunctions(command.body.javaClass).all { it is AfterFunction.Sync }

    /** The aggregate the command is for. */
    val ref = command.ref

    /** Whether this execution's states are cached: not when it runs without the partition's lease. */
    val caching = lease?.held != false

    /**
     * Whether the request id was looked up since the state decided on was loaded, and found nothing. A lookup made
     * before a load says nothing of what the load read: another node may have committed the request between the two
     * (#8507), so each load clears it ([beforeDeciding]).
     */
    private var lookedUp = false

    /** The version a lookup found the request committed at; 0 when none did. */
    private var foundAt = 0

    /** Whether the state most recently loaded by [StateSourcing.load] came from the cache. */
    var loadedFromCache: Boolean = false
        internal set

    /**
     * The duplicate answer when the request id is committed, the voided answer when it was voided ([voided]),
     * [CommandOutcome.Unknown] when the lookup fails with a non-fatal failure other than [StorageUnavailableException],
     * a cancellation of the backend's own while the caller is active included ([undecidedBy]), or null when neither
     * holds its key (remembered).
     * The caller's own cancellation, a fatal error, or a [StorageUnavailableException] is thrown: the runtime answers an
     * unavailable store [me.ahoo.wow.api.result.FrameworkCodes.STORAGE_UNAVAILABLE], never "committed nothing" (#8159).
     */
    suspend fun lookUp(void: Boolean = false): CommandOutcome? = lookUp(suppress = null, void = void)

    /**
     * [lookUp], attaching [suppress] to a failing lookup's throwable when non-null (for a command whose own failure
     * preceded the lookup and is not shared with other commands carrying different causes), but never to a cancellation
     * ([undecidedBy]).
     */
    private suspend fun lookUp(suppress: Throwable?, void: Boolean = false): CommandOutcome? {
        val existing = try {
            if (void) {
                log.voidRequest(command.ref, command.requestId, command.sourceAppendId)
            } else {
                log.findByRequestId(command.ref, command.requestId)
            }
        } catch (cancelled: CancellationException) {
            return undecidedBy(
                cancelled,
                "Looking up the request of $ref's command ${command.id} was cancelled by its backend",
            )
        } catch (unavailable: StorageUnavailableException) {
            if (suppress != null) {
                unavailable.suppress(suppress)
                logger.warn(FailureReasons.DEFAULT.forLog(unavailable)) {
                    "Looking up the request of $ref's command ${command.id} failed: " +
                        "${FailureReasons.DEFAULT.reasonOf(unavailable)}."
                }
            }
            throw unavailable
        } catch (
            @Suppress("TooGenericExceptionCaught") // A failed lookup never answers "committed nothing" (#8159).
            lookupFailure: Throwable,
        ) {
            return unknownLookup(lookupFailure, suppress)
        }
        lookedUp = existing == null
        return when (existing) {
            null -> null
            is EventStreamRecord -> {
                foundAt = existing.version
                duplicateOf(existing, suppress)
            }

            is RequestLookup.Voided -> voided(existing.sourceAppendId)
        }
    }

    /** Answers [CommandOutcome.Unknown] for a non-fatal lookup failure, throwing a fatal error in it instead. */
    private fun unknownLookup(lookupFailure: Throwable, suppress: Throwable?): CommandOutcome.Unknown =
        unknown(lookupFailure, suppress, "Looking up the request of $ref's command ${command.id} failed")

    /** Answers [CommandOutcome.Unknown] for [failure], logged as [what] says; a fatal error in it is thrown instead. */
    private fun unknown(failure: Throwable, suppress: Throwable?, what: String): CommandOutcome.Unknown {
        Fatals.fatalIn(failure)?.let { throw it }
        suppress?.let(failure::suppress)
        // What is suppressed in it is looked at too, and logged with it.
        logger.warn(FailureReasons.DEFAULT.forLog(failure)) { "$what: ${FailureReasons.DEFAULT.reasonOf(failure)}." }
        return CommandOutcome.Unknown(failure)
    }

    /**
     * Answers [CommandOutcome.Unknown] for [cancelled], which a read of the log threw, logged as [what] says: a
     * cancellation of the backend's own, while the caller is active or where no caller can cancel it
     * ([kotlinx.coroutines.NonCancellable]), decides nothing of the request, so it is neither "committed nothing" nor
     * the caller's. Nothing is suppressed in it: a cancellation may be shared by all that its job cancelled. A fatal
     * error in it, or the caller's own cancellation, is thrown instead.
     */
    private suspend fun undecidedBy(cancelled: CancellationException, what: String): CommandOutcome.Unknown {
        Fatals.fatalIn(cancelled)?.let { throw it }
        currentCoroutineContext().ensureActive()
        return unknown(cancelled, suppress = null, what)
    }

    /**
     * The duplicate answer when [loaded], the state just loaded, holds the request in its recent requests, or a lookup
     * made now finds it when it must: for a decide that does I/O, and for every command without recent requests
     * ([recentRequests] 0). Called after every load, whatever was looked up before it;
     * [CommandOutcome.Unknown] when confirming or looking up the request fails with a non-fatal failure other than
     * [StorageUnavailableException], a cancellation of the backend's own included ([undecidedBy]); null to decide.
     * [loaded] stays cached when the command is answered from it.
     */
    suspend fun beforeDeciding(loaded: CachedState): CommandOutcome? {
        lookedUp = false
        loaded.recentVersionOf(command.requestId)?.let { version ->
            val existing = try {
                log.read(command.ref, version, version).firstOrNull()
            } catch (cancelled: CancellationException) {
                val what = "Confirming the recent request of $ref's command ${command.id} was cancelled by its backend"
                return answered(loaded, undecidedBy(cancelled, what))
            } catch (unavailable: StorageUnavailableException) {
                throw unavailable
            } catch (
                // A failed confirmation never answers "committed nothing" (#8159).
                @Suppress("TooGenericExceptionCaught")
                lookupFailure: Throwable,
            ) {
                return answered(loaded, unknownLookup(lookupFailure, suppress = null))
            }
            if (existing?.requestId == command.requestId) {
                return answered(loaded, duplicateOf(existing))
            }
        }
        if (pure && recentRequests != 0) {
            return null
        }
        return lookUp()?.let { answered(loaded, it) }
    }

    /**
     * The answer to the command when its request was voided ([EventLog.voidRequest]): refused for good, on every
     * attempt of the request, since none ever commits. A void of another source ([sourceAppendId]) is no answer to it
     * ([SourceCommits]).
     */
    fun voided(sourceAppendId: String?): CommandOutcome {
        SourceCommits.check(command, RequestLookup.Voided.of(sourceAppendId))
        return voided(command)
    }

    /**
     * The answer to the command when [existing] committed its request: a duplicate, or a refusal. A retry of a stream
     * that transferred its aggregate ([transferred]) reads the one before it, whose scope is what its caller is checked
     * on. Under an access policy, a caller that check answers must also read the state before such a stream, replayed
     * ([stateBefore]); one it refuses is refused before any replay. What cannot be read or replayed decides nothing, so
     * the retry is not answered as the duplicate it is: it is [CommandOutcome.Unknown], as after a failed lookup, or the
     * [StorageUnavailableException] is thrown ([decisive]), with [suppress] attached when non-null, but never to a
     * cancellation ([undecidedBy]).
     *
     * A stream of another source commit is no answer to the command, whoever asks: that is checked first, and thrown
     * ([SourceCommits]), never read as a retry that cannot be decided.
     */
    suspend fun duplicateOf(existing: EventStreamRecord, suppress: Throwable? = null): CommandOutcome {
        SourceCommits.check(command, existing)
        // A creation leaves its aggregate within its creator's reach, transferred or not ([leaves]): its scope after it.
        val moved = !reach.trusted && existing.version > 1 && transferred(existing)
        return decisive(suppress) {
            val before = if (moved) scopeBefore(existing) else existing.scope
            if (!reach.retries(existing, before, codec)) return notFound(command)
            val replayed = if (moved && reach.governed) stateBefore(existing) else null
            duplicate(existing, command, commandType, model, reach, replayed, commandTypes)
        }
    }

    /**
     * What [check] decides of a retry whose request did commit. A failure of it, whatever it is, decides nothing: it is
     * never answered on less than the check reads, nor as "committed nothing". A cancellation of the backend's own while
     * the caller is active is such a failure ([undecidedBy]); a [StorageUnavailableException], the caller's own
     * cancellation and a fatal error are thrown.
     */
    private suspend inline fun decisive(suppress: Throwable?, check: () -> CommandOutcome): CommandOutcome = try {
        check()
    } catch (cancelled: CancellationException) {
        undecidedBy(
            cancelled,
            "Checking whether the retry ${command.id} of $ref's command may be answered was cancelled by its backend",
        )
    } catch (unavailable: StorageUnavailableException) {
        suppress?.let(unavailable::suppress)
        throw unavailable
    } catch (
        @Suppress("TooGenericExceptionCaught") // Whatever stops the check, the request did commit.
        failure: Throwable,
    ) {
        unknown(failure, suppress, "Whether the retry ${command.id} of $ref's command may be answered is undecided")
    }

    /**
     * The state [existing]'s aggregate had before it, replayed from the log, at most [maxReplay] streams. A later stamp
     * of the stream before rewrites the attributes it records, so they are no account of that state; the replay is. It
     * fails when it cannot be replayed: further than [maxReplay], a history the log does not hold whole, an event it
     * cannot read or evolve, a store that fails or does not answer within the log's timeout.
     */
    private suspend fun stateBefore(existing: EventStreamRecord): CachedState {
        @Suppress("UNCHECKED_CAST") // The model of [existing]'s aggregate type, whatever its state class.
        val typed = model as AggregateModel<Any>
        val version = existing.version - 1
        return checkNotNull(history.stateAt(typed, existing.ref, version, snapshot = null, maxReplay)) {
            "The log holds ${existing.ref}@${existing.version} and not the whole history before it."
        }
    }

    /**
     * The scope [existing]'s aggregate had before it: the scope of the stream before it. It fails when the log does not
     * hold that one, a history it lost a part of.
     */
    private suspend fun scopeBefore(existing: EventStreamRecord): Scope {
        val version = existing.version - 1
        val before = checkNotNull(log.read(existing.ref, version, version).firstOrNull()) {
            "The log holds ${existing.ref}@${existing.version} and not the stream before it."
        }
        return before.scope
    }

    /**
     * [outcome], a refusal decided on [loaded] once its events evolved the state, which may have changed it in place:
     * answered as [standing] answers it, but [loaded] is not cached again, so the aggregate's next command loads it
     * anew.
     */
    suspend fun dropping(loaded: CachedState, cached: Boolean, outcome: CommandOutcome): CommandOutcome? {
        if (!lookedUp) {
            lookUp()?.let { return it }
        }
        if (cached && behindLog(loaded.version)) {
            return null
        }
        return outcome
    }

    /** The aggregate's cached state, taken out; none when this execution runs without the lease, dropped. */
    fun cached(): CachedState? = states.take(ref)?.takeIf { caching }

    /** How many request keys before its snapshot a load reads with the aggregate's tail: as many as are kept. */
    val earlier: Int get() = recentRequests

    /**
     * The recent requests of a load that read [tail], the first page of the aggregate's, null when none are kept: the
     * load adds the streams after the page as it reads them, so they end as the latest of the whole tail.
     */
    fun recentOf(tail: AggregateTail): RecentRequests? = RecentRequests.of(recentRequests, tail)

    /** Empty recent-request ring populated incrementally during a streaming replay; null when [recentRequests] is 0. */
    fun emptyRecent(): RecentRequests? = RecentRequests.empty(recentRequests)

    /** Caches [evolved], the state [stream] committed, its recent requests holding the request now. */
    fun committed(stream: EventStreamRecord, evolved: CachedState) {
        if (caching) {
            evolved.requests?.add(stream.requestId, stream.version)
            states.put(ref, evolved)
        }
    }

    /**
     * [outcome], decided on [loaded] without appending, keeping [loaded] cached: decided without evolving, the state
     * is as loaded (decide purity is the user's contract, F4). A duplicate instead when the request is committed:
     * nothing appended, so the request key never saw it. Null when [loaded] came from the cache ([cached]) and
     * the log has moved past it: the command is decided again on a reloaded state.
     */
    suspend fun standing(loaded: CachedState, cached: Boolean, outcome: CommandOutcome): CommandOutcome? {
        refused(loaded)?.let { return it }
        if (cached && behindLog(loaded.version)) {
            return null
        }
        return answered(loaded, outcome)
    }

    /**
     * Whether the log holds a stream of the aggregate after [version], the version of a cached state a command was
     * rejected on or changed nothing on. Without fencing, another node may have committed to the
     * aggregate while its owner's cache held it: a command that appends meets that stream as a version conflict, but
     * one that appends nothing must read what follows, or it answers from a state the log has moved past.
     *
     * It reads from the version after [version] on, not that version alone: a log that lost it and goes on past it
     * would otherwise read as one that ends at [version]. The first stream found being of a later version fails the
     * command with a [NonContiguousHistoryException], as a load of that history does. Nothing follows the last version
     * there is.
     */
    private suspend fun behindLog(version: Int): Boolean {
        if (version == Int.MAX_VALUE) return false
        val expected = version + 1
        val next = log.read(ref, expected).firstOrNull() ?: return false
        if (next.version != expected) {
            throw NonContiguousHistoryException(ref, expected, next.version)
        }
        return true
    }

    /**
     * [failure], which loading the state threw: answered as [failed] answers it, after a lookup made now, since one
     * made before the load speaks for nothing it would have read. A [StorageUnavailableException] is thrown before
     * this, without a lookup.
     */
    suspend fun loadFailed(failure: Throwable): CommandOutcome {
        lookedUp = false
        return failed(failure)
    }

    /**
     * [failure], which this execution's command failed with, its attempt compensated and nothing of it appended (its
     * decision threw, its late slot wait was refused, or the log said its append wrote nothing): thrown, or the
     * duplicate answer instead when the request is committed, or the voided answer when it was voided
     * ([failedDuplicate]). A fatal error in it ([Fatals.fatalIn]) is thrown in its place.
     */
    suspend fun failed(failure: Throwable): CommandOutcome =
        failedDuplicate(failure) ?: throw Fatals.fatalIn(failure) ?: failure

    /**
     * The duplicate answer to [failure], as [failed] answers it, when a lookup finds the request committed (the voided
     * answer when it finds the request voided, which no attempt of it ever gets past): a retry
     * whose original committed fails nothing, whatever deciding it again on a later state met. Null when the request
     * id was looked up since the state was loaded, when [failure] is a cancellation (the caller's, or under
     * [kotlinx.coroutines.NonCancellable] a backend's, answered as before) or a fatal error, and when it is not
     * committed. A lookup that fails is answered [CommandOutcome.Unknown] (never "committed nothing", #8159), with
     * [failure] suppressed in its cause when [suppressFailure] is true; so is one its backend cancels while the caller
     * is active, or under [kotlinx.coroutines.NonCancellable], with nothing suppressed in the cancellation
     * ([undecidedBy]). A [StorageUnavailableException], the caller's own cancellation, or a fatal error is thrown (the
     * runtime answers an unavailable store retryable). The state the failure may have evolved is not cached again
     * ([lookUp] caches nothing): the next command reloads it.
     */
    suspend fun failedDuplicate(failure: Throwable, suppressFailure: Boolean = true): CommandOutcome? {
        if (lookedUp || failure is CancellationException || Fatals.fatalIn(failure) != null) {
            return null
        }
        val outcome = lookUp(suppress = failure.takeIf { suppressFailure })
        if (outcome != null && outcome !is CommandOutcome.Unknown) {
            val message = {
                "$ref's command ${command.id} failed on a request its log holds: answered as it holds it " +
                    "(${FailureReasons.DEFAULT.reasonOf(failure)})."
            }
            // What its compensations met is suppressed in it: logged, since the duplicate answer does not carry it.
            if (failure.suppressed.isNotEmpty()) {
                logger.warn(FailureReasons.DEFAULT.forLog(failure), message)
            } else if (logger.isDebugEnabled()) {
                logger.debug(FailureReasons.DEFAULT.forLog(failure), message)
            }
        }
        return outcome
    }

    /** The duplicate answer to an outcome that appends nothing, decided on [loaded], when the request is committed. */
    private suspend fun refused(loaded: CachedState): CommandOutcome? =
        if (lookedUp) null else lookUp()?.let { answered(loaded, it) }

    /**
     * [outcome], answered without deciding on [loaded], which stays as it was cached, unless a lookup found the request
     * committed after [loaded]'s version: another node committed to the aggregate meanwhile, and [loaded] is behind.
     */
    private fun answered(loaded: CachedState, outcome: CommandOutcome): CommandOutcome {
        if (caching && foundAt <= loaded.version) {
            states.put(command.ref, loaded)
        }
        return outcome
    }
}

/**
 * The setup each command of the [Kernel] takes before it is decided, alone ([Kernel.execute]) or as a member of a
 * batch ([Batching]): who it may reach ([CommandReach]), and how its request is checked ([RequestCheck]).
 */
internal class RequestChecks(
    private val log: EventLog,
    private val states: StateCache,
    /** Its [KernelOptions.recentRequests] and [KernelOptions.maxReplay]. */
    private val options: KernelOptions,
    private val policies: WritePolicies,
    private val codec: EventCodec,
    private val history: StateHistory,
    private val commandTypes: CommandTypes = CommandTypes.NONE,
) {
    /** The check of [command], of [commandType], which [decider] of [model] decides, if anything, run under [lease]. */
    fun of(
        model: AggregateModel<*>,
        decider: DecideFunction<*>?,
        command: Command<*>,
        commandType: CommandType,
        lease: ExecutionLease?,
    ): RequestCheck = RequestCheck(
        log,
        states,
        options.recentRequests,
        model,
        decider,
        command,
        lease,
        CommandReach(model, policies.of(model.type), command),
        commandType,
        codec,
        history,
        options.maxReplay,
        commandTypes,
    )
}

/**
 * Whether this kernel would answer [admitted], a command of [model], as the duplicate of [existing], the stream that
 * committed its request: its commit, or the rejection it committed ([RequestCheck.duplicateOf], what [Kernel.execute]
 * answers a retry by). False when it would refuse it instead: its caller is out of the scope [existing]'s aggregate had,
 * or of what its access policy lets that caller read, or the request id is another command's or another aggregate's.
 *
 * Admission asks before it lets a command its validators refuse by now go on to be answered (#10852): only a true answer
 * may tell its sender that the request committed. Nothing is decided, loaded or appended for the command, and it says
 * nothing of one whose request committed nothing.
 *
 * What cannot be told, as a store that fails, a history the log lost a part of, or a committed command type this
 * release does not know ([UndecidedRetryException], #11246), is thrown, never false: the request did commit, so no
 * refusal may say that it did not.
 */
@InternalWowApi
suspend fun Kernel.retries(model: AggregateModel<*>, admitted: Command<*>, existing: EventStreamRecord): Boolean {
    val type = model.findCommandType(admitted.body.javaClass) ?: return false
    return duplicateOf(model, admitted, type, existing) != null
}

/**
 * What this kernel answers [retry] by [existing] alone, the stream its request committed on its aggregate, of [model]:
 * the commit, or the rejection it committed; null when [retry]'s caller may not be told of it, as [retries] decides.
 * Admission answers a request so when its transformer makes something else of it by now (#10876), so [retry]'s body is
 * not read: the command is the one [existing] records, one [model] decides no more too.
 */
@InternalWowApi
suspend fun Kernel.answerOf(
    model: AggregateModel<*>,
    retry: Command<*>,
    existing: EventStreamRecord,
): CommandOutcome? {
    val type = model.findCommandType(existing.commandType) ?: CommandType(existing.commandType, retry.body.javaClass)
    return duplicateOf(model, retry, type, existing)
}

private suspend fun Kernel.duplicateOf(
    model: AggregateModel<*>,
    admitted: Command<*>,
    type: CommandType,
    existing: EventStreamRecord,
): CommandOutcome? {
    val check = checks.of(model, decider = null, admitted.narrowedTo(model), type, lease = null)
    return when (val answer = check.duplicateOf(existing)) {
        is CommandOutcome.AlreadyCommitted -> answer
        is CommandOutcome.Rejected -> answer.takeIf { it.duplicate }
        is CommandOutcome.Unknown -> throw RetryCheckUnknownException(answer.cause)
        else -> null
    }
}

/**
 * [Kernel.retries], [Kernel.answerOf] or admission's request lookup could not determine whether a committed stream
 * answers a refused command as its duplicate (for example, a non-transient lookup error or lost aggregate history): the
 * request may have committed, so admission must never answer a refusal. Uses a fixed value-free message (#6796).
 */
@InternalWowApi
class RetryCheckUnknownException(cause: Throwable) : RuntimeException("The retry check could not be decided.", cause)

private val logger = KotlinLogging.logger(Kernel::class.java.name)
