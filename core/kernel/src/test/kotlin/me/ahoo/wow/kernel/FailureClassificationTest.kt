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
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.client.CommandRejectedException
import me.ahoo.wow.api.client.CommandRequest
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.api.problem.RetryAdvice
import me.ahoo.wow.api.problem.WowProblemException
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.subscribe.ExecutionId
import me.ahoo.wow.api.subscribe.UnrecoverableHandlingException
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.id.IdGenerators
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.sink.SinkDestinationRemovedException
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.FailureClassifier
import me.ahoo.wow.test.rejectedResult
import me.ahoo.wow.test.stateEvent
import org.junit.jupiter.api.Test
import java.net.ConnectException
import java.sql.SQLException
import java.sql.SQLTransientConnectionException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The classification the runtime's subscriptions and the test DSL share: a handler's `@Retry`, the classifiers given,
 * the built-in rules, and the rejections that park at once.
 */
class FailureClassificationTest {
    private val classification = FailureClassification.DEFAULT

    @Test
    fun `the built-in rules know a downstream that is down, one that pushes back and a value refused for good`() {
        classification.classify(StorageUnavailableException("down"), null).assert().isEqualTo(FailureClass.SYSTEMIC)
        classification.classify(SinkDestinationRemovedException("removed"), null).assert()
            .isEqualTo(FailureClass.SYSTEMIC)
        classification.classify(IllegalStateException("wrapped", StorageUnavailableException("down")), null).assert()
            .isEqualTo(FailureClass.SYSTEMIC)
        classification.classify(StorageBusyException("busy"), null).assert().isEqualTo(FailureClass.BACKPRESSURE)
        FailureClassification.retryAfterOf(StorageBusyException("busy")).assert().isNull()
        val hintedBusy = StorageBusyException("busy", retryAfter = 50.milliseconds)
        FailureClassification.retryAfterOf(hintedBusy).assert().isEqualTo(50.milliseconds)
        FailureClassification.retryAfterOf(IllegalStateException("wrapped", hintedBusy)).assert()
            .isEqualTo(50.milliseconds)
        val busy = WowProblemException(FrameworkCodes.COMMAND_BUSY, 429, RetryAdvice.SAME_REQUEST, 1.seconds, "busy")
        classification.classify(busy, null).assert().isEqualTo(FailureClass.BACKPRESSURE)
        FailureClassification.retryAfterOf(IllegalStateException("x", busy)).assert().isEqualTo(1.seconds)
        classification.classify(StorageRefusedException("refused"), null).assert().isEqualTo(FailureClass.UNRECOVERABLE)
        classification.classify(IllegalStateException("broken"), null).assert().isEqualTo(FailureClass.RECOVERABLE)
        // A Wow API the handler used in a way it cannot serve fails the same way every time: the code's mistake.
        classification.classify(Misuse.Argument("No aggregate has a state of X."), null).assert()
            .isEqualTo(FailureClass.UNRECOVERABLE)
        classification.classify(Misuse.State("No URL calls context x."), null).assert()
            .isEqualTo(FailureClass.UNRECOVERABLE)
    }

    @Test
    fun `a load that overran while its log answered is recoverable, no outage and no aggregate's own failure`() {
        // #10696: a cause would be the overrun, a StorageUnavailableException, which the walk over causes finds.
        val overrun = DecideTimeoutException.load(AggregateType("shop", "cart").ref("tenant", "c-1"), 512, 5.seconds)
        overrun.cause.assert().isNull()
        overrun.bounded.assert().isFalse()
        overrun.assert().isNotInstanceOf(AggregateOwnFailure::class.java)
        classification.classify(overrun, null).assert().isEqualTo(FailureClass.RECOVERABLE)
        classification.classify(IllegalStateException("wrapped", overrun), null).assert()
            .isEqualTo(FailureClass.RECOVERABLE)
    }

    @Test
    fun `the handler's lists come first, then the classifiers given, then the built-in rules`() {
        val down = StorageUnavailableException("down")
        classification.classify(down, HandlerRetry(recoverable = listOf(StorageUnavailableException::class.java)))
            .assert().isEqualTo(FailureClass.RECOVERABLE)
        val given = FailureClassification.of(
            listOf(FailureClassifier { FailureClass.UNRECOVERABLE.takeIf { _ -> it is IllegalArgumentException } }),
        )
        given.classify(IllegalArgumentException("bad"), null).assert().isEqualTo(FailureClass.UNRECOVERABLE)
        given.classify(down, null).assert().isEqualTo(FailureClass.SYSTEMIC)
    }

    @Test
    fun `the kernel's own failures are classified before a handler's lists, whatever they name`() {
        val retryAll = HandlerRetry(
            recoverable = listOf(IllegalStateException::class.java, IllegalArgumentException::class.java),
        )
        listOf(
            UndeclaredSendException("shop.saga", String::class.java, "derives"),
            InvalidDerivedRequestException("No command request."),
            Misuse.State("No URL calls context x."),
            Misuse.Argument("No aggregate has a state of X."),
            // Wrapped, as a handler may rethrow it.
            IllegalStateException("wrapped", UndeclaredSendException("shop.saga", String::class.java, "derives")),
        ).forEach { classification.classify(it, retryAll).assert().isEqualTo(FailureClass.UNRECOVERABLE) }
        val parkAll = HandlerRetry(unrecoverable = listOf(IllegalStateException::class.java))
        val cart = AggregateType("shop", "cart").ref("tenant", "c-1")
        val late = HandlerTimeoutException("shop.saga", cart, 3, 5.seconds)
        classification.classify(late, parkAll).assert().isEqualTo(FailureClass.RECOVERABLE)
        val nonContiguous = NonContiguousHistoryException(cart, expected = 2, actual = 4)
        nonContiguous.assert().isInstanceOf(AggregateOwnFailure::class.java)
        classification.classify(nonContiguous, parkAll).assert().isEqualTo(FailureClass.RECOVERABLE)
        // Its aggregate's own (#8467), taken for systemic by neither a list nor an application's classifier.
        late.assert().isInstanceOf(AggregateOwnFailure::class.java)
        val systemicAll = FailureClassification.of(listOf(FailureClassifier { FailureClass.SYSTEMIC }))
        systemicAll.classify(late, HandlerRetry(systemic = listOf(IllegalStateException::class.java))).assert()
            .isEqualTo(FailureClass.RECOVERABLE)
        // The handler's own failure of the same class is still its list's.
        classification.classify(IllegalStateException("mine"), parkAll).assert().isEqualTo(FailureClass.UNRECOVERABLE)
    }

    @Test
    fun `wow's own classifiers come before the handler's lists and the application's, then modules and built-in`() {
        val down = StorageUnavailableException("down")
        val module = FailureClassifier {
            when (it) {
                is StorageUnavailableException -> FailureClass.RECOVERABLE
                is IllegalArgumentException -> FailureClass.SYSTEMIC
                else -> null
            }
        }
        val own = FailureClassifier { FailureClass.BACKPRESSURE.takeIf { _ -> it is IllegalArgumentException } }
        val modules = FailureClassification.of(own = listOf(own), modules = listOf(module))
        // A module's rule overrides the built-in one; Wow's own comes before handler lists, application and modules.
        modules.classify(down, null).assert().isEqualTo(FailureClass.RECOVERABLE)
        modules.classify(
            IllegalArgumentException("bad"),
            HandlerRetry(unrecoverable = listOf(IllegalArgumentException::class.java)),
        ).assert().isEqualTo(FailureClass.BACKPRESSURE)
        // For failures Wow's own does not claim, the application's overrides a module's.
        val application =
            FailureClassifier { FailureClass.UNRECOVERABLE.takeIf { _ -> it is IllegalArgumentException } }
        FailureClassification.of(listOf(application), modules = listOf(module))
            .classify(IllegalArgumentException("bad"), null).assert().isEqualTo(FailureClass.UNRECOVERABLE)
        // And Wow's own still comes before the application's.
        FailureClassification.of(listOf(application), listOf(own), listOf(module))
            .classify(IllegalArgumentException("bad"), null).assert().isEqualTo(FailureClass.BACKPRESSURE)
    }

    @Test
    fun `a classifier that throws an exception should be no opinion, the next one asked`() {
        val throwing = FailureClassifier { throw UnsupportedOperationException("the classifier is broken") }
        val next = FailureClassifier { FailureClass.UNRECOVERABLE.takeIf { _ -> it is ArithmeticException } }
        FailureClassification.of(listOf(throwing, next), modules = emptyList())
            .classify(ArithmeticException("failed"), null).assert().isEqualTo(FailureClass.UNRECOVERABLE)
        // With none left, the default.
        FailureClassification.of(listOf(throwing), modules = emptyList())
            .classify(ArithmeticException("failed"), null).assert().isEqualTo(FailureClass.RECOVERABLE)
    }

    @Test
    fun `a classifier that throws an error should be no opinion, a stack overflow too`() {
        listOf(NotImplementedError("TODO"), StackOverflowError("deep")).forEach { error ->
            val throwing = FailureClassifier { throw error }
            val next = FailureClassifier { FailureClass.SYSTEMIC.takeIf { _ -> it is ArithmeticException } }
            FailureClassification.of(listOf(throwing, next), modules = emptyList())
                .classify(ArithmeticException("failed"), null).assert().describedAs(error.javaClass.name)
                .isEqualTo(FailureClass.SYSTEMIC)
            FailureClassification.of(listOf(throwing), modules = emptyList())
                .classify(ArithmeticException("failed"), null).assert().describedAs(error.javaClass.name)
                .isEqualTo(FailureClass.RECOVERABLE)
        }
    }

    @Test
    fun `a classifier's fatal error should escape, as the node's to handle`() {
        val fatal = OutOfMemoryError("heap")
        val throwing = FailureClassifier { throw fatal }
        val thrown = runCatching {
            FailureClassification.of(listOf(throwing), modules = emptyList()).classify(ArithmeticException("x"), null)
        }.exceptionOrNull()
        thrown.assert().isSameAs(fatal)
    }

    @Test
    fun `a classifier's own cancellation or interrupt should be no opinion, no interrupt flag left on the thread`() {
        val unrecoverable = FailureClassifier { FailureClass.UNRECOVERABLE }
        listOf(CancellationException("its own withTimeout"), InterruptedException("join")).forEach { failure ->
            val throwing = FailureClassifier { throw failure }
            FailureClassification.of(listOf(throwing, unrecoverable), modules = emptyList())
                .classify(ArithmeticException("x"), null).assert().describedAs(failure.javaClass.name)
                .isEqualTo(FailureClass.UNRECOVERABLE)
            Thread.interrupted().assert().describedAs(failure.javaClass.name).isFalse()
        }
    }

    @Test
    fun `a failure a handler says no retry changes should park at once, unless its own @Retry says otherwise`() {
        class UnknownBuyerException : UnrecoverableHandlingException("The notification service knows no such buyer.")
        classification.classify(UnrecoverableHandlingException("No retry changes this."), null)
            .assert().isEqualTo(FailureClass.UNRECOVERABLE)
        classification.classify(UnknownBuyerException(), null).assert().isEqualTo(FailureClass.UNRECOVERABLE)
        classification.classify(IllegalStateException("wrapped", UnknownBuyerException()), null)
            .assert().isEqualTo(FailureClass.UNRECOVERABLE)
        classification.classify(
            UnknownBuyerException(),
            HandlerRetry(recoverable = listOf(UnknownBuyerException::class.java)),
        ).assert().isEqualTo(FailureClass.RECOVERABLE)
    }

    @Test
    fun `without the modules that own them, raw JDBC and network failures are recoverable`() {
        // Neither wow-postgres nor wow-client is on this classpath: no module classifies their technologies' failures.
        FailureClassification.MODULES.assert().isEmpty()
        listOf(
            ConnectException("refused"),
            SQLTransientConnectionException("pool timed out"),
            SQLException("connection failure", "08006"),
        ).forEach { classification.classify(it, null).assert().isEqualTo(FailureClass.RECOVERABLE) }
    }

    @Test
    fun `a call's rejection no handler takes is a rejection, which parks at once`() {
        val command = Command("c-1", "r-1", AggregateType("shop", "cart").ref("t", "cart-1"), AddItem("mug", 1))
        val rejected = CommandRejectedException(rejectedResult(command, "cart.full", "The cart is full."))
        val thrown = CallRejectedHandlingException(rejected)
        thrown.rejected.assert().isSameAs(rejected)
        thrown.error.code.assert().isEqualTo("cart.full")
        (thrown is HandlingRejectedException).assert().isTrue()
    }

    data class Order(val id: String)
    data class OrderPlaced(val note: String)
    data class Ship(val orderId: String)

    /** A saga context whose contracts name no command: as a node whose peer's api module is missing. */
    private fun sagaContext(): ExecutionSagaContext {
        val order = AggregateType("shop", "order").ref("t", "o-1")
        val execution = ExecutionId("shop", "ShipmentSaga.onPlaced", order, 1)
        return ExecutionSagaContext(
            execution,
            stateEvent(order, Order("o-1"), OrderPlaced("n")),
            IdGenerators.DEFAULT,
            CommandTypes.NONE,
            EventCodec(),
        )
    }

    private val shipment = AggregateType("shop", "shipment")

    private fun classOf(mistake: () -> Unit): FailureClass =
        classification.classify(checkNotNull(runCatching(mistake).exceptionOrNull()), null)

    @Test
    fun `a saga's own mistakes should be unrecoverable wherever its derivation finds them`() {
        // #6795: each fails the same way on every retry, so the aggregate parks at once, as a wait or a timeout on a
        // request does (InvalidDerivedRequestException) and as a decide function's misused schedule does (Misuse).
        val mistakes = mapOf<String, () -> Unit>(
            "a request with a timeout" to {
                sagaContext().commandsOf(listOf(CommandRequest.of(Ship("o-1"), type = shipment, timeout = 1.seconds)))
            },
            "a request whose target no contract names" to {
                sagaContext().commandsOf(listOf(CommandRequest.of(Ship("o-1"))))
            },
            "a lifecycle command without its target" to {
                sagaContext().commandsOf(listOf(CommandRequest.of(DeleteAggregate(), "o-1")))
            },
            "a schedule of a command no Manifest names" to {
                sagaContext().schedule("remind", ScheduleRule.At(1_000), CommandRequest.of(Ship("o-1"), "s-1", shipment))
            },
            "a schedule with an expected version" to {
                sagaContext().schedule(
                    "remind",
                    ScheduleRule.At(1_000),
                    CommandRequest.of(Ship("o-1"), "s-1", shipment, expectedVersion = 3),
                )
            },
            "a context that is not the kernel's" to {
                derivationOf(ExecutionContext(ExecutionId("shop", "ShipmentSaga.onPlaced", shipment.ref("t", "s"), 1)))
            },
        )
        mistakes.forEach { (mistake, make) ->
            classOf(make).assert().describedAs(mistake).isEqualTo(FailureClass.UNRECOVERABLE)
        }
    }

    @Test
    fun `a cause-less history-incomplete problem stays recoverable despite systemic or unrecoverable handler rules`() {
        val incomplete = WowProblemException(
            FrameworkCodes.AGGREGATE_HISTORY_INCOMPLETE,
            500,
            RetryAdvice.NONE,
            null,
            "The history of shop.cart/t/c-1 is incomplete: version 2 is missing.",
        )
        val systemicApp = FailureClassifier {
            FailureClass.SYSTEMIC.takeIf { _ -> it is WowProblemException && it.status >= 500 }
        }
        val withApp = FailureClassification.of(listOf(systemicApp), modules = emptyList())
        withApp.classify(incomplete, HandlerRetry(systemic = listOf(WowProblemException::class.java)))
            .assert().isEqualTo(FailureClass.RECOVERABLE)
        withApp.classify(incomplete, HandlerRetry(unrecoverable = listOf(WowProblemException::class.java)))
            .assert().isEqualTo(FailureClass.RECOVERABLE)
        withApp.classify(incomplete, null).assert().isEqualTo(FailureClass.RECOVERABLE)
    }

    private suspend fun decodeFailureViaKernel(
        model: AggregateModel<Order>,
        codec: EventCodec,
        id: String,
        record: EventRecord,
    ): Throwable {
        val log = InMemoryEventLog(1)
        val ref = model.type.ref("t", id)
        log.append(
            EventStreamRecord(
                ref = ref,
                version = 1,
                commandId = "c-$id",
                requestId = "r-$id",
                commandType = "shop.order.Place",
                commitTime = 1L,
                events = listOf(record),
                scope = Scope.NONE,
                appendId = "append-$id",
            ),
        )
        return checkNotNull(runCatching { Kernel(log, codec = codec).stateAt(model, ref, 1) }.exceptionOrNull())
    }

    private fun commandFailedProblem(cause: Throwable) =
        WowProblemException(FrameworkCodes.COMMAND_FAILED, 500, RetryAdvice.NONE, null, "failed", cause = cause)

    @Test
    fun `own-log newer-revision and unknown-event decode failures stay recoverable before retry lists and classifiers`():
        Unit = runBlocking {
        val model = aggregate<Order>("shop", "order") {
            initial { Order(it.id) }
            evolve<OrderPlaced> { }
            retired("shop.order.Legacy")
        }
        val codec = EventCodec()
        val newerRecord = EventRecord("shop.order.OrderPlaced", 2, """{"note":"ok"}""")
        val unknownRecord = EventRecord("shop.order.AddedInNextMinor", 1, """{"note":"ok"}""")
        val malformedRecord = EventRecord("shop.order.OrderPlaced", 1, "{not json")
        val retiredRecord = EventRecord("shop.order.Legacy", 1, "{}")
        val bareNewer = checkNotNull(runCatching { codec.decode(model, newerRecord) }.exceptionOrNull())
        val bareUnknown = checkNotNull(runCatching { codec.decode(model, unknownRecord) }.exceptionOrNull())
        val bareMalformed = checkNotNull(runCatching { codec.decode(model, malformedRecord) }.exceptionOrNull())
        val bareRetired = checkNotNull(runCatching { codec.decode(model, retiredRecord) }.exceptionOrNull())
        val wrappedNewer = decodeFailureViaKernel(model, codec, "o-newer", newerRecord)
        val wrappedUnknown = decodeFailureViaKernel(model, codec, "o-unknown", unknownRecord)
        val wrappedMalformed = decodeFailureViaKernel(model, codec, "o-bad", malformedRecord)

        val classes = listOf(IllegalStateException::class.java, IllegalArgumentException::class.java)
        val retryLists = listOf(HandlerRetry(unrecoverable = classes), HandlerRetry(systemic = classes))
        val appClassifiers = listOf(
            FailureClassification.of(listOf(FailureClassifier { FailureClass.UNRECOVERABLE })),
            FailureClassification.of(listOf(FailureClassifier { FailureClass.SYSTEMIC })),
        )

        // Rolling-upgrade mismatches (bare and wrapped in UnreadableEventException) are Wow's own recoverable
        // failures before any @Retry list or application classifier (#11074).
        bareNewer.assert().isInstanceOf(EventRevisionException::class.java)
        bareUnknown.assert().isInstanceOf(UnknownEventException::class.java)
        val own = listOf(bareNewer, bareUnknown, wrappedNewer, wrappedUnknown, commandFailedProblem(wrappedNewer))
        val notOwn = listOf(
            bareMalformed,
            bareRetired,
            wrappedMalformed,
            commandFailedProblem(wrappedMalformed),
            IllegalStateException("x"),
        )
        own.forEach { AggregateOwnFailure.isOwn(it).assert().isTrue() }
        notOwn.forEach { AggregateOwnFailure.isOwn(it).assert().isFalse() }
        listOf(bareNewer, bareUnknown, wrappedNewer, wrappedUnknown).forEach { failure ->
            retryLists.forEach { classification.classify(failure, it).assert().isEqualTo(FailureClass.RECOVERABLE) }
            appClassifiers.forEach { custom ->
                custom.classify(failure, retryLists.first()).assert().isEqualTo(FailureClass.RECOVERABLE)
            }
        }

        // Genuine payload deserialization errors remain classified by their cause.
        bareMalformed.assert().isNotInstanceOf(AggregateOwnFailure::class.java)
        bareRetired.assert().isNotInstanceOf(AggregateOwnFailure::class.java)
        val unrecoverablePayload = HandlerRetry(unrecoverable = listOf(RuntimeException::class.java))
        classification.classify(bareMalformed, unrecoverablePayload).assert().isEqualTo(FailureClass.UNRECOVERABLE)
        classification.classify(wrappedMalformed, unrecoverablePayload).assert().isEqualTo(FailureClass.UNRECOVERABLE)
        appClassifiers.first().classify(wrappedMalformed, null).assert().isEqualTo(FailureClass.UNRECOVERABLE)
    }
}
