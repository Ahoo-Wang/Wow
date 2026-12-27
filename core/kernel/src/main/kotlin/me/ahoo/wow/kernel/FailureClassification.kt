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

import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.ErrorInfo
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.subscribe.UnacceptedRejectionException
import me.ahoo.wow.api.subscribe.UnrecoverableHandlingException
import me.ahoo.wow.kernel.schedule.UnreadableScheduleRuleException
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.FailureClassifier
import me.ahoo.wow.spi.transport.TransportRefusedException
import me.ahoo.wow.spi.transport.TransportUnavailableException
import java.util.ServiceLoader
import kotlin.time.Duration

/**
 * How a handler's failures are classified, by the runtime's subscriptions and by the test DSL alike: Wow's own
 * failures first ([KernelFailures] and the caller's [own], walked cause by cause so an outer failure wins over its
 * cause), whatever the handler's lists or application classifiers say; then a handler's own
 * `@Retry(recoverable, unrecoverable, systemic)` ([HandlerRetry.classify]), of the failure itself or, for an
 * [UnreadableEventException], of what the kernel could not read; then, for the failure and each of its causes
 * in turn, each of [classifiers] in order, the first class one gives deciding; [FailureClass.RECOVERABLE] when none
 * does. A classifier that throws anything but a fatal error, an [Error] or its own cancellation included, gives no
 * opinion: it is logged ([ExtensionFailures]) and the next one is asked. [of] orders them: Wow's own ([KernelFailures]
 * and [own]) before the handler's lists, then the application's, then the modules' found on the classpath ([MODULES]),
 * then the built-in rules for Wow's SPI failures ([BuiltInFailures]). A [HandlingRejectedException] is no failure to
 * classify: a business outcome, it parks the aggregate at once.
 *
 * It also gives the reason a parked aggregate records for a failure ([reasonOf]), by its [reasons]: the class name and
 * a value-free description, never the failure's message (#6588); and the failure as the node's log takes it ([forLog]).
 */
@InternalWowApi
class FailureClassification private constructor(
    private val own: List<FailureClassifier>,
    private val classifiers: List<FailureClassifier>,
    private val reasons: FailureReasons = FailureReasons.DEFAULT,
) {
    private val extensions = ExtensionFailures("failure classifier")

    /** The reason a parked aggregate records for [failure] ([FailureReasons.reasonOf]). */
    fun reasonOf(failure: Throwable): String = reasons.reasonOf(failure)

    /**
     * [failure] as the node's log takes it: without its messages when a describer knows any of it
     * ([FailureReasons.forLog]).
     */
    fun forLog(failure: Throwable): Throwable = reasons.forLog(failure)

    /** The class of [failure] of a handler whose budget is [retry]. */
    fun classify(failure: Throwable, retry: HandlerRetry?): FailureClass {
        // An event the kernel could not read classifies as what it could not read (its cause).
        val subject = (failure as? UnreadableEventException)?.cause ?: failure
        // Wow's own failures are no handler's: a list or classifier naming IllegalStateException would misclassify
        // them (#10765). Walked cause by cause so an outer failure (e.g. an undecodable record) wins over its cause.
        causes(failure).forEach { cause ->
            own.forEach { classifier -> classifier.classify(cause)?.let { return it } }
        }
        retry?.classify(subject)?.let { return it }
        // A classifier that throws gives no opinion: the others classify, as if it had none (#7537).
        causes(failure).forEach { cause ->
            classifiers.forEach { classifier ->
                extensions.consulted(classifier) { it.classify(cause) }?.let { return it }
            }
        }
        return FailureClass.RECOVERABLE
    }

    @InternalWowApi
    companion object {
        /** The causes a classification walks at most: the failure, its cause, and so on. */
        private const val MAX_CAUSES = 16

        /**
         * The classifiers of the modules on the classpath (`ServiceLoader`, from a module's
         * `META-INF/services/me.ahoo.wow.spi.subscription.FailureClassifier`), as `StoreProvider`s and
         * `TransportProvider`s are found: each knows the raw failures of its own technology that an application's
         * handler meets (a JDBC driver's in `wow-postgres`, the JDK's network failures in `wow-client`), in the order
         * of their class names.
         */
        val MODULES: List<FailureClassifier> by lazy { modulesOf(FailureClassification::class.java.classLoader) }

        /** The modules' classifiers [classLoader] finds, as [MODULES] are found. */
        fun modulesOf(classLoader: ClassLoader): List<FailureClassifier> =
            ServiceLoader.load(FailureClassifier::class.java, classLoader).sortedBy { it.javaClass.name }

        /** The modules' classifiers, then the built-in one: no application's, as the test DSL classifies. */
        val DEFAULT: FailureClassification by lazy { of() }

        /**
         * Wow's own classifiers ([KernelFailures] and the caller's [own], e.g. the runtime's) before a handler's
         * `@Retry` lists, then the [application]'s, then the [modules]', then the built-in rules for SPI failures:
         * the first that knows a failure decides; [reasons] gives the reasons ([reasonOf]).
         */
        fun of(
            application: List<FailureClassifier> = emptyList(),
            own: List<FailureClassifier> = emptyList(),
            modules: List<FailureClassifier> = MODULES,
            reasons: FailureReasons = FailureReasons.DEFAULT,
        ): FailureClassification = FailureClassification(
            own = listOf(KernelFailures) + own,
            classifiers = application + modules + BuiltInFailures,
            reasons = reasons,
        )

        /**
         * The wait [failure] asks for before a retry, the server's `Retry-After` ([WowProblemException.retryAfter] or
         * [StorageBusyException.retryAfter]), from it or the first of its causes that gives one; null when none does.
         */
        fun retryAfterOf(failure: Throwable): Duration? = causes(failure).firstNotNullOfOrNull {
            when (it) {
                is WowProblemException -> it.retryAfter
                is StorageBusyException -> it.retryAfter
                else -> null
            }
        }

        private fun causes(failure: Throwable): Sequence<Throwable> {
            val seen = HashSet<Throwable>()
            return generateSequence(failure) { it.cause }.takeWhile { seen.add(it) }.take(MAX_CAUSES)
        }
    }
}

/**
 * The failures classified whatever the modules: Wow's own SPI failures, which every backend throws for its
 * technology's. A raw failure of a technology (a JDBC driver's, the JDK's network failures) is the classifier's of the
 * module that owns it ([FailureClassification.MODULES]); without that module, it is recoverable.
 *
 * - [FailureClass.SYSTEMIC], a downstream that is down: a store a port could not reach ([StorageUnavailableException],
 *   or a command or call answered `wow.storage.unavailable`), a peer a client reached no node of
 *   (`wow.peer.unavailable`), a transport it could not reach ([TransportUnavailableException]), and a sink whose
 *   destination table, view or index was removed under an advanced checkpoint ([SinkDestinationRemovedException]).
 * - [FailureClass.BACKPRESSURE], a downstream that is up but overloaded: a store that did not admit the call
 *   ([StorageBusyException], a query store's bulkhead or a server at its capacity; checked before the
 *   [StorageUnavailableException] it is a kind of), and a command or call answered `wow.command.busy`,
 *   `wow.wait.timeout` or `wow.query.busy`, or 429 with a `Retry-After` ([WowProblemException]). The runtime adds the
 *   commands its own executors refused as busy.
 * - [FailureClass.UNRECOVERABLE], a value a store or a transport refused for good ([StorageRefusedException],
 *   [TransportRefusedException]): writing it again fails the same way, so the aggregate is parked at once; and a
 *   failure a handler says no retry changes ([UnrecoverableHandlingException]). The kernel's own are [KernelFailures]'.
 *
 * Nothing else is unrecoverable: an entry this version cannot decode, say, is retried and parked, and its parked
 * retries handle it once a version that can runs. A store's timeout ([me.ahoo.wow.spi.StorageTimeoutException]) is
 * recoverable, retried within its budget, and counted toward an inferred pause: a store that hangs hangs for every
 * aggregate, so it is no [AggregateOwnFailure].
 */
internal object BuiltInFailures : FailureClassifier {
    private const val TOO_MANY_REQUESTS = 429

    /** The codes of a downstream that asks to be called later. */
    private val BACKPRESSURE_CODES: Set<String> =
        setOf(FrameworkCodes.COMMAND_BUSY, FrameworkCodes.WAIT_TIMEOUT, FrameworkCodes.QUERY_BUSY)

    override fun classify(failure: Throwable): FailureClass? = when (failure) {
        is StorageBusyException -> FailureClass.BACKPRESSURE
        is WowProblemException -> when {
            failure.code in BACKPRESSURE_CODES -> FailureClass.BACKPRESSURE
            failure.status == TOO_MANY_REQUESTS && failure.retryAfter != null -> FailureClass.BACKPRESSURE
            failure.code == FrameworkCodes.STORAGE_UNAVAILABLE -> FailureClass.SYSTEMIC
            failure.code == FrameworkCodes.PEER_UNAVAILABLE -> FailureClass.SYSTEMIC
            else -> null
        }
        is StorageRefusedException,
        is TransportRefusedException,
        is UnrecoverableHandlingException,
        -> FailureClass.UNRECOVERABLE
        is StorageUnavailableException,
        is TransportUnavailableException,
        is SinkDestinationRemovedException,
        -> FailureClass.SYSTEMIC
        else -> null
    }
}

/**
 * The kernel's own failures, classified before a handler's `@Retry` lists and classifiers
 * ([FailureClassification.classify]): several extend [IllegalStateException], so a list naming it would turn the code's
 * mistake into retries, or an aggregate's own framework failure into an unrecoverable park or a partition pause (#10765).
 *
 * - [FailureClass.UNRECOVERABLE], the code's mistake, which fails the same way every time: a saga's handler that sends
 *   a command its `@Sends` does not declare ([UndeclaredSendException]), or that derives what is no derived request
 *   ([InvalidDerivedRequestException]: no command request, or one with a wait or a timeout); a Wow API the handler
 *   used in a way it cannot serve ([Misuse]: a read of a state class no aggregate has, a command to a context no peer
 *   describes).
 * - [FailureClass.RECOVERABLE], every [AggregateOwnFailure] (a handler's timeout, a version gap, an undecodable record,
 *   an own-log newer-revision or unknown-event decode mismatch, a peer event revision or upgrade failure, a
 *   non-contiguous history, an undeliverable receipt, a hung command decision) and an unreadable stored schedule rule
 *   ([UnreadableScheduleRuleException]).
 */
internal object KernelFailures : FailureClassifier {
    override fun classify(failure: Throwable): FailureClass? = when {
        failure is UndeclaredSendException || failure is InvalidDerivedRequestException || failure is Misuse ->
            FailureClass.UNRECOVERABLE
        AggregateOwnFailure.isOwn(failure) || failure is UnreadableScheduleRuleException ->
            FailureClass.RECOVERABLE
        else -> null
    }
}

/**
 * A recoverable failure Wow has established is its aggregate's alone, never a sign that what every aggregate of a
 * partition needs is down: [KernelFailures] classifies it [FailureClass.RECOVERABLE] before a handler's `@Retry` lists
 * and every classifier (#10765), and a subscription's partition pause counts it toward no pause and charges it to its
 * aggregate while paused too, so it is retried within its budget and then parked, however many aggregates fail so
 * within the window, while the partition goes on with the rest. Wow's own failures implement it:
 * - an attempt that ran past its handler's timeout ([HandlerTimeoutException], #8467): a hung aggregate spends its own
 *   budget, while a store that hangs for every aggregate still counts when its own time limit
 *   ([me.ahoo.wow.spi.StorageTimeoutException]) is shorter than the handler's timeout;
 * - an own-log newer-revision ([EventRevisionException]) or unknown-event ([UnknownEventException]) decode mismatch
 *   during a rolling upgrade (#11074), whether thrown bare or wrapped in [UnreadableEventException] (or a local
 *   [WowProblemException] carrying one);
 * - an undecodable topic record, a state topic version gap, a peer event revision or upgrade mismatch, a
 *   non-contiguous aggregate history, a hung command decision, and a command intake's undeliverable receipt (#7804).
 *
 * The pause inspects [isOwn] rather than walking arbitrary application causes: Wow throws its own failures unwrapped
 * or inside [UnreadableEventException] (or a local [WowProblemException] carrying one), and [isOwn] also treats a
 * [WowProblemException] answered with [FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE] from a read or command the same
 * way (whose cause does not cross a forward or a peer HTTP hop).
 */
@InternalWowApi
interface AggregateOwnFailure {
    @InternalWowApi
    companion object {
        /**
         * Whether [failure] is established to be its aggregate's own recoverable failure: an [AggregateOwnFailure]
         * itself, an [UnreadableEventException] whose cause is one, a [WowProblemException] answered with
         * [FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE], or a [WowProblemException] directly wrapping such an
         * [UnreadableEventException].
         */
        fun isOwn(failure: Throwable): Boolean = when (failure) {
            is AggregateOwnFailure -> true
            is UnreadableEventException -> failure.cause is AggregateOwnFailure
            is WowProblemException ->
                failure.code == FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE ||
                    (failure.cause as? UnreadableEventException)?.let(::isOwn) == true
            else -> false
        }
    }
}

/**
 * A handling that failed for a business reason, which no retry changes: a subscription does not retry it but parks
 * the aggregate at once, and a wait at the hop ends REJECTED with [error]. A saga's call or derived command whose
 * rejection no `@OnRejected` handler takes ends a handling so.
 */
@InternalWowApi
open class HandlingRejectedException(val error: ErrorInfo, message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * A saga's handler let through the rejection of a synchronous call it made, which no `@OnRejected` handler of the
 * saga takes: a business outcome, so the aggregate parks at once, without a retry, as for a derived command's
 * rejection no handler takes, and a wait at the saga's hop ends REJECTED with the target's error.
 */
@InternalWowApi
class CallRejectedHandlingException(val rejected: CommandRejectedException) :
    HandlingRejectedException(rejected.error, rejected.message!!, rejected)

/**
 * A saga's `@OnRejected` [handler] did not accept the rejection it was handed ([UnacceptedRejectionException],
 * `CommandReceipt.Rejected.accept`): a business outcome, answered as a rejection no handler takes, so the aggregate parks
 * at once, without a retry, and a wait at the saga's hop ends REJECTED with the rejection's error.
 */
@InternalWowApi
class UnacceptedRejectionHandlingException(val handler: String, val unaccepted: UnacceptedRejectionException) :
    HandlingRejectedException(unaccepted.rejected.error, "$handler ${unaccepted.message}", unaccepted)
