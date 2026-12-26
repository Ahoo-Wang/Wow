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

package me.ahoo.wow.clickhouse

import com.clickhouse.client.api.Client
import com.clickhouse.data.ClickHouseFormat
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.VirtualThreads
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.util.Arrays

/**
 * Unified JSON row streaming and mid-stream exception framing for ClickHouse HTTP `JSONEachRow` and
 * `JSONCompactEachRowWithNamesAndTypes` responses.
 *
 * ClickHouse sends HTTP 200 as soon as the first rows flush; any later failure appends either an `__exception__`
 * frame (24.11+ plain, 25.11+ tagged with length trailer, possibly truncating a row mid-line) or, if a proxy strips
 * `http_write_exception_in_output_format=0`, a `{"exception": "..."}` row (for `JSONEachRow`) or a 1-element
 * `["Code: ..."]` array (for `JSONCompactEachRow*`), and then intentionally aborts the chunked transfer. Every JSON
 * read passes [SETTINGS] and decodes through [objects] / [arrays] so the server's error code survives chunk
 * truncation, row data is never quoted in an uncoded failure, and a bare connection reset or an I/O failure while
 * reading classifies as unavailable.
 */
@InternalWowApi
object ClickHouseJsonRows {
    /** What every JSON read sends; no other read does. */
    val SETTINGS: Map<String, String> = mapOf("http_write_exception_in_output_format" to "0")

    private const val EXCEPTION_ROW_PREFIX = "{\"exception\": \""
    private const val COMPACT_EXCEPTION_PREFIX = "[\"Code: "
    private const val MAX_ERROR_CHARS = 32_768
    private const val ERROR_BUFFER_SIZE = 4_096
    private const val NON_JSON_LINE_MESSAGE = "ClickHouse answered a line that is not a JSON row."
    private const val INTERRUPTED_STREAM_MESSAGE =
        "ClickHouse response stream was interrupted without a server error code."

    private val CODE_PATTERN = Regex("^Code: (\\d+)\\.", RegexOption.MULTILINE)
    private val ROW_READER: ObjectReader =
        WowJson.mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    /** Lazy `JSONEachRow` sequence holding one line at a time; [body] stays the caller's to close. */
    fun objects(body: InputStream): Sequence<ObjectNode> = readRows(body, '{', '}', ObjectNode::class.java)

    /** Lazy `JSONCompactEachRow*` sequence holding one line at a time; [body] stays the caller's to close. */
    fun arrays(body: InputStream): Sequence<ArrayNode> = readRows(body, '[', ']', ArrayNode::class.java)

    /** Materialized `JSONEachRow` read for bounded results (metadata, catalog rows). */
    suspend fun list(
        client: Client,
        sql: String,
        parameters: Map<String, Any> = emptyMap(),
        settings: Map<String, String>,
        dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    ): List<ObjectNode> {
        val rows = ArrayList<ObjectNode>()
        each(client, sql, parameters, settings, dispatcher) { rows.add(it) }
        return rows
    }

    /**
     * Hands [take] the rows of a `JSONEachRow` read one at a time as they arrive, until it answers false; returns
     * whether it took them all. The response is closed when this returns or throws, however much of it was read, which
     * gives its connection back; note that closing a half-read HTTP response still reads and discards the rest of that
     * response body so the pooled connection can be reused, so callers that stop early should bound each query's size.
     */
    internal suspend fun each(
        client: Client,
        sql: String,
        parameters: Map<String, Any>,
        settings: Map<String, String>,
        dispatcher: CoroutineDispatcher,
        take: (ObjectNode) -> Boolean,
    ): Boolean = dispatcher.clickhouse {
        val querySettings = ClickHouseMetadata.querySettings(ClickHouseFormat.JSONEachRow, settings + SETTINGS)
        client.query(sql, parameters, querySettings).awaitResponse().use { response ->
            objects(response.inputStream).all { row ->
                ensureActive()
                take(row)
            }
        }
    }

    /** Materialized `JSONCompactEachRowWithNamesAndTypes` header read (bounded to the query's header rows). */
    suspend fun header(
        client: Client,
        sql: String,
        settings: Map<String, String>,
        dispatcher: CoroutineDispatcher = VirtualThreads.dispatcher,
    ): List<ArrayNode> = dispatcher.clickhouse {
        val querySettings = ClickHouseMetadata.querySettings(
            ClickHouseFormat.JSONCompactEachRowWithNamesAndTypes,
            settings + SETTINGS,
        )
        client.query(sql, emptyMap(), querySettings).awaitResponse().use { response ->
            arrays(response.inputStream).toList()
        }
    }

    private fun <T : JsonNode> readRows(
        body: InputStream,
        open: Char,
        close: Char,
        nodeType: Class<T>,
    ): Sequence<T> = sequence {
        val reader = PartialReadRecoveringInputStream(body).bufferedReader(Charsets.UTF_8)
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) continue
            val parsed = parseRow(line, open, close, nodeType)
            if (parsed != null) {
                yield(parsed)
            } else {
                throw streamException(line, reader)
            }
        }
    }

    private fun <T : JsonNode> parseRow(line: String, open: Char, close: Char, nodeType: Class<T>): T? {
        if (line.length < 2 || line[0] != open || line[line.lastIndex] != close) return null
        if (open == '{' && line.startsWith(EXCEPTION_ROW_PREFIX)) return null
        val tree = try {
            ROW_READER.readTree(line)
        } catch (_: JacksonException) {
            return null
        }
        if (tree is ArrayNode && isCompactExceptionRow(tree)) return null
        return if (nodeType.isInstance(tree)) nodeType.cast(tree) else null
    }

    private fun isCompactExceptionRow(row: ArrayNode): Boolean =
        row.size() == 1 && row[0].isString && CODE_PATTERN.find(row[0].stringValue())?.range?.first == 0

    private fun streamException(line: String, reader: BufferedReader): ClickHouseStreamException {
        val tail = StringBuilder()
        var ioFailure: IOException? = null
        val buffer = CharArray(ERROR_BUFFER_SIZE)
        try {
            while (tail.length < MAX_ERROR_CHARS) {
                val remaining = MAX_ERROR_CHARS - tail.length
                val read = reader.read(buffer, 0, minOf(buffer.size, remaining))
                if (read < 0) break
                tail.append(buffer, 0, read)
            }
        } catch (failure: IOException) {
            ioFailure = failure
        }

        val firstText = when {
            line.startsWith(EXCEPTION_ROW_PREFIX) ->
                exceptionRowMessage(line) ?: line.removePrefix(EXCEPTION_ROW_PREFIX).take(MAX_ERROR_CHARS)
            line.startsWith(COMPACT_EXCEPTION_PREFIX) ->
                compactExceptionRowMessage(line) ?: line.removePrefix("[\"").take(MAX_ERROR_CHARS)
            else -> line.take(MAX_ERROR_CHARS)
        }
        val combined = if (tail.isEmpty()) firstText else "$firstText\n$tail"
        val match = CODE_PATTERN.find(combined)
        if (match != null) {
            val message = combined.substring(match.range.first).trimEnd()
            return ClickHouseStreamException(message).apply {
                ioFailure?.let(::addSuppressed)
            }
        }
        val fallback = if (ioFailure != null) INTERRUPTED_STREAM_MESSAGE else NON_JSON_LINE_MESSAGE
        return ClickHouseStreamException(fallback, ioFailure)
    }

    private fun exceptionRowMessage(line: String): String? = try {
        val node = ROW_READER.readTree(line)
        node.get("exception").stringValue()
    } catch (_: JacksonException) {
        null
    }

    private fun compactExceptionRowMessage(line: String): String? = try {
        val node = ROW_READER.readTree(line)
        (node as? ArrayNode)?.takeIf(::isCompactExceptionRow)?.get(0)?.stringValue()
    } catch (_: JacksonException) {
        null
    }

    /**
     * Recovers decompressed bytes already copied into the caller's buffer before an underlying [IOException].
     *
     * `client-v2`'s `CompressedBlockInputStream.read(b, off, len)` loops calling `refill()` until `len` bytes are
     * filled: when ClickHouse flushes a short final LZ4 block containing an `__exception__` frame and then aborts the
     * chunked transfer, `read` copies the frame into `b`, calls `refill()` for more bytes, and throws
     * `ConnectionClosedException`—discarding the frame already sitting in `b`. Zero-filling the slice before delegating
     * lets us surface those UTF-8 bytes first (neither JSONEachRow nor ClickHouse error frames contain NUL bytes) and
     * rethrow the [IOException] on the next read, where [streamException] attaches it as suppressed (when a code was
     * found) or as cause (when none was).
     */
    private class PartialReadRecoveringInputStream(private val delegate: InputStream) : InputStream() {
        private var deferredFailure: IOException? = null

        override fun read(): Int {
            val single = ByteArray(1)
            return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and BYTE_MASK
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            deferredFailure?.let { failure ->
                deferredFailure = null
                throw failure
            }
            Arrays.fill(b, off, off + len, 0)
            return try {
                delegate.read(b, off, len)
            } catch (failure: IOException) {
                val recovered = recoveredLength(b, off, len)
                if (recovered > 0) {
                    deferredFailure = failure
                    recovered
                } else {
                    throw failure
                }
            }
        }

        private fun recoveredLength(b: ByteArray, off: Int, len: Int): Int {
            var end = off + len - 1
            while (end >= off && b[end] == 0.toByte()) {
                end--
            }
            return end - off + 1
        }
    }

    private const val BYTE_MASK = 0xFF
}

/**
 * A statement that failed on the server after its HTTP 200 headers were sent.
 * [message] starts at the server's `Code: N.` when one was present; without one it is a fixed sentence that quotes
 * no row data.
 */
internal class ClickHouseStreamException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause) {
    /** The ClickHouse error code [message] starts with (`Code: 159. DB::Exception: ...`), when it does. */
    val code: Int? = CODE.find(message)?.groupValues?.get(1)?.toIntOrNull()

    private companion object {
        val CODE = Regex("^Code: (\\d+)\\.")
    }
}
