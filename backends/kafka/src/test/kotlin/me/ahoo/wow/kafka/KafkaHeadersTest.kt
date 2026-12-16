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

package me.ahoo.wow.kafka

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeHeaders
import me.ahoo.wow.spi.transport.EnvelopeKind
import org.apache.kafka.common.header.internals.RecordHeader
import org.apache.kafka.common.header.internals.RecordHeaders
import org.junit.jupiter.api.Test

class KafkaHeadersTest {
    @Test
    fun `of map should encode standard cached headers, custom headers, and empty map`() {
        KafkaHeaders.of(emptyMap()).assert().isEmpty()

        val standard = linkedMapOf(
            EnvelopeHeaders.FORMAT to Envelope.FORMAT.toString(),
            EnvelopeHeaders.KIND to EnvelopeKind.STATE_EVENT.wire,
            EnvelopeHeaders.TYPE to "shop.order",
            EnvelopeHeaders.PARTITIONS to "64",
            "x-custom" to "你好",
        )
        val first = KafkaHeaders.of(standard)
        val second = KafkaHeaders.of(standard)

        // Cached envelope headers reuse the same pre-encoded RecordHeader instances.
        (first[0] === second[0]).assert().isTrue()
        (first[1] === second[1]).assert().isTrue()
        (first[2] === second[2]).assert().isTrue()
        (first[3] === second[3]).assert().isTrue()
        first[4].value().decodeToString().assert().isEqualTo("你好")

        // Other standard kinds and non-default format/kind values encode accurately.
        val otherKinds = linkedMapOf(
            EnvelopeHeaders.FORMAT to "99",
            EnvelopeHeaders.KIND to EnvelopeKind.COMMAND.wire,
        )
        val commandHeaders = KafkaHeaders.of(otherKinds)
        commandHeaders[0].value().decodeToString().assert().isEqualTo("99")
        commandHeaders[1].value().decodeToString().assert().isEqualTo(EnvelopeKind.COMMAND.wire)

        val receiptHeaders = KafkaHeaders.of(mapOf(EnvelopeHeaders.KIND to EnvelopeKind.COMMAND_RECEIPT.wire))
        receiptHeaders.single().value().decodeToString().assert().isEqualTo(EnvelopeKind.COMMAND_RECEIPT.wire)

        val unknownKindHeaders = KafkaHeaders.of(mapOf(EnvelopeHeaders.KIND to "custom-kind"))
        unknownKindHeaders.single().value().decodeToString().assert().isEqualTo("custom-kind")

        // Overflowing bounded cache beyond 256 values still encodes every header accurately.
        repeat(270) { i ->
            val encoded = KafkaHeaders.of(mapOf(EnvelopeHeaders.TYPE to "ctx.agg$i"))
            encoded.single().value().decodeToString().assert().isEqualTo("ctx.agg$i")
        }
    }

    @Test
    fun `of kafka headers should handle empty, null values, duplicates, and unicode`() {
        KafkaHeaders.of(RecordHeaders()).assert().isEmpty()

        val headers = RecordHeaders(
            listOf(
                RecordHeader("k1", "first".toByteArray(Charsets.UTF_8)),
                RecordHeader("k1", "last".toByteArray(Charsets.UTF_8)),
                RecordHeader("null-val", null),
                RecordHeader("utf8", "测试🚀".toByteArray(Charsets.UTF_8)),
            ),
        )
        KafkaHeaders.of(headers).assert().isEqualTo(
            mapOf(
                "k1" to "last",
                "utf8" to "测试🚀",
            ),
        )
    }
}
