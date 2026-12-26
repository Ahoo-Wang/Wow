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

package me.ahoo.wow.runtime.ledger

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.decide.Rejection
import me.ahoo.wow.kernel.memory.InMemoryFailureLedger
import me.ahoo.wow.runtime.cancelledByFatal
import me.ahoo.wow.runtime.carrying
import me.ahoo.wow.runtime.overflown
import me.ahoo.wow.runtime.subscription.RetryOutcome
import me.ahoo.wow.runtime.subscription.RuntimeFailures
import me.ahoo.wow.spi.StorageRefusedException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.ledger.ParkedAggregates
import me.ahoo.wow.spi.observation.ObservedEvent.MaintenanceSkipped.Work
import me.ahoo.wow.spi.subscription.FailureClass
import me.ahoo.wow.spi.subscription.FailureClassifier
import me.ahoo.wow.spi.subscription.FailureDescriber
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The skips of a context's background work on their own: what the walk's and the rebuild's tests do not reach. */
class MaintenanceSkipsTest {
    private val type = AggregateType("office", "document")
    private val other = AggregateType("office", "other")
    private val ledger = InMemoryFailureLedger()
    private val skips =
        MaintenanceSkips("office", Work.ACCESS_WALK, { of -> SkipLedger(ledger, 4).takeIf { of == type } })
    private val parked = SubscriptionId("office", MaintenanceSkips.ACCESS_WALK)

    @Test
    fun `a type without a ledger skips nothing, a failure of it stopping the work`(): Unit = runBlocking {
        val ref = other.ref("tenant", "a")

        assertThrows<StorageRefusedException> {
            runBlocking { skips.attempt(ref) { throw StorageRefusedException("refused") } }
        }
        skips.attempt(ref) {}.assert().isTrue()
        skips.retry(ref, parkingId = null) { true }.assert().isEqualTo(RetryOutcome.RESOLVED)
        skips.absent(ref).assert().isFalse()
        skips.skip(ref).assert().isTrue()
        skips.parked(ref).assert().isFalse()
        skips.toString().assert().isEqualTo("MaintenanceSkips(office, wow.access.walk)")
    }

    @Test
    fun `an operator's retry resolves on success, keeps the entry when it fails again, and rethrows the rest`(): Unit =
        runBlocking {
            val ref = type.ref("tenant", "a")
            ParkedAggregates(ledger).park(ParkedAggregate.of(parked, ref, 0, 1, "skipped", 1))

            val unreplayable = UnreplayableHistoryException(ref, IllegalStateException("again"))
            skips.retry(ref, parkingId = null) { throw unreplayable }.assert().isEqualTo(RetryOutcome.PARKED)
            (ledger.parked(parked, ref) != null).assert().isTrue()
            assertThrows<StorageUnavailableException> {
                runBlocking { skips.retry(ref, parkingId = null) { throw StorageUnavailableException("down") } }
            }
            assertThrows<CancellationException> {
                runBlocking { skips.retry(ref, parkingId = null) { throw CancellationException("stopping") } }
            }
            skips.retry(ref, parkingId = null) { false }.assert().isEqualTo(RetryOutcome.PARKED)
            (ledger.parked(parked, ref) != null).assert().isTrue()

            skips.retry(ref, parkingId = null) { true }.assert().isEqualTo(RetryOutcome.RESOLVED)
            (ledger.parked(parked, ref) != null).assert().isFalse()
        }

    @Test
    fun `a fatal error below a failure is thrown, and skips nothing`(): Unit = runBlocking {
        val ref = type.ref("tenant", "a")
        val refused = { cause: Throwable? -> StorageRefusedException("refused", cause) }
        val fatal = OutOfMemoryError("heap")
        (carrying(fatal, refused) + UnreplayableHistoryException(ref, fatal)).forEach { failure ->
            skips.skippable(failure).assert().describedAs(failure.toString()).isFalse()
            runCatching { skips.attempt(ref) { throw failure } }.exceptionOrNull().assert().isSameAs(fatal)
            runCatching { skips.retry(ref, parkingId = null) { throw failure } }.exceptionOrNull().assert()
                .isSameAs(fatal)
            (ledger.parked(parked, ref) != null).assert().isFalse()
        }

        val cancelled = cancelledByFatal()
        runCatching { skips.attempt(ref) { throw cancelled } }.exceptionOrNull().assert().isSameAs(cancelled)
        runCatching { skips.retry(ref, parkingId = null) { throw cancelled } }.exceptionOrNull().assert()
            .isSameAs(cancelled)
        (ledger.parked(parked, ref) != null).assert().isFalse()

        // A stack overflow is the aggregate's, however deep it is.
        val overflown = overflown(refused)
        skips.attempt(ref) { throw overflown }.assert().isFalse()
        (ledger.parked(parked, ref) != null).assert().isTrue()
        skips.retry(ref, parkingId = null) { throw overflown }.assert().isEqualTo(RetryOutcome.PARKED)
    }

    @Test
    fun `a success resolves the entry that stood before it began, never one made while it ran`(): Unit = runBlocking {
        val ref = type.ref("tenant", "a")
        suspend fun parks() = ParkedAggregates(ledger).park(ParkedAggregate.of(parked, ref, 0, 1, "skipped", 1)).changed

        // Made by this node, which lists what it parks, while the run's listing stands.
        skips.attempt(type.ref("tenant", "b")) {}.assert().isTrue()
        skips.attempt(ref) { skips.absent(ref).assert().isTrue() }.assert().isTrue()
        (ledger.parked(parked, ref) != null).assert().isTrue()

        // The next success is of work that began after it.
        skips.attempt(ref) {}.assert().isTrue()
        (ledger.parked(parked, ref) != null).assert().isFalse()

        // Beyond the entries it lists, too.
        repeat(MANY) {
            ParkedAggregates(
                ledger
            ).park(ParkedAggregate.of(parked, type.ref("tenant", "p-%06d".format(it)), 0, 1, "skipped", 1))
        }
        skips.refresh()
        skips.attempt(ref) { parks().assert().isTrue() }.assert().isTrue()
        (ledger.parked(parked, ref) != null).assert().isTrue()

        // If a standing entry is replaced by a new parkingId while work runs, attempt's fenced resolve keeps the new one.
        val before = ledger.parked(parked, ref)!!
        val newer = before.copyWith(parkingId = "newer-parking-id", reason = "replaced while running")
        skips.attempt(ref) {
            ledger.replace(before, newer.copyWith(revision = before.revision + 1)).assert().isTrue()
        }.assert().isTrue()
        ledger.parked(parked, ref)!!.parkingId.assert().isEqualTo("newer-parking-id")
    }

    @Test
    fun `beyond the entries it lists, every success resolves its aggregate's entry by key`(): Unit = runBlocking {
        repeat(MANY) {
            val ref = type.ref("tenant", "p-%06d".format(it))
            ParkedAggregates(ledger).park(ParkedAggregate.of(parked, ref, 0, 1, "skipped", 1))
        }
        val last = type.ref("tenant", "p-%06d".format(MANY - 1))

        skips.attempt(last) {}.assert().isTrue()

        (ledger.parked(parked, last) != null).assert().isFalse()
    }

    @Test
    fun `an aggregate is parked as the run's listing says, and beyond the entries it lists as its entry says`(): Unit =
        runBlocking {
            val one = type.ref("tenant", "a")
            val other = type.ref("tenant", "b")
            ParkedAggregates(ledger).park(ParkedAggregate.of(parked, one, 0, 1, "skipped", 1))
            skips.parked(one).assert().isTrue()
            skips.parked(other).assert().isFalse()

            repeat(MANY) {
                ParkedAggregates(
                    ledger
                ).park(ParkedAggregate.of(parked, type.ref("tenant", "p-%06d".format(it)), 0, 1, "skipped", 1))
            }
            skips.refresh()
            skips.parked(type.ref("tenant", "p-%06d".format(MANY - 1))).assert().isTrue()
            skips.parked(type.ref("tenant", "q")).assert().isFalse()
        }

    /** The skips of [work] whose application classifier throws [thrown] for every failure it is asked of. */
    private fun skipsClassifiedBy(thrown: Throwable) = MaintenanceSkips(
        "office",
        Work.ACCESS_WALK,
        { of -> SkipLedger(ledger, 4).takeIf { of == type } },
        RuntimeFailures.of(listOf(FailureClassifier { throw thrown })),
    )

    @Test
    fun `a classifier that throws an exception should be no opinion, the work's own failure the one thrown`(): Unit =
        runBlocking {
            val skips = skipsClassifiedBy(UnsupportedOperationException("the classifier is broken"))
            val ref = type.ref("tenant", "a")
            val attempted = runCatching { skips.attempt(ref) { throw StorageUnavailableException("down") } }
            attempted.exceptionOrNull().assert().isInstanceOf(StorageUnavailableException::class.java)
            ParkedAggregates(ledger).park(ParkedAggregate.of(parked, ref, 0, 1, "skipped", 1))
            val retried = runCatching {
                skips.retry(ref, parkingId = null) { throw StorageUnavailableException("down") }
            }
            retried.exceptionOrNull().assert().isInstanceOf(StorageUnavailableException::class.java)
            // A value refused for good is still unrecoverable by the rest: the aggregate is skipped.
            skips.attempt(type.ref("tenant", "b")) { throw StorageRefusedException("refused") }.assert().isFalse()
            (ledger.parked(parked, type.ref("tenant", "b")) != null).assert().isTrue()
        }

    @Test
    fun `a classifier that throws an error should be no opinion, never ending the work's loop`(): Unit = runBlocking {
        listOf(NotImplementedError("TODO"), StackOverflowError("deep")).forEach { error ->
            val skips = skipsClassifiedBy(error)
            val ref = type.ref("tenant", "e-${error.javaClass.simpleName}")
            val attempted = runCatching { skips.attempt(ref) { throw StorageUnavailableException("down") } }
            attempted.exceptionOrNull().assert().describedAs(error.javaClass.name)
                .isInstanceOf(StorageUnavailableException::class.java)
            skips.attempt(ref) { throw StorageRefusedException("refused") }.assert()
                .describedAs(error.javaClass.name).isFalse()
        }
    }

    @Test
    fun `a describer that throws an error should describe nothing, the aggregate still skipped`(): Unit = runBlocking {
        val skips = MaintenanceSkips(
            "office",
            Work.ACCESS_WALK,
            { of -> SkipLedger(ledger, 4).takeIf { of == type } },
            RuntimeFailures.of(describers = listOf(FailureDescriber { throw NotImplementedError("TODO") })),
        )
        val ref = type.ref("tenant", "a")
        skips.attempt(ref) { throw StorageRefusedException("refused") }.assert().isFalse()
        ledger.parked(parked, ref)?.reason.assert()
            .isEqualTo("It failed: me.ahoo.wow.spi.StorageRefusedException")
    }

    @Test
    fun `a parked maintenance reason should not split a UTF-16 surrogate pair across MAX_REASON (#9313)`(): Unit =
        runBlocking {
            val skips = MaintenanceSkips(
                "office",
                Work.ACCESS_WALK,
                { of -> SkipLedger(ledger, 4).takeIf { of == type } },
                RuntimeFailures.of(listOf(FailureClassifier { FailureClass.UNRECOVERABLE })),
            )
            val ref = type.ref("tenant", "surrogate")
            val prefix = "It failed: ${RejectedException::class.java.name}: "
            val message = "x".repeat(1_000 - prefix.length - 1) + "\uD83D\uDE00tail"
            skips.attempt(ref) { throw RejectedException(Rejection.of("err", message)) }.assert().isFalse()
            val reason = ledger.parked(parked, ref)?.reason!!
            reason.assert().isEqualTo(prefix + "x".repeat(1_000 - prefix.length - 1))
            runCatching { reason.encodeToByteArray(throwOnInvalidSequence = true) }.isSuccess.assert().isTrue()
        }

    private companion object {
        /** More than the entries a run lists, a page past them. */
        const val MANY = 10_200
    }
}
