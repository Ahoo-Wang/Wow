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
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withPermit
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.result.CommandResult
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Hop
import me.ahoo.wow.api.result.Stage
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.kernel.RefusedCommand
import me.ahoo.wow.kernel.StartFrom
import me.ahoo.wow.runtime.InFlightLimit
import me.ahoo.wow.runtime.admission.AdmittedCommand
import me.ahoo.wow.runtime.admission.AuthorizerFailedException
import me.ahoo.wow.runtime.admission.ServiceCommandAdmission
import me.ahoo.wow.runtime.admission.UnprovenRefusalException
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
import me.ahoo.wow.spi.observation.ObservedEvent
import me.ahoo.wow.spi.observation.Observer
import me.ahoo.wow.spi.transport.PartitionedSource
import me.ahoo.wow.spi.transport.TopicAdmin
import me.ahoo.wow.spi.wait.WaitContext
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The command intake of one bounded [context]: the subscription [NAME] of its
 * command topic, run by the owners of the context's log partitions, each over the command partition of the same
 * number, so a command is executed where its aggregate's log partition is owned, mostly with no forwarding: a creation
 * sent without an id, and a command to a type of a fixed tenant, get their aggregate's partition only here and may be
 * forwarded to its owner.
 *
 * Before a command runs, in this order, the first step that refuses answering it as 2 says below, before any aggregate
 * decides it and with nothing appended:
 *
 * - its aggregate type and its command type, resolved from the record; a caller's request a relaying
 *   node marked as one ([CommandWire.relayed]) for an internal command (`@InternalCommand`) is a command type the
 *   context does not have (#7676);
 * - a service acting as itself, malformed if marked a relayed caller's request; another service, held to `wow.callers`
 *   (`CallPermits`, #7741); a relayed caller's request, refused for a platform role outside `(platform)` (#7786);
 * - a command that carries a caller, admitted by this node's tenant policy and reserved targets, as its port admits
 *   that caller ([ServiceCommandAdmission.callerRefusalOf], #7676);
 * - a caller's request a relaying node marked as one, authorized by this node's command authorizer, told that the
 *   caller is one a calling service vouches for ([me.ahoo.wow.runtime.admission.CommandAction.vouched]), in the tenant
 *   and scope that admission decided (#7739). The relaying node's own authorizer decided it too; a record no relaying
 *   node marked (the service's own topic-routed command, a saga's, a timer's, a producer's, an older relaying node's)
 *   is not authorized here;
 * - its body, read as its command type, and its fields, as the command and its caller take them
 *   ([FrameworkCodes.COMMAND_MALFORMED], #8089);
 * - its tenant, its aggregate id and the node's validators, and a creation that names no aggregate given its id
 *   ([ServiceCommandAdmission.admit]): that id, the request of a command the validators refuse, and the request of a
 *   server-owned command refused for its form are the store reads here.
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
 *    The next command waits so after one that changed nothing too, and after one refused before any aggregate
 *    decided it.
 * 3. **Technical failures** throw: a contended or unknown outcome, an executor that is closing, a store that is down,
 *    a receipt the broker does not acknowledge, an authorizer that gives no answer. The subscription retries them,
 *    then parks the aggregate in the context's failure ledger under [NAME], at the command's offset
 *    ([me.ahoo.wow.spi.ledger.ParkedAggregate.fromPosition]); its later commands wait until it is retried or skipped.
 *    The wait of the command it parked, and of each command held behind it, ends FAILED parked ([parked], [held]).
 *    A receipt the broker does not acknowledge is told apart by whether the broker answers the node ([IntakeReceipts]):
 *    when it does not, the node's transport is out, and the partition pauses until it is back, parking nothing; when
 *    it does, the receipts topic the record names is missing, refuses the node's writes or has a partition that takes
 *    none, which only the commands that reply there meet: that command is retried, then parked as above, with a reason
 *    naming the topic ([UndeliverableReceiptException], #7804), counted toward no pause, so the partition's other
 *    aggregates go on however many fail so. Its retry, by an operator or the ledger's automatic ones, once the topic
 *    takes the receipt, handles the command again: a rejection is decided again, on the state its aggregate's later
 *    commands of the topic were held from unless a commit reached it another way (then it may commit, and sends a
 *    receipt only when the record asked for a commit's), and a commit, which the log holds, is answered as a
 *    duplicate, sending its receipt, also when the node's validators refuse the command by now (#10852), or, for one
 *    the server itself made, when the node no longer reads it (#11059); one another check refuses (caller admission, a
 *    call permit, an authorizer, or the form of a command that carries a caller) is refused, its commit untold.
 *    A skip drops the receipt: the sender's saga never hears of the command.
 *
 * An aggregate type or command type the context does not know is the sender's mistake, or a contract the sender has
 * and this service does not yet: it is not this aggregate's failure, and parking it would hold its
 * later commands for an operator. Such a command is rejected as [FrameworkCodes.COMMAND_UNHANDLED], with its receipt
 * as in 2 (unless a server-owned command of an aggregate type served here already committed, #11059). So is a caller's
 * request a relaying node marked as one ([CommandWire.relayed]) for an internal command
 * (`@InternalCommand`), decided from its command type before anything else (#7676). A marked one is then held to the
 * service's platform roles (#7786), a command that carries a caller admitted by this node's tenant policy and reserved
 * targets, as its port admits that caller, and a marked one authorized by this node's authorizer
 * ([ServiceCommandAdmission.callerRefusalOf], #7676, #7739): a refusal of any is answered the same way, with
 * its own code and words, before the body is read. An authorizer that fails gives no answer
 * ([AuthorizerFailedException]), a technical failure as in 3: the command is retried, then parked, never settled. A
 * command whose body is not of its command type, a property the type does not have among them, is
 * rejected as [FrameworkCodes.COMMAND_MALFORMED], its violation naming the property, the same way (unless a server-owned
 * command already committed, #11059): the body is read as a
 * port reads one, but for a property the type lacks that holds `null`, which is absent ([ClusterCodec.command]), never
 * committed without what it gave. So is one whose fields the command or its caller refuse, a negative expected
 * version or a caller with a blank tenant among them, with that type's own message (#8089); one whose id is blank,
 * which no result or receipt can name, is settled with one WARN line and nothing answered. A command whose body the
 * node's validators (the gateway's) find violations in is rejected as
 * [FrameworkCodes.COMMAND_INVALID], listing them, the same way and before any aggregate decides it ([ServiceCommandAdmission]), as the
 * gateway refuses an admitted one, unless its request committed, or may commit still: that commit answers it, a duplicate (#10852, #11058). So is a command that names no aggregate and cannot be given one, as
 * [FrameworkCodes.COMMAND_MALFORMED] (again unless a server-owned command already committed, #11059): one that does not create its aggregate ("`<command type>` needs an aggregate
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
     * Whether it runs the ledger's system commands alone ([LEDGER_NAME]): for a node publishing its failure ledger
     * without full intake. Passes over non-ledger commands (counted as [FrameworkCodes.COMMAND_UNHANDLED], warned once
     * per type, no receipt or signal, #10655), starting at the topic's end.
     */
    private val ledgerOnly: Boolean = false,
    private val observer: Observer = Observer.NONE,
) {
    private val models: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }
    private val receipts = IntakeReceipts(context, topics)
    private val passedOver: MutableSet<String> = ConcurrentHashMap.newKeySet()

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
     * rejection with no events, a command that changed nothing, a refusal before any aggregate decided it,
     * or an outcome this node did not see; its aggregate's next command on the topic then waits until the checkpoint is
     * stored past it, so the command is never decided again behind a later command of the topic. [at] is where the
     * record is in the topic, which a refusal that answers nothing names ([refuse]).
     */
    internal suspend fun execute(wire: CommandWire, wait: WaitContext?, at: LogPosition? = null): HandledEntry {
        if (wire.type.startsWith(LEDGER_PREFIX)) {
            executeLedger(wire, at)
            return HandledEntry.NOTHING
        }
        if (ledgerOnly) return passOver(wire)
        val model = models[wire.ref.type]
            ?: return refuse(wire, wait, at, unhandled("Context $context has no aggregate ${wire.ref.type}."))
        // A caller's request a relaying node marked as one, for an internal command, is one this context does not have
        // (#7676): decided from its command type first, so that no later answer says the command exists.
        val type = model.findCommandType(wire.type)?.takeUnless { wire.relayed && admission.internal(it) }
            ?: return unread(model, null, wire, wait, at, unhandled("${wire.ref.type} has no command type ${wire.type}."))
        // A caller's request is admitted as this node's port admits it, by its own policy (#7676), and one a relaying
        // node marked is authorized by this node's authorizer (#7739): before its body is read.
        refusedCaller(model, type, wire, wait, at)?.let { return it }
        val received = when (val read = ClusterCodec.command(type, wire)) {
            is WireCommand.Of -> sanitizeDecidedAt(wire, read.command)
            // The body is the sender's mistake, refused as a port refuses it: never committed without what it gave. So
            // is a field the command or its caller refuses (#8089): never thrown to be retried and then parked.
            is WireCommand.Malformed -> return unread(model, type, wire, wait, at, read.error)
        }
        val relayed = admission.asItsCallers(model, received, wire.target, wire.actingTenant)
        // For the tenant its sender sent it for: without one, the tenant its ref names counts.
        return dispatchAdmitted(
            model,
            wire,
            wait,
            at,
            admission.admit(model, relayed, wire.actingTenant, coordinator, isServerOwn = wire.isServerOwn),
        )
    }

    /** Runs or answers [admitted] produced by [ServiceCommandAdmission] for [wire]. */
    private suspend fun dispatchAdmitted(
        model: AggregateModel<*>,
        wire: CommandWire,
        wait: WaitContext?,
        at: LogPosition?,
        admitted: AdmittedCommand,
    ): HandledEntry = when (admitted) {
        is AdmittedCommand.Refused -> refuse(wire, wait, at, admitted.error)
        is AdmittedCommand.Answered ->
            settled(wire, admitted.command, coordinator.answered(model, admitted.command, wait, admitted.known), wait)

        is AdmittedCommand.Run -> {
            if (admitted.command.body !is RefusedCommand) {
                awaitDue(admitted.command)
            }
            val settlement = limit.intakes.withPermit { coordinator.forward(model, admitted.command, wait) }
            settled(wire, admitted.command, settlement, wait)
        }
    }

    /** Answers [settlement], how [command], [wire]'s, ended: its receipt is sent, or its technical failure thrown (3). */
    private suspend fun settled(
        wire: CommandWire,
        command: Command<*>,
        settlement: Settlement,
        wait: WaitContext?,
    ): HandledEntry {
        // A receipt carries the rest of the command's chain on, past its commit.
        val next = wait?.afterCommitted()?.takeIf { it.remaining.isNotEmpty() }
        settlement.rejection?.let { rejection ->
            val error = settlement.committed.error ?: rejection.toError()
            receipts.rejected(wire, error, next, settlement.committed.version, command.ref)
            if (command.body is RefusedCommand && !settlement.committed.duplicate) {
                observer.observed(ObservedEvent.Refused(wire.ref.type, error.code))
            }
            return handledOf(settlement)
        }
        // A busy node is backpressure: the subscription retries without spending its budget.
        settlement.busyOf(command)?.let { throw it }
        if (settlement.failed) {
            throw intakeFailureOf(wire.id, wire.ref, settlement)
        }
        receipts.committed(wire, settlement.committed, next)
        return handledOf(settlement)
    }

    /**
     * Proves [error] for [wire], which this node does not read as a command of [type] of [model] (null when it has
     * none of the name), routing server-owned records through the aggregate's lane (#11185, #11059).
     */
    private suspend fun unread(
        model: AggregateModel<*>,
        type: CommandType?,
        wire: CommandWire,
        wait: WaitContext?,
        at: LogPosition?,
        error: ErrorInfo,
    ): HandledEntry =
        dispatchAdmitted(model, wire, wait, at, admission.proveUnread(model, type, wire, error, wire.isServerOwn))

    /**
     * [refuse]s [wire], of [type] of [model], when this node does not admit its caller
     * ([ServiceCommandAdmission.callerRefusalOf]); null when it does. An authorizer that gives no answer refuses nothing:
     * its failure is thrown, to be retried and then parked, but of a record with a blank id, which is refused anyway.
     */
    private suspend fun refusedCaller(
        model: AggregateModel<*>,
        type: CommandType,
        wire: CommandWire,
        wait: WaitContext?,
        at: LogPosition?,
    ): HandledEntry? {
        val refusal = try {
            admission.callerRefusalOf(model, type, wire)
        } catch (failed: AuthorizerFailedException) {
            if (wire.id.isNotBlank()) throw failed
            return refuse(wire, wait, at, ErrorInfo(FrameworkCodes.COMMAND_MALFORMED, "Its id is blank."), failed)
        }
        return refusal?.let { refuse(wire, wait, at, it) }
    }

    // A relayed caller request never carries a decision clock override.
    private fun sanitizeDecidedAt(wire: CommandWire, command: Command<*>): Command<*> =
        if (wire.relayed && command.decidedAt != null) command.copyWith(decidedAt = null) else command

    /** Passes over a non-ledger command on a ledger-only intake: warns once per type and counts it as refused. */
    private fun passOver(wire: CommandWire): HandledEntry {
        if (passedOver.size < MAX_PASSED_OVER && passedOver.add(wire.type)) {
            val sender = wire.replyTo?.let { " from ${it.context}" }.orEmpty()
            logger.warn {
                "Commands ${wire.type}$sender on ${topics.commandsOf(context)} are passed over: this node takes the " +
                    "ledger's commands alone. If this service should run them, set wow.kafka.command-intake.enabled " +
                    "to true: it then also runs those the topic still holds. Warned once per command type; " +
                    "wow.command.refusals counts each."
            }
        }
        observer.observed(ObservedEvent.Refused(wire.ref.type, FrameworkCodes.COMMAND_UNHANDLED))
        return HandledEntry.NOTHING
    }

    /** Runs the `wow.ledger.*` record [wire]: its refusal is settled as any other's ([settleRefused], #8133). */
    private suspend fun executeLedger(wire: CommandWire, at: LogPosition?) {
        ledger.execute(wire)?.let { settleRefused(wire, at, it) { receipts.rejected(wire, it, null) } }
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
     * The refusal, saying [message], of an aggregate type or a command type this context does not know: a sender's
     * mistake, or a contract the sender has and this service does not yet, which no retry here mends.
     */
    private fun unhandled(message: String) = ErrorInfo(FrameworkCodes.COMMAND_UNHANDLED, message)

    /**
     * Refuses [wire] with [error] before any aggregate decides it: the sender's rejection, not a failure of the
     * aggregate it names, so the command is settled and that aggregate's later commands go on, once the checkpoint is
     * stored past it. The node waiting on [wait], while the wait lasts, is signalled the rejection at the context's
     * ACCEPTED, as the gateway answers its own refusals: it says nothing of an earlier attempt under the request id,
     * looked up for the server's own commands alone (#10749, #11059). The receipt goes where [wire] says
     * ([settleRefused]), with neither the rest of the wait chain nor a version, as a decide function's rejection has;
     * the sender's saga takes it in its `@OnRejected` handler, or parks there without one. Nothing holds the refusal: a
     * handling of [wire] again decides it again ([HandledEntry.UNRECORDED]).
     */
    private suspend fun refuse(
        wire: CommandWire,
        wait: WaitContext?,
        at: LogPosition?,
        error: ErrorInfo,
        cause: Throwable? = null,
    ): HandledEntry {
        // A refusal left at ACCEPTED is unproven: never send a final rejection receipt or settle a server-owned
        // command silently, except when its request is permanently voided (final at any hop), its id is blank, or its
        // requestId is blank (no command with a blank requestId can ever commit).
        val unproven = error.code != FrameworkCodes.COMMAND_REQUEST_VOIDED &&
            wire.id.isNotBlank() &&
            wire.requestId.isNotBlank() &&
            (wire.replyTo != null || wire.isServerOwn)
        if (unproven) {
            throw UnprovenRefusalException(error.code)
        }
        return settleRefused(wire, at, error, cause) {
            logger.warn { "Command ${wire.id} (${wire.type}) on ${wire.ref} is refused: ${error.code}." }
            wait?.takeUnless { it.expiredAt(clock.millis()) }
                ?.let { coordinator.signal(it, wire.refused(error, clock.millis())) }
            receipts.rejected(wire, error, null)
        }
    }

    /**
     * Settles [wire], refused with [error]: [answer]s it, then observes the refusal, found from outside whether or not
     * anybody waited (#10327): last, as a refusal whose answer fails is not settled but retried, then parked.
     *
     * A record with a blank id is not answered (#8089): a result and a receipt name their command, so neither can be
     * built. One WARN line names where it is ([at]), the blank field and the refusal's code, never a value of it
     * (#7658), with the authorizer's failure as its [cause] when it gave no answer. A blank request id alone is
     * answered as any refusal is: neither the result nor the receipt holds it.
     */
    private suspend fun settleRefused(
        wire: CommandWire,
        at: LogPosition?,
        error: ErrorInfo,
        cause: Throwable? = null,
        answer: suspend () -> Unit,
    ): HandledEntry {
        if (wire.id.isNotBlank()) {
            answer()
        } else {
            val where = at?.let { "offset ${it.sequence - 1} of partition ${it.partition} of " }.orEmpty() +
                topics.commandsOf(context)
            logger.warn(cause) {
                "Settling the command record at $where with nothing answered: its id is blank, refused as ${error.code}."
            }
        }
        observer.observed(ObservedEvent.Refused(wire.ref.type, error.code))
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

    /**
     * Ends [wait], of [wire]'s command, FAILED [ResultCodes.SUBSCRIPTION_PARKED] with [message] at the first COMMITTED
     * hop its chain names before a HANDLED one, the context's when it names none.
     */
    private suspend fun failParked(wire: CommandWire, wait: WaitContext, message: String) {
        val hop = wait.remaining.takeWhile { it.stage != Stage.HANDLED }.firstOrNull { it.stage == Stage.COMMITTED }
            ?: Hop.committed(wire.ref.type.context)
        val result = wire.refused(ErrorInfo(ResultCodes.SUBSCRIPTION_PARKED, message), clock.millis())
        coordinator.signal(wait, result.copyWith(hop = hop, status = CommandResult.Status.FAILED))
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

    /** Whether [this] command wire is server-owned (no caller, not relayed, derived or expecting a saga receipt). */
    private val CommandWire.isServerOwn: Boolean
        get() = !relayed && caller == null && (causation != null || replyTo != null)

    @InternalWowApi
    companion object {
        /** The intake's subscription in each context: its checkpoints and its parked aggregates are under it. */
        const val NAME: String = "wow.commands"

        /** The subscription of an intake of the ledger's system commands alone ([ledgerOnly]). */
        const val LEDGER_NAME: String = "wow.ledger.commands"

        private const val LEDGER_PREFIX: String = "${Ledger.NAMESPACE}."
        private const val MAX_PASSED_OVER: Int = 1_024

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
            partitions: Int,
            admin: TopicAdmin? = null,
        ) {
            val count = admin?.partitions(setOf(topic))?.let { it[topic] ?: 0 } ?: source.partitions(topic).size
            check(count == partitions) {
                val found = if (count == 0) "does not exist" else "has $count partitions"
                "The command topic $topic of context $context $found: it must have $partitions partitions, as many " +
                    "as the context's log${NodeTopics.autoCreateHint(count)}. Create it so before the service starts."
            }
        }
    }
}
