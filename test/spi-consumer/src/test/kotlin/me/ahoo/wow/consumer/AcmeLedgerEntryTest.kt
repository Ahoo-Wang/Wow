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
import me.ahoo.wow.spi.ledger.ParkedAmendment
import me.ahoo.wow.spi.ledger.amended
import me.ahoo.wow.spi.subscription.SubscriptionId
import org.junit.jupiter.api.Test

/**
 * A ledger entry as a store outside Wow reads it, amends it and writes it back, on the public SPI alone: the name of a
 * request a later version stored stays as it is (#10969).
 */
class AcmeLedgerEntryTest {
    @Test
    fun `a stored request this version does not know should be read, amended and written back as it is`() {
        val read = entryOf("later-request")
        read.request.assert().isNull()
        read.unknownRequest.assert().isEqualTo("later-request")

        val amended = checkNotNull(read.amended(ParkedAmendment.MarkRecoverable.of(Recoverable.UNRECOVERABLE)))
        storedRequestOf(amended).assert().isEqualTo("later-request")

        val taken = checkNotNull(amended.amended(ParkedAmendment.TakeRequest.of(amended.revision)))
        storedRequestOf(taken).assert().isNull()
    }

    @Test
    fun `a stored request this version knows, or none, should never be read as an unknown one`() {
        LedgerRequest.entries.forEach { request ->
            val read = entryOf(WireNames.of(request))
            read.request.assert().isEqualTo(request)
            read.unknownRequest.assert().isNull()
            storedRequestOf(read).assert().isEqualTo(WireNames.of(request))
        }
        storedRequestOf(entryOf(null)).assert().isNull()
    }

    /** The entry of a row whose request column holds [storedRequest]. */
    private fun entryOf(storedRequest: String?): ParkedAggregate {
        val request = storedRequest?.let { WireNames.entryOf<LedgerRequest>(it) }
        return ParkedAggregate.of(
            subscription = SubscriptionId.of("acme", "OrderProjection.onOrder"),
            ref = AggregateType("acme", "order").ref("tenant", "o-1"),
            partition = 0,
            fromVersion = 1,
            reason = "boom",
            failedAt = 1_000L,
            request = request,
            unknownRequest = storedRequest.takeIf { request == null },
        )
    }

    /** What the request column of [entry]'s row holds. */
    private fun storedRequestOf(entry: ParkedAggregate): String? =
        entry.request?.let(WireNames::of) ?: entry.unknownRequest
}
