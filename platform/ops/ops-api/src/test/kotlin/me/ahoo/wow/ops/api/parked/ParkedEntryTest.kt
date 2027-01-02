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

package me.ahoo.wow.ops.api.parked

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.exc.ValueInstantiationException
import tools.jackson.databind.node.ObjectNode

class ParkedEntryTest {
    private val aggregate = EntryAggregate("eshop-ordering", "order", "acme", "o-1")
    private val spec = EntryRetrySpec(maxRetries = 5, initialBackoff = "PT30S", claimTtl = "PT1M")

    private fun entry(reason: String = "timeout", parkingId: String = "park-1"): ParkedEntry = ParkedEntry.of(
        service = "ordering",
        context = "eshop-ordering",
        subscription = "order.projection",
        aggregate = aggregate,
        parkingId = parkingId,
        fromVersion = 2,
        reason = reason,
        failedAt = 1000L,
        retrySpec = spec,
        status = "scheduled",
        recordedAt = 1100L,
    )

    @Test
    fun `of constructs a value with defaults, value equality and no data-class members`() {
        val one = entry()
        val same = entry()
        val other = entry(reason = "boom")

        one.assert().isEqualTo(one)
        one.assert().isEqualTo(same)
        one.hashCode().assert().isEqualTo(same.hashCode())
        one.assert().isNotEqualTo(other)
        one.assert().isNotEqualTo("not-an-entry")
        one.assert().isNotEqualTo(entry(parkingId = "park-2"))
        one.toString().assert().contains("service=ordering", "status=scheduled", "parkingId=park-1")
        one.fromPosition.assert().isNull()
        one.skipOnly.assert().isFalse()
        one.retries.assert().isZero()
        one.lastRetryAt.assert().isNull()
        one.recoverable.assert().isEqualTo(ParkedEntry.UNKNOWN)
        one.request.assert().isNull()
        one.nextRetryAt.assert().isNull()
        one.parkingId.assert().isEqualTo("park-1")
        one.revision.assert().isZero()
        one.answering.assert().isNull()

        val methods = ParkedEntry::class.java.declaredMethods.map { it.name }.toSet()
        methods.none { it == "copy" || it.startsWith("component") }.assert().isTrue()
    }

    @Test
    fun `revision and answering validate bounds and participate in value semantics`() {
        val one = entry()
        val withMeta = ParkedEntry.of(
            service = "ordering",
            context = "eshop-ordering",
            subscription = "order.projection",
            aggregate = aggregate,
            parkingId = "park-1",
            fromVersion = 2,
            reason = "timeout",
            failedAt = 1000L,
            retrySpec = spec,
            status = "scheduled",
            recordedAt = 1100L,
            revision = 3L,
            answering = "cmd-9",
        )
        withMeta.revision.assert().isEqualTo(3L)
        withMeta.answering.assert().isEqualTo("cmd-9")
        withMeta.assert().isNotEqualTo(one)
        withMeta.toString().assert().contains("revision=3", "answering=cmd-9")
        assertThrownBy<IllegalArgumentException> {
            ParkedEntry.of(
                service = "ordering",
                context = "eshop-ordering",
                subscription = "order.projection",
                aggregate = aggregate,
                parkingId = "park-1",
                fromVersion = 2,
                reason = "timeout",
                failedAt = 1000L,
                retrySpec = spec,
                status = "scheduled",
                recordedAt = 1100L,
                revision = -1L,
            )
        }
        listOf("", "  ").forEach { blank ->
            assertThrownBy<IllegalArgumentException> {
                ParkedEntry.of(
                    service = "ordering",
                    context = "eshop-ordering",
                    subscription = "order.projection",
                    aggregate = aggregate,
                    parkingId = "park-1",
                    fromVersion = 2,
                    reason = "timeout",
                    failedAt = 1000L,
                    retrySpec = spec,
                    status = "scheduled",
                    recordedAt = 1100L,
                    answering = blank,
                )
            }
        }
    }

    @Test
    fun `an entry, its resolution and its resolved event never name a blank parking`() {
        listOf("", "  ").forEach { blank ->
            assertThrownBy<IllegalArgumentException> { entry(parkingId = blank) }
            assertThrownBy<IllegalArgumentException> {
                ParkedResolution("ordering", "eshop-ordering", "p", aggregate, blank, ParkedResolution.RETRIED, 1L)
            }
            assertThrownBy<IllegalArgumentException> { ParkedResolved(ParkedResolution.RETRIED, 1L, blank) }
        }
    }

    @Test
    fun `an operator's request never names a blank parking, built or read from its JSON`() {
        val requests: List<(String) -> Any> = listOf(
            { RetryRequested("back", it) },
            { SkipRequested("discard", it) },
            { MarkRecoverableRequested("recoverable", it) },
            { ApplyRetrySpecRequested(maxRetries = 1, parkingId = it) },
        )
        requests.forEach { request ->
            val named = request("park-1")
            val json = WowJson.mapper.writeValueAsString(named)
            WowJson.mapper.readValue(json, named.javaClass).assert().isEqualTo(named)
            listOf("", "  ", "\t\n").forEach { blank ->
                assertThrownBy<IllegalArgumentException> { request(blank) }
                val unnamed = WowJson.mapper.valueToTree<ObjectNode>(named).put("parkingId", blank)
                assertThrownBy<ValueInstantiationException> { WowJson.mapper.treeToValue(unnamed, named.javaClass) }
            }
        }
    }
}
