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

package me.ahoo.wow.runtime.command

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withPermit
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.DecideTimeoutException
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.runtime.InFlightLimit
import me.ahoo.wow.runtime.admission.CallerRefusal
import me.ahoo.wow.runtime.admission.CreationIds
import me.ahoo.wow.runtime.admission.ServiceCommandAdmission
import me.ahoo.wow.runtime.client.InProcessCommandClient
import me.ahoo.wow.runtime.cluster.ClusterCodec
import me.ahoo.wow.runtime.cluster.CommandWire
import me.ahoo.wow.runtime.cluster.WireCommand
import me.ahoo.wow.runtime.ledger.LedgerCommands
import me.ahoo.wow.runtime.node.NodeTopics
import me.ahoo.wow.runtime.node.ParkedOps
import me.ahoo.wow.runtime.node.SourceTopics
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.SourcedEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.runtime.wait.ResultCodes
import me.ahoo.wow.runtime.wait.Settlement
import me.ahoo.wow.runtime.wait.WaitCoordinator
import me.ahoo.wow.runtime.wait.busyOf
import me.ahoo.wow.runtime.wait.toError
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.observation.trace
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.TopicAdmin
import me.ahoo.wow.spi.transport.TopicMessage
import me.ahoo.wow.spi.transport.TopicProducer
import me.ahoo.wow.spi.transport.TransportUnavailableException
import me.ahoo.wow.spi.wait.WaitContext
import java.time.Clock
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The command intake of one bounded [context]: the subscription [NAME] of its
 * command topic, run by the owners of the context's log partitions, each over the command partition of the same
 * number, so a command is executed where its aggregate's log partition is owned, with no forwarding.
 *
 * Before a command runs, in this order, the first step that refuses answering it as 2 says below, before any aggregate
 * decides it and with nothing appended:
 *
 * - its aggregate type and its command type, resolved from the record ([unhandled]); a caller's request a relaying
 *   node marked as one ([CommandWire.relayed]) for an internal command (`@InternalCommand`) is a command type the
 *   context does not have (#7676);
 * - a record whose caller is a service acting as itself, malformed when it is marked as a relayed caller's request, and
 *   another service's otherwise held to `wow.callers` (`CallPermits`, #7741);
 * - a caller's request a relaying node marked as one, refused for a platform role outside `(platform)` (#7786);
 * - a command that carries a caller, admitted by this node's tenant policy and reserved targets, as its port admits
 *   that caller ([ServiceCommandAdmission.callerRefusalOf], #7676);
 * - a caller's request a relaying node marked as one, authorized by this node's command authorizer, told that the
 *   caller is one a calling service vouches for ([me.ahoo.wow.runtime.admission.CommandAction.vouched]), in the tenant
 *   and scope that admission decided (#7739). The relaying node's own authorizer decided it too; a record no relaying
 *   node marked (the service's own topic-routed command, a saga's, a timer's, a producer's, an older relaying node's)
 *   is not authorized here;
 * - its body, read as its command type, and its fields, as the command and its caller take them
 *   ([FrameworkCodes.COMMAND_MALFORMED], #8089);
 * - its tenant, its aggregate id and the node's validators ([ServiceCommandAdmission.refusalOf]);
 * - a creation that names no aggregate given its id, the one store read of these steps ([ServiceCommandAdmission.assign]).
 *
 * For each command, in its aggregate's lane (one aggregate's commands in order, different aggregates in parallel):
 *
 * 1. **Execute** it through the context's [coordinator] ([WaitCoordinator.forward]) with the wait context its
 *    envelope carries, a creation that names no aggregate given its id first by the context's creation ids ([admission]): the id its request
 *    committed or claimed, so every copy of one request targets one aggregate, a copy handled again after a forward
 *    that failed while its owner was still deciding included. The kernel deduplicates by request id, so a command
 *    delivered twice, or sent twice by a saga that retried, is not committed again; the waiting node is signalled as
 *    for a saga's command.
 * 2. **Settle** the outcome: committed, a duplicate or no change is done; when the command asks for the receipt of its
 *    commit ([me.ahoo.wow.runtime.cluster.ReplyTo.committed]), the receipt, a [CommandReceipt.Committed] with
 *    the aggregate, its version and the command's result, no state, is sent to `wow.<replyTo.context>.receipts` and
 *    acknowledged by the broker **before** the entry completes, in the same order as a rejection's below. A duplicate
 *    request answers with the original aggregate and version again, the result marked `duplicate`;
 *    the saga drops the copy by the command id. A receipt carries the command's wait context past its commit, so a
 *    chain whose next hop is the saga's `@OnCommitted` handler goes on through it. A rejection is a business outcome:
 * it is not retried nor parked, and nothing is written to the log; when the command says where to reply
 *    ([CommandWire.replyTo]), the receipt, a [CommandReceipt.Rejected], is sent to `wow.<replyTo.context>.receipts` and
 *    acknowledged by the broker **before** the entry completes, so the checkpoint never passes a rejection whose
 *    receipt is not durable. A crash in between handles the command again from the checkpoint, and a rejection again
 *    sends its receipt again, which the sender drops by the command id. Nothing holds the rejection, so the
 *    aggregate's next command on the topic waits until the checkpoint is stored past it ([HandledEntry.unrecorded],
 *    #7803): no command of the topic commits before the rejected one could be read again, which is then decided on the
 *    state it was rejected on. A commit that reaches the aggregate another way is not held: a request at the port for
 *    a type not routed through the topic, a command a saga or a timer of this service derives in process, a forward
 *    from another node; a command read again after one is decided on the state it finds, as a command sent again is.
 *    The next command waits so after one that changed nothing too, and after one refused or failed before any
 *    aggregate decided it.
 * 3. **Technical failures** throw: a contended or unknown outcome, an executor that is closing, a store that is down,
 *    a receipt the broker does not acknowledge. The subscription retries them, then parks the aggregate in the
 *    context's failure ledger under [NAME], at the command's offset
 *    ([me.ahoo.wow.spi.ledger.ParkedAggregate.fromPosition]); its later commands wait until it is retried or skipped.
 *    The wait of the command it parked, and of each command held behind it, ends FAILED parked ([parked], [held]).
 *    A receipt the broker does not acknowledge is told apart by whether the broker answers the node ([sendReceipt]):
 *    when it does not, the node's transport is out, and the partition pauses until it is back, parking nothing; when
 *    it does, the receipts topic the record names is missing, refuses the node's writes or has a partition that takes
 *    none, which only the commands that reply there meet: that command is retried, then parked as above, with a reason
 *    naming the topic ([UndeliverableReceiptException], #7804), counted toward no pause, so the partition's other
 *    aggregates go on however many fail so. Its retry, by an operator or the ledger's automatic ones, once the topic
 *    takes the receipt, handles the command again: a rejection is decided again, on the state its aggregate's later
 *    commands of the topic were held from unless a commit reached it another way (then it may commit, and sends a
 *    receipt only when the record asked for a commit's), and a commit, which the log holds, is answered as a
 *    duplicate, sending its receipt. A skip drops the receipt: the sender's saga never hears of the command.
 *
 * An aggregate type or command type the context does not know is the sender's mistake, or a contract the sender has
 * and this service does not yet: it is not this aggregate's failure, and parking it would hold its
 * later commands for an operator. Such a command is rejected as [FrameworkCodes.COMMAND_UNHANDLED], with its receipt as in 2
 * ([unhandled]). So is a caller's request a relaying node marked as one ([CommandWire.relayed]) for an internal command
 * (`@InternalCommand`), decided from its command type before anything else (#7676). A marked one is then held to the
 * service's platform roles (#7786), a command that carries a caller admitted by this node's tenant policy and reserved
 * targets, as its port admits that caller, and a marked one authorized by this node's authorizer
 * ([ServiceCommandAdmission.callerRefusalOf], #7676, #7739): a refusal of any is answered the same way, with its own code and words, before the body is read. An authorizer that fails fails that
 * request alone, FAILED through its wait ([answer]). A command whose body is not of its command type, a property the type does not have among them, is
 * rejected as [FrameworkCodes.COMMAND_MALFORMED], its violation naming the property, the same way: the body is read as a
 * port reads one, but for a property the type lacks that holds `null`, which is absent ([ClusterCodec.command]), never
 * committed without what it gave. So is one whose fields the command or its caller refuse, a negative expected
 * version or a caller with a blank tenant among them, with that type's own message (#8089); one whose id is blank,
 * which no result or receipt can name, is settled with one WARN line and nothing answered. A command whose body the
 * node's validators (the gateway's) find violations in is rejected as
 * [FrameworkCodes.COMMAND_INVALID], listing them, the same way and before any aggregate decides it ([ServiceCommandAdmission]), as the
 * gateway refuses an admitted one. So is a command that names no aggregate and cannot be given one, as
 * [FrameworkCodes.COMMAND_MALFORMED]: one that does not create its aggregate ("`<command type>` needs an aggregate
 * id.", as the gateway refuses its request), or one to an aggregate whose id is its owner's that has no owner.
 *
 * A command the node refuses as busy is backpressure, not a failure: the intake
 * throws a [me.ahoo.wow.runtime.CommandBusyException], which its subscription retries after a backoff without
 * spending its retry budget. The intakes of a node execute at most [InFlightLimit.intakes] commands at once, half its
 * in-flight bound, so a node that owns many partitions of a backlog leaves room for its callers, sagas and timers. A
 * command a schedule sent waits in its lane for its due time first ([awaitDue]).
 *
 * The checkpoint is the offset after the last command whose outcome is settled, every command before it settled too
 * (the subscription's contiguous low watermark), so a handover or a restart executes again at most what was in
 * flight, which the kernel deduplicates.
 *
 * The ledger's system commands (`wow.ledger.*`), which the ops context sends for an entry of this
 * service, are not the kernel's: [ledger] runs them on the node's parked entries, and settles them as above.
 */
@InternalWowApi
class CommandIntake internal constructor(
    private val context: String,
    models: Collection<AggregateModel<*>>,
    private val coordinator: WaitCoordinator,
    private val topics: SourceTopics,
    /** The context's admission ([me.ahoo.wow.runtime.node.ContextNode.admission]): the tenant, validation and id. */
    private val admission: ServiceCommandAdmission,
    private val ledger: LedgerCommands = LedgerCommands(ParkedOps { emptyList() }),
    /**
     * The node's in-flight bound, whose [InFlightLimit.intakes] bound the commands the intakes of all
     * its contexts execute at once.
     */
    private val limit: InFlightLimit = InFlightLimit(),
    /** The longest the intake waits for a scheduled command's due time before it runs it. */
    private val maxScheduleWait: Duration = DEFAULT_MAX_SCHEDULE_WAIT,
    private val clock: Clock = Clock.systemUTC(),
    /**
     * Whether it runs the ledger's system commands alone ([LEDGER_NAME]): the intake of a node that publishes its
     * failure ledger but takes no other command from its topic, so the operators' actions on its parked entries reach it.
     * It passes over every other command, which the node does not take, and starts at the end of the
     * topic: an action sent before it first ran is not run long after, on an entry parked again since.
     */
    private val ledgerOnly: Boolean = false,
) {
    private val models: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }
    private val producer: TopicProducer = requireNotNull(topics.producer) { "An intake sends receipts." }

    /** The intake's subscription, of every message of the command topic. */
    val subscription: Subscription = if (ledgerOnly) {
        Subscription.messages(LEDGER_NAME, context, StartFrom.END) { entry ->
            execute(entry.message as CommandWire, entry.transport?.wait, entry.position)
        }
    } else {
        Subscription.messages(NAME, context, parked = ::parked, held = ::held) { entry ->
            execute(entry.message as CommandWire, entry.transport?.wait, entry.position)
        }
    }

    /**
     * Executes [wire] with [wait] and settles its outcome, or throws a technical failure. It answers
     * [HandledEntry.UNRECORDED] when the command ended with nothing in the log that holds its outcome (#7803): a
     * rejection with no events, a command that changed nothing, a refusal or a failure before any aggregate decided it,
     * or an outcome this node did not see; its aggregate's next command on the topic then waits until the checkpoint is
     * stored past it, so the command is never decided again behind a later command of the topic. [at] is where the
     * record is in the topic, which a refusal that answers nothing names ([refuse]).
     */
    internal suspend fun execute(wire: CommandWire, wait: WaitContext?, at: LogPosition? = null): HandledEntry {
        if (wire.type.startsWith(LEDGER_PREFIX)) {
            executeLedger(wire, at)
            return HandledEntry.NOTHING
        }
        if (ledgerOnly) {
            return HandledEntry.NOTHING
        }
        val model = models[wire.ref.type]
            ?: return unhandled(wire, wait, at, "Context $context has no aggregate ${wire.ref.type}.")
        // A caller's request a relaying node marked as one, for an internal command, is one this context does not have
        // (#7676): decided from its command type first, so that no later answer says the command exists.
        val type = model.findCommandType(wire.type)?.takeUnless { wire.relayed && admission.internal(it) }
            ?: return unhandled(wire, wait, at, "${wire.ref.type} has no command type ${wire.type}.")
        // A caller's request is admitted as this node's port admits it, by its own policy (#7676), and one a relaying
        // node marked is authorized by this node's authorizer (#7739): before its body is read.
        admission.callerRefusalOf(model, type, wire)?.let { return answer(wire, wait, at, it) }
        val received = when (val read = ClusterCodec.command(type, wire)) {
            is WireCommand.Of -> sanitizeDecidedAt(wire, read.command)
            // The body is the sender's mistake, refused as a port refuses it: never committed without what it gave. So
            // is a field the command or its caller refuses (#8089): never thrown to be retried and then parked.
            is WireCommand.Malformed -> return refuse(wire, wait, at, read.error)
        }
        val relayed = admission.asItsCallers(model, received, wire.target, wire.actingTenant)
        // For the tenant its sender sent it for: without one, the tenant its ref names counts.
        admission.refusalOf(model, relayed, wire.actingTenant)?.let { return refuse(wire, wait, at, it) }
        // In its tenant; a creation that names no aggregate takes the id its request created, or a new one.
        val command = admission.assign(model, relayed, wire.actingTenant)
            ?: return refuse(wire, wait, at, CreationIds.voided(relayed.requestId))
        awaitDue(command)
        val settlement = limit.intakes.withPermit { coordinator.forward(model, command, wait) }
        // A receipt carries the rest of the command's chain on, past its commit.
        val next = wait?.afterCommitted()?.takeIf { it.remaining.isNotEmpty() }
        settlement.rejection?.let { rejection ->
            reply(wire.copyWith(ref = command.ref), rejection.toError(), next, settlement.committed.version)
            return handledOf(settlement)
        }
        // A busy node is backpressure: the subscription retries without spending its budget.
        settlement.busyOf(command)?.let { throw it }
        if (settlement.failed) {
            throw intakeFailureOf(wire.id, wire.ref, settlement)
        }
        replyCommitted(wire, settlement.committed, next)
        return handledOf(settlement)
    }

    /** Runs the `wow.ledger.*` record [wire]: its refusal is answered, unless its id is blank ([unkeyed], #8133). */
    // A relayed caller request never carries a decision clock override.
    private fun sanitizeDecidedAt(wire: CommandWire, command: Command<*>): Command<*> =
        if (wire.relayed && command.decidedAt != null) command.copyWith(decidedAt = null) else command

    private suspend fun executeLedger(wire: CommandWire, at: LogPosition?) {
        ledger.execute(wire)?.let { if (unkeyed(wire, at, it) == null) reply(wire, it, null) }
    }

    /**
     * What the intake did with a command settled as [settlement] says: recorded when the log holds its outcome under
     * its request key (a commit, a rejection committed with its events, a duplicate of either), which a handling of it
     * again meets; else [HandledEntry.UNRECORDED]: a rejection with no events or a command that changed nothing, which
     * a handling of it again decides on the state it then finds, and an outcome another node settled, which this one
     * cannot tell.
     */
    private fun handledOf(settlement: Settlement): HandledEntry = when (val outcome = settlement.outcome) {
        is CommandOutcome.Committed, is CommandOutcome.AlreadyCommitted -> HandledEntry.NOTHING
        is CommandOutcome.Rejected -> if (outcome.duplicate) HandledEntry.NOTHING else HandledEntry.UNRECORDED
        else -> HandledEntry.UNRECORDED
    }

    /**
     * Refuses [wire], of an aggregate type or a command type this context does not know, as
     * [FrameworkCodes.COMMAND_UNHANDLED]: a sender's mistake, or a contract the sender has and this service does
     * not yet, which no retry here mends. It is the sender's rejection, not a failure of the aggregate it names, so
     * the command is settled and that aggregate's later commands go on, once the checkpoint is stored past it. No aggregate decided it, so the wait ends
     * here: the node waiting on [wait], unless the wait has expired, is signalled the rejection at the first COMMITTED
     * hop its chain names before a HANDLED one, the context's when it names none. The receipt goes where [wire] says,
     * but unlike a decide function's rejection it carries neither the rest of the wait chain nor a version; the
     * sender's saga takes it in its `@OnRejected` handler, or parks there without one.
     */
    private suspend fun unhandled(
        wire: CommandWire,
        wait: WaitContext?,
        at: LogPosition?,
        message: String,
    ): HandledEntry =
        refuse(wire, wait, at, ErrorInfo(FrameworkCodes.COMMAND_UNHANDLED, message))

    /**
     * Refuses [wire] with [error] before any aggregate decides it, as [unhandled] says: the waiting node is signalled
     * the rejection while the wait lasts, and the receipt goes where [wire] says. Nothing holds the refusal: a handling
     * of [wire] again decides it again ([HandledEntry.UNRECORDED]). A record with a blank id is [unkeyed]: settled
     * with nothing answered.
     */
    private suspend fun refuse(
        wire: CommandWire,
        wait: WaitContext?,
        at: LogPosition?,
        error: ErrorInfo,
    ): HandledEntry {
        unkeyed(wire, at, error)?.let { return it }
        logger.warn { "Command ${wire.id} (${wire.type}) on ${wire.ref} is refused: ${error.code} ${error.message}" }
        wait?.takeUnless {
            it.expiredAt(
                clock.millis()
            )
        }?.let { coordinator.signal(it, unhandledResult(wire, it, error)) }
        reply(wire, error, null)
        return HandledEntry.UNRECORDED
    }

    /**
     * Answers [refusal] of [wire]: a refusal as [refuse] does. A failure of its authorizer ([CallerRefusal.failed],
     * #7739) fails that request alone, as [ServiceCommandAdmission.callerRefusalOf] says: the entry is settled, so
     * nothing is retried, paused or parked and the aggregate's later commands go on, once the checkpoint is past it; the waiting node is signalled
     * FAILED at the command's COMMITTED hop while the wait lasts, with the refusal's code, the cause logged at WARN; no
     * receipt is sent, as for any failure (a relayed caller's request asks for none). The port answers a store's outage
     * of its authorizer with the same code, and any other failure of it as an unexpected error, a 500 with no Wow code
     * (or an application mapper's), where this one is `wow.command.failed`; and it answers at admission, before
     * anything is accepted, so its caller whose plan ends at ACCEPTED sees the failure, where this one's does not.
     * Nothing holds the failure either ([HandledEntry.UNRECORDED]).
     */
    private suspend fun answer(
        wire: CommandWire,
        wait: WaitContext?,
        at: LogPosition?,
        refusal: CallerRefusal,
    ): HandledEntry {
        val cause = refusal.cause ?: return refuse(wire, wait, at, refusal.error)
        val error = refusal.error
        unkeyed(wire, at, error, cause)?.let { return it }
        logger.warn(cause) {
            "Command ${wire.id} (${wire.type}) on ${wire.ref} failed before it ran: ${error.code} ${error.message}"
        }
        wait?.takeUnless { it.expiredAt(clock.millis()) }?.let {
            coordinator.signal(it, unhandledResult(wire, it, error).copyWith(status = CommandResult.Status.FAILED))
        }
        return HandledEntry.UNRECORDED
    }

    /**
     * [HandledEntry.UNRECORDED] for [wire] refused with [error] when its id is blank (#8089), else null: a result and a
     * receipt name their command, so neither can be built, and nothing is answered; the record is settled, and its
     * aggregate's later commands go on. One WARN line names where it is ([at]), the blank field and the refusal's code,
     * never a value of the record (#7658), with the authorizer's failure as its [cause] when that is the refusal. A
     * blank request id alone is answered as any refusal is: neither the result nor the receipt holds it.
     */
    private fun unkeyed(
        wire: CommandWire,
        at: LogPosition?,
        error: ErrorInfo,
        cause: Throwable? = null,
    ): HandledEntry? {
        if (wire.id.isNotBlank()) {
            return null
        }
        val where = at?.let { "offset ${it.sequence - 1} of partition ${it.partition} of " }.orEmpty() +
            topics.commandsOf(context)
        logger.warn(cause) {
            "Settling the command record at $where with nothing answered: its id is blank, refused as ${error.code}."
        }
        return HandledEntry.UNRECORDED
    }

    /**
     * The intake parked [entry]'s command after its retries ([failure] the last one): a technical failure, which no
     * signal told its wait of, since the intake runs the command again until then (`InheritedWaits.forward`). The wait,
     * while it lasts, ends FAILED at the command's COMMITTED hop, [ResultCodes.SUBSCRIPTION_PARKED], as a subscription
     * that parks the aggregate it waits for ends it: the cause stays in the ledger and the logs.
     */
    private suspend fun parked(entry: SourcedEntry, failure: Throwable) {
        val wire = entry.message as? CommandWire ?: return
        val wait = waitOf(entry) ?: return
        logger.debug(failure) { "Wait ${wait.waitId} fails: $NAME parked the command ${wire.id} on ${wire.ref}." }
        failParked(
            wire,
            wait,
            "The command ${wire.id} on ${wire.ref} is parked by $NAME after its retries; the failure ledger has the cause.",
        )
    }

    /**
     * [entry]'s command is held behind an earlier command of its aggregate that the intake parked: it was not executed,
     * and runs once that one is retried or skipped. Its wait, while it lasts, ends as the parked command's does (#7324):
     * nothing else would tell it, its own hops coming only once it runs.
     */
    private suspend fun held(entry: SourcedEntry) {
        val wire = entry.message as? CommandWire ?: return
        val wait = waitOf(entry) ?: return
        failParked(
            wire,
            wait,
            "The command ${wire.id} on ${wire.ref} was not executed: it is held behind an earlier command of its " +
                "aggregate that $NAME parked, and runs once that one is retried or skipped. Retrying it with the same " +
                "request id is safe.",
        )
    }

    /** The wait [entry]'s command carries, while it lasts. */
    private fun waitOf(entry: SourcedEntry): WaitContext? =
        entry.transport?.wait?.takeUnless { it.expiredAt(clock.millis()) }

    /** Ends [wait], of [wire]'s command, FAILED [ResultCodes.SUBSCRIPTION_PARKED] at its COMMITTED hop with [message]. */
    private suspend fun failParked(wire: CommandWire, wait: WaitContext, message: String) {
        val error = ErrorInfo(ResultCodes.SUBSCRIPTION_PARKED, message)
        coordinator.signal(wait, unhandledResult(wire, wait, error).copyWith(status = CommandResult.Status.FAILED))
    }

    /** The REJECTED result of [wire], refused with [error] before any decide function, at [wait]'s COMMITTED hop. */
    private fun unhandledResult(wire: CommandWire, wait: WaitContext, error: ErrorInfo): CommandResult {
        val hop = wait.remaining.takeWhile { it.stage != Stage.HANDLED }.firstOrNull { it.stage == Stage.COMMITTED }
            ?: Hop.committed(wire.ref.type.context)
        return wire.refused(hop, error, clock.millis())
    }

    /**
     * Waits, in the command's lane, until the slot a schedule sent [command] for is due by this node's clock, at most
     * [maxScheduleWait]: a command another context's timer sent whose firing node's
     * clock runs ahead is not refused by the kernel as not due ([me.ahoo.wow.kernel.ScheduleNotDueException]), which
     * would park the aggregate, since nothing sends it again once the broker took it. One due later than that still
     * reaches the kernel, which refuses it, and the subscription retries it, then parks.
     */
    private suspend fun awaitDue(command: Command<*>) {
        val due = command.schedule?.due ?: return
        val now = command.decidedAt ?: clock.millis()
        if (due <= now) {
            return
        }
        if (command.decidedAt != null) {
            return
        }
        val remaining = due - now
        // Guard against Long subtraction overflow if `now` is negative and `due` is near Long.MAX_VALUE.
        delay(if (remaining < 0) maxScheduleWait else minOf(remaining.milliseconds, maxScheduleWait))
    }

    /**
     * Sends the success receipt of [wire], committed with [result], to where it says when it asks for one,
     * and waits for the broker.
     */
    private suspend fun replyCommitted(wire: CommandWire, result: CommandResult, wait: WaitContext?) {
        val replyTo = wire.replyTo?.takeIf { it.committed } ?: return
        val committed = CommandReceipt.Committed<Any>(
            commandId = wire.id,
            commandType = wire.type,
            ref = result.ref,
            version = checkNotNull(result.version) { "A committed command's result carries its version." },
            result = result,
            causation = wire.causation ?: Causation(wire.id, wire.id),
            executionId = replyTo.executionId(),
            operator = wire.operator,
            scope = wire.scope,
            headers = RequestFacts.propagatedOf(wire.headers),
        )
        // The receipt goes on in the trace the command was executed in.
        sendReceipt(wire, replyTo.context, CommandMessages.receipt(committed, currentCoroutineContext().trace, wait))
    }

    /** Sends the receipt of [wire]'s rejection with [error] to where it says, and waits for the broker. */
    private suspend fun reply(wire: CommandWire, error: ErrorInfo, wait: WaitContext?, version: Int? = null) {
        val replyTo = wire.replyTo
        if (replyTo == null) {
            // A business rejection is an outcome, not an incident: no INFO line per command.
            logger.debug { "Command ${wire.id} on ${wire.ref} was rejected: ${error.code} ${error.message}" }
            return
        }
        val rejected = CommandReceipt.Rejected<Any>(
            commandId = wire.id,
            commandType = wire.type,
            ref = wire.ref,
            error = error,
            causation = wire.causation ?: Causation(wire.id, wire.id),
            executionId = replyTo.executionId(),
            operator = wire.operator,
            scope = wire.scope,
            headers = RequestFacts.propagatedOf(wire.headers),
            version = version,
        )
        // The receipt goes on in the trace the command was executed in.
        sendReceipt(wire, replyTo.context, CommandMessages.receipt(rejected, currentCoroutineContext().trace, wait))
    }

    /**
     * Sends [receipt], of [wire]'s command, to the receipts topic of [replyTo], the context the command's record names,
     * and waits for the broker. A send the transport could not have acknowledged
     * ([TransportUnavailableException]) is told apart by whether the broker answers the node ([undeliverable]):
     *
     * - when it does not, the node's transport is out, which every command would meet: the failure is thrown as it is,
     *   and the partition pauses until the broker is back, parking nothing;
     * - when it does, the topic is missing, refuses the node's writes, or has a partition that takes no writes (no
     *   leader, too few replicas in sync, a write that timed out), which only the commands that reply there meet
     *   (#7804): an [UndeliverableReceiptException], that command's own failure, retried and then parked with a reason
     *   naming the topic, while the partition's other aggregates go on, however many of them fail so.
     *
     * A receipt the transport refuses for good (a record past the broker's size, a topic name it does not take) parks
     * the command at once, as any [me.ahoo.wow.spi.transport.TransportRefusedException] does.
     */
    private suspend fun sendReceipt(wire: CommandWire, replyTo: String, receipt: TopicMessage) {
        val topic = topics.receiptsOf(replyTo)
        try {
            producer.send(topic, receipt)
        } catch (unavailable: TransportUnavailableException) {
            throw undeliverable(wire, topic, unavailable)
        }
    }

    /**
     * What the failed send of [wire]'s receipt to [topic] ([unavailable]) is, by asking the node's admin
     * ([SourceTopics.admin]): the send's failure as it is, an outage, when the admin does not describe the intake's own
     * command topic, which the node reads, or the node has none; else an [UndeliverableReceiptException], [topic]
     * [missing][UndeliverableReceiptException.missing] when the admin describes it as absent.
     */
    private suspend fun undeliverable(
        wire: CommandWire,
        topic: String,
        unavailable: TransportUnavailableException,
    ): Exception {
        val admin = topics.admin ?: return unavailable
        described(admin, topics.commandsOf(context)) ?: return unavailable
        val missing = described(admin, topic)?.containsKey(topic) == false
        return UndeliverableReceiptException(topic, wire.id, missing, unavailable)
    }

    /**
     * What [admin] describes of [topic]: its partitions when it exists, an empty map when it does not, null when the
     * admin fails, whatever its failure. Its own cancellation, the attempt's timeout among them, goes on.
     */
    private suspend fun described(admin: TopicAdmin, topic: String): Map<String, Int>? = try {
        admin.partitions(setOf(topic))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
        null
    }

    @InternalWowApi
    companion object {
        /** The intake's subscription in each context: its checkpoints and its parked aggregates are under it. */
        const val NAME: String = "wow.commands"

        /** The subscription of an intake of the ledger's system commands alone ([ledgerOnly]). */
        const val LEDGER_NAME: String = "wow.ledger.commands"

        private const val LEDGER_PREFIX: String = "${Ledger.NAMESPACE}."

        private val logger = KotlinLogging.logger {}

        /** The default of [maxScheduleWait]: as long as a timer's claim holds (`wow.timers.claim-ttl`). */
        internal val DEFAULT_MAX_SCHEDULE_WAIT: Duration = 30.seconds

        /**
         * Fails unless [context]'s command topic in [source] has [partitions] partitions, its log's:
         * the producers pick a command's partition by the log's partitioner over the topic's partitions, so any other
         * count sends commands to partitions whose owner does not own their aggregates.
         */
        internal suspend fun checkPartitions(
            topic: String,
            source: PartitionedSource,
            context: String,
            partitions: Int
        ) {
            val count = source.partitions(topic).size
            check(count == partitions) {
                val found = if (count == 0) "does not exist" else "has $count partitions"
                "The command topic $topic of context $context $found: it must have $partitions partitions, as many " +
                    "as the context's log${NodeTopics.autoCreateHint(count)}. Create it so before the service starts."
            }
        }
    }
}

/**
 * Why [settlement] of the command [id] on [ref] fails the intake's handling: the problem of its result, with its code,
 * as a saga's derived command fails, so the subscription classifies it by the code (a store that is unavailable is
 * systemic and pauses the partition; a wait that ran out is backpressure), from the cause when it is known. The cause
 * is named by its class alone: the message is a caller's answer, which a parked reason keeps, and the cause's own
 * message may carry the values it failed on (#6796).
 */
internal fun failureOf(id: String, ref: AggregateRef, settlement: Settlement): WowProblemException {
    val error = settlement.committed.error
    val message = if (settlement.committed.status == CommandResult.Status.UNKNOWN) {
        "The command $id on $ref ended with a status this node does not know: whether it committed is unknown."
    } else {
        "The command $id on $ref failed: ${error?.code} ${error?.message}" +
            settlement.cause?.let { " (${it.javaClass.name})" }.orEmpty()
    }
    return InProcessCommandClient.problemOf(settlement.committed, message, settlement.failure)
}

/**
 * Why [settlement] fails the intake's handling of its command: [failureOf], unless the command's decision ran past its
 * bound ([DecideTimeoutException.bounded]). That is the aggregate the intake handles hanging, its own failure
 * ([HungDecisionException]), as a handler's timeout is (#8467): retried within its budget and parked, counted toward
 * no pause. A decision a store's time limit or a query's ended stays counted, as a store that hangs hangs for every
 * aggregate (#8484).
 */
internal fun intakeFailureOf(id: String, ref: AggregateRef, settlement: Settlement): Exception {
    val failure = failureOf(id, ref, settlement)
    val hung = (settlement.cause as? DecideTimeoutException)?.bounded == true
    return if (hung) HungDecisionException(failure) else failure
}

/**
 * The command the intake ran hung: its decision ran past its bound ([problem], `wow.command.decide-timeout`). The
 * aggregate's own failure ([AggregateOwnFailure]), classified as its problem is.
 */
internal class HungDecisionException(val problem: WowProblemException) :
    RuntimeException(problem.message, problem),
    AggregateOwnFailure

/**
 * The intake could not write the receipt of the command [commandId] to [topic], the receipts topic of the context its
 * record names (`replyTo`), while the broker answers the node ([CommandIntake], #7804): the topic is [missing], as the
 * node's admin describes it, or it does not take the node's writes, refusing them or with a partition that takes none
 * (no leader, too few replicas in sync), which the admin does not tell apart. Only the commands that reply there meet
 * it, so it is that command's own failure, never an outage of the node's transport, and it counts toward no pause of
 * the partition however many aggregates meet it ([AggregateOwnFailure]): retried, then parked with a reason naming the
 * topic and what to do, create it, or grant the node `Write` on it or wait until its partitions take writes again, then
 * retry the parked command, as its automatic retries do. [cause] is the send's failure, as the transport gave it.
 */
internal class UndeliverableReceiptException(
    val topic: String,
    commandId: String,
    val missing: Boolean,
    cause: TransportUnavailableException,
) : RuntimeException(
    "The receipt of the command $commandId could not be written to $topic while the broker answers this node: " +
        if (missing) {
            "the topic is missing. Create it, then retry the parked command."
        } else {
            "the topic does not take this node's writes. Grant the node Write on it, or wait until its partitions " +
                "take writes again, then retry the parked command."
        },
    cause,
),
    AggregateOwnFailure
