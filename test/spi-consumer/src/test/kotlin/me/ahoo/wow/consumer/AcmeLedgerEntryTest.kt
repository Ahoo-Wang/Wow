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

package me.ahoo.wow.consumer

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.ledger.LedgerRequest
import me.ahoo.wow.api.ledger.Recoverable
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.spi.ledger.ParkedAggregate
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test

/**
 * A ledger entry as a store outside Wow reads and writes it on the public SPI alone: unrecognized request and
 * recoverability wire names written by a later version round-trip intact (#10969).
 */
class AcmeLedgerEntryTest {
    @Test
    fun `a stored request and recoverability this version does not know should round-trip as stored`() {
        val read = entryOf(storedRequest = "later-request", storedRecoverable = "later-mark")
        read.request.assert().isNull()
        read.unknownRequest.assert().isEqualTo("later-request")
        read.recoverable.assert().isEqualTo(Recoverable.UNKNOWN)
        read.unknownRecoverable.assert().isEqualTo("later-mark")
        storedRequestOf(read).assert().isEqualTo("later-request")
        storedRecoverableOf(read).assert().isEqualTo("later-mark")
    }

    @Test
    fun `a stored request or recoverability this version knows should never be read as an unknown one`() {
        LedgerRequest.entries.forEach { request ->
            val read =
                entryOf(storedRequest = WireNames.of(request), storedRecoverable = WireNames.of(Recoverable.UNKNOWN))
            read.request.assert().isEqualTo(request)
            read.unknownRequest.assert().isNull()
            storedRequestOf(read).assert().isEqualTo(WireNames.of(request))
        }
        Recoverable.entries.forEach { recoverable ->
            val read = entryOf(storedRequest = null, storedRecoverable = WireNames.of(recoverable))
            read.recoverable.assert().isEqualTo(recoverable)
            read.unknownRecoverable.assert().isNull()
            storedRecoverableOf(read).assert().isEqualTo(WireNames.of(recoverable))
        }
        storedRequestOf(entryOf(null, WireNames.of(Recoverable.UNKNOWN))).assert().isNull()
    }

    /** The entry of a row whose request and recoverable columns hold the given wire names. */
    private fun entryOf(storedRequest: String?, storedRecoverable: String): ParkedAggregate {
        val request = storedRequest?.let { WireNames.entryOf<LedgerRequest>(it) }
        val knownRecoverable = WireNames.entryOf<Recoverable>(storedRecoverable)
        return ParkedAggregate.of(
            subscription = SubscriptionId.of("acme", "OrderProjection.onOrder"),
            ref = AggregateType("acme", "order").ref("tenant", "o-1"),
            partition = 0,
            fromVersion = 1,
            reason = "boom",
            failedAt = 1_000L,
            recoverable = knownRecoverable ?: Recoverable.UNKNOWN,
            request = request,
            unknownRequest = storedRequest.takeIf { request == null },
            unknownRecoverable = storedRecoverable.takeIf { knownRecoverable == null },
        )
    }

    /** What the request column of [entry]'s row holds. */
    private fun storedRequestOf(entry: ParkedAggregate): String? =
        entry.request?.let(WireNames::of) ?: entry.unknownRequest

    /** What the recoverable column of [entry]'s row holds. */
    private fun storedRecoverableOf(entry: ParkedAggregate): String =
        entry.unknownRecoverable ?: WireNames.of(entry.recoverable)
}
