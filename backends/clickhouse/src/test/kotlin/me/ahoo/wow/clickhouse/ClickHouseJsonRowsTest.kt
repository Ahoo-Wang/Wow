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
import com.clickhouse.client.api.query.QueryResponse
import com.clickhouse.client.api.query.QuerySettings
import com.clickhouse.data.ClickHouseFormat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.clickhouse.query.ClickHouseExecutor
import me.ahoo.wow.spi.StorageBusyException
import me.ahoo.wow.spi.StorageTimeoutException
import me.ahoo.wow.spi.StorageUnavailableException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger

/**
 * Byte-exact fixture tests for [ClickHouseJsonRows]: ClickHouse 24.11/25.3 `__exception__` frames, mid-row truncation,
 * 25.11+ tagged frames, `{"exception": "..."}` fallback rows, normal `exception` columns, trailing chunk-abort
 * `IOException` handling, premature EOF/reset, error size bounding, array streams, and lazy evaluation.
 */
class ClickHouseJsonRowsTest {
    private fun streamOf(text: String): InputStream = ByteArrayInputStream(text.toByteArray(Charsets.UTF_8))

    private fun failingStream(prefix: String, failure: IOException): InputStream {
        val bytes = prefix.toByteArray(Charsets.UTF_8)
        var offset = 0
        return object : InputStream() {
            override fun read(): Int {
                if (offset < bytes.size) return bytes[offset++].toInt() and 0xFF
                throw failure
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (offset < bytes.size) {
                    val count = minOf(len, bytes.size - offset)
                    System.arraycopy(bytes, offset, b, off, count)
                    offset += count
                    return count
                }
                throw failure
            }
        }
    }

    @Test
    fun `25_3 exception frame between rows preserves error code and yields earlier rows`() {
        val body = "{\"id\":\"a\"}\n" +
            "__exception__\r\n" +
            "Code: 159. DB::Exception: Timeout exceeded: elapsed 1.005 seconds, maximum: 1. " +
            "(TIMEOUT_EXCEEDED) (version 25.3.14.14 (official build))\r\n" +
            "__exception__\r\n"
        val seen = mutableListOf<String>()
        val error = assertThrows<ClickHouseStreamException> {
            ClickHouseJsonRows.objects(streamOf(body)).forEach { seen += it.get("id").stringValue() }
        }
        seen.assert().containsExactly("a")
        error.code.assert().isEqualTo(159)
        error.message.assert().startsWith("Code: 159.")
        ClickHouseExecutor.translate(error, Duration.ofSeconds(1)).assert()
            .isInstanceOf(StorageTimeoutException::class.java)
    }

    @Test
    fun `mid-row truncation before exception frame keeps server code and quotes no row data`() {
        val body = "{\"id\":\"secret-row\",\"na__exception__\r\n" +
            "Code: 241. DB::Exception: Memory limit (total) exceeded: would use 16.00 GiB. " +
            "(MEMORY_LIMIT_EXCEEDED) (version 25.3.14.14 (official build))\r\n"
        val error = assertThrows<ClickHouseStreamException> {
            ClickHouseJsonRows.objects(streamOf(body)).toList()
        }
        error.code.assert().isEqualTo(241)
        error.message.assert().startsWith("Code: 241.").doesNotContain("secret-row")
        ClickHouseFailures.translate(error).assert()
            .isInstanceOf(StorageUnavailableException::class.java)
            .isNotInstanceOf(StorageBusyException::class.java)
    }

    @Test
    fun `25_11 tagged exception frame preserves error code and maps busy code to StorageBusyException`() {
        val body = "{\"id\":\"a\"}\n" +
            "\r\n__exception__\r\n" +
            "1234abcd5678ef90\r\n" +
            "Code: 202. DB::Exception: Too many simultaneous queries. (TOO_MANY_SIMULTANEOUS_QUERIES)\n" +
            "89 1234abcd5678ef90\r\n" +
            "__exception__\r\n"
        val error = assertThrows<ClickHouseStreamException> {
            ClickHouseJsonRows.objects(streamOf(body)).toList()
        }
        error.code.assert().isEqualTo(202)
        error.message.assert().startsWith("Code: 202.")
        ClickHouseFailures.translate(error).assert().isInstanceOf(StorageBusyException::class.java)
    }

    @Test
    fun `pre-25_11 JSON exception row is refused with its code while a normal exception column passes`() {
        val exceptionRow = "{\"id\":\"a\"}\n" +
            "{\"exception\": \"Code: 159. DB::Exception: Timeout exceeded. (TIMEOUT_EXCEEDED)\"}\n"
        val error = assertThrows<ClickHouseStreamException> {
            ClickHouseJsonRows.objects(streamOf(exceptionRow)).toList()
        }
        error.code.assert().isEqualTo(159)
        error.message.assert().startsWith("Code: 159.").doesNotContain("{\"exception\":")
        ClickHouseExecutor.translate(error, Duration.ofSeconds(2)).assert()
            .isInstanceOf(StorageTimeoutException::class.java)

        val truncatedExceptionRow = "{\"exception\": \"Code: 160. DB::Exception: Estimated query execution time"
        val truncatedError = assertThrows<ClickHouseStreamException> {
            ClickHouseJsonRows.objects(streamOf(truncatedExceptionRow)).toList()
        }
        truncatedError.code.assert().isEqualTo(160)
        ClickHouseExecutor.translate(truncatedError, Duration.ofSeconds(2)).assert()
            .isInstanceOf(StorageTimeoutException::class.java)

        val uncodedExceptionRow = "{\"exception\": \"secret-payload-without-code\"}\n"
        val uncodedError = assertThrows<ClickHouseStreamException> {
            ClickHouseJsonRows.objects(streamOf(uncodedExceptionRow)).toList()
        }
        uncodedError.code.assert().isNull()
        uncodedError.message.assert().doesNotContain("secret-payload-without-code")

        val normalRows = "{\"exception\":\"Code: 159. user text\"}\n" +
            "{\"note\":\"line1\\n__exception__\\nCode: 160. DB::Exception: fake\"}\n"
        val parsed = ClickHouseJsonRows.objects(streamOf(normalRows)).toList()
        parsed.map { it.toString() }.assert().hasSize(2)
        parsed[0].get("exception").stringValue().assert().isEqualTo("Code: 159. user text")
        parsed[1].get("note").stringValue().assert().contains("\n__exception__\nCode: 160.")
    }

    @Test
    fun `trailing tokens or inline exception marker fail without quoting row data`() {
        listOf(
            "{\"id\":\"secret\"}__exception__\n",
            "{\"id\":\"secret\"}{\"id\":\"other\"}\n",
            "{\"id\":\"secret\"",
            "<html>502 Bad Gateway: secret</html>\n",
            "[1, 2, 3]\n",
            "}\n",
        ).forEach { bad ->
            val error = assertThrows<ClickHouseStreamException>(bad) {
                ClickHouseJsonRows.objects(streamOf(bad)).toList()
            }
            error.code.assert().describedAs(bad).isNull()
            error.cause.assert().describedAs(bad).isNull()
            error.message.assert().describedAs(bad)
                .isEqualTo("ClickHouse answered a line that is not a JSON row.")
                .doesNotContain("secret", "<html>", "[1, 2, 3]")
            ClickHouseFailures.isUnavailable(error).assert().describedAs(bad).isFalse()
        }

        val inlineWithCode = "{\"id\":\"secret\"}__exception__\r\nCode: 395. DB::Exception: boom\r\n"
        val coded = assertThrows<ClickHouseStreamException> {
            ClickHouseJsonRows.objects(streamOf(inlineWithCode)).toList()
        }
        coded.code.assert().isEqualTo(395)
        coded.message.assert().startsWith("Code: 395.").doesNotContain("secret")
    }

    @Test
    fun `frame followed by chunk-abort IOException keeps server code and attaches IOException as suppressed`() {
        val abort = IOException("Premature end of chunk coded message body: closing chunk expected")
        val body = failingStream(
            "{\"id\":\"a\"}\n__exception__\r\nCode: 159. DB::Exception: Timeout exceeded. (TIMEOUT_EXCEEDED)\r\n",
            abort,
        )
        val error = assertThrows<ClickHouseStreamException> {
            ClickHouseJsonRows.objects(body).toList()
        }
        error.code.assert().isEqualTo(159)
        error.cause.assert().isNull()
        error.suppressed.toList().assert().containsExactly(abort)
        ClickHouseFailures.isUnavailable(error).assert().isFalse()
        ClickHouseExecutor.translate(error, Duration.ofSeconds(1)).assert()
            .isInstanceOf(StorageTimeoutException::class.java)
    }

    @Test
    fun `partial buffer populated before IOException in same read call still recovers the server error code`() {
        val abort = IOException("Premature end of chunk coded message body: closing chunk expected")
        val payload = (
            "{\"id\":\"a\"}\n__exception__\r\n" +
                "Code: 160. DB::Exception: Estimated query execution time is too big. (TOO_SLOW)\r\n"
            ).toByteArray(Charsets.UTF_8)
        // Simulates client-v2 CompressedBlockInputStream.read(b, off, len), which copies the final LZ4 block into b
        // and then calls refill(), throwing IOException before returning the bytes already copied into b.
        val compressedLike = object : InputStream() {
            private var served = false

            override fun read(): Int = throw abort

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!served) {
                    served = true
                    val count = minOf(len, payload.size)
                    System.arraycopy(payload, 0, b, off, count)
                }
                throw abort
            }
        }
        val seen = mutableListOf<String>()
        val error = assertThrows<ClickHouseStreamException> {
            ClickHouseJsonRows.objects(compressedLike).forEach { seen += it.get("id").stringValue() }
        }
        seen.assert().containsExactly("a")
        error.code.assert().isEqualTo(160)
        error.cause.assert().isNull()
        error.suppressed.toList().assert().containsExactly(abort)
        ClickHouseExecutor.translate(error, Duration.ofSeconds(1)).assert()
            .isInstanceOf(StorageTimeoutException::class.java)
    }

    @Test
    fun `premature EOF or connection reset without server code classifies as StorageUnavailableException`() {
        val reset = SocketException("Connection reset")
        val partialThenReset = failingStream("{\"id\":\"secret-partial\"\n{\"id\":\"secret-next", reset)
        val error = assertThrows<ClickHouseStreamException> {
            ClickHouseJsonRows.objects(partialThenReset).toList()
        }
        error.code.assert().isNull()
        error.cause.assert().isSameAs(reset)
        error.message.assert().doesNotContain("secret-partial", "secret-next")
        ClickHouseFailures.translate(error).assert().isInstanceOf(StorageUnavailableException::class.java)

        val immediateReset = failingStream("{\"id\":\"ok\"}\n", reset)
        val rawIo = assertThrows<SocketException> {
            ClickHouseJsonRows.objects(immediateReset).toList()
        }
        ClickHouseFailures.translate(rawIo).assert().isInstanceOf(StorageUnavailableException::class.java)
    }

    @Test
    fun `huge truncated row and huge error tail remain bounded while still extracting the code`() {
        val hugeLine = "{\"id\":\"${"x".repeat(40_000)}__exception__\r\n" +
            "Code: 241. DB::Exception: Memory limit (for query) exceeded: ${"y".repeat(40_000)}\r\n"
        val error = assertThrows<ClickHouseStreamException> {
            ClickHouseJsonRows.objects(streamOf(hugeLine)).toList()
        }
        error.code.assert().isEqualTo(241)
        error.message.assert().startsWith("Code: 241.").doesNotContain("xxxx")
        checkNotNull(error.message).length.assert().isLessThanOrEqualTo(33_000)
    }

    @Test
    fun `objects sequence is lazy and holds one line at a time on an endless stream`() {
        val linesServed = AtomicInteger(0)
        val endless = object : InputStream() {
            private var current = ByteArray(0)
            private var index = 0

            override fun read(): Int {
                if (index >= current.size) {
                    val n = linesServed.incrementAndGet()
                    current = "{\"n\":$n}\n".toByteArray(Charsets.UTF_8)
                    index = 0
                }
                return current[index++].toInt() and 0xFF
            }
        }
        val firstThree = ClickHouseJsonRows.objects(endless).take(3).map { it.get("n").intValue() }.toList()
        firstThree.assert().containsExactly(1, 2, 3)
        // BufferedReader prefetches one 8 KiB buffer at most, never consuming unbounded lines.
        linesServed.get().assert().isLessThan(2_000)
    }

    @Test
    fun `arrays parses JSONCompactEachRow headers and refuses exception frames and compact fallback error rows`() {
        val header = "[\"id\",\"amount\"]\n[\"String\",\"Decimal(18, 2)\"]\n"
        val rows = ClickHouseJsonRows.arrays(streamOf(header)).toList()
        rows.size.assert().isEqualTo(2)
        rows[0].values().map { it.stringValue() }.assert().containsExactly("id", "amount")
        rows[1].values().map { it.stringValue() }.assert().containsExactly("String", "Decimal(18, 2)")

        // Multi-column header whose first name starts with "Code: " or 1-column non-code header stays accepted.
        val trickyHeader = "[\"Code: 1. label\",\"amount\"]\n[\"String\",\"Int64\"]\n"
        ClickHouseJsonRows.arrays(streamOf(trickyHeader)).toList().size.assert().isEqualTo(2)
        val singleColHeader = "[\"Code: label\"]\n[\"String\"]\n"
        ClickHouseJsonRows.arrays(streamOf(singleColHeader)).toList().size.assert().isEqualTo(2)

        val frameError = assertThrows<ClickHouseStreamException> {
            ClickHouseJsonRows.arrays(
                streamOf("__exception__\r\nCode: 47. DB::Exception: Missing columns\r\n"),
            ).toList()
        }
        frameError.code.assert().isEqualTo(47)

        // ClickHouse JSONCompactEachRow* writes in-band exceptions as a 1-element string array ["Code: ..."].
        val compactFallback = assertThrows<ClickHouseStreamException> {
            ClickHouseJsonRows.arrays(
                streamOf("[\"Code: 159. DB::Exception: Timeout exceeded. (TIMEOUT_EXCEEDED)\"]\n"),
            ).toList()
        }
        compactFallback.code.assert().isEqualTo(159)
        compactFallback.message.assert().startsWith("Code: 159.")

        val truncatedCompact = assertThrows<ClickHouseStreamException> {
            ClickHouseJsonRows.arrays(
                streamOf("[\"Code: 60. DB::Exception: Unknown table"),
            ).toList()
        }
        truncatedCompact.code.assert().isEqualTo(60)
    }

    @Test
    fun `list and header send http_write_exception_in_output_format=0 with caller settings and close responses`(): Unit =
        runBlocking {
            val captured = mutableListOf<QuerySettings>()
            val listResponse = mockk<QueryResponse>(relaxed = true) {
                every { inputStream } returns streamOf("{\"id\":\"1\"}\n")
            }
            val headerResponse = mockk<QueryResponse>(relaxed = true) {
                every { inputStream } returns streamOf("[\"id\"]\n[\"String\"]\n")
            }
            val client = mockk<Client> {
                every { query(any<String>(), any<Map<String, Any>>(), capture(captured)) } answers {
                    val format = thirdArg<QuerySettings>().format
                    CompletableFuture.completedFuture(
                        if (format == ClickHouseFormat.JSONCompactEachRowWithNamesAndTypes) {
                            headerResponse
                        } else {
                            listResponse
                        },
                    )
                }
            }
            val objects = ClickHouseJsonRows.list(
                client = client,
                sql = "SELECT '1' AS id",
                settings = mapOf("final" to "0"),
                dispatcher = Dispatchers.Unconfined,
            )
            objects.single().get("id").stringValue().assert().isEqualTo("1")

            val arrays = ClickHouseJsonRows.header(
                client = client,
                sql = "SELECT * FROM (SELECT '1' AS id) LIMIT 0",
                settings = mapOf("final" to "0"),
                dispatcher = Dispatchers.Unconfined,
            )
            arrays.size.assert().isEqualTo(2)

            captured.size.assert().isEqualTo(2)
            captured[0].format.assert().isEqualTo(ClickHouseFormat.JSONEachRow)
            captured[1].format.assert().isEqualTo(ClickHouseFormat.JSONCompactEachRowWithNamesAndTypes)
            captured.forEach { qs ->
                qs.allSettings.mapKeys { it.key.substringAfterLast("clickhouse_setting_") }.assert()
                    .containsEntry("http_write_exception_in_output_format", "0")
                    .containsEntry("final", "0")
            }
            verify(exactly = 1) { listResponse.close() }
            verify(exactly = 1) { headerResponse.close() }
        }
}
