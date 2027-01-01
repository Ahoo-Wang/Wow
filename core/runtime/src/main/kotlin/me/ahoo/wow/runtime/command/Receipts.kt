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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.subscribe.CommandReceipt
import me.ahoo.wow.kernel.HandlingRejectedException
import me.ahoo.wow.kernel.UnacceptedRejectionHandlingException
import me.ahoo.wow.runtime.contract.ContractDirectory
import me.ahoo.wow.runtime.subscription.HandledEntry
import me.ahoo.wow.runtime.subscription.Subscription
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.ledger.ReceiptMark
import me.ahoo.wow.spi.wait.WaitContext

/**
 * Hands the receipts of the commands a context's sagas derived to the sagas' handlers,
 * executes what they derive and returns their ids; null when no handler takes the receipt.
 * [me.ahoo.wow.runtime.binding.SagaReceipts] is the annotated sagas'.
 */
@InternalWowApi
interface ReceiptHandler {
    /** Hands [rejected], of a command of the class [command], to the saga's `@OnRejected` handler of it. */
    suspend fun rejected(rejected: CommandReceipt.Rejected<*>, command: Class<*>): List<String>?

    /**
     * Hands [committed], of a command of the class [command], to the saga's `@OnCommitted` handler of it. [wait] is
     * the rest of the command's wait chain past its commit, if any: when its next hop is that handler, the handler's
     * commands carry it on and the hop is signalled, as a saga's hop is.
     */
    suspend fun committed(
        committed: CommandReceipt.Committed<*>,
        command: Class<*>,
        wait: WaitContext? = null
    ): List<String>?
}

/**
 * The receipts of one bounded [context]: the subscription of its receipts topic,
 * `wow.<context>.receipts`, where the contexts its sagas sent commands to wrote why they rejected one, or, when the
 * saga or a parked retry of it asked for it, that they committed one.
 *
 * Each receipt runs in the lane of the saga's aggregate (the commit its execution handled) and goes to [handler] with
 * the command's class, which the [contracts] give its type name (the schema `#/$defs/<binary name>` of the command)
 * and the [classLoader] loads: the saga's `@OnRejected` handler for it compensates, its `@OnCommitted`
 * handler goes on, and what either derives is executed with ids derived from the command's, so a second execution
 * derives the same requests.
 *
 * - **Deduplicated by command id, kind and source commit**: the target may send a receipt more than once (a
 *   crash between the receipt and its checkpoint, or a duplicate request answered again), so a receipt of the same
 *   kind and source commit whose command was handled here recently ([REMEMBERED] of them) is dropped; a receipt of
 *   another source commit (including absent vs present) is not dropped and still reaches the handler and
 *   [me.ahoo.wow.kernel.SourceCommits]. An older copy, after a restart, reaches the handler again, whose commands the
 *   kernel does not decide twice. A commit after a rejection of the same command and source is not a copy: the target
 *   logs no rejection, so the command sent again was decided again; the commit reaches the `@OnCommitted` handler,
 *   with a warning that the rejection was compensated before.
 * - A rejection no `@OnRejected` handler takes, or whose code the handler does not accept, parks the saga's source
 *   aggregate under the deriving handler's subscription at that execution's version ([parkDeriving], #7456), so its
 *   parked retry runs the deriving handler again; the receipt is not remembered as handled, so a later rejection of
 *   the retried command parks it again, on whichever node reads it (#8834); the park tells a copy by the receipt's
 *   position. A rejection that still parks under `wow.receipts.<context>` — a compensation's, or one whose deriving
 *   handler cannot be parked (gone, its filter no longer covering the source aggregate, or reading a source that cannot
 *   be re-read by version) — parks at once marked unrecoverable, with no automatic retries: an operator's skip or a
 *   release ends it.
 * - A receipt that parks nothing settles its command ([settleAwaited]), a copy's too: when a parked retry sent it, the
 *   deriving subscription awaits it in the ledger, to know a rejection for one more of that execution. It costs one
 *   read of the ledger for each receipt of a command nothing awaits.
 * - A commit's receipt no handler takes is logged and passed over, unless a parked retry awaited it: the saga's hop was
 *   complete when the command was accepted.
 * - A command type the contracts do not know, a class that cannot be loaded, a handler that throws, or a command it
 *   derives that fails, fails the receipt: retried, then the saga's aggregate parks under the subscription's name, at
 *   the receipt's offset. A rejection the handler meets, of a command it derives or of a call it lets through, parks
 *   it at once.
 */
internal class Receipts internal constructor(
    private val context: String,
    private val contracts: ContractDirectory,
    private val handler: ReceiptHandler,
    private val classLoader: ClassLoader =
        Thread.currentThread().contextClassLoader ?: Receipts::class.java.classLoader,
    /** Has the subscription that derived the receipt's command await it no more, and says whether it did. */
    private val settleAwaited: suspend (CommandReceipt<*>) -> Boolean = { false },
    private val parkDeriving: suspend (
        CommandReceipt.Rejected<*>,
        HandlingRejectedException,
        ReceiptMark?,
    ) -> Boolean = { _, _, _ -> false },
) {
    private val handled = object : LinkedHashMap<ReceiptKey, Boolean>(REMEMBERED, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ReceiptKey, Boolean>?): Boolean =
            size > REMEMBERED
    }

    /** The subscription of every receipt of the context's receipts topic. */
    val subscription: Subscription = Subscription.messages(
        nameOf(context),
        context,
        rejectionsUnrecoverable = true,
    ) { entry ->
        when (val receipt = entry.message) {
            is CommandReceipt.Committed<*> -> handle(receipt, entry.transport?.wait)
            else -> handle(
                receipt as CommandReceipt.Rejected<*>,
                entry.position?.let { ReceiptMark(it.partition, it.sequence, entry.incarnation) },
            )
        }
        HandledEntry.NOTHING
    }

    /**
     * Hands [rejected] to the handler once per command id when handled; parks the saga's source aggregate under its
     * deriving subscription ([parkDeriving]) when no handler takes it or the handler does not accept its code, or
     * throws to park under `wow.receipts.<context>` as unrecoverable when it cannot. [mark] is where the receipt was read
     * in the receipts topic: a rejection read again there is a copy of one the park answered.
     *
     * A rejection the handler took is awaited no more ([settleAwaited]), nor is the copy of one: a parked retry sends
     * its command again under the same id, and awaits its receipt anew.
     */
    internal suspend fun handle(rejected: CommandReceipt.Rejected<*>, mark: ReceiptMark? = null) {
        val key = key(rejected.commandId, REJECTED, rejected.sourceAppendId)
        if (synchronized(handled) { key in handled }) {
            logger.debug { "Dropping a copy of the $REJECTED receipt of ${rejected.commandId}." }
            settleAwaited(rejected)
            return
        }
        val rejection = try {
            if (handler.rejected(rejected, commandClassOf(rejected.commandType)) != null) {
                settleAwaited(rejected)
                synchronized(handled) { handled[key] = true }
                return
            }
            UnhandledReceiptRejectionException(context, rejected)
        } catch (unaccepted: UnacceptedRejectionHandlingException) {
            unaccepted
        }
        if (parkDeriving(rejected, rejection, mark)) {
            return
        }
        throw rejection
    }

    /**
     * Hands [committed], with the [wait] its receipt carries, to the handler once per command id; first, and for each
     * copy too, the command is awaited no more ([settleAwaited]). One that was awaited is a parked retry's, which asked
     * for this receipt whether a handler takes it or not.
     */
    internal suspend fun handle(committed: CommandReceipt.Committed<*>, wait: WaitContext? = null) {
        val awaited = settleAwaited(committed)
        once(committed.commandId, COMMITTED, committed.sourceAppendId) {
            if (synchronized(handled) { key(committed.commandId, REJECTED, committed.sourceAppendId) in handled }) {
                // A rejection is not in the log, so the command, sent again, was decided again.
                logger.warn {
                    "${committed.commandType} ${committed.commandId} on ${committed.ref} committed after its rejection " +
                        "was handled: ${committed.executionId.subscription} in $context compensated a command that " +
                        "then committed."
                }
            }
            if (handler.committed(committed, commandClassOf(committed.commandType), wait) == null && !awaited) {
                logger.warn {
                    "No @OnCommitted handler of ${committed.executionId.subscription} in $context takes the receipt " +
                        "of ${committed.commandType} ${committed.commandId} on ${committed.ref}."
                }
            }
        }
    }

    /**
     * Runs [handle] unless the receipt of [commandId] of [kind] from [sourceAppendId] was handled recently, and
     * remembers it once it was. Receipts from distinct source commits carry distinct keys so a replacement commit after
     * a restore is never dropped as a copy of the lost one and still reaches the handler (and [me.ahoo.wow.kernel.SourceCommits]).
     * A commit and a rejection of one command are told apart: a target does not log a rejection,
     * so a command a saga sent again with its id after a rejection is decided again and may commit;
     * the commit then reaches the `@OnCommitted` handler instead of being dropped as a copy of the rejection.
     */
    private suspend fun once(commandId: String, kind: String, sourceAppendId: String?, handle: suspend () -> Unit) {
        val key = key(commandId, kind, sourceAppendId)
        if (synchronized(handled) { key in handled }) {
            logger.debug { "Dropping a copy of the $kind receipt of $commandId." }
            return
        }
        handle()
        synchronized(handled) { handled[key] = true }
    }

    private fun key(commandId: String, kind: String, sourceAppendId: String?): ReceiptKey =
        ReceiptKey(kind, commandId, sourceAppendId)

    private data class ReceiptKey(val kind: String, val commandId: String, val source: String?)

    /**
     * The class of the command type [commandType] (`ctx.agg.Command`), by its schema in the contracts; a system
     * command a saga sends to another context, which no Manifest declares, by its system name
     * ([SystemCommandGroups.SENT_BY_A_SAGA]): an aggregate's lifecycle or schedule command, and a ledger command
     * (`wow.ledger.*`), which an owning service refuses back to the ops saga that sent it.
     */
    internal fun commandClassOf(commandType: String): Class<*> {
        SystemCommandGroups.SENT_BY_A_SAGA.classOf(commandType)?.let { return it }
        val binary = checkNotNull(contracts.classNameOf(commandType)) {
            "No Manifest of the service or its peers declares the command type $commandType."
        }
        return Class.forName(binary, false, classLoader)
    }

    companion object {
        /** How many receipts, by command id and kind, a context remembers handling. */
        const val REMEMBERED: Int = 4_096
        private const val REJECTED = "rejected"
        private const val COMMITTED = "committed"
        private const val LOAD_FACTOR = 0.75f
        private val logger = KotlinLogging.logger {}

        /**
         * The receipts' subscription in [context]: its checkpoints and its parked aggregates are under it, one per
         * context, so two contexts of a service sharing a failure ledger never share an entry.
         */
        fun nameOf(context: String): String = "wow.receipts.$context"
    }
}

/**
 * Another context rejected a command a saga of [context] derived, and the saga has no `@OnRejected` handler for it:
 * parks the saga's source aggregate under its deriving subscription at that execution's version, or under the receipts
 * subscription as unrecoverable when that handler cannot be parked, its reason naming the rejection's code and message.
 */
internal class UnhandledReceiptRejectionException(val context: String, val rejected: CommandReceipt.Rejected<*>) :
    HandlingRejectedException(
        rejected.error,
        "${rejected.executionId.subscription} in $context takes no rejection of ${rejected.commandType}: " +
            "the derived command ${rejected.commandId} on ${rejected.ref} was rejected: " +
            "${rejected.error.code} ${rejected.error.message}",
    )
