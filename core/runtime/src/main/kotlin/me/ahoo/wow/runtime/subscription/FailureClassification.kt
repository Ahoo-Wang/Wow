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

package me.ahoo.wow.runtime.subscription

import me.ahoo.wow.kernel.AggregateOwnFailure
import me.ahoo.wow.kernel.FailureClassification
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.SourceCommitConflictException
import me.ahoo.wow.runtime.CommandBusyException
import me.ahoo.wow.runtime.access.PartialStateAccessException
import me.ahoo.wow.runtime.access.TargetCatchUpPendingException
import me.ahoo.wow.runtime.binding.UnreadReceiptsException
import me.ahoo.wow.runtime.command.UndeliverableReceiptException
import me.ahoo.wow.runtime.contract.PeerRevisionException
import me.ahoo.wow.runtime.reservation.ReservationLostException
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.FailureClassifier
import me.ahoo.wow.spi.subscription.FailureDescriber
import me.ahoo.wow.spi.subscription.FailureDescription

/**
 * How the subscriptions of a runtime classify their handlers' failures: Wow's own failures first (the kernel's
 * [me.ahoo.wow.kernel.KernelFailures] and the runtime's [OwnFailures]), then the handler's `@Retry`, then the
 * application's classifiers, then the modules' on the classpath ([FailureClassification.MODULES]), then the built-in
 * rules for SPI failures.
 */
internal object RuntimeFailures {
    /** The runtime's own classification, with no application classifier or describer. */
    val DEFAULT: FailureClassification by lazy { of() }

    /**
     * Wow's own classifiers ([OwnFailures] with the kernel's), then the handler's `@Retry`, then the [application]'s
     * classifiers, then the modules', then the built-in SPI rules; and the reasons of the [describers]' descriptions,
     * then the modules', then the runtime's own ([RuntimeDescriptions]).
     */
    fun of(
        application: List<FailureClassifier> = emptyList(),
        describers: List<FailureDescriber> = emptyList(),
    ): FailureClassification = FailureClassification.of(
        application,
        own = listOf(OwnFailures),
        reasons = FailureReasons.of(describers, own = listOf(RuntimeDescriptions)),
    )
}

/** The words of the runtime's descriptions. */
internal enum class RuntimePhrase {
    NOT_DECODABLE_BY_THIS_VERSION,
    DERIVES,
    TO_CONTEXT,
    BUT_ITS_CONTEXT_READS_NO_RECEIPTS,
    DECLARE_A_REJECTION_HANDLER_OF,
    AN_EARLIER_VERSION_OF_THE_AGGREGATE_WAS_NOT_DELIVERED,
    WAIT_AND_A_LATE_RECORD_RESOLVES_IT_IN_ORDER,
    OR_RETRY_BY_HAND_TO_ACCEPT_THE_GAP_AND_GO_ON_FROM_THE_NEXT_VERSION,
    OR_SKIP_TO_DROP_WHAT_IT_HOLDS,
    PEER_EVENT,
    IS_AT_REVISION,
    WHILE_THE_CONTRACT_DECLARES_REVISION,
    RETRY_ONCE_THE_CONSUMER_HOLDS_THE_CONTRACT_OF_THAT_REVISION,
    WHOSE_CLASS_READS_FROM_REVISION,
    TAKE_A_CONTRACT_WHOSE_CLASS_CARRIES_AN_UPGRADE_FROM_IT_THEN_RETRY,
    OR_SKIP_THE_ENTRY_OR_READ_IT_WITH_A_HANDLER_OF_THE_WHOLE_STREAM,
    RECEIPTS_TOPIC,
    IS_MISSING_WHILE_THE_BROKER_ANSWERS,
    CREATE_IT_THEN_RETRY,
    HAS_TOO_FEW_PARTITIONS,
    WHILE_THE_RECEIPT_GOES_TO_PARTITION,
    GIVE_IT_AT_LEAST_AS_MANY_AS_THE_LOG_OF_THE_CONTEXT_THAT_READS_IT_THEN_RETRY,
    DOES_NOT_TAKE_WRITES_OF_THIS_NODE_WHILE_THE_BROKER_ANSWERS,
    GRANT_THIS_NODE_WRITE_ON_IT_OR_WAIT_UNTIL_ITS_PARTITIONS_TAKE_WRITES_AGAIN_THEN_RETRY,
    LOST_A_KEY_IT_RESERVED_IN_THE_NAMESPACE,
    THE_AGGREGATE,
    COMMITTED_WITH_IT,
    BUT_IT_IS_HELD_BY_THE_AGGREGATE,
    BUT_NO_AGGREGATE_HOLDS_IT,
    RELEASE_IT_FROM_THE_FORMER_THEN_RETRY,
    OR_FREE_IT_AND_RESERVE_IT_FOR_THE_FORMER_AGAIN_THEN_SKIP,
    SENT_FROM_SOURCE_COMMIT,
    BUT_ITS_TARGET_HOLDS_THE_REQUEST_ID_FROM_SOURCE_COMMIT,
    BUT_ITS_TARGET_HOLDS_THE_REQUEST_ID_WITH_NO_SOURCE_COMMIT_ID_STORED,
    WHOSE_ID_IS_NO_NAME,
}

/**
 * What only the runtime throws, described: a message of a topic this version cannot decode
 * ([UndecodableEntryException]), what it could not decode being its cause's; a version a state topic did not deliver
 * ([VersionGapException]), by its code and what each of an operator's actions does; and a saga's command to another context
 * from a context that reads no receipts ([UnreadReceiptsException]), by the handler, the command's class and its
 * target's context; and another context's event a typed handler takes at a revision its contract does not declare
 * ([PeerRevisionException], #7604), by the event's name, the revision found and the contract's, and what an operator
 * does: retry once the consumer holds the newer contract, or, for an earlier revision, take a contract whose class
 * carries an upgrade from it, skip the entry or read it with a handler of the whole stream; and a receipt the command intake could not write while the
 * broker answers the node ([UndeliverableReceiptException], #7804), by its receipts topic, whether the node's admin
 * describes it as missing or of too few partitions for the receipt's, and what an operator does: create it, add
 * partitions to it, or grant the node `Write` on it or wait until its partitions take writes again, then retry. A
 * topic's name the description does not take (longer than a name) is left out. A committed fact's lost key describes
 * itself ([ReservationLostException.describe], #10328), and so does what keeps a history from being stamped with its
 * access attributes: a state this node computes only a part of ([PartialStateAccessException.describe]), by how many
 * fields, and a Sink that is behind ([TargetCatchUpPendingException.describe]), by its subscription and the position.
 * A timer's command whose request its target holds from another source commit ([SourceCommitConflictException]) is
 * described by the two commits' ids, or by that none is stored, and by nothing the command holds.
 */
internal object RuntimeDescriptions : FailureDescriber {
    override fun describe(failure: Throwable): FailureDescription? = when (failure) {
        is UndecodableEntryException ->
            FailureDescription.of(FailureDescription.phrase(RuntimePhrase.NOT_DECODABLE_BY_THIS_VERSION))

        is VersionGapException -> FailureDescription.of(
            FailureDescription.name(VersionGapException.CODE),
            FailureDescription.phrase(RuntimePhrase.AN_EARLIER_VERSION_OF_THE_AGGREGATE_WAS_NOT_DELIVERED),
            FailureDescription.phrase(RuntimePhrase.WAIT_AND_A_LATE_RECORD_RESOLVES_IT_IN_ORDER),
            FailureDescription.phrase(RuntimePhrase.OR_RETRY_BY_HAND_TO_ACCEPT_THE_GAP_AND_GO_ON_FROM_THE_NEXT_VERSION),
            FailureDescription.phrase(RuntimePhrase.OR_SKIP_TO_DROP_WHAT_IT_HOLDS),
        )

        is UnreadReceiptsException -> {
            val command = FailureDescription.type(failure.command.body.javaClass)
            FailureDescription.of(
                FailureDescription.name(failure.handler),
                FailureDescription.phrase(RuntimePhrase.DERIVES),
                command,
                FailureDescription.phrase(RuntimePhrase.TO_CONTEXT),
                FailureDescription.name(failure.command.ref.type.context),
                FailureDescription.phrase(RuntimePhrase.BUT_ITS_CONTEXT_READS_NO_RECEIPTS),
                FailureDescription.phrase(RuntimePhrase.DECLARE_A_REJECTION_HANDLER_OF),
                command,
            )
        }

        is PeerRevisionException -> describe(failure)

        is ReservationLostException -> failure.describe()

        is PartialStateAccessException -> failure.describe()

        is TargetCatchUpPendingException -> failure.describe()

        is UndeliverableReceiptException -> {
            val parts = listOfNotNull(
                FailureDescription.phrase(RuntimePhrase.RECEIPTS_TOPIC),
                runCatching { FailureDescription.name(failure.topic) }.getOrNull(),
            ) + undelivered(failure)
            FailureDescription.of(*parts.toTypedArray())
        }

        is SourceCommitConflictException -> describe(failure)

        else -> null
    }

    private fun describe(failure: SourceCommitConflictException): FailureDescription {
        val sent = listOf(FailureDescription.phrase(RuntimePhrase.SENT_FROM_SOURCE_COMMIT), commitOf(failure.sent))
        val held = failure.stored?.let {
            listOf(
                FailureDescription.phrase(RuntimePhrase.BUT_ITS_TARGET_HOLDS_THE_REQUEST_ID_FROM_SOURCE_COMMIT),
                commitOf(it),
            )
        } ?: listOf(
            FailureDescription.phrase(
                RuntimePhrase.BUT_ITS_TARGET_HOLDS_THE_REQUEST_ID_WITH_NO_SOURCE_COMMIT_ID_STORED,
            ),
        )
        return FailureDescription.of(*(sent + held).toTypedArray())
    }

    /** The id of a source commit; a fixed phrase for a text that is no name, which a producer of a topic may write. */
    private fun commitOf(id: String): FailureDescription.Part = runCatching { FailureDescription.name(id) }
        .getOrElse { FailureDescription.phrase(RuntimePhrase.WHOSE_ID_IS_NO_NAME) }

    /** Why the receipts topic of [failure] did not take the receipt, and what an operator does. */
    private fun undelivered(failure: UndeliverableReceiptException): List<FailureDescription.Part> {
        val tooFew = failure.tooFew
        return when {
            failure.missing -> listOf(
                FailureDescription.phrase(RuntimePhrase.IS_MISSING_WHILE_THE_BROKER_ANSWERS),
                FailureDescription.phrase(RuntimePhrase.CREATE_IT_THEN_RETRY),
            )

            tooFew != null -> listOf(
                FailureDescription.phrase(RuntimePhrase.HAS_TOO_FEW_PARTITIONS),
                FailureDescription.code(tooFew.partitions.toLong()),
                FailureDescription.phrase(RuntimePhrase.WHILE_THE_RECEIPT_GOES_TO_PARTITION),
                FailureDescription.code(tooFew.partition.toLong()),
                FailureDescription.phrase(
                    RuntimePhrase.GIVE_IT_AT_LEAST_AS_MANY_AS_THE_LOG_OF_THE_CONTEXT_THAT_READS_IT_THEN_RETRY
                ),
            )

            else -> listOf(
                FailureDescription.phrase(RuntimePhrase.DOES_NOT_TAKE_WRITES_OF_THIS_NODE_WHILE_THE_BROKER_ANSWERS),
                FailureDescription.phrase(
                    RuntimePhrase.GRANT_THIS_NODE_WRITE_ON_IT_OR_WAIT_UNTIL_ITS_PARTITIONS_TAKE_WRITES_AGAIN_THEN_RETRY
                ),
            )
        }
    }

    private fun describe(failure: PeerRevisionException): FailureDescription {
        val then = if (failure.newer) {
            listOf(
                FailureDescription.phrase(RuntimePhrase.RETRY_ONCE_THE_CONSUMER_HOLDS_THE_CONTRACT_OF_THAT_REVISION)
            )
        } else {
            listOf(
                FailureDescription.phrase(RuntimePhrase.WHOSE_CLASS_READS_FROM_REVISION),
                FailureDescription.code(failure.readsFrom.toLong()),
                FailureDescription.phrase(
                    RuntimePhrase.TAKE_A_CONTRACT_WHOSE_CLASS_CARRIES_AN_UPGRADE_FROM_IT_THEN_RETRY
                ),
                FailureDescription.phrase(
                    RuntimePhrase.OR_SKIP_THE_ENTRY_OR_READ_IT_WITH_A_HANDLER_OF_THE_WHOLE_STREAM
                ),
            )
        }
        val parts = listOf(
            FailureDescription.phrase(RuntimePhrase.PEER_EVENT),
            FailureDescription.name(failure.name),
            FailureDescription.phrase(RuntimePhrase.IS_AT_REVISION),
            FailureDescription.code(failure.found.toLong()),
            FailureDescription.phrase(RuntimePhrase.WHILE_THE_CONTRACT_DECLARES_REVISION),
            FailureDescription.code(failure.declared.toLong()),
        ) + then
        return FailureDescription.of(*parts.toTypedArray())
    }
}

/**
 * What only the runtime throws that is not already a [FailureClass.RECOVERABLE] [AggregateOwnFailure]:
 * - [CommandBusyException]: a command the node's own executor refused as busy is [FailureClass.BACKPRESSURE], a
 *   downstream that is up but overloaded, as a store that did not admit a call is;
 * - [UnreadReceiptsException]: a saga's command to another context from a context that reads no receipts is the code's
 *   mistake, [FailureClass.UNRECOVERABLE];
 * - [ReservationLostException]: a key a committed fact lost is [FailureClass.UNRECOVERABLE]: no retry gets it back, so
 *   it parks its aggregate at once, for an operator;
 * - [SourceCommitConflictException]: a command whose request its target holds from another source commit is
 *   [FailureClass.UNRECOVERABLE]: what the target holds never changes, so it parks at once, for an operator.
 *
 * Classified before a handler's `@Retry` lists and application classifiers (#10765), as [me.ahoo.wow.kernel.KernelFailures]
 * is. [UndecodableEntryException], [VersionGapException], [PeerRevisionException], [UndeliverableReceiptException],
 * [PartialStateAccessException], [TargetCatchUpPendingException] and
 * [me.ahoo.wow.runtime.command.HungDecisionException] implement [AggregateOwnFailure] and are classified
 * [FailureClass.RECOVERABLE] by the kernel first.
 */
internal object OwnFailures : FailureClassifier {
    override fun classify(failure: Throwable): FailureClass? = when (failure) {
        is CommandBusyException -> FailureClass.BACKPRESSURE
        is UnreadReceiptsException -> FailureClass.UNRECOVERABLE
        is ReservationLostException -> FailureClass.UNRECOVERABLE
        is SourceCommitConflictException -> FailureClass.UNRECOVERABLE
        else -> null
    }
}
