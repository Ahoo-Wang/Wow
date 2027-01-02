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
import me.ahoo.wow.ops.api.parked.ApplyRetrySpec
import me.ahoo.wow.ops.api.parked.ApplyRetrySpecRequested
import me.ahoo.wow.ops.api.parked.ParkedEntry
import me.ahoo.wow.ops.api.parked.ParkedRecorded
import me.ahoo.wow.ops.api.parked.RecordParked
import me.ahoo.wow.ops.domain.parked.ParkedSpec.Companion.ENTRY
import me.ahoo.wow.ops.domain.parked.ParkedSpec.Companion.ID
import me.ahoo.wow.ops.domain.parked.ParkedSpec.Companion.PARKING
import me.ahoo.wow.ops.domain.parked.ParkedSpec.Companion.entry
import me.ahoo.wow.test.AggregateSpec
import me.ahoo.wow.test.aggregateSpec
import org.junit.jupiter.api.Test

/** Monotonic ledger revision ordering and explicit `answering` correlation on [Parked]. */
class ParkedRevisionSpec {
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
    fun `unchanged higher revision advances the revision fence, rejects delayed stale revision, and preserves pending request`() {
        val a0 = entry("revision" to 0L)
        val b1 = entry("recoverable" to "unrecoverable", "revision" to 1L)
        val a2 = entry("revision" to 2L)
        // Delivery order A0, A2, B1 while a request is pending: A2 advances revision without clearing requested, then B1 is ignored.
        parkedSpec {
            given(ParkedRecorded(a0), ApplyRetrySpecRequested(parkingId = PARKING))
            whenCommand(RecordParked(a2)) {
                expectEvents(ParkedRecorded(a2))
                expectState {
                    revision.assert().isEqualTo(2L)
                    recoverable.assert().isEqualTo(ParkedEntry.UNKNOWN)
                    requested.assert().isEqualTo(ParkedState.APPLY_RETRY_SPEC)
                }
            }
            whenCommand(RecordParked(b1)) {
                expectUnchanged()
                expectState {
                    revision.assert().isEqualTo(2L)
                    recoverable.assert().isEqualTo(ParkedEntry.UNKNOWN)
                    requested.assert().isEqualTo(ParkedState.APPLY_RETRY_SPEC)
                }
            }
        }
        // Replaying the committed history [A0, A2] preserves revision 2 and still rejects B1.
        parkedSpec {
            given(ParkedRecorded(a0), ParkedRecorded(a2))
            whenCommand(RecordParked(b1)) {
                expectUnchanged()
                expectState { revision.assert().isEqualTo(2L) }
            }
        }
    }

    @Test
    fun `an earlier overlapping operator answer leaves a newer pending request intact`() {
        parkedSpec {
            given(ParkedRecorded(ENTRY))
            whenCommand(ApplyRetrySpec(maxRetries = 10, parkingId = PARKING)) {
                expectState {
                    requested.assert().isEqualTo(ParkedState.APPLY_RETRY_SPEC)
                    requestVersion.assert().isEqualTo(2)
                }
            }
            whenCommand(ApplyRetrySpec(maxRetries = 10, parkingId = PARKING)) {
                expectState {
                    requested.assert().isEqualTo(ParkedState.APPLY_RETRY_SPEC)
                    requestVersion.assert().isEqualTo(3)
                }
            }
            // Reply to request v2 arrives first (unchanged content, revision 1): v3 stays pending.
            val reply1 = entry("revision" to 1L, "answering" to "2")
            whenCommand(RecordParked(reply1)) {
                expectEvents(ParkedRecorded(reply1))
                expectState {
                    revision.assert().isEqualTo(1L)
                    requested.assert().isEqualTo(ParkedState.APPLY_RETRY_SPEC)
                    requestVersion.assert().isEqualTo(3)
                }
            }
            // Reply to request v3 arrives next (unchanged content, revision 2): clears requested.
            val reply2 = entry("revision" to 2L, "answering" to "3")
            whenCommand(RecordParked(reply2)) {
                expectEvents(ParkedRecorded(reply2))
                expectState {
                    revision.assert().isEqualTo(2L)
                    requested.assert().isNull()
                }
            }
        }
    }
}
