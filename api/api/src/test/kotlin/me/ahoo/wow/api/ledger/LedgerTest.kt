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

package me.ahoo.wow.api.ledger

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateIdLimits
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.wire.WireNames
import org.junit.jupiter.api.Test

/** The failure ledger's names, ids and records across services (decision D141). */
class LedgerTest {
    private val ref = AggregateType("eshop-payment", "payment").ref("(0)", "alice-1")

    @Test
    fun `the system commands have system names`() {
        Ledger.nameOf(RetryParked::class.java).assert().isEqualTo("wow.ledger.RetryParked")
        Ledger.nameOf(SkipParked::class.java).assert().isEqualTo("wow.ledger.SkipParked")
        Ledger.nameOf(MarkParkedRecoverable::class.java).assert().isEqualTo("wow.ledger.MarkParkedRecoverable")
        Ledger.nameOf(ApplyParkedRetrySpec::class.java).assert().isEqualTo("wow.ledger.ApplyParkedRetrySpec")
        Ledger.nameOf(String::class.java).assert().isNull()
        Ledger.COMMANDS.keys.assert().containsExactly(
            Ledger.RETRY_PARKED,
            Ledger.SKIP_PARKED,
            Ledger.MARK_PARKED_RECOVERABLE,
            Ledger.APPLY_PARKED_RETRY_SPEC,
        )
    }

    @Test
    fun `an entry's ops id is a hash of its service, its subscription's context and name, and its aggregate`() {
        // SHA-256 of the escaped fields joined by ':', its first 128 bits in hexadecimal, after 'p' (#6626).
        Ledger.parkedId("eshop-payment-service", "eshop-payment", "PaymentGatewaySaga.onPaymentRequested", ref)
            .assert().isEqualTo("p2a5de1e311ba2b01cceadee4acca4271")
        Ledger.parkedId("svc", "c", "s", ref.type.ref("a:b", "50%")).assert()
            .isEqualTo("pd0c2a05b7b82db392fbd5032d8cd2f2e")
        Ledger.targetOf("eshop-payment", "p2a5de1e311ba2b01cceadee4acca4271").toString().assert()
            .isEqualTo("eshop-payment.wow.ledger/(0)/p2a5de1e311ba2b01cceadee4acca4271")
        assertThrownBy<IllegalArgumentException> { Ledger.parkedId(" ", "c", "s", ref) }
        assertThrownBy<IllegalArgumentException> { Ledger.parkedId("svc", " ", "s", ref) }
        assertThrownBy<IllegalArgumentException> { Ledger.parkedId("svc", "c", " ", ref) }
    }

    @Test
    fun `an entry's ops id has one length, whatever its tenant and id`() {
        // The longest tenant the rules allow, in a script that percent-encodes to nine characters each, and the longest
        // id: 256 characters of two bytes each, 512 in UTF-8 (AggregateIdLimits, #6628).
        val tenant = "租".repeat(256)
        val id = "é".repeat(AggregateIdLimits.MAX_LENGTH)
        AggregateIdLimits.utf8Length(id).assert().isEqualTo(AggregateIdLimits.MAX_BYTES)
        val longest = Ledger.parkedId("svc", "c", "s", ref.type.ref(tenant, id))
        longest.assert().matches("p[0-9a-f]{32}")
        Ledger.parkedId("svc", "c", "s", ref.type.ref("t", "i")).length.assert().isEqualTo(longest.length)
        // Only the fields decide it.
        Ledger.parkedId("svc", "c", "s", ref.type.ref(tenant, id)).assert().isEqualTo(longest)
    }

    @Test
    fun `two entries whose fields join alike have ops ids of their own`() {
        val type = ref.type
        val shifted = listOf(
            Ledger.parkedId("svc", "c", "s", type.ref("a:b", "c")),
            Ledger.parkedId("svc", "c", "s", type.ref("a", "b:c")),
            Ledger.parkedId("svc", "c:s", "x", type.ref("a", "c")),
            Ledger.parkedId("svc:c", "s", "x", type.ref("a", "c")),
            Ledger.parkedId("svc", "c", "s", type.ref("a", "%3A")),
            Ledger.parkedId("svc", "c", "s", type.ref("a", ":")),
            Ledger.parkedId("svc", "c", "s", AggregateType("a.b", "c").ref("t", "i")),
            Ledger.parkedId("svc", "c", "s", AggregateType("a", "b.c").ref("t", "i")),
        )
        shifted.toSet().assert().hasSize(shifted.size)
        shifted.forEach { it.assert().matches("p[0-9a-f]{32}") }
    }

    @Test
    fun `the commands name the entry and the parking they act on, in plain fields`() {
        val commands: List<LedgerCommand> = commandsOn("park-1")
        commands.map { it.subscription to it.toRef() }.toSet().assert().containsExactly("s" to ref)
        commands.map { listOf(it.context, it.aggregate, it.tenantId, it.id, it.parkingId) }.toSet().assert()
            .containsExactly(listOf("eshop-payment", "payment", "(0)", "alice-1", "park-1"))
        RetryParked.of("s", "eshop-payment", "payment", "(0)", "alice-1", "park-1").assert()
            .isEqualTo(RetryParked.of("s", ref, "park-1"))
        SkipParked.of("s", "eshop-payment", "payment", "(0)", "alice-1", "park-1").assert()
            .isEqualTo(SkipParked.of("s", ref, "park-1"))
        MarkParkedRecoverable.of("s", "eshop-payment", "payment", "(0)", "alice-1", "park-1", Recoverable.UNKNOWN)
            .assert().isEqualTo(MarkParkedRecoverable.of("s", ref, "park-1", Recoverable.UNKNOWN))
        ApplyParkedRetrySpec.of("s", "eshop-payment", "payment", "(0)", "alice-1", "park-1", claimTtl = "2m").assert()
            .isEqualTo(ApplyParkedRetrySpec.of("s", ref, "park-1", claimTtl = "2m"))
        ApplyParkedRetrySpec.of("s", ref, "park-1").initialBackoff.assert().isNull()
    }

    @Test
    fun `a command, an entry and a resolution never name a blank parking`() {
        listOf("", "   ").forEach { blank ->
            assertThrownBy<IllegalArgumentException> { RetryParked.of("s", ref, blank) }
            assertThrownBy<IllegalArgumentException> { SkipParked.of("s", ref, blank) }
            assertThrownBy<IllegalArgumentException> { MarkParkedRecoverable.of("s", ref, blank, Recoverable.UNKNOWN) }
            assertThrownBy<IllegalArgumentException> { ApplyParkedRetrySpec.of("s", ref, blank) }
            assertThrownBy<IllegalArgumentException> { entry(blank) }
            assertThrownBy<IllegalArgumentException> { resolution(blank) }
        }
        entry("park-1").copyWith(recordedAt = 3L, revision = 2L, answering = "cmd-1").let {
            it.parkingId.assert().isEqualTo("park-1")
            it.revision.assert().isEqualTo(2L)
            it.answering.assert().isEqualTo("cmd-1")
        }
        assertThrownBy<IllegalArgumentException> { entry("park-1").copyWith(revision = -1L) }
        listOf("", "   ").forEach { blank ->
            assertThrownBy<IllegalArgumentException> { entry("park-1").copyWith(answering = blank) }
        }
        resolution("park-1").parkingId.assert().isEqualTo("park-1")
    }

    private fun commandsOn(parkingId: String): List<LedgerCommand> = listOf(
        RetryParked.of("s", ref, parkingId),
        SkipParked.of("s", ref, parkingId),
        MarkParkedRecoverable.of("s", ref, parkingId, Recoverable.RECOVERABLE),
        ApplyParkedRetrySpec.of("s", ref, parkingId, maxRetries = 3),
    )

    private fun entry(parkingId: String): LedgerEntry = LedgerEntry(
        service = "eshop-payment-service",
        context = "eshop-payment",
        subscription = "PaymentGatewaySaga.onPaymentRequested",
        aggregate = LedgerAggregate.of(ref),
        parkingId = parkingId,
        fromVersion = 1,
        reason = "down",
        failedAt = 1L,
        retrySpec = LedgerRetrySpec.of(3, "PT1M", "PT2M"),
        status = "scheduled",
        recordedAt = 2L,
    )

    private fun resolution(parkingId: String): LedgerResolution = LedgerResolution.of(
        service = "eshop-payment-service",
        context = "eshop-payment",
        subscription = "PaymentGatewaySaga.onPaymentRequested",
        aggregate = LedgerAggregate.of(ref),
        parkingId = parkingId,
        outcome = LedgerResolution.RETRIED,
        resolvedAt = 2L,
    )

    @Test
    fun `a ledger entry's default recoverable mark spells the wire name of Recoverable-UNKNOWN (#9186)`() {
        val spelled = WireNames.of(Recoverable.UNKNOWN)
        spelled.assert().isEqualTo("unknown")
        LedgerEntry.UNKNOWN.assert().isEqualTo(spelled)
        entry("park-1").recoverable.assert().isEqualTo(spelled)
        WireNames.of(Recoverable.RECOVERABLE).assert().isEqualTo("recoverable")
        WireNames.of(Recoverable.UNRECOVERABLE).assert().isEqualTo("unrecoverable")
    }
}
