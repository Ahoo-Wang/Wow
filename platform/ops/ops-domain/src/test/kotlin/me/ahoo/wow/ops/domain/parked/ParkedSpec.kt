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

package me.ahoo.wow.ops.domain.parked

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.subscribe.PublishedEvent
import me.ahoo.wow.kernel.FailureReasons
import me.ahoo.wow.kernel.UnreadableEventException
import me.ahoo.wow.ops.api.parked.ActionRefused
import me.ahoo.wow.ops.api.parked.ApplyRetrySpec
import me.ahoo.wow.ops.api.parked.ApplyRetrySpecRequested
import me.ahoo.wow.ops.api.parked.EntryAggregate
import me.ahoo.wow.ops.api.parked.EntryRetrySpec
import me.ahoo.wow.ops.api.parked.MarkRecoverable
import me.ahoo.wow.ops.api.parked.MarkRecoverableRequested
import me.ahoo.wow.ops.api.parked.ParkedEntry
import me.ahoo.wow.ops.api.parked.ParkedRecorded
import me.ahoo.wow.ops.api.parked.ParkedResolution
import me.ahoo.wow.ops.api.parked.ParkedResolved
import me.ahoo.wow.ops.api.parked.ParkedStatus
import me.ahoo.wow.ops.api.parked.RecordActionRefused
import me.ahoo.wow.ops.api.parked.RecordParked
import me.ahoo.wow.ops.api.parked.RecordResolved
import me.ahoo.wow.ops.api.parked.Retry
import me.ahoo.wow.ops.api.parked.RetryRequested
import me.ahoo.wow.ops.api.parked.Skip
import me.ahoo.wow.ops.api.parked.SkipRequested
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

/** The ops view of one parked entry (decision D141): the records of its service, and an operator's actions. */
class ParkedSpec {
    data class Card(val holder: String, val digits: Int)

    private fun parkedSpec(block: AggregateSpec<ParkedState>.() -> Unit) =
        aggregateSpec(parkedModel(), id = ID, block = block)

    @Test
    fun `a record creates the entry, and one that says nothing new changes nothing`() {
        parkedSpec {
            whenCommand(RecordParked(ENTRY)) {
                expectEvents(ParkedRecorded(ENTRY))
                expectState {
                    service.assert().isEqualTo("eshop-payment-service")
                    context.assert().isEqualTo("eshop-payment")
                    subscription.assert().isEqualTo(SUBSCRIPTION)
                    aggregate.assert().isEqualTo(AGGREGATE)
                    fromVersion.assert().isEqualTo(1)
                    fromPosition.assert().isNull()
                    reason.assert().isEqualTo("java.net.ConnectException: The gateway is down.")
                    errorType.assert().isEqualTo("java.net.ConnectException")
                    failedAt.assert().isEqualTo(100L)
                    retries.assert().isEqualTo(0)
                    lastRetryAt.assert().isNull()
                    retrySpec.maxRetries.assert().isEqualTo(10)
                    recoverable.assert().isEqualTo(ParkedEntry.UNKNOWN)
                    request.assert().isNull()
                    status.assert().isEqualTo(ParkedStatus.SCHEDULED)
                    nextRetryAt.assert().isEqualTo(280L)
                    recordedAt.assert().isEqualTo(110L)
                    resolved.assert().isFalse()
                }
            }
            // A scan sends it again later.
            whenCommand(RecordParked(entry("recordedAt" to 200))) { expectUnchanged() }
            // A record published before the one the entry holds.
            whenCommand(RecordParked(entry("retries" to 5, "recordedAt" to 50))) { expectUnchanged() }
            val exhausted = entry("retries" to 10, "status" to ParkedStatus.EXHAUSTED, "recordedAt" to 300)
            whenCommand(RecordParked(exhausted)) {
                expectEvents(ParkedRecorded(exhausted))
                expectState { status.assert().isEqualTo(ParkedStatus.EXHAUSTED) }
            }
        }
    }

    @Test
    fun `a record under an id its fields do not hash to is refused, and records nothing`() {
        val another = Ledger.parkedId("another-service", "eshop-payment", SUBSCRIPTION, AGGREGATE.toRef())
        aggregateSpec(parkedModel(), id = another) {
            whenCommand(RecordParked(ENTRY)) {
                expectRejected(ParkedRejections.MISMATCHED) { message.assert().contains(ID) }
            }
        }
    }

    @Test
    fun `a record that names no service is refused as invalid`() {
        parkedSpec {
            whenCommand(RecordParked(entry("service" to " "))) { expectRejected(ParkedRejections.INVALID) }
        }
    }

    @Test
    fun `a record of another entry than the one recorded under its id is refused, not merged`() {
        // What only a collision of the hash could bring: the entry recorded under ID is another aggregate's.
        parkedSpec {
            given(ParkedRecorded(entry("aggregate" to AGGREGATE.copy(id = "bob-2"))))
            whenCommand(RecordParked(ENTRY)) {
                expectRejected(ParkedRejections.MISMATCHED) { message.assert().contains("bob-2", "alice-1") }
            }
        }
    }

    @Test
    fun `an entry of the longest tenant and id the rules allow is recorded with every field`() {
        // A tenant of 256 characters that percent-encode to nine each, and the longest id the rules allow: 256
        // characters of two bytes each, 512 in UTF-8 (#6626, #6628).
        val longest = AGGREGATE.copy(tenantId = "租".repeat(256), id = "é".repeat(256))
        val entry = entry("aggregate" to longest)
        val id = Ledger.parkedId("eshop-payment-service", "eshop-payment", SUBSCRIPTION, longest.toRef())
        aggregateSpec(parkedModel(), id = id) {
            whenCommand(RecordParked(entry)) {
                expectEvents(ParkedRecorded(entry))
                expectState {
                    aggregate.assert().isEqualTo(longest)
                    service.assert().isEqualTo("eshop-payment-service")
                    subscription.assert().isEqualTo(SUBSCRIPTION)
                }
            }
        }
    }

    @Test
    fun `a resolution resolves the entry once, and a late record of its parking changes nothing`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY))
            // The resolution of an earlier parking of the aggregate.
            whenCommand(RecordResolved(resolution(failedAt = 50))) { expectUnchanged() }
            whenCommand(RecordResolved(RESOLUTION)) {
                expectEvents(ParkedResolved(ParkedResolution.RETRIED, 100, 400))
                expectState {
                    resolved.assert().isTrue()
                    status.assert().isEqualTo(ParkedStatus.RESOLVED)
                    outcome.assert().isEqualTo(ParkedResolution.RETRIED)
                    resolvedAt.assert().isEqualTo(400L)
                }
            }
            whenCommand(RecordResolved(resolution(outcome = ParkedResolution.RESOLVED))) { expectUnchanged() }
            whenCommand(RecordParked(entry("recordedAt" to 500))) { expectUnchanged() }
            whenCommand(Retry()) { expectRejected(ParkedRejections.RESOLVED) }
            // The aggregate parks again: a new parking.
            val again = entry("failedAt" to 600, "recordedAt" to 610)
            whenCommand(RecordParked(again)) {
                expectEvents(ParkedRecorded(again))
                expectState {
                    resolved.assert().isFalse()
                    outcome.assert().isNull()
                }
            }
        }
    }

    @Test
    fun `a resolution of a later parking keeps its time, so that parking's late record does not reopen the entry`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY))
            // The aggregate parked again at 200 and was resolved before the record of that parking arrived.
            whenCommand(RecordResolved(resolution(failedAt = 200))) {
                expectEvents(ParkedResolved(ParkedResolution.RETRIED, 200, 400))
                expectState {
                    resolved.assert().isTrue()
                    failedAt.assert().isEqualTo(200L)
                }
            }
            whenCommand(RecordParked(entry("failedAt" to 200, "recordedAt" to 210))) { expectUnchanged() }
            whenCommand(RecordParked(entry("failedAt" to 100, "recordedAt" to 220))) { expectUnchanged() }
        }
    }

    @Test
    fun `a resolved entry records the resolution of a later parking, and no other`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY), ParkedResolved(ParkedResolution.RETRIED, 100, 400))
            // Again, of the same parking, of an earlier one, or undated: nothing new.
            whenCommand(RecordResolved(resolution(failedAt = 100, outcome = ParkedResolution.SKIPPED))) {
                expectUnchanged()
            }
            whenCommand(RecordResolved(resolution(failedAt = 50))) { expectUnchanged() }
            whenCommand(RecordResolved(resolution(failedAt = null, outcome = ParkedResolution.NOT_PARKED))) {
                expectUnchanged()
            }
            // A later parking's: its time is the bound of the late records from then on.
            whenCommand(RecordResolved(resolution(failedAt = 300, outcome = ParkedResolution.SKIPPED))) {
                expectEvents(ParkedResolved(ParkedResolution.SKIPPED, 300, 400))
                expectState {
                    failedAt.assert().isEqualTo(300L)
                    outcome.assert().isEqualTo(ParkedResolution.SKIPPED)
                }
            }
            whenCommand(RecordParked(entry("failedAt" to 300, "recordedAt" to 310))) { expectUnchanged() }
            // A parking even 1 ms after the resolved failure time opens the entry again (#10958).
            val again = entry("failedAt" to 301, "recordedAt" to 311)
            whenCommand(RecordParked(again)) {
                expectEvents(ParkedRecorded(again))
                expectState { resolved.assert().isFalse() }
            }
        }
    }

    @Test
    @OptIn(InternalWowApi::class) // The service's own reasons, as its node records them.
    fun `an entry its service parked for a value should hold no value, in its event and its state`() {
        // #6588: the reason its service records for the probe's handler, whose event's value does not read.
        val failure = runCatching {
            val card = WowJson.mapper.readTree("""{"holder":"a","digits":"$NUMBER"}""")
            WowJson.mapper.treeToValue(card, Card::class.java)
        }.exceptionOrNull()!!
        val parked = entry("reason" to FailureReasons.DEFAULT.reasonOf(failure))
        parkedSpec {
            whenCommand(RecordParked(parked)) {
                expectEvents(ParkedRecorded(parked))
                expectState {
                    reason.assert().isEqualTo(
                        "tools.jackson.databind.exc.MismatchedInputException: cannot read 'digits' as int",
                    )
                    errorType.assert().isEqualTo("tools.jackson.databind.exc.MismatchedInputException")
                }
            }
        }
        WowJson.mapper.writeValueAsString(parked).assert().doesNotContain(NUMBER)
    }

    @Test
    fun `the error type is what the reason names before its message, else the whole reason`() {
        ParkedState.errorTypeOf("java.lang.IllegalStateException: a: b").assert()
            .isEqualTo("java.lang.IllegalStateException")
        // A reason of a failure only its causes say something of, and one of its class name alone (#6588).
        ParkedState.errorTypeOf("java.lang.IllegalStateException: caused by java.net.ConnectException").assert()
            .isEqualTo("java.lang.IllegalStateException")
        ParkedState.errorTypeOf("java.lang.IllegalStateException").assert()
            .isEqualTo("java.lang.IllegalStateException")
        ParkedState.errorTypeOf("The gateway is down.").assert().isEqualTo("The gateway is down.")
        parkedSpec {
            given(ParkedRecorded(ENTRY))
            val other = entry("reason" to "The gateway is down again.", "recordedAt" to 300)
            whenCommand(RecordParked(other)) {
                expectState { errorType.assert().isEqualTo("The gateway is down again.") }
            }
        }
    }

    @Test
    fun `an entry its source no longer holds is skip-only, its error type said by the field, not by its reason`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY))
            val gone = entry(
                "skipOnly" to true,
                "reason" to "orders gained partitions while the order was parked: it cannot be retried.",
                "recordedAt" to 300,
            )
            whenCommand(RecordParked(gone)) {
                expectState {
                    skipOnly.assert().isTrue()
                    errorType.assert().isEqualTo(ParkedState.SKIP_ONLY)
                }
            }
        }
    }

    @Test
    fun `a skip-only entry refuses Retry while allowing Skip, MarkRecoverable and ApplyRetrySpec`() {
        val gone = entry(
            "skipOnly" to true,
            "reason" to "orders gained partitions while the order was parked: it cannot be retried.",
            "recordedAt" to 300,
        )
        parkedSpec {
            given(ParkedRecorded(gone))
            whenCommand(Retry()) { expectRejected(ParkedRejections.SKIP_ONLY) }
            whenCommand(Retry("try anyway", failedAt = 100)) { expectRejected(ParkedRejections.SKIP_ONLY) }
            // Stale parking still fails as stale before skip-only.
            whenCommand(Retry("old", failedAt = 99)) { expectRejected(ParkedRejections.STALE) }
            // Skip, mark and retry spec stay available on a skip-only entry.
            whenCommand(MarkRecoverable("unrecoverable", failedAt = 100)) {
                expectEvents(MarkRecoverableRequested("unrecoverable", 100))
            }
            whenCommand(ApplyRetrySpec(maxRetries = 1, failedAt = 100)) {
                expectEvents(ApplyRetrySpecRequested(maxRetries = 1, failedAt = 100))
            }
            whenCommand(Skip("discard", failedAt = 100)) {
                expectEvents(SkipRequested("discard", 100))
            }
            // Once resolved, resolved takes precedence over skip-only.
            whenCommand(RecordResolved(resolution(failedAt = 100, outcome = ParkedResolution.SKIPPED))) {
                expectEvents(ParkedResolved(ParkedResolution.SKIPPED, 100, 400))
            }
            whenCommand(Retry()) { expectRejected(ParkedRejections.RESOLVED) }
            // Parked again without skipOnly: Retry is allowed once more.
            val again = entry("failedAt" to 500, "recordedAt" to 510, "skipOnly" to false)
            whenCommand(RecordParked(again)) {
                expectEvents(ParkedRecorded(again))
            }
            whenCommand(Retry("back", failedAt = 500)) {
                expectEvents(RetryRequested("back", 500))
            }
        }
    }

    @Test
    fun `a resolution its service did not date resolves the entry`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY))
            whenCommand(RecordResolved(resolution(failedAt = null, outcome = ParkedResolution.NOT_PARKED))) {
                expectEvents(ParkedResolved(ParkedResolution.NOT_PARKED, null, 400))
            }
        }
    }

    @Test
    fun `a request ends once the service publishes the entry again, though the entry says nothing new`() {
        // ParkedState: requested lasts "until the service publishes the entry again". A spec that changes nothing,
        // the one the console sends unchanged, comes back as the same entry, later: the request is done.
        parkedSpec {
            given(ParkedRecorded(ENTRY), ApplyRetrySpecRequested(failedAt = 100))
            whenCommand(RecordParked(entry("recordedAt" to 300))) {
                expectState { requested.assert().describedAs("the request answered").isNull() }
            }
        }
    }

    @Test
    fun `the same entry, published no later than the one held, leaves the request pending`() {
        // A scan's record sent before the service answered: the same entry, published at or before the one held.
        parkedSpec {
            given(ParkedRecorded(entry("recordedAt" to 300)), ApplyRetrySpecRequested(failedAt = 100))
            whenCommand(RecordParked(entry("recordedAt" to 300))) { expectUnchanged() }
            whenCommand(RecordParked(entry("recordedAt" to 200))) { expectUnchanged() }
        }
    }

    @Test
    fun `an operator's actions are recorded for the owning service`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY))
            // Each names the parking it acts on, the one the entry records.
            whenCommand(Retry("fixed")) {
                expectEvents(RetryRequested("fixed", 100))
                expectState { requested.assert().isEqualTo(ParkedState.RETRY) }
            }
            whenCommand(Skip(failedAt = 100)) {
                expectEvents(SkipRequested(failedAt = 100))
                expectState { requested.assert().isEqualTo(ParkedState.SKIP) }
            }
            whenCommand(MarkRecoverable("unrecoverable")) {
                expectEvents(MarkRecoverableRequested("unrecoverable", 100))
                expectState { requested.assert().isEqualTo(ParkedState.MARK_RECOVERABLE) }
            }
            whenCommand(MarkRecoverable("maybe")) { expectRejected(ParkedRejections.INVALID) }
            // A parking the operator saw before the one the entry records now is stale.
            whenCommand(Retry("fixed", failedAt = 99)) {
                // Both parkings named as instants an operator reads, never as epoch milliseconds.
                expectRejected(ParkedRejections.STALE) {
                    message.assert().contains(
                        "again at 1970-01-01T00:00:00.100Z",
                        "parking at 1970-01-01T00:00:00.099Z"
                    )
                }
            }
            whenCommand(Skip(failedAt = 99)) { expectRejected(ParkedRejections.STALE) }
            whenCommand(MarkRecoverable("recoverable", failedAt = 99)) { expectRejected(ParkedRejections.STALE) }
            whenCommand(ApplyRetrySpec(maxRetries = 3, failedAt = 99)) { expectRejected(ParkedRejections.STALE) }
            whenCommand(MarkRecoverable("recoverable", failedAt = 100)) {
                expectEvents(MarkRecoverableRequested("recoverable", 100))
            }
            whenCommand(ApplyRetrySpec(maxRetries = 3, initialBackoff = "PT1M", claimTtl = "30s", failedAt = 100)) {
                expectEvents(ApplyRetrySpecRequested(3, "PT1M", "30s", 100))
                expectState { requested.assert().isEqualTo(ParkedState.APPLY_RETRY_SPEC) }
            }
            whenCommand(ApplyRetrySpec()) { expectEvents(ApplyRetrySpecRequested(failedAt = 100)) }
            // Its count and durations are input, refused at admission (ApplyRetrySpecInputTest), not by the entry.
            // The service's next record answers the request.
            whenCommand(RecordParked(entry("request" to "retry", "recordedAt" to 700))) {
                expectState { requested.assert().isNull() }
            }
        }
    }

    @Test
    fun `a retry, a mark and a retry spec that name no parking act on the one the entry holds now`() {
        parkedSpec {
            // Parked again: the entry holds the parking at 200 now.
            given(ParkedRecorded(ENTRY), ParkedRecorded(entry("failedAt" to 200, "recordedAt" to 210)))
            whenCommand(Retry()) { expectEvents(RetryRequested(failedAt = 200)) }
            whenCommand(MarkRecoverable("unrecoverable")) {
                expectEvents(MarkRecoverableRequested("unrecoverable", 200))
            }
            whenCommand(ApplyRetrySpec(maxRetries = 1)) {
                expectEvents(ApplyRetrySpecRequested(maxRetries = 1, failedAt = 200))
            }
        }
    }

    @Test
    fun `a history recorded before the requests named their parking no longer loads`() {
        // A skip request as v10.0.0-alpha.1 to alpha.5 recorded it, a mark as alpha.1 to beta.1 did: no parking.
        val unnamed = listOf(
            PublishedEvent.of("ops.parked.SkipRequested", 1, """{"reason":"not needed"}"""),
            PublishedEvent.of("ops.parked.MarkRecoverableRequested", 1, """{"recoverable":"unrecoverable"}"""),
        )
        unnamed.forEach { requested ->
            parkedSpec {
                given(ParkedRecorded(ENTRY))
                givenRecords(requested)
                whenCommand(RecordParked(entry("recordedAt" to 300))) {
                    expectError<UnreadableEventException> {
                        message.assert().contains("${requested.name}@1 does not read", "failedAt")
                    }
                }
            }
        }
    }

    @Test
    fun `a refusal of the owning service is recorded on the entry until the next request (D226)`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY), RetryRequested("fixed", 100))
            whenCommand(RecordActionRefused(Ledger.RETRY_PARKED, "wow.auth.forbidden", "Not from the ops saga.")) {
                expectEvents(ActionRefused(Ledger.RETRY_PARKED, "wow.auth.forbidden", "Not from the ops saga."))
                expectState {
                    requested.assert().isNull()
                    refusedAction.assert().isEqualTo(Ledger.RETRY_PARKED)
                    refusalCode.assert().isEqualTo("wow.auth.forbidden")
                    refusalReason.assert().isEqualTo("Not from the ops saga.")
                }
            }
            // The service's next record leaves the refusal shown.
            whenCommand(RecordParked(entry("retries" to 1, "recordedAt" to 700))) {
                expectState { refusedAction.assert().isEqualTo(Ledger.RETRY_PARKED) }
            }
            // A new request clears it.
            whenCommand(Skip(failedAt = 100)) {
                expectState {
                    requested.assert().isEqualTo(ParkedState.SKIP)
                    refusedAction.assert().isNull()
                    refusalCode.assert().isNull()
                    refusalReason.assert().isNull()
                }
            }
        }
    }

    @Test
    fun `a refusal of a resolved entry changes nothing`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY), ParkedResolved(ParkedResolution.RETRIED, 100, 400))
            whenCommand(RecordActionRefused(Ledger.SKIP_PARKED, "wow.auth.forbidden", "No.")) { expectUnchanged() }
        }
        // A resolution clears a refusal.
        parkedSpec {
            given(ParkedRecorded(ENTRY), ActionRefused(Ledger.SKIP_PARKED, "wow.auth.forbidden", "No."))
            whenCommand(RecordResolved(RESOLUTION)) {
                expectState { refusedAction.assert().isNull() }
            }
        }
    }

    @Test
    fun `parkingId reopens resolved entries on newer failure or later recordedAt while ignoring stale records`() {
        val first = entry("parkingId" to "park-1", "failedAt" to 100, "recordedAt" to 110)
        val sameMsNew = entry("parkingId" to "park-2", "failedAt" to 100, "recordedAt" to 401)
        parkedSpec {
            given(ParkedRecorded(first))
            whenCommand(RecordResolved(resolution(failedAt = 100, parkingId = "park-1", resolvedAt = 400))) {
                expectEvents(ParkedResolved(ParkedResolution.RETRIED, 100, 400, "park-1"))
                expectState {
                    resolved.assert().isTrue()
                    parkingId.assert().isEqualTo("park-1")
                }
            }
            // Late record of the resolved parking is ignored even with a later recordedAt.
            whenCommand(RecordParked(entry("parkingId" to "park-1", "failedAt" to 100, "recordedAt" to 600))) {
                expectUnchanged()
            }
            // Late record of an earlier parking recorded at or before resolvedAt is ignored.
            whenCommand(RecordParked(entry("parkingId" to "park-0", "failedAt" to 95, "recordedAt" to 400))) {
                expectUnchanged()
            }
            // Equal-failedAt record with recordedAt <= resolvedAt does not reopen.
            whenCommand(RecordParked(entry("parkingId" to "park-tie", "failedAt" to 100, "recordedAt" to 400))) {
                expectUnchanged()
            }
            // New parking at equal failedAt reopens when recorded strictly after resolvedAt.
            whenCommand(RecordParked(sameMsNew)) {
                expectEvents(ParkedRecorded(sameMsNew))
                expectState {
                    resolved.assert().isFalse()
                    parkingId.assert().isEqualTo("park-2")
                }
            }
        }
    }

    @Test
    fun `fresh lower-clock or later-failedAt parkingId reopens a resolved entry`() {
        val first = entry("parkingId" to "park-2", "failedAt" to 100, "recordedAt" to 401)
        val earlierClockNew = entry("parkingId" to "park-3", "failedAt" to 90, "recordedAt" to 501)
        val reopenedAfter = entry("parkingId" to "park-4", "failedAt" to 91, "recordedAt" to 600)
        parkedSpec {
            given(ParkedRecorded(first), ParkedResolved(ParkedResolution.RETRIED, 100, 500, "park-2"))
            // Fresh parking from a slower clock reopens once recorded strictly after resolvedAt (ops-console.md).
            whenCommand(RecordParked(earlierClockNew)) {
                expectEvents(ParkedRecorded(earlierClockNew))
                expectState {
                    resolved.assert().isFalse()
                    parkingId.assert().isEqualTo("park-3")
                    failedAt.assert().isEqualTo(90L)
                }
            }
            whenCommand(RecordResolved(resolution(failedAt = 90, parkingId = "park-3", resolvedAt = 600))) {
                expectEvents(ParkedResolved(ParkedResolution.RETRIED, 90, 600, "park-3"))
            }
            // New parking with strictly later failedAt reopens even when recordedAt == resolvedAt.
            whenCommand(RecordParked(reopenedAfter)) {
                expectEvents(ParkedRecorded(reopenedAfter))
                expectState {
                    resolved.assert().isFalse()
                    parkingId.assert().isEqualTo("park-4")
                    failedAt.assert().isEqualTo(91L)
                }
            }
        }
    }

    @Test
    fun `#11187 an entry adopted again after its resolution reopens by its own id and time, not by the first one's`() {
        val adopted = entry("parkingId" to "park-1", "failedAt" to 100, "recordedAt" to 110)
        parkedSpec {
            given(ParkedRecorded(adopted), ParkedResolved(ParkedResolution.RETRIED, 100, 400, "park-1"))
            // Adopted again under the id resolved, it would read as a late record of that parking, however late.
            whenCommand(RecordParked(entry("parkingId" to "park-1", "failedAt" to 100, "recordedAt" to 500))) {
                expectUnchanged()
            }
            // Its own id and a later time reopen the entry, by a clock behind the resolution's too.
            val again = entry("parkingId" to "park-2", "failedAt" to 101, "recordedAt" to 400)
            whenCommand(RecordParked(again)) {
                expectEvents(ParkedRecorded(again))
                expectState {
                    resolved.assert().isFalse()
                    parkingId.assert().isEqualTo("park-2")
                }
            }
        }
    }

    @Test
    fun `#11187 the time an entry was adopted again bounds the late records of the parkings before it`() {
        val adopted = entry("parkingId" to "park-1", "failedAt" to 100, "recordedAt" to 110)
        val again = entry("parkingId" to "park-2", "failedAt" to 410, "recordedAt" to 420)
        parkedSpec {
            given(ParkedRecorded(adopted), ParkedResolved(ParkedResolution.RETRIED, 100, 400, "park-1"))
            whenCommand(RecordParked(again)) {
                expectEvents(ParkedRecorded(again))
                expectState { failedAt.assert().isEqualTo(410L) }
            }
            // A late resolution of the first one leaves it standing.
            whenCommand(RecordResolved(resolution(failedAt = 100, parkingId = "park-1", resolvedAt = 430))) {
                expectUnchanged()
            }
            whenCommand(RecordResolved(resolution(failedAt = 410, parkingId = "park-2", resolvedAt = 500))) {
                expectEvents(ParkedResolved(ParkedResolution.RETRIED, 410, 500, "park-2"))
            }
            // Resolved, it is reopened by neither the first one nor the member's before it, recorded by then.
            listOf("park-1" to 100, "park-0" to 99).forEach { (id, at) ->
                whenCommand(RecordParked(entry("parkingId" to id, "failedAt" to at, "recordedAt" to 450))) {
                    expectUnchanged()
                }
            }
        }
    }

    @Test
    fun `stale resolutions with a different parkingId do not resolve a standing newer parking`() {
        val standing = entry("parkingId" to "park-2", "failedAt" to 200, "recordedAt" to 400)
        parkedSpec {
            given(ParkedRecorded(standing))
            // Equal failedAt and resolvedAt <= recordedAt does not resolve standing park-2.
            whenCommand(RecordResolved(resolution(failedAt = 200, parkingId = "park-1", resolvedAt = 400))) {
                expectUnchanged()
            }
            // Earlier failedAt does not resolve standing park-2 even when resolvedAt > recordedAt.
            whenCommand(RecordResolved(resolution(failedAt = 100, parkingId = "park-1", resolvedAt = 490))) {
                expectUnchanged()
            }
            // Missing failedAt with a different parkingId is also rejected as stale.
            whenCommand(RecordResolved(resolution(failedAt = null, parkingId = "park-1", resolvedAt = 490))) {
                expectUnchanged()
            }
            // Resolution naming park-2 resolves it.
            whenCommand(RecordResolved(resolution(failedAt = 200, parkingId = "park-2", resolvedAt = 500))) {
                expectEvents(ParkedResolved(ParkedResolution.RETRIED, 200, 500, "park-2"))
            }
        }
    }

    companion object {
        const val SUBSCRIPTION = "PaymentGatewaySaga.onPaymentRequested"
        val AGGREGATE = EntryAggregate("eshop-payment", "payment", "(0)", "alice-1")
        val ID = Ledger.parkedId("eshop-payment-service", "eshop-payment", SUBSCRIPTION, AGGREGATE.toRef())

        /**
         * The fields of the entry the tests record. A [ParkedEntry] is a wire record whose constructor is Wow's own
         * (decision D216): the tests read it from its JSON, as the ops context receives it.
         */
        private val ENTRY_FIELDS: Map<String, Any?> = mapOf(
            "service" to "eshop-payment-service",
            "context" to "eshop-payment",
            "subscription" to SUBSCRIPTION,
            "aggregate" to AGGREGATE,
            "fromVersion" to 1,
            "reason" to "java.net.ConnectException: The gateway is down.",
            "failedAt" to 100,
            "retrySpec" to EntryRetrySpec(10, "PT3M", "PT2M"),
            "status" to ParkedStatus.SCHEDULED,
            "nextRetryAt" to 280,
            "recordedAt" to 110,
        )

        /** The entry with [changes] to its fields. */
        const val NUMBER = "4111 1111 1111 1111"

        fun entry(vararg changes: Pair<String, Any?>): ParkedEntry =
            WowJson.mapper.convertValue(ENTRY_FIELDS + changes, ParkedEntry::class.java)

        val ENTRY = entry()
        fun resolution(
            failedAt: Long? = 100,
            outcome: String = ParkedResolution.RETRIED,
            parkingId: String? = null,
            resolvedAt: Long = 400,
        ): ParkedResolution =
            ParkedResolution(
                service = "eshop-payment-service",
                context = "eshop-payment",
                subscription = SUBSCRIPTION,
                aggregate = AGGREGATE,
                failedAt = failedAt,
                outcome = outcome,
                resolvedAt = resolvedAt,
                parkingId = parkingId,
            )

        val RESOLUTION = resolution()
    }
}
