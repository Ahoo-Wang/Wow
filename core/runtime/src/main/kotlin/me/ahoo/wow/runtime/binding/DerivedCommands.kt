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

package me.ahoo.wow.runtime.binding

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import me.ahoo.wow.api.aggregate.AggregateIdSource
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.kernel.RefusedCommand
import me.ahoo.wow.kernel.RetryCheckUnknownException
import me.ahoo.wow.runtime.admission.AdmissionIdentity
import me.ahoo.wow.runtime.admission.AdmittedCommand
import me.ahoo.wow.runtime.admission.ServiceCommandAdmission
import me.ahoo.wow.runtime.admission.UnprovenRefusalException
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.runtime.cluster.ReplyTo
import me.ahoo.wow.runtime.command.CommandSender
import me.ahoo.wow.runtime.node.CommandOutcomeStatus
import me.ahoo.wow.runtime.node.TriggeredCommand
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.busyOf
import me.ahoo.wow.runtime.wait.toError
import me.ahoo.wow.spi.Fatals
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.wait.WaitContext

/**
 * Executes the commands a saga derived from an entry on the aggregates of
 * its own bounded context, the [models], through that context's [coordinator], which routes each to the owner of its
 * partition as it routes an admitted command:
 *
 * - **Each settled on its own**: every command is executed, whatever another's outcome; the saga's handling is done once
 *   every one is committed (or changed nothing, or was already committed by an earlier execution of the same commit),
 *   rejected, or, for another context, acknowledged by the broker. The commands of a context are committed in its own
 *   log, so they need not wait beyond COMMITTED.
 * - **Order per target only**: the commands to one aggregate are executed in the order the saga derived them; those to
 *   different aggregates run concurrently, at most [MAX_CONCURRENT_TARGETS] at once. One saga entry may derive many
 *   (a recompilation of every dataset that reads a source): the bound keeps one entry from taking the node's whole
 *   in-flight budget ([me.ahoo.wow.runtime.ExecutorOptions.maxInFlight], 4,096 by default) with its fan-out, so the
 *   other subscriptions' entries keep theirs, while it still overlaps the commits of different partitions.
 * - **Wait chains**: when the entry's wait context waits for this saga next ([waitOf]), the commands carry the rest of
 *   the chain on ([WaitContext.derived]): [WaitCoordinator.forward] signals their own hops to the waiting node, and the
 *   saga's hop, signalled by the subscription with their ids, is complete once each of them reached the next hop; with
 *   none derived, it is complete at once.
 * - **Validation**: a command of its own context is checked by the node's validators ([admission]) before it runs, as the gateway
 *   checks an admitted one: one they find violations in is routed into the aggregate's lane to prove
 *   [FrameworkCodes.COMMAND_INVALID] at `COMMITTED` (or return an earlier commit, #11185); an id-less creation voids
 *   its request id atomically, while an unlocatable command retries as unknown and parks.
 *   One to another context is checked there, at the target's intake.
 * - **Rejections** are business outcomes: a rejected command does not stop the others. The result lists each one
 *   ([Executed.rejected]), in the order the saga derived them, and each goes to the saga's `@OnRejected` handler on its
 *   own ([SagaReceipts]), as the receipt of a rejection by another context does; nothing is retried for it.
 * - **Commits** of its own context: the result lists each command committed (or already committed, or unchanged)
 *   with its outcome ([Executed.committed]), for the saga's `@OnCommitted` handler.
 * - **Creations without an id**: a command of its own context that names no aggregate
 *   ([me.ahoo.wow.api.aggregate.AggregateRef.isAssigned]) takes its id from the context's creation ids ([admission]) before it runs: the id its
 *   request already created or claimed, else a new one from its aggregate type's generator, claimed. One to another
 *   context takes it there, at the target's intake. One to an aggregate whose id is its owner's, of any context, has
 *   its owner's before it is executed or sent ([addressed]), and is rejected without one, as
 *   [FrameworkCodes.COMMAND_MALFORMED] ([AdmissionIdentity.unaddressed]), the answer admission gives its request: no
 *   aggregate decides it, and it is not retried. So is one that names no aggregate and does not create one, a
 *   schedule's included: "`<command type>` needs an aggregate id.", as the gateway refuses its request.
 * - **Other contexts**: the commands to aggregates of contexts outside the saga's own are sent
 *   to their contexts' command topics through the sender ([CommandSender.sendAll]), those of one topic as one batch, and
 *   are done once the broker has acknowledged them, a durable ACCEPTED; its outcome is the target's, and a rejection comes back as a receipt to the [ReplyTo] the caller gives
 *   it. It carries [wait] on, so the target signals the waiting node as this context would.
 * - **Scope**: a derived command is not checked against the caller's scope on an existing target; the
 *   root command was authorized at its admission. Each carries a causation, so the kernel tells it from a caller's
 *   ([me.ahoo.wow.kernel.isDerived]): one a handler built without it is given itself as its root.
 * - **Backpressure**: a command the node refused as busy (its lane full, or the node at its most commands in flight)
 * fails the handling with a [me.ahoo.wow.runtime.CommandBusyException], which the subscription
 *   retries after a backoff without spending its retry budget.
 * - **Technical failures** fail the handling: a command whose outcome is contended or unknown, or that the executor
 *   did not take (the node closing), a command the broker
 *   did not acknowledge, one to another context with no sender (a node without a command transport), and one to an
 *   aggregate type its own context does not have. The subscription retries the handling, which derives the same
 *   requests again, then parks the aggregate.
 */
internal class DerivedCommands(
    models: Collection<AggregateModel<*>>,
    private val coordinator: WaitCoordinator,
    private val sender: CommandSender? = null,
    /** The context's admission ([me.ahoo.wow.runtime.node.ContextNode.admission]): the tenant, validation and id. */
    private val admission: ServiceCommandAdmission,
    /** Optional per-invocation decision clock override propagated to every executed derived command. */
    private val decidedAt: Long? = null,
) {
    private val models: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }
    private val contexts: Set<String> = models.mapTo(HashSet()) { it.type.context }

    /** Whether one of the context's models decides the commands of [type]: a command to it stays in the context. */
    fun decides(type: AggregateType): Boolean = models[type] != null

    /**
     * [command] to the aggregate it goes to, as far as that is known before it runs: one that names none, of a type
     * whose id is its owner's as its model or its contract says, takes its owner's ([AdmissionIdentity.toItsOwners]).
     * The one place that decides it for a derived command, before anything groups, filters
     * ([me.ahoo.wow.runtime.node.ScheduleOps]), keys or partitions ([CommandSender.sendAll]) it by its aggregate:
     * later, it would lose its place among the others to that aggregate (#10653). Its request id, derived before,
     * stays. One that still names none is a creation given its id as it runs, or is refused then
     * ([AdmissionIdentity.unaddressed]).
     */
    fun addressed(command: Command<*>): Command<*> {
        val type = command.ref.type
        val owned = !command.ref.isAssigned &&
            (models[type]?.idSource ?: sender?.idSourceOf(type)) == AggregateIdSource.OWNER
        return if (owned) AdmissionIdentity.toItsOwners(command) ?: command else command
    }

    /**
     * Executes every one of [commands], derived by an execution of the [acting] tenant (its commit's, its receipt's or
     * its job instance's), with [wait] when the saga's hop is waited for; returns the ids of those it executed, in the
     * order they were derived, those that were rejected and those of its own context it committed. A command to another
     * context is sent with the [replyTo] its receipt goes to, if any.
     */
    suspend fun execute(
        commands: List<Command<*>>,
        acting: String,
        wait: WaitContext?,
        replyTo: (Command<*>) -> ReplyTo? = { null },
    ): Executed {
        // The kernel derives each command in its chain: it carries the causation of the commit it answers.
        val derived = commands.map { withDecidedAt(addressed(it)) }
        val (local, remote) = derived.indices.partition { models[derived[it].ref.type] != null }
        val outcomes = arrayOfNulls<Outcome>(derived.size)
        coroutineScope {
            if (remote.isNotEmpty()) {
                launch {
                    send(remote.map { derived[it] }, acting, wait, replyTo)
                    remote.forEach { outcomes[it] = Outcome(derived[it].id) }
                }
            }
            inTurn(derived, local, acting) { outcomes[it] = executeHere(derived[it], acting, wait) }
        }
        val settled = outcomes.map { checkNotNull(it) }
        return Executed(
            executed = settled.map { it.id },
            rejected = settled.mapNotNull { it.rejected },
            committed = settled.mapNotNull { it.committed },
        )
    }

    /**
     * Executes [commands] for a manual ops trigger, recording every command's full outcome (including technical
     * failures, non-fatal [Error]s, and local cancellations instead of throwing) so the caller receives a complete
     * report of every derived command. Fatal JVM errors ([Fatals.isFatal]) and the caller's own cancellation still
     * propagate. Remote commands that fail before any broker send (missing transport, unknown command contract, or an
     * aggregate type of this context not hosted here) report [FrameworkCodes.COMMAND_FAILED]; unacknowledged broker
     * sends report [FrameworkCodes.COMMAND_UNKNOWN] since the message may have been written (#10562).
     */
    suspend fun executeDetailed(
        commands: List<Command<*>>,
        acting: String,
        replyTo: (Command<*>) -> ReplyTo? = { null },
    ): DetailedExecuted {
        val derived = commands.map { withDecidedAt(addressed(it)) }
        val (local, remote) = derived.indices.partition { models[derived[it].ref.type] != null }
        val results = arrayOfNulls<DetailedOutcome>(derived.size)
        coroutineScope {
            if (remote.isNotEmpty()) {
                launch { sendRemoteDetailed(derived, remote, acting, replyTo, results) }
            }
            inTurn(derived, local, acting) { results[it] = executeHereDetailed(derived[it], acting) }
        }
        val settled = results.map { checkNotNull(it) }
        return DetailedExecuted(
            commands = settled.map { it.reported },
            rejected = settled.mapNotNull { it.rejected },
            committed = settled.mapNotNull { it.committed },
        )
    }

    private suspend fun sendRemoteDetailed(
        derived: List<Command<*>>,
        remote: List<Int>,
        acting: String,
        replyTo: (Command<*>) -> ReplyTo?,
        results: Array<DetailedOutcome?>,
    ) {
        val toSend = ArrayList<Triple<Int, Command<*>, String>>(remote.size)
        for (index in remote) {
            val command = derived[index]
            val prepared = prepareRemote(command)
            if (prepared.failure != null) {
                results[index] = prepared.failure
            } else {
                toSend += Triple(index, command, checkNotNull(prepared.type))
            }
        }
        if (toSend.isEmpty()) return
        val transport = checkNotNull(sender)
        toSend.groupBy { (_, command, _) -> command.ref.type.context }.values.forEach { batch ->
            sendRemoteBatch(transport, batch, acting, replyTo, results)
        }
    }

    private fun prepareRemote(command: Command<*>): PreparedRemote {
        val fallbackType = "${command.ref.type}.${command.body.javaClass.simpleName}"
        if (command.ref.type.context in contexts) {
            val message =
                "A saga derived ${command.id} for ${command.ref}, an aggregate type its context does not have."
            return PreparedRemote(
                failure = failed(command, fallbackType, command.ref, ErrorInfo(FrameworkCodes.COMMAND_FAILED, message)),
            )
        }
        val transport = sender
        if (transport == null) {
            val message = "A saga derived ${command.id} for ${command.ref}, of the context " +
                "${command.ref.type.context}: a command across contexts goes through the command topic, " +
                "and this node has no command transport."
            return PreparedRemote(
                failure = failed(command, fallbackType, command.ref, ErrorInfo(FrameworkCodes.COMMAND_FAILED, message)),
            )
        }
        val type = try {
            transport.typeOf(command)
        } catch (failure: IllegalStateException) {
            return PreparedRemote(
                failure = failed(
                    command,
                    fallbackType,
                    command.ref,
                    ErrorInfo(FrameworkCodes.COMMAND_FAILED, checkNotNull(failure.message)),
                ),
            )
        }
        return PreparedRemote(type = type)
    }

    // Broker send errors report COMMAND_UNKNOWN because writes may have landed.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun sendRemoteBatch(
        transport: CommandSender,
        batch: List<Triple<Int, Command<*>, String>>,
        acting: String,
        replyTo: (Command<*>) -> ReplyTo?,
        results: Array<DetailedOutcome?>,
    ) {
        val acknowledged = try {
            transport.sendAll(batch.map { (_, command, _) -> command to replyTo(command) }, null, acting)
            true
        } catch (thrown: Throwable) {
            if (Fatals.isFatal(thrown)) throw thrown
            currentCoroutineContext().ensureActive()
            false
        }
        batch.forEach { (index, command, type) ->
            results[index] = if (acknowledged) {
                DetailedOutcome(TriggeredCommand(command.id, type, command.ref, CommandOutcomeStatus.SENT))
            } else {
                failed(
                    command,
                    type,
                    command.ref,
                    ErrorInfo(
                        FrameworkCodes.COMMAND_UNKNOWN,
                        "The command topic did not acknowledge the command; whether it was written is unknown.",
                    ),
                )
            }
        }
    }

    private class PreparedRemote(val type: String? = null, val failure: DetailedOutcome? = null)

    /**
     * Launches [execute] for each of [local], the indices of the commands of [derived] to the context's own aggregates:
     * those to one aggregate in turn, in the tenant each is sent in, in the order they were derived. A creation without
     * an id is a target of its own until it has one, and so is one refused for its tenant.
     */
    private fun CoroutineScope.inTurn(
        derived: List<Command<*>>,
        local: List<Int>,
        acting: String,
        execute: suspend (Int) -> Unit,
    ) {
        val targets = Semaphore(MAX_CONCURRENT_TARGETS)
        local.groupBy { admission.targetOf(derived[it], acting)?.takeIf { ref -> ref.isAssigned } ?: it }
            .values.forEach { indices -> launch { targets.withPermit { indices.forEach { execute(it) } } } }
    }

    @Suppress("TooGenericExceptionCaught") // Whatever its admission failed with, the report lists the command.
    private suspend fun executeHereDetailed(derived: Command<*>, acting: String): DetailedOutcome {
        val model = models.getValue(derived.ref.type)
        val commandType = try {
            model.commandType(derived.body.javaClass).name
        } catch (failure: IllegalArgumentException) {
            val fallbackType = "${derived.ref.type}.${derived.body.javaClass.simpleName}"
            val error = ErrorInfo(FrameworkCodes.COMMAND_FAILED, checkNotNull(failure.message))
            return failed(derived, fallbackType, derived.ref, error)
        }
        val (command, settlement) = try {
            admitAndForward(model, derived, acting, wait = null)
        } catch (failure: Throwable) {
            if (Fatals.isFatal(failure)) throw failure
            currentCoroutineContext().ensureActive()
            logger.warn(failure) { "Derived command ${derived.id} on ${derived.ref} was neither admitted nor refused." }
            return failed(derived, commandType, derived.ref, notAdmitted(derived, failure))
        }
        val reported = reportedCommand(derived, command, settlement)
        if (settlement.failed) {
            // What a newer owner's status or an unproven ACCEPTED refusal says is unknown (#10379, #11185).
            val error = settlement.committed.error.takeIf { settlement.committed.status == CommandResult.Status.FAILED }
                ?: ErrorInfo(FrameworkCodes.COMMAND_UNKNOWN, unknownStatusOf(reported, settlement))
            return failed(reported, commandType, settlement.committed.ref, error)
        }
        settlement.rejection?.let { rejection ->
            val error = settlement.committed.error ?: rejection.toError()
            return DetailedOutcome(
                TriggeredCommand(
                    reported.id,
                    commandType,
                    settlement.committed.ref,
                    CommandOutcomeStatus.REJECTED,
                    version = settlement.committed.version,
                    error = error,
                ),
                rejected = Rejected(reported, rejection, commandType, settlement.committed.version, error.violations),
            )
        }
        val status = when {
            settlement.committed.duplicate -> CommandOutcomeStatus.DUPLICATE
            settlement.outcome is CommandOutcome.Unchanged -> CommandOutcomeStatus.UNCHANGED
            else -> CommandOutcomeStatus.COMMITTED
        }
        return DetailedOutcome(
            TriggeredCommand(
                reported.id,
                commandType,
                settlement.committed.ref,
                status,
                version = settlement.committed.version,
            ),
            committed = Committed(reported, commandType, settlement.committed),
        )
    }

    /** The outcome of [command], of [commandType], on [ref]: neither committed nor rejected, for [error]. */
    private fun failed(command: Command<*>, commandType: String, ref: AggregateRef, error: ErrorInfo) =
        DetailedOutcome(TriggeredCommand(command.id, commandType, ref, CommandOutcomeStatus.FAILED, error = error))

    /**
     * The error of [derived], whose admission gave no answer: it failed with [failure], a store it could not read (its
     * request's lookup), or something that threw, named by its class alone, since its message may carry values (#6796).
     * An earlier execution may have committed it, so it is unknown, not one that committed nothing.
     */
    private fun notAdmitted(derived: Command<*>, failure: Throwable): ErrorInfo =
        if (failure is StorageUnavailableException) {
            ErrorInfo(FrameworkCodes.STORAGE_UNAVAILABLE, failure.message ?: "A store is unavailable.")
        } else {
            val root = if (failure is RetryCheckUnknownException) failure.cause ?: failure else failure
            val message = "The outcome of ${derived.id} on ${derived.ref} is not known: ${root.javaClass.name}."
            ErrorInfo(FrameworkCodes.COMMAND_UNKNOWN, message)
        }

    private fun withDecidedAt(command: Command<*>): Command<*> =
        if (decidedAt != null && command.decidedAt == null) command.copyWith(decidedAt = decidedAt) else command

    private class DetailedOutcome(
        val reported: TriggeredCommand,
        val rejected: Rejected? = null,
        val committed: Committed? = null,
    )

    internal data class DetailedExecuted(
        val commands: List<TriggeredCommand>,
        val rejected: List<Rejected>,
        val committed: List<Committed>,
    )

    /**
     * Executes [derived], a command of the saga's own context derived for the [acting] tenant, through its partition's
     * owner.
     */
    private suspend fun executeHere(derived: Command<*>, acting: String, wait: WaitContext?): Outcome {
        val model = models.getValue(derived.ref.type)
        val commandType = model.commandType(derived.body.javaClass).name
        val (command, settlement) = admitAndForward(model, derived, acting, wait)
        val reported = reportedCommand(derived, command, settlement)
        failureOf(reported, settlement)?.let { throw it }
        settlement.rejection?.let { rejection ->
            val violations = settlement.committed.error?.violations.orEmpty()
            return Outcome(
                reported.id,
                rejected = Rejected(reported, rejection, commandType, settlement.committed.version, violations),
            )
        }
        return Outcome(reported.id, committed = Committed(reported, commandType, settlement.committed))
    }

    /** Preserves [derived]'s domain body class (for `@OnRejected`/`@OnCommitted` dispatch) when routed as [RefusedCommand]. */
    private fun reportedCommand(derived: Command<*>, routed: Command<*>, settlement: Settlement): Command<*> =
        if (routed.body is RefusedCommand) {
            val target = settlement.committed.ref.takeIf { it.isAssigned } ?: routed.ref
            derived.copyWith(ref = target)
        } else {
            routed
        }

    private suspend fun admitAndForward(
        model: AggregateModel<*>,
        derived: Command<*>,
        acting: String,
        wait: WaitContext?,
    ): Pair<Command<*>, Settlement> = when (val admitted = admission.admit(model, derived, acting, coordinator)) {
        is AdmittedCommand.Run -> admitted.command to coordinator.forward(model, admitted.command, wait)
        is AdmittedCommand.Answered ->
            admitted.command to coordinator.answered(model, admitted.command, wait, admitted.known)

        is AdmittedCommand.Refused -> throw UnprovenRefusalException(admitted.error.code)
    }

    /** What executing one command came to: its id, and its rejection or its commit of this context. */
    private class Outcome(val id: String, val rejected: Rejected? = null, val committed: Committed? = null)

    /**
     * Sends [commands], to aggregates of other contexts, derived for the [acting] tenant, to their command topics and
     * waits for the broker: each target decides the tenant of its own type from it.
     */
    private suspend fun send(
        commands: List<Command<*>>,
        acting: String,
        wait: WaitContext?,
        replyTo: (Command<*>) -> ReplyTo?,
    ) {
        commands.forEach { command ->
            check(command.ref.type.context !in contexts) {
                "A saga derived ${command.id} for ${command.ref}, an aggregate type its context does not have."
            }
        }
        val sender = checkNotNull(sender) {
            val command = commands.first()
            "A saga derived ${command.id} for ${command.ref}, of the context ${command.ref.type.context}: a command " +
                "across contexts goes through the command topic, and this node has no command transport."
        }
        sender.sendAll(commands.map { it to replyTo(it) }, wait, acting)
    }

    /**
     * Why [settlement] fails the saga, or null when [command] is settled: committed, unchanged, already committed or
     * rejected, here or on its partition's owner.
     */
    private fun failureOf(command: Command<*>, settlement: Settlement): Exception? {
        if (!settlement.failed) {
            return null
        }
        // A busy node is backpressure, which the subscription retries and throttles.
        settlement.busyOf(command)?.let { return it }
        val error = settlement.committed.error
        val message = when {
            settlement.committed.status == CommandResult.Status.UNKNOWN || settlement.unprovenRejection ->
                unknownStatusOf(command, settlement)

            else ->
                "The derived command ${command.id} on ${command.ref} failed: ${error?.code} ${error?.message}" +
                    settlement.cause?.let { " (${it.javaClass.name})" }.orEmpty()
        }
        // With its code, so the subscription tells backpressure (`wow.wait.timeout`) from an outage or a defect. Its
        // cause is named by its class alone: the message is a caller's answer, which a parked reason keeps, and the
        // cause's own message may carry the values it failed on (#6796); the cause itself goes with it, to the log.
        return InProcessCommandClient.problemOf(settlement.committed, message, settlement.failure)
    }

    private fun unknownStatusOf(command: Command<*>, settlement: Settlement): String = if (settlement.unprovenRejection) {
        "The derived command ${command.id} on ${command.ref} was refused before its aggregate's lane " +
            "(${settlement.committed.error?.code}): whether it committed is unknown."
    } else {
        "The derived command ${command.id} on ${command.ref} ended with a status this node does not know: " +
            "whether it committed is unknown."
    }

    /**
     * What [execute] did: the ids of the commands it [executed], every one, in the order they were derived; those that
     * were [rejected], and those of its own context it [committed], each in that order.
     */
    data class Executed(
        val executed: List<String>,
        val rejected: List<Rejected> = emptyList(),
        val committed: List<Committed> = emptyList(),
    )

    /**
     * The derived [command] of its own context, of the full type name [commandType], was committed (or had been, or
     * changed nothing) with [result] at its `committed` hop.
     */
    data class Committed(val command: Command<*>, val commandType: String, val result: CommandResult) {
        /**
         * The commit as the saga's `@OnCommitted` handler takes it, from the saga's [execution] that
         * derived it: on the aggregate the result names, the one a creation without an id got.
         */
        fun toReceipt(execution: ExecutionId): CommandReceipt.Committed<Any> = CommandReceipt.Committed(
            commandId = command.id,
            commandType = commandType,
            ref = result.ref,
            version = checkNotNull(result.version) { "A committed command's result carries its version." },
            result = result,
            causation = checkNotNull(command.causation) { "A derived command carries its causation." },
            executionId = execution,
            operator = command.operator,
            scope = command.scope,
            headers = RequestFacts.propagatedOf(command.headers),
        )
    }

    /**
     * The derived [command], of the full type name [commandType], was refused with [rejection], answered at [version]
     * ([CommandReceipt.Rejected.version]); refused as invalid, with the [violations] the node's validators found.
     */
    data class Rejected(
        val command: Command<*>,
        val rejection: Rejection,
        val commandType: String,
        val version: Int? = null,
        val violations: List<Violation> = emptyList(),
    ) {
        /** The error a wait at the saga's hop ends with. */
        val error: ErrorInfo
            get() = ErrorInfo(rejection.code, rejection.message, violations, rejection.extensions)

        /** The rejection as the saga's `@OnRejected` handler takes it, from the saga's [execution] that derived it. */
        fun toReceipt(execution: ExecutionId): CommandReceipt.Rejected<Any> = CommandReceipt.Rejected(
            commandId = command.id,
            commandType = commandType,
            ref = command.ref,
            error = error,
            causation = checkNotNull(command.causation) { "A derived command carries its causation." },
            executionId = execution,
            operator = command.operator,
            scope = command.scope,
            headers = RequestFacts.propagatedOf(command.headers),
            version = version,
        )
    }

    companion object {
        /** The most aggregates the commands of one execution are executed on at once. */
        const val MAX_CONCURRENT_TARGETS: Int = 16

        private val logger = KotlinLogging.logger {}

        /**
         * The wait context the commands a saga named [subscription] of [context] derives from an entry carry on: the
         * rest of the entry's chain ([WaitContext.derived]) when its next hop is this saga; otherwise null.
         */
        @JvmStatic
        fun waitOf(entryWait: WaitContext?, context: String, subscription: String): WaitContext? =
            waitOf(entryWait, context, setOf(subscription))

        /**
         * The wait context the commands a saga matching any of [subscriptions] of [context] derives from an entry
         * carry on: the rest of the entry's chain ([WaitContext.derived]) when its next hop is any of [subscriptions]
         * (the shared subscription name or one of its member names); otherwise null.
         */
        internal fun waitOf(entryWait: WaitContext?, context: String, subscriptions: Set<String>): WaitContext? {
            val next = entryWait?.nextHandled ?: return null
            val ours = next.subscription in subscriptions && (next.context == null || next.context == context)
            return if (ours) entryWait.derived() else null
        }
    }
}

/**
 * Commands a saga derived were [rejected], and the saga has no `@OnRejected` handler for them, or commands its handler
 * derived to compensate were rejected in turn: the aggregate parks once, at once, without a retry, listing every one of
 * them, and a wait at the saga's hop ends REJECTED with the first rejection.
 */
internal class DerivedCommandRejectedException(val rejected: List<Pair<Command<*>, Rejection>>) :
    HandlingRejectedException(rejected.first().second.toError(), messageOf(rejected)) {
    /** The first rejected command. */
    val command: Command<*> get() = rejected.first().first

    /** The first rejection. */
    val rejection: Rejection get() = rejected.first().second

    private companion object {
        fun messageOf(rejected: List<Pair<Command<*>, Rejection>>): String {
            require(rejected.isNotEmpty()) { "At least one derived command was rejected." }
            if (rejected.size == 1) {
                val (command, rejection) = rejected.single()
                return "The derived command ${command.id} on ${command.ref} was rejected: " +
                    "${rejection.code} ${rejection.message}"
            }
            val each = rejected.joinToString("; ") { (command, rejection) ->
                "${command.id} on ${command.ref}: ${rejection.code} ${rejection.message}"
            }
            return "${rejected.size} derived commands were rejected: $each."
        }
    }
}

/** The rejections of [this], as a [DerivedCommandRejectedException] parks them, or null when none was rejected. */
internal fun List<DerivedCommands.Rejected>.parking(): DerivedCommandRejectedException? =
    takeIf { it.isNotEmpty() }?.let { rejected ->
        DerivedCommandRejectedException(
            rejected.map { it.command to it.rejection }
        )
    }
