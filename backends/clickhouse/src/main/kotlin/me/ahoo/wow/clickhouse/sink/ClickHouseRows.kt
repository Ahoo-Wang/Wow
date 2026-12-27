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

package me.ahoo.wow.clickhouse.sink

import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import me.ahoo.wow.spi.state.StateEventRecord
import tools.jackson.core.JacksonException
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonToken
import tools.jackson.core.ObjectWriteContext
import tools.jackson.core.StreamWriteFeature
import tools.jackson.core.json.JsonFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The row of a [StateEventRecord] in the base table, a `JSONEachRow` object written with [WowJson], so numbers keep
 * their exact text; in `_state`, which the Sink inserts into without the history, the same row without `headers` and
 * `events` ([ClickHouseSinkSchema.STATE_COLUMNS]):
 *
 * | Column | From |
 * | --- | --- |
 * | `id` | `ref@version` ([StateEventRecord.id]) |
 * | `tenant_id`, `aggregate_id` | the ref's tenant and id (the context and aggregate are the table's) |
 * | `version`, `command_id`, `request_id`, `command_type` | as they are |
 * | `commit_time` | the commit time in UTC, to the millisecond |
 * | `owner_id`, `space_id` | the scope, empty when none |
 * | `deleted` | as it is |
 * | `access` | the access attributes as JSON text, the built-in `owner` and `space` among them ([AccessValues]); empty when the record has none |
 * | `correlation_id`, `causation_id` | the causation, empty when none |
 * | `headers` | the request facts, leaving out `remote_ip` and `user_agent` unless `includeClientFacts` is true; in the history only |
 * | `operator_id`, `operator_tenant_id`, `operator_acted_elsewhere` | the operator; empty and false when none |
 * | `events` | each event's `(name, revision, body, index)`: the body as JSON text, and its 0-based stored position in the commit ([StateEventPayload.index], or its place in the record when null); in the history only |
 * | `state`, `schema_fingerprint` | the state as JSON text and its schema's fingerprint; empty without the state |
 * | `state_numbers` | the exact text of each top-level number of the state, which `_state_flat` reads exact numbers from |
 * | `access_as_of` | the version the access attributes are of ([StateEventRecord.accessVersion]); 0 when the record has none |
 * | `access_as_of_epoch` | the claim epoch the access attributes are of ([StateEventRecord.accessEpoch]); 0 when unclaimed |
 *
 * The transport is not a fact and is not kept.
 */
internal object ClickHouseRows {
    private val COMMIT_TIME: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneOffset.UTC)

    /** The request facts of where a request came from, stripped from the warehouse unless opted in. */
    private val CLIENT_FACTS: Set<String> = RequestFacts.STANDARD - RequestFacts.PROPAGATED

    /**
     * Streaming JSON factory for `JSONEachRow` bodies: leaves closing the underlying [OutputStream] to the HTTP client,
     * and disables Jackson's default space separator between root objects so each row ends with `\n` alone.
     */
    private val STREAMING_FACTORY: JsonFactory = JsonFactory.builder()
        .disable(StreamWriteFeature.AUTO_CLOSE_TARGET)
        .rootValueSeparator("")
        .build()

    /** The row of [record]: the base table's, or `_state`'s without [history]. */
    fun rowOf(record: StateEventRecord, history: Boolean = true, includeClientFacts: Boolean = false): ObjectNode {
        val bytes = bodyOf(listOf(record), history, includeClientFacts)
        return WowJson.mapper.readTree(bytes) as ObjectNode
    }

    /**
     * Streams the `JSONEachRow` body of [records] directly into [output]: one row per line, the base table's, or
     * `_state`'s without [history], without materializing intermediate [ObjectNode] trees or a full-batch buffer.
     * Leaves [output] open for the caller.
     */
    fun writeBody(
        records: List<StateEventRecord>,
        output: OutputStream,
        history: Boolean = true,
        includeClientFacts: Boolean = false,
    ) {
        if (records.isEmpty()) {
            return
        }
        try {
            STREAMING_FACTORY.createGenerator(ObjectWriteContext.empty(), output).use { generator ->
                records.forEach { record ->
                    writeRow(generator, record, history, includeClientFacts)
                    generator.writeRaw('\n')
                }
                generator.flush()
            }
        } catch (failure: JacksonException) {
            // Unwrap transport I/O errors so ClickHouse client-v2 sees the underlying IOException natively.
            val cause = failure.cause
            if (cause is IOException) {
                throw cause
            }
            throw failure
        }
    }

    /**
     * Streams a single `JSONEachRow` line (including its trailing `\n`) for [record] into [output].
     * Leaves [output] open for the caller.
     */
    fun writeRow(
        record: StateEventRecord,
        output: OutputStream,
        history: Boolean = true,
        includeClientFacts: Boolean = false,
    ) {
        try {
            STREAMING_FACTORY.createGenerator(ObjectWriteContext.empty(), output).use { generator ->
                writeRow(generator, record, history, includeClientFacts)
                generator.writeRaw('\n')
                generator.flush()
            }
        } catch (failure: JacksonException) {
            val cause = failure.cause
            if (cause is IOException) {
                throw cause
            }
            throw failure
        }
    }

    /**
     * Splits [items] into non-empty batches bounded by [batchSize] items and [maxBatchBytes] bytes, flushing buffered
     * items before any single item larger than [maxBatchBytes]. When [items] has a single element or [batchSize] is 1,
     * invokes [onSingle] (defaulting to [action]) directly without allocating chunk buffers; otherwise calls [sizeOf]
     * and [onAdded] per item and flushes each accumulated chunk to [action].
     */
    suspend fun <T> forEachBatch(
        items: List<T>,
        batchSize: Int,
        maxBatchBytes: Int,
        sizeOf: (T) -> Long,
        onAdded: (T) -> Unit = {},
        onSingle: (suspend (List<T>) -> Unit)? = null,
        action: suspend (List<T>) -> Unit,
    ) {
        val direct = onSingle ?: action
        if (items.size == 1) {
            direct(items)
            return
        }
        if (batchSize == 1) {
            for (item in items) {
                direct(listOf(item))
            }
            return
        }
        val limit = maxBatchBytes.toLong()
        val chunk = ArrayList<T>()
        var chunkBytes = 0L
        for (item in items) {
            val itemBytes = sizeOf(item)
            if (chunk.isNotEmpty() && (chunk.size >= batchSize || chunkBytes + itemBytes > limit)) {
                action(chunk)
                chunk.clear()
                chunkBytes = 0L
            }
            chunk.add(item)
            onAdded(item)
            chunkBytes += itemBytes
        }
        if (chunk.isNotEmpty()) {
            action(chunk)
        }
    }

    /**
     * Splits [records] into non-empty batches bounded by both [batchSize] rows and [maxBatchBytes] UTF-8 payload
     * bytes, encoding each record at most once. Single-record inserts stream directly without buffering; a single
     * record larger than [maxBatchBytes] flushes any buffered rows first and runs in a one-record batch of its own.
     */
    suspend fun forEachBatch(
        records: List<StateEventRecord>,
        batchSize: Int,
        maxBatchBytes: Int,
        history: Boolean = true,
        includeClientFacts: Boolean = false,
        action: suspend (chunk: List<StateEventRecord>, write: (OutputStream) -> Unit) -> Unit,
    ) {
        var rowBuffer: ByteArrayOutputStream? = null
        var chunkBuffer: ByteArrayOutputStream? = null
        forEachBatch(
            items = records,
            batchSize = batchSize,
            maxBatchBytes = maxBatchBytes,
            sizeOf = { record ->
                val row = (rowBuffer ?: ByteArrayOutputStream().also { rowBuffer = it }).apply { reset() }
                writeRow(record, row, history, includeClientFacts)
                row.size().toLong()
            },
            onAdded = {
                val chunk = chunkBuffer ?: ByteArrayOutputStream().also { chunkBuffer = it }
                checkNotNull(rowBuffer).writeTo(chunk)
            },
            onSingle = { chunk ->
                val record = chunk[0]
                action(chunk) { writeRow(record, it, history, includeClientFacts) }
            },
        ) { chunk ->
            val buffer = checkNotNull(chunkBuffer)
            action(chunk) { buffer.writeTo(it) }
            buffer.reset()
        }
    }

    /** The exact UTF-8 byte length of [record]'s `JSONEachRow` line (including its trailing `\n`). */
    fun rowBytes(record: StateEventRecord, history: Boolean = true, includeClientFacts: Boolean = false): Long {
        val counter = CountingOutputStream()
        writeRow(record, counter, history, includeClientFacts)
        return counter.count
    }

    /** The `JSONEachRow` body of [records]: one row per line, the base table's, or `_state`'s without [history]. */
    fun bodyOf(
        records: List<StateEventRecord>,
        history: Boolean = true,
        includeClientFacts: Boolean = false,
    ): ByteArray = ByteArrayOutputStream().also { writeBody(records, it, history, includeClientFacts) }.toByteArray()

    private fun writeRow(
        generator: JsonGenerator,
        record: StateEventRecord,
        history: Boolean,
        includeClientFacts: Boolean,
    ) {
        generator.writeStartObject()
        generator.writeStringProperty("id", record.id)
        generator.writeStringProperty("tenant_id", record.ref.tenantId)
        generator.writeStringProperty("aggregate_id", record.ref.id)
        generator.writeNumberProperty("version", record.version)
        generator.writeStringProperty("command_id", record.commandId)
        generator.writeStringProperty("request_id", record.requestId)
        generator.writeStringProperty("command_type", record.commandType)
        generator.writeStringProperty("commit_time", COMMIT_TIME.format(Instant.ofEpochMilli(record.commitTime)))
        generator.writeStringProperty("owner_id", record.scope.ownerId.orEmpty())
        generator.writeStringProperty("space_id", record.scope.spaceId.orEmpty())
        generator.writeBooleanProperty("deleted", record.deleted)
        generator.writeStringProperty("access", record.access?.let(AccessValues::text).orEmpty())
        generator.writeStringProperty("correlation_id", record.causation?.correlationId.orEmpty())
        generator.writeStringProperty("causation_id", record.causation?.causationId.orEmpty())
        if (history) {
            generator.writeObjectPropertyStart("headers")
            record.headers.forEach { (key, value) ->
                if (includeClientFacts || key !in CLIENT_FACTS) {
                    generator.writeStringProperty(key, value)
                }
            }
            generator.writeEndObject()
        }
        generator.writeStringProperty("operator_id", record.operator?.id.orEmpty())
        generator.writeStringProperty("operator_tenant_id", record.operator?.tenantId.orEmpty())
        generator.writeBooleanProperty("operator_acted_elsewhere", record.operator?.actedElsewhere ?: false)
        if (history) {
            generator.writeArrayPropertyStart("events")
            record.events.forEachIndexed { at, event ->
                generator.writeStartObject()
                generator.writeStringProperty("name", event.name)
                generator.writeNumberProperty("revision", event.revision)
                generator.writeStringProperty("body", textOf(event))
                generator.writeNumberProperty("index", event.index ?: at)
                generator.writeEndObject()
            }
            generator.writeEndArray()
        }
        val state = record.state
        generator.writeStringProperty("state", state?.let(::textOf).orEmpty())
        generator.writeStringProperty("schema_fingerprint", state?.schemaFingerprint.orEmpty())
        writeStateNumbers(generator, state)
        generator.writeNumberProperty("access_as_of", record.accessVersion ?: 0)
        generator.writeNumberProperty("access_as_of_epoch", record.accessEpoch)
        generator.writeEndObject()
    }

    /**
     * Writes the exact text of each top-level number of [state] into `state_numbers`. When [state] carries its codec's
     * JSON text ([PublishedState.stateText]), scans only top-level fields with a streaming parser (skipping nested
     * objects and arrays) so wide states are never parsed into a full [JsonNode] tree.
     */
    private fun writeStateNumbers(generator: JsonGenerator, state: PublishedState?) {
        generator.writeObjectPropertyStart("state_numbers")
        if (state != null) {
            val text = state.stateText
            if (text != null) {
                topLevelNumbersOf(text).forEach { (name, number) ->
                    generator.writeStringProperty(name, number)
                }
            } else {
                state.state.properties().forEach { (name, value) ->
                    if (value.isNumber) {
                        generator.writeStringProperty(name, value.decimalValue().toPlainString())
                    }
                }
            }
        }
        generator.writeEndObject()
    }

    private fun topLevelNumbersOf(text: String): Map<String, String> {
        val numbers = LinkedHashMap<String, String>()
        WowJson.mapper.createParser(text).use { parser ->
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return emptyMap()
            }
            while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                val name = parser.currentName()
                when (parser.nextToken()) {
                    JsonToken.VALUE_NUMBER_INT, JsonToken.VALUE_NUMBER_FLOAT ->
                        numbers[name] = parser.decimalValue.toPlainString()
                    JsonToken.START_OBJECT, JsonToken.START_ARRAY -> {
                        numbers.remove(name)
                        parser.skipChildren()
                    }
                    else -> numbers.remove(name)
                }
            }
        }
        return numbers
    }

    private fun textOf(node: JsonNode): String = WowJson.mapper.writeValueAsString(node)

    /** [event]'s body as the codec's text it was made from, or its tree written. */
    private fun textOf(event: StateEventPayload): String = event.bodyText ?: textOf(event.body)

    /** [state]'s state as the codec's text it was made from, or its tree written. */
    fun textOf(state: PublishedState): String = state.stateText ?: textOf(state.state)

    /** Zero-allocation [OutputStream] that counts written bytes. */
    private class CountingOutputStream : OutputStream() {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            count += len
        }
    }
}
