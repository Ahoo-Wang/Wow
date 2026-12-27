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

import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventPayload
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.core.JacksonException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

class ClickHouseRowsTest {
    @Test
    fun `a record should map to one row of the base table`() {
        val row = ClickHouseRows.rowOf(SinkFixtures.recordOf())
        row.propertyNames().toList().assert()
            .containsExactlyElementsOf(ClickHouseSinkSchema.BASE_COLUMNS.map { it.name })
        row.get("id").asString().assert().isEqualTo("shop.order/tenant-1/order-1@1")
        row.get("tenant_id").asString().assert().isEqualTo("tenant-1")
        row.get("aggregate_id").asString().assert().isEqualTo("order-1")
        row.get("version").asInt().assert().isEqualTo(1)
        row.get("command_id").asString().assert().isEqualTo("command-1")
        row.get("request_id").asString().assert().isEqualTo("request-1")
        row.get("command_type").asString().assert().isEqualTo("shop.order.PlaceOrder")
        // 1_760_000_000_124 ms after the epoch, in UTC.
        row.get("commit_time").asString().assert().isEqualTo("2025-10-09 08:53:20.124")
        row.get("owner_id").asString().assert().isEqualTo("owner-1")
        row.get("space_id").asString().assert().isEmpty()
        row.get("deleted").asBoolean().assert().isFalse()
        row.get(
            "access"
        ).stringValue().assert().isEqualTo("""{"owner":"owner-1","space":null,"colors":["blue","red"]}""")
        row.get("correlation_id").asString().assert().isEqualTo("correlation-1")
        row.get("causation_id").asString().assert().isEqualTo("upstream@1")
        WowJson.mapper.writeValueAsString(row.get("headers")).assert().isEqualTo("""{"app":"web"}""")
        row.get("operator_id").asString().assert().isEqualTo("alice")
        row.get("operator_tenant_id").asString().assert().isEqualTo("tenant-0")
        row.get("operator_acted_elsewhere").asBoolean().assert().isTrue()
        row.get("schema_fingerprint").asString().assert().isEqualTo("fingerprint-1")
    }

    @Test
    fun `a record should map to one row of the current state without the history`() {
        val row = ClickHouseRows.rowOf(SinkFixtures.recordOf(), history = false)
        row.propertyNames().toList().assert()
            .containsExactlyElementsOf(ClickHouseSinkSchema.STATE_COLUMNS.map { it.name })
        row.get("state_numbers").assert().isEqualTo(ClickHouseRows.rowOf(SinkFixtures.recordOf()).get("state_numbers"))
    }

    @Test
    fun `numbers should keep their exact text in the events, the state and the state's numbers`() {
        val row = ClickHouseRows.rowOf(SinkFixtures.recordOf())
        WowJson.mapper.writeValueAsString(row.get("events")).assert().isEqualTo(
            """[{"name":"order_placed","revision":1,"body":"{\"total\":12.30,\"lines\":[{\"price\":0.10}]}","index":0},""" +
                """{"name":"order_noted","revision":2,"body":"{\"note\":\"fast\"}","index":1}]""",
        )
        row.get("state").asString().assert().isEqualTo(SinkFixtures.stateOf(1))
        WowJson.mapper.writeValueAsString(row.get("state_numbers")).assert().isEqualTo(
            """{"quantity":"1","total":"12.30","price":"1500","rate":"0.5","version":"1",""" +
                """"big":"123456789012345678901234567.123456789"}""",
        )
        ClickHouseRows.rowOf(SinkFixtures.recordOf(state = """{"tiny":1E-7,"huge":1E+3}"""))
            .get("state_numbers").let { WowJson.mapper.writeValueAsString(it) }
            .assert().isEqualTo("""{"tiny":"0.0000001","huge":"1000"}""")
    }

    @Test
    fun `events tuple should preserve explicit stored positions after earlier events are retired`() {
        val retiredGap = SinkFixtures.recordOf().copyWith(
            events = listOf(
                StateEventPayload.ofText("order_noted", 2, """{"note":"kept"}""", index = 2),
                StateEventPayload.ofText("order_audited", 1, """{"ok":true}""", index = 4),
            ),
        )
        val row = ClickHouseRows.rowOf(retiredGap)
        WowJson.mapper.writeValueAsString(row.get("events")).assert().isEqualTo(
            """[{"name":"order_noted","revision":2,"body":"{\"note\":\"kept\"}","index":2},""" +
                """{"name":"order_audited","revision":1,"body":"{\"ok\":true}","index":4}]""",
        )
    }

    @Test
    fun `a body and a state made from the codec's text should be written as that text, numbers read alike`() {
        // A double as the codec writes it: its exponent without a sign, which the tree would write with one.
        val text = """{"double":1.0E20,"total":12.30}"""
        val fromTrees = SinkFixtures.recordOf(state = text)
        val record = fromTrees.copyWith(
            events = listOf(StateEventPayload.ofText("order_placed", 1, text)),
            state = PublishedState.ofText(1, "fingerprint-1", text),
        )
        val row = ClickHouseRows.rowOf(record)
        row.get("events").single().get("body").asString().assert().isEqualTo(text)
        row.get("state").asString().assert().isEqualTo(text)
        val treeRow = ClickHouseRows.rowOf(fromTrees)
        treeRow.get("state").asString().assert().isEqualTo("""{"double":1.0E+20,"total":12.30}""")
        row.get("state_numbers").assert().isEqualTo(treeRow.get("state_numbers"))
    }

    @Test
    fun `a record without an operator should leave the operator columns empty`() {
        val row = ClickHouseRows.rowOf(SinkFixtures.recordOf(operator = null))
        row.get("operator_id").asString().assert().isEmpty()
        row.get("operator_tenant_id").asString().assert().isEmpty()
        row.get("operator_acted_elsewhere").asBoolean().assert().isFalse()
    }

    @Test
    fun `a record without its state should leave the state columns empty`() {
        val row = ClickHouseRows.rowOf(SinkFixtures.recordOf(state = null))
        row.get("state").asString().assert().isEmpty()
        row.get("schema_fingerprint").asString().assert().isEmpty()
        row.get("state_numbers").isEmpty.assert().isTrue()
    }

    @Test
    fun `the body should hold one row per line`() {
        val body = ClickHouseRows.bodyOf(listOf(SinkFixtures.recordOf(version = 1), SinkFixtures.recordOf(version = 2)))
            .toString(Charsets.UTF_8)
        val lines = body.removeSuffix("\n").split("\n")
        lines.size.assert().isEqualTo(2)
        WowJson.mapper.readTree(lines[1]).get("id").asString().assert().isEqualTo("shop.order/tenant-1/order-1@2")
    }

    @Test
    fun `streaming body should preserve utf8, escaping, exact byte length, and leave output open`() {
        val state = """{"note":"中文 \"quoted\" \\ slash\nline2\t🚀","nested":{"skip":99},"arr":[1,2],"amount":12.30}"""
        val record1 = SinkFixtures.recordOf(version = 1, state = null).copyWith(
            state = PublishedState.ofText(1, "fingerprint-1", state),
        )
        val record2 = SinkFixtures.recordOf(version = 2, state = state)
        var closed = false
        val buffer = object : ByteArrayOutputStream() {
            override fun close() {
                closed = true
                super.close()
            }
        }
        ClickHouseRows.writeBody(listOf(record1, record2), buffer)
        closed.assert().isFalse()
        val streamed = buffer.toByteArray()
        val expectedBytes = ClickHouseRows.rowBytes(record1) + ClickHouseRows.rowBytes(record2)
        streamed.size.toLong().assert().isEqualTo(expectedBytes)
        ClickHouseRows.rowBytes(record1, history = false).assert()
            .isEqualTo(ClickHouseRows.bodyOf(listOf(record1), history = false).size.toLong())

        val lines = streamed.toString(Charsets.UTF_8).removeSuffix("\n").split("\n")
        lines.size.assert().isEqualTo(2)
        // No stray leading space between root objects in NDJSON.
        lines.forEach { it.assert().startsWith("{").endsWith("}") }
        val row1 = WowJson.mapper.readTree(lines[0])
        val row2 = WowJson.mapper.readTree(lines[1])
        row1.get("state").asString().assert().isEqualTo(state)
        row1.get("state_numbers").assert().isEqualTo(row2.get("state_numbers"))
        WowJson.mapper.writeValueAsString(row1.get("state_numbers")).assert().isEqualTo("""{"amount":"12.30"}""")

        // Empty records write zero bytes and do not close the output stream.
        val empty = ByteArrayOutputStream()
        ClickHouseRows.writeBody(emptyList(), empty)
        empty.size().assert().isEqualTo(0)
    }

    @Test
    fun `state text with non-object json or duplicate keys should match tree semantics for state_numbers`() {
        val nonObject = SinkFixtures.recordOf(version = 1, state = null).copyWith(
            state = PublishedState.ofText(1, "fingerprint-1", "[1,2,3]"),
        )
        ClickHouseRows.rowOf(nonObject).get("state_numbers").isEmpty.assert().isTrue()

        val duplicate = SinkFixtures.recordOf(version = 1, state = null).copyWith(
            state = PublishedState.ofText(1, "fingerprint-1", """{"a":1,"b":2,"a":"text","b":3.50}"""),
        )
        WowJson.mapper.writeValueAsString(ClickHouseRows.rowOf(duplicate).get("state_numbers"))
            .assert().isEqualTo("""{"b":"3.50"}""")
    }

    @Test
    fun `streaming body should unwrap IOException from the target output stream`() {
        val failing = object : OutputStream() {
            override fun write(b: Int): Unit = throw IOException("broken pipe")
            override fun write(b: ByteArray, off: Int, len: Int): Unit = throw IOException("broken pipe")
        }
        val failure = assertThrows<IOException> {
            ClickHouseRows.writeBody(listOf(SinkFixtures.recordOf()), failing)
        }
        failure.message.assert().isEqualTo("broken pipe")
        assertThrows<IOException> {
            ClickHouseRows.writeRow(SinkFixtures.recordOf(), failing)
        }.message.assert().isEqualTo("broken pipe")
    }

    @Test
    fun `rows should strip remote_ip and user_agent headers by default while keeping app_id and custom facts`() {
        val record = SinkFixtures.recordOf(
            headers = linkedMapOf(
                RequestFacts.APP_ID to "console",
                RequestFacts.REMOTE_IP to "203.0.113.9",
                RequestFacts.USER_AGENT to "shop-app/1.0",
                "X-Trace" to "trace-1",
            ),
        )
        val row = ClickHouseRows.rowOf(record)
        WowJson.mapper.writeValueAsString(row.get("headers")).assert()
            .isEqualTo("""{"app_id":"console","X-Trace":"trace-1"}""")
        val body = ClickHouseRows.bodyOf(listOf(record))
        ClickHouseRows.rowBytes(record).assert().isEqualTo(body.size.toLong())
        body.toString(Charsets.UTF_8).assert()
            .doesNotContain("remote_ip", "203.0.113.9", "user_agent", "shop-app/1.0")

        val includedRow = ClickHouseRows.rowOf(record, includeClientFacts = true)
        WowJson.mapper.writeValueAsString(includedRow.get("headers")).assert()
            .isEqualTo(
                """{"app_id":"console","remote_ip":"203.0.113.9","user_agent":"shop-app/1.0","X-Trace":"trace-1"}""",
            )
        val includedBody = ClickHouseRows.bodyOf(listOf(record), includeClientFacts = true)
        ClickHouseRows.rowBytes(record, includeClientFacts = true).assert().isEqualTo(includedBody.size.toLong())
        includedBody.size.assert().isGreaterThan(body.size)

        // Without history (_state), headers are never written even when includeClientFacts is true.
        val stateRow = ClickHouseRows.rowOf(record, history = false, includeClientFacts = true)
        stateRow.has("headers").assert().isFalse()
    }

    @Test
    fun `forEachBatch handles empty input, batchSize 1, single-record streaming, and non-IO Jackson failures`() =
        runTest {
            val r1 = SinkFixtures.recordOf(version = 1)
            val r2 = SinkFixtures.recordOf(version = 2)
            val r3 = SinkFixtures.recordOf(version = 3)

            // Empty records invoke action zero times.
            var emptyCalls = 0
            ClickHouseRows.forEachBatch(emptyList(), batchSize = 4, maxBatchBytes = 1024) { _, _ ->
                emptyCalls++
            }
            emptyCalls.assert().isEqualTo(0)

            // Single-record batch streams directly using default history/includeClientFacts arguments.
            val singleBodies = mutableListOf<ByteArray>()
            ClickHouseRows.forEachBatch(listOf(r1), batchSize = 4, maxBatchBytes = 1024 * 1024) { chunk, write ->
                chunk.assert().containsExactly(r1)
                singleBodies += ByteArrayOutputStream().also(write).toByteArray()
            }
            singleBodies.single().assert().isEqualTo(ClickHouseRows.bodyOf(listOf(r1)))

            // Multi-record input with batchSize = 1 streams each record individually.
            val records = listOf(r1, r2, r3)
            val oneByOne = mutableListOf<Pair<List<Int>, ByteArray>>()
            ClickHouseRows.forEachBatch(
                records = records,
                batchSize = 1,
                maxBatchBytes = 1024 * 1024,
            ) { chunk, write ->
                oneByOne += chunk.map { it.version } to ByteArrayOutputStream().also(write).toByteArray()
            }
            oneByOne.map { it.first }.assert().containsExactly(listOf(1), listOf(2), listOf(3))
            oneByOne.forEachIndexed { idx, (_, bytes) ->
                bytes.assert().isEqualTo(ClickHouseRows.bodyOf(listOf(records[idx])))
            }

            // Multi-record input splitting by batchSize with default flags matches bodyOf byte-for-byte.
            val byCount = mutableListOf<Pair<List<Int>, ByteArray>>()
            ClickHouseRows.forEachBatch(
                records = records,
                batchSize = 2,
                maxBatchBytes = 1024 * 1024,
            ) { chunk, write ->
                byCount += chunk.map { it.version } to ByteArrayOutputStream().also(write).toByteArray()
            }
            byCount.map { it.first }.assert().containsExactly(listOf(1, 2), listOf(3))
            byCount[0].second.assert().isEqualTo(ClickHouseRows.bodyOf(listOf(r1, r2)))
            byCount[1].second.assert().isEqualTo(ClickHouseRows.bodyOf(listOf(r3)))

            // Non-IOException JacksonException is rethrown directly by writeRow.
            val malformed = SinkFixtures.recordOf(version = 1, state = null).copyWith(
                state = PublishedState.ofText(1, "fingerprint-1", "{not-json"),
            )
            assertThrows<JacksonException> {
                ClickHouseRows.writeRow(malformed, ByteArrayOutputStream())
            }
        }
}
