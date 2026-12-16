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

import me.ahoo.wow.spi.transport.Envelope
import me.ahoo.wow.spi.transport.EnvelopeHeaders
import me.ahoo.wow.spi.transport.EnvelopeKind
import org.apache.kafka.common.header.Headers
import org.apache.kafka.common.header.internals.RecordHeader
import java.util.concurrent.ConcurrentHashMap

/** Headers as Kafka holds them, UTF-8 text both ways; a header without a value is left out, a repeated one's last wins. */
internal object KafkaHeaders {
    private const val MAX_CACHED_VALUES = 256

    private val FORMAT_CURRENT_TEXT = Envelope.FORMAT.toString()
    private val FORMAT_CURRENT =
        RecordHeader(EnvelopeHeaders.FORMAT, FORMAT_CURRENT_TEXT.toByteArray(Charsets.UTF_8))
    private val KIND_STATE_EVENT =
        RecordHeader(EnvelopeHeaders.KIND, EnvelopeKind.STATE_EVENT.wire.toByteArray(Charsets.UTF_8))
    private val KIND_COMMAND =
        RecordHeader(EnvelopeHeaders.KIND, EnvelopeKind.COMMAND.wire.toByteArray(Charsets.UTF_8))
    private val KIND_RECEIPT =
        RecordHeader(EnvelopeHeaders.KIND, EnvelopeKind.COMMAND_RECEIPT.wire.toByteArray(Charsets.UTF_8))
    private val typeCache = ConcurrentHashMap<String, RecordHeader>()
    private val partitionsCache = ConcurrentHashMap<String, RecordHeader>()

    fun of(headers: Map<String, String>): List<RecordHeader> {
        if (headers.isEmpty()) {
            return emptyList()
        }
        val list = ArrayList<RecordHeader>(headers.size)
        for ((name, value) in headers) {
            list.add(headerOf(name, value))
        }
        return list
    }

    fun of(headers: Headers): Map<String, String> {
        val array = headers.toArray()
        if (array.isEmpty()) {
            return emptyMap()
        }
        val result = LinkedHashMap<String, String>(array.size * 2)
        for (header in array) {
            header.value()?.let { result[header.key()] = String(it, Charsets.UTF_8) }
        }
        return result
    }

    private fun headerOf(name: String, value: String): RecordHeader = when (name) {
        EnvelopeHeaders.FORMAT -> if (value == FORMAT_CURRENT_TEXT) FORMAT_CURRENT else raw(name, value)
        EnvelopeHeaders.KIND -> when (value) {
            EnvelopeKind.STATE_EVENT.wire -> KIND_STATE_EVENT
            EnvelopeKind.COMMAND.wire -> KIND_COMMAND
            EnvelopeKind.COMMAND_RECEIPT.wire -> KIND_RECEIPT
            else -> raw(name, value)
        }
        EnvelopeHeaders.TYPE -> cached(typeCache, name, value)
        EnvelopeHeaders.PARTITIONS -> cached(partitionsCache, name, value)
        else -> raw(name, value)
    }

    private fun cached(cache: ConcurrentHashMap<String, RecordHeader>, name: String, value: String): RecordHeader {
        cache[value]?.let { return it }
        val header = raw(name, value)
        if (cache.size < MAX_CACHED_VALUES) {
            cache.putIfAbsent(value, header)?.let { return it }
        }
        return header
    }

    private fun raw(name: String, value: String): RecordHeader = RecordHeader(name, value.toByteArray(Charsets.UTF_8))
}
