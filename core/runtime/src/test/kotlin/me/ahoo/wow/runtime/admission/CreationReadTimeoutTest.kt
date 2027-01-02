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

package me.ahoo.wow.runtime.admission

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.KernelOptions
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.node.ServiceNodeOptions
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.CreationClaim
import me.ahoo.wow.spi.log.EventLog
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Admission's duplicate request lookup and [ServiceNodeOptions.logReadTimeout] bound slow event log reads (#8923). */
class CreationReadTimeoutTest {
    private val type = AggregateType("shop", "order")

    @Test
    fun `CommittedRequests bounds findByRequestId and answers null when no log serves the type`() = runTest {
        val backing = InMemoryEventLog()
        val hung = object : EventLog by backing {
            var hang = false

            override suspend fun findByRequestId(ref: AggregateRef, requestId: String): RequestLookup? =
                if (hang) awaitCancellation() else backing.findByRequestId(ref, requestId)

            override suspend fun findByRequestId(
                type: AggregateType,
                tenantId: String,
                requestId: String,
            ): RequestLookup? = if (hang) awaitCancellation() else backing.findByRequestId(type, tenantId, requestId)
        }
        val committed = CommittedRequests.of(1.seconds) { if (it == type) hung else null }
        committed.find(AggregateType("other", "item"), "t", "r-1").assert().isEqualTo(RequestAnswer.Free)
        committed.find(AggregateType("other", "item").ref("t", "i-1"), "r-1").assert().isEqualTo(RequestAnswer.Free)
        committed.find(type, "t", "r-1").assert().isEqualTo(RequestAnswer.Free)
        committed.find(type.ref("t", "o-1"), "r-1").assert().isEqualTo(RequestAnswer.Free)

        hung.hang = true
        val failure = assertThrows<StorageUnavailableException> { committed.find(type, "t", "r-1") }
        failure.message.assert().contains("1s", "looking up request")
        currentTime.assert().isEqualTo(1_000L)

        val refFailure = assertThrows<StorageUnavailableException> { committed.find(type.ref("t", "o-1"), "r-1") }
        refFailure.message.assert().contains("1s", "looking up request")
        currentTime.assert().isEqualTo(2_000L)

        // Single-log factory carries the timeout too.
        val single = CommittedRequests.of(hung, 2.seconds)
        assertThrows<StorageUnavailableException> { single.find(type, "t", "r-2") }
        currentTime.assert().isEqualTo(4_000L)
        assertThrows<StorageUnavailableException> { single.find(type.ref("t", "o-2"), "r-2") }
        currentTime.assert().isEqualTo(6_000L)
    }

    @Test
    fun `CommittedRequests bounds claimCreation and answers the claim when no log serves the type`() = runTest {
        val backing = InMemoryEventLog()
        val hung = object : EventLog by backing {
            var hang = false

            override suspend fun claimCreation(
                type: AggregateType,
                tenantId: String,
                requestId: String,
                claim: CreationClaim,
            ): CreationClaim =
                if (hang) awaitCancellation() else backing.claimCreation(type, tenantId, requestId, claim)
        }
        val claim = CreationClaim.of("o-1", Scope("alice"))
        val committed = CommittedRequests.of(1.seconds) { if (it == type) hung else null }
        committed.claim(AggregateType("other", "item"), "t", "r-1", claim).assert().isSameAs(claim)
        committed.claim(type, "t", "r-1", claim).assert().isSameAs(claim)

        hung.hang = true
        val failure = assertThrows<StorageUnavailableException> { committed.claim(type, "t", "r-1", claim) }
        failure.message.assert().contains("1s", "claiming creation")
        currentTime.assert().isEqualTo(1_000L)

        val single = CommittedRequests.of(hung, 2.seconds)
        assertThrows<StorageUnavailableException> { single.claim(type, "t", "r-2", claim) }
        currentTime.assert().isEqualTo(3_000L)
    }

    @Test
    fun `CommittedRequests bounds hasCreationClaims and answers false when no log serves the type`() = runTest {
        val backing = InMemoryEventLog()
        val hung = object : EventLog by backing {
            var hang = false

            override suspend fun hasCreationClaims(type: AggregateType): Boolean =
                if (hang) awaitCancellation() else backing.hasCreationClaims(type)
        }
        val committed = CommittedRequests.of(1.seconds) { if (it == type) hung else null }
        committed.hasCreationClaims(AggregateType("other", "item")).assert().isFalse()
        committed.hasCreationClaims(type).assert().isFalse()

        hung.hang = true
        val failure = assertThrows<StorageUnavailableException> { committed.hasCreationClaims(type) }
        failure.message.assert().contains("1s", "checking creation claims")
        currentTime.assert().isEqualTo(1_000L)

        val single = CommittedRequests.of(hung, 2.seconds)
        assertThrows<StorageUnavailableException> { single.hasCreationClaims(type) }
        currentTime.assert().isEqualTo(3_000L)
    }

    @Test
    fun `ServiceNodeOptions logReadTimeout defaults to five seconds and requires a positive duration`() {
        val defaults = ServiceNodeOptions()
        defaults.logReadTimeout.assert().isEqualTo(KernelOptions.DEFAULT_LOG_READ_TIMEOUT)
        val custom = defaults.copyWith(logReadTimeout = 3.seconds)
        custom.logReadTimeout.assert().isEqualTo(3.seconds)
        custom.toString().assert().contains("logReadTimeout=3s")
        custom.assert().isNotEqualTo(defaults)
        assertThrownBy<IllegalArgumentException> { ServiceNodeOptions(logReadTimeout = Duration.ZERO) }
    }
}
