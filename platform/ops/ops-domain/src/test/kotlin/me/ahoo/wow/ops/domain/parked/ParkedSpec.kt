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
    fun `a clock rollback still accepts a newer revision of the same parking`() {
        val current = entry("revision" to 1L, "recordedAt" to 1_000L)
        val newerWithEarlierClock = entry("retries" to 1, "revision" to 2L, "recordedAt" to 500L)
        parkedSpec {
            given(ParkedRecorded(current))
            whenCommand(RecordParked(newerWithEarlierClock)) {
                expectEvents(ParkedRecorded(newerWithEarlierClock))
                expectState {
                    retries.assert().isEqualTo(1)
                    revision.assert().isEqualTo(2L)
                    recordedAt.assert().isEqualTo(500L)
                }
            }
        }
    }

    @Test
    fun `a late record with an older revision is ignored even when its clock is ahead`() {
        val current = entry("retries" to 2, "revision" to 3L, "recordedAt" to 500L)
        val staleWithLaterClock = entry("retries" to 1, "revision" to 2L, "recordedAt" to 9_000L)
        parkedSpec {
            given(ParkedRecorded(current))
            whenCommand(RecordParked(staleWithLaterClock)) {
                expectUnchanged()
                expectState {
                    retries.assert().isEqualTo(2)
                    revision.assert().isEqualTo(3L)
                }
            }
        }
    }

    @Test
    fun `an answering reply with unchanged content clears requested regardless of wall clock`() {
        val current = entry("revision" to 1L, "recordedAt" to 300L)
        val unchangedAnswer = entry("revision" to 2L, "recordedAt" to 100L, "answering" to "cmd-1")
        parkedSpec {
            given(ParkedRecorded(current), ApplyRetrySpecRequested(parkingId = PARKING))
            whenCommand(RecordParked(unchangedAnswer)) {
                expectEvents(ParkedRecorded(unchangedAnswer))
                expectState {
                    requested.assert().describedAs("the request answered").isNull()
                    revision.assert().isEqualTo(2L)
                }
            }
        }
    }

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
            val exhausted = entry(
                "retries" to 10,
                "status" to ParkedStatus.EXHAUSTED,
                "recordedAt" to 300,
                "revision" to 2L,
            )
            whenCommand(RecordParked(exhausted)) {
                expectEvents(ParkedRecorded(exhausted))
                expectState {
                    status.assert().isEqualTo(ParkedStatus.EXHAUSTED)
                    revision.assert().isEqualTo(2L)
                }
            }
            // A late record with an older revision changes nothing even with a later wall clock.
            whenCommand(RecordParked(entry("retries" to 5, "recordedAt" to 900, "revision" to 1L))) {
                expectUnchanged()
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
            // The resolution of another parking of the aggregate.
            whenCommand(RecordResolved(resolution(parkingId = "park-0"))) { expectUnchanged() }
            whenCommand(RecordResolved(RESOLUTION)) {
                expectEvents(ParkedResolved(ParkedResolution.RETRIED, 400, PARKING))
                expectState {
                    resolved.assert().isTrue()
                    status.assert().isEqualTo(ParkedStatus.RESOLVED)
                    outcome.assert().isEqualTo(ParkedResolution.RETRIED)
                    resolvedAt.assert().isEqualTo(400L)
                    parkingId.assert().isEqualTo(PARKING)
                    resolvedParkingIds.assert().containsExactly(PARKING)
                }
            }
            whenCommand(RecordResolved(resolution(outcome = ParkedResolution.RESOLVED))) { expectUnchanged() }
            whenCommand(RecordParked(entry("recordedAt" to 500))) { expectUnchanged() }
            whenCommand(Retry()) { expectRejected(ParkedRejections.RESOLVED) }
            // The aggregate parks again: a new parking.
            val again = entry("parkingId" to "park-2", "failedAt" to 600, "recordedAt" to 610)
            whenCommand(RecordParked(again)) {
                expectEvents(ParkedRecorded(again))
                expectState {
                    resolved.assert().isFalse()
                    outcome.assert().isNull()
                    parkingId.assert().isEqualTo("park-2")
                    resolvedParkingIds.assert().containsExactly(PARKING)
                }
            }
        }
    }

    @Test
    fun `a parking is opened, replaced and resolved by its id alone, wherever the clocks stand`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY))
            // Another parking takes the entry's place though its service's clock is behind: it is no late record.
            val behind = entry("parkingId" to "park-2", "failedAt" to 50, "recordedAt" to 10)
            whenCommand(RecordParked(behind)) {
                expectEvents(ParkedRecorded(behind))
                expectState {
                    parkingId.assert().isEqualTo("park-2")
                    failedAt.assert().isEqualTo(50L)
                }
            }
            // The resolution of the first one, dated far after it, ends that one alone.
            whenCommand(RecordResolved(resolution(parkingId = PARKING, resolvedAt = 9_000))) { expectUnchanged() }
            whenCommand(RecordResolved(resolution(parkingId = "park-2", resolvedAt = 5))) {
                expectEvents(ParkedResolved(ParkedResolution.RETRIED, 5, "park-2"))
            }
            // Resolved, the entry opens again for a parking dated before all of it.
            val earlier = entry("parkingId" to "park-3", "failedAt" to 1, "recordedAt" to 2)
            whenCommand(RecordParked(earlier)) {
                expectEvents(ParkedRecorded(earlier))
                expectState { resolved.assert().isFalse() }
            }
        }
    }

    @Test
    fun `a late record of any parking resolved lately changes nothing, however many cycles passed since`() {
        parkedSpec {
            val cycles = ParkedState.MAX_RESOLVED_IDS + 2
            (1..cycles).forEach { cycle ->
                whenCommand(RecordParked(entry("parkingId" to "cycle-$cycle"))) {
                    expectEventTypes(ParkedRecorded::class)
                }
                whenCommand(RecordResolved(resolution(parkingId = "cycle-$cycle"))) {
                    expectEventTypes(ParkedResolved::class)
                }
            }
            // The latest are kept, the last one resolved at the end; the first two are forgotten.
            val kept = (3..cycles).map { "cycle-$it" }
            kept.forEach { parking ->
                whenCommand(RecordParked(entry("parkingId" to parking, "failedAt" to 9_000, "recordedAt" to 9_000))) {
                    expectUnchanged()
                    expectState { resolvedParkingIds.assert().isEqualTo(kept) }
                }
            }
            val next = entry("parkingId" to "cycle-next")
            whenCommand(RecordParked(next)) {
                expectEvents(ParkedRecorded(next))
                expectState { resolvedParkingIds.assert().isEqualTo(kept) }
            }
            // While the next one stands, a late record of an earlier one is late still.
            whenCommand(RecordParked(entry("parkingId" to "cycle-5", "recordedAt" to 9_000))) { expectUnchanged() }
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
            whenCommand(Retry("try anyway", PARKING)) { expectRejected(ParkedRejections.SKIP_ONLY) }
            // Stale parking still fails as stale before skip-only.
            whenCommand(Retry("old", "park-0")) { expectRejected(ParkedRejections.STALE) }
            // Skip, mark and retry spec stay available on a skip-only entry.
            whenCommand(MarkRecoverable("unrecoverable", PARKING)) {
                expectEvents(MarkRecoverableRequested("unrecoverable", PARKING))
            }
            whenCommand(ApplyRetrySpec(maxRetries = 1, parkingId = PARKING)) {
                expectEvents(ApplyRetrySpecRequested(maxRetries = 1, parkingId = PARKING))
            }
            whenCommand(Skip("discard", PARKING)) {
                expectEvents(SkipRequested("discard", PARKING))
            }
            // Once resolved, resolved takes precedence over skip-only.
            whenCommand(RecordResolved(resolution(outcome = ParkedResolution.SKIPPED))) {
                expectEvents(ParkedResolved(ParkedResolution.SKIPPED, 400, PARKING))
            }
            whenCommand(Retry()) { expectRejected(ParkedRejections.RESOLVED) }
            // Parked again without skipOnly: Retry is allowed once more.
            val again = entry("parkingId" to "park-2", "recordedAt" to 510, "skipOnly" to false)
            whenCommand(RecordParked(again)) {
                expectEvents(ParkedRecorded(again))
            }
            whenCommand(Retry("back", "park-2")) {
                expectEvents(RetryRequested("back", "park-2"))
            }
        }
    }

    @Test
    fun `a request ends once the service publishes an answering reply, though the entry says nothing new`() {
        // ParkedState: requested lasts until the service publishes the entry again. A spec that changes nothing,
        // the one the console sends unchanged, comes back with answering set: the request is done.
        parkedSpec {
            given(ParkedRecorded(ENTRY), ApplyRetrySpecRequested(parkingId = PARKING))
            whenCommand(RecordParked(entry("recordedAt" to 300, "answering" to "cmd-1"))) {
                expectState { requested.assert().describedAs("the request answered").isNull() }
            }
        }
    }

    @Test
    fun `the same entry from a scan without answering leaves the request pending regardless of recordedAt`() {
        // A scan's record sent before the service answered: the same entry without `answering` leaves the request pending.
        parkedSpec {
            given(ParkedRecorded(entry("recordedAt" to 300)), ApplyRetrySpecRequested(parkingId = PARKING))
            whenCommand(RecordParked(entry("recordedAt" to 900))) { expectUnchanged() }
            whenCommand(RecordParked(entry("recordedAt" to 200))) { expectUnchanged() }
        }
    }

    @Test
    fun `an operator's actions are recorded for the owning service`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY))
            // Each names the parking it acts on, the one the entry records.
            whenCommand(Retry("fixed")) {
                expectEvents(RetryRequested("fixed", PARKING))
                expectState {
                    requested.assert().isEqualTo(ParkedState.RETRY)
                    requestVersion.assert().isEqualTo(2)
                }
            }
            whenCommand(Skip(parkingId = PARKING)) {
                expectEvents(SkipRequested(parkingId = PARKING))
                expectState {
                    requested.assert().isEqualTo(ParkedState.SKIP)
                    requestVersion.assert().isEqualTo(3)
                }
            }
            whenCommand(MarkRecoverable("unrecoverable")) {
                expectEvents(MarkRecoverableRequested("unrecoverable", PARKING))
                expectState { requested.assert().isEqualTo(ParkedState.MARK_RECOVERABLE) }
            }
            whenCommand(MarkRecoverable("maybe")) { expectRejected(ParkedRejections.INVALID) }
            // A parking the operator saw that the entry does not hold now is stale: both are named.
            listOf(
                Retry("fixed", "park-0"),
                Skip(parkingId = "park-0"),
                MarkRecoverable("recoverable", "park-0"),
                ApplyRetrySpec(maxRetries = 3, parkingId = "park-0"),
            ).forEach { stale ->
                whenCommand(stale) {
                    expectRejected(ParkedRejections.STALE) { message.assert().contains(PARKING, "park-0") }
                }
            }
            whenCommand(MarkRecoverable("recoverable", PARKING)) {
                expectEvents(MarkRecoverableRequested("recoverable", PARKING))
            }
            whenCommand(ApplyRetrySpec(3, "PT1M", "30s", PARKING)) {
                expectEvents(ApplyRetrySpecRequested(3, "PT1M", "30s", PARKING))
                expectState { requested.assert().isEqualTo(ParkedState.APPLY_RETRY_SPEC) }
            }
            whenCommand(ApplyRetrySpec()) { expectEvents(ApplyRetrySpecRequested(parkingId = PARKING)) }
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
            // Parked again: the entry holds the second parking now.
            given(ParkedRecorded(ENTRY), ParkedRecorded(entry("parkingId" to "park-2", "recordedAt" to 210)))
            whenCommand(Retry()) { expectEvents(RetryRequested(parkingId = "park-2")) }
            whenCommand(MarkRecoverable("unrecoverable")) {
                expectEvents(MarkRecoverableRequested("unrecoverable", "park-2"))
            }
            whenCommand(ApplyRetrySpec(maxRetries = 1)) {
                expectEvents(ApplyRetrySpecRequested(maxRetries = 1, parkingId = "park-2"))
            }
        }
    }

    @Test
    fun `an action on a parking resolved and parked again in the same millisecond is stale and requests nothing`() {
        parkedSpec {
            given(
                ParkedRecorded(ENTRY),
                ParkedResolved(ParkedResolution.RETRIED, 100, PARKING),
                ParkedRecorded(entry("parkingId" to "park-2")),
            )
            listOf(
                Retry(parkingId = PARKING),
                Skip(parkingId = PARKING),
                MarkRecoverable("recoverable", PARKING),
                ApplyRetrySpec(maxRetries = 0, parkingId = PARKING),
            ).forEach { stale ->
                whenCommand(stale) {
                    expectRejected(ParkedRejections.STALE)
                    expectState {
                        failedAt.assert().describedAs("the two parkings share their time").isEqualTo(ENTRY.failedAt)
                        requested.assert().isNull()
                    }
                }
            }
        }
    }

    @Test
    fun `an action that names a blank parking is invalid, though the host refuses it before`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY))
            listOf("", "  ").flatMap { blank ->
                listOf(
                    Retry(parkingId = blank),
                    Skip(parkingId = blank),
                    MarkRecoverable("recoverable", blank),
                    ApplyRetrySpec(maxRetries = 0, parkingId = blank),
                )
            }.forEach { command ->
                whenCommand(command) {
                    expectRejected(ParkedRejections.INVALID) { message.assert().contains("never blank") }
                }
            }
        }
    }

    @Test
    fun `a history recorded before the requests named their parking no longer loads`() {
        // A skip request as a pre-release recorded it, naming the parking by its time, and a mark that named none.
        val unnamed = listOf(
            PublishedEvent.of("ops.parked.SkipRequested", 1, """{"reason":"not needed","failedAt":100}"""),
            PublishedEvent.of("ops.parked.MarkRecoverableRequested", 1, """{"recoverable":"unrecoverable"}"""),
        )
        unnamed.forEach { requested ->
            parkedSpec {
                given(ParkedRecorded(ENTRY))
                givenRecords(requested)
                whenCommand(RecordParked(entry("recordedAt" to 300))) {
                    expectError<UnreadableEventException> {
                        message.assert().contains("${requested.name}@1 does not read", "parkingId")
                    }
                }
            }
        }
    }

    @Test
    fun `a refusal of the owning service is recorded on the entry until the next request (D226)`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY), RetryRequested("fixed", PARKING))
            whenCommand(refusal(1, "wow.auth.forbidden", "Not from the ops saga.")) {
                expectEvents(ActionRefused(1, Ledger.RETRY_PARKED, "wow.auth.forbidden", "Not from the ops saga."))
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
            whenCommand(Skip(parkingId = PARKING)) {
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
            given(
                ParkedRecorded(ENTRY),
                RetryRequested(parkingId = PARKING),
                ParkedResolved(ParkedResolution.RETRIED, 400, PARKING),
            )
            whenCommand(refusal(1)) { expectUnchanged() }
        }
        // A resolution clears a refusal.
        parkedSpec {
            given(ParkedRecorded(ENTRY), RetryRequested(parkingId = PARKING))
            given(ActionRefused(1, Ledger.RETRY_PARKED, "wow.auth.forbidden", "No."))
            whenCommand(RecordResolved(RESOLUTION)) {
                expectState { refusedAction.assert().isNull() }
            }
        }
    }

    @Test
    fun `late refusal of an earlier request must leave a newer pending request intact`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY))
            // Two requests alike, of the same action on the same parking: only their commits tell them apart.
            whenCommand(Retry()) { expectState { requestVersion.assert().isEqualTo(2) } }
            whenCommand(Retry()) { expectState { requestVersion.assert().isEqualTo(3) } }
            // The refusal of the first arrives after the second was made: the history keeps it, the state does not show it.
            whenCommand(refusal(2, reason = "first refused")) {
                expectEvents(ActionRefused(2, Ledger.RETRY_PARKED, STALE, "first refused"))
                expectState {
                    requested.assert().isEqualTo(ParkedState.RETRY)
                    refusedAction.assert().isNull()
                    refusalReason.assert().isNull()
                }
            }
            whenCommand(refusal(3, reason = "second refused")) {
                expectState {
                    requested.assert().isNull()
                    refusedAction.assert().isEqualTo(Ledger.RETRY_PARKED)
                    refusalReason.assert().isEqualTo("second refused")
                }
            }
        }
    }

    @Test
    fun `late refusal of an earlier request says nothing once the service answered the later one`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY))
            whenCommand(Retry()) { expectState { requestVersion.assert().isEqualTo(2) } }
            whenCommand(Retry()) { expectState { requestVersion.assert().isEqualTo(3) } }
            whenCommand(RecordParked(entry("retries" to 1, "recordedAt" to 300))) {
                expectState {
                    requested.assert().isNull()
                    requestVersion.assert().isEqualTo(3)
                }
            }
            whenCommand(refusal(2)) {
                expectEventTypes(ActionRefused::class)
                expectState {
                    requested.assert().isNull()
                    refusedAction.assert().isNull()
                }
            }
        }
    }

    @Test
    fun `a refusal is shown though the record the service sent with it came first`() {
        // A stale action's service publishes the entry as it stands, then refuses: the record ends the request, and the
        // refusal, still of the last one, says why it came to nothing.
        parkedSpec {
            given(ParkedRecorded(ENTRY))
            whenCommand(Retry()) { expectState { requested.assert().isEqualTo(ParkedState.RETRY) } }
            whenCommand(RecordParked(entry("parkingId" to "park-2", "recordedAt" to 300))) {
                expectState { requested.assert().isNull() }
            }
            whenCommand(refusal(2)) {
                expectState {
                    parkingId.assert().isEqualTo("park-2")
                    refusedAction.assert().isEqualTo(Ledger.RETRY_PARKED)
                    refusalCode.assert().isEqualTo(STALE)
                }
            }
        }
    }

    @Test
    fun `parkingId reopens a resolved entry for another parking and keeps it closed for the one resolved`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY))
            whenCommand(RecordResolved(RESOLUTION)) {
                expectEvents(ParkedResolved(ParkedResolution.RETRIED, 400, PARKING))
            }
            // A late record of the resolved parking is ignored even with a later time (#11187): adopted again under
            // the id resolved, an entry would read as one.
            whenCommand(RecordParked(entry("failedAt" to 500, "recordedAt" to 600))) { expectUnchanged() }
            // Another parking at the same time, recorded at the time of the resolution, opens the entry again (#10958).
            val sameMs = entry("parkingId" to "park-2", "recordedAt" to 400)
            whenCommand(RecordParked(sameMs)) {
                expectEvents(ParkedRecorded(sameMs))
                expectState {
                    resolved.assert().isFalse()
                    parkingId.assert().isEqualTo("park-2")
                    failedAt.assert().isEqualTo(ENTRY.failedAt)
                }
            }
            // The late resolution of the first one, sent again, leaves the second standing.
            whenCommand(RecordResolved(resolution(resolvedAt = 9_000))) { expectUnchanged() }
        }
    }

    @Test
    fun `late resolution with larger failedAt from an earlier parking must never close current parking`() {
        val standing = entry("parkingId" to "park-b", "failedAt" to 100, "recordedAt" to 110)
        parkedSpec {
            // Its service's clock went back after the earlier parking, which failed, and ended, later by that clock.
            given(ParkedRecorded(entry("parkingId" to "park-a", "failedAt" to 200, "recordedAt" to 210)))
            whenCommand(RecordParked(standing)) { expectEvents(ParkedRecorded(standing)) }
            whenCommand(RecordResolved(resolution(parkingId = "park-a", resolvedAt = 250))) {
                expectUnchanged()
                expectState { parkingId.assert().isEqualTo("park-b") }
            }
            whenCommand(RecordResolved(resolution(parkingId = "park-b", resolvedAt = 120))) {
                expectEvents(ParkedResolved(ParkedResolution.RETRIED, 120, "park-b"))
            }
        }
    }

    /** The owning service's refusal of the request the entry's commit [requestVersion] recorded, a retry. */
    private fun refusal(requestVersion: Int, code: String = STALE, reason: String = "No.") =
        RecordActionRefused(requestVersion, Ledger.RETRY_PARKED, code, reason)

    companion object {
        const val SUBSCRIPTION = "PaymentGatewaySaga.onPaymentRequested"
        val AGGREGATE = EntryAggregate("eshop-payment", "payment", "(0)", "alice-1")
        val ID = Ledger.parkedId("eshop-payment-service", "eshop-payment", SUBSCRIPTION, AGGREGATE.toRef())

        /** The parking of [ENTRY]. */
        const val PARKING = "park-1"

        /** The code an owning service refuses an action on another parking with. */
        private const val STALE = "wow.ledger.stale"

        /**
         * The fields of the entry the tests record. A [ParkedEntry] is a wire record whose constructor is Wow's own
         * (decision D216): the tests read it from its JSON, as the ops context receives it.
         */
        private val ENTRY_FIELDS: Map<String, Any?> = mapOf(
            "service" to "eshop-payment-service",
            "context" to "eshop-payment",
            "subscription" to SUBSCRIPTION,
            "aggregate" to AGGREGATE,
            "parkingId" to PARKING,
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
            parkingId: String = PARKING,
            outcome: String = ParkedResolution.RETRIED,
            resolvedAt: Long = 400,
        ): ParkedResolution =
            ParkedResolution(
                service = "eshop-payment-service",
                context = "eshop-payment",
                subscription = SUBSCRIPTION,
                aggregate = AGGREGATE,
                parkingId = parkingId,
                outcome = outcome,
                resolvedAt = resolvedAt,
            )

        val RESOLUTION = resolution()
    }
}
