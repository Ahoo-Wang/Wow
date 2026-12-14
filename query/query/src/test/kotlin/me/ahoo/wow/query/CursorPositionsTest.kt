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

package me.ahoo.wow.query

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.CursorQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.QueryErrorCodes
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.CursorTokens
import me.ahoo.wow.query.backend.PageWindow
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.backend.aggregate
import me.ahoo.wow.query.dataset.DefaultDatasetQueryGateway
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryErrors
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.resolve.MAX_OPERAND_INTEGER_DIGITS
import me.ahoo.wow.query.resolve.MAX_OPERAND_SCALE
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Base64

/** The cursor token shell the core owns and the JSON position codec (9.x covered them in `BackendQueriesTest`). */
class CursorPositionsTest {
    private val aggregate = AggregateType("context", "aggregate")
    private val schema = gatewaySchema()
    private val sort = listOf(Sort(QueryField("aggregateId"), Sort.Direction.ASC))
    private val codec = CursorPositionCodec.JSON

    @Test
    fun `a position is a value of its native values`() {
        val values = mutableListOf<Any?>("a", 1L)
        val position = CursorPosition(values)
        values += "changed"
        position.values.assert().containsExactly("a", 1L)
        position.assert().isEqualTo(CursorPosition(listOf("a", 1L)))
        position.hashCode().assert().isEqualTo(CursorPosition(listOf("a", 1L)).hashCode())
        position.assert().isNotEqualTo(CursorPosition(listOf("a")))
        position.equals("a").assert().isFalse()
        position.toString().assert().isEqualTo("CursorPosition(size=2)")
        val sensitive = CursorPosition(listOf("alice@example.com", 98765L))
        sensitive.toString().assert().isEqualTo("CursorPosition(size=2)").doesNotContain("alice@example.com", "98765")
        PageWindow.Keyset(sensitive, 10).toString().assert()
            .isEqualTo("Keyset(after=CursorPosition(size=2), limit=10)")
            .doesNotContain("alice@example.com", "98765")
        PageWindow.Keyset(null, 10).toString().assert().isEqualTo("Keyset(after=null, limit=10)")
        assertThrows<UnsupportedOperationException> { (position.values as MutableList<Any?>).add("x") }
    }

    @Test
    fun `the JSON codec round-trips every JSON scalar`() {
        val position = CursorPosition(listOf(null, true, "text", 7L, 2.5))
        codec.decode(codec.encode(position), 5).assert().isEqualTo(position)
        // An Int is written as a JSON integer and read back as a long.
        codec.decode(codec.encode(CursorPosition(listOf(7))), 1).assert().isEqualTo(CursorPosition(listOf(7L)))
    }

    @Test
    fun `the JSON codec refuses what it did not produce`() {
        listOf(CursorPosition(listOf(Any())), CursorPosition(listOf(Double.NaN)), CursorPosition(listOf(1.5f)))
            .forEach { position -> assertThrows<IllegalArgumentException> { codec.encode(position) } }
        assertThrows<IllegalArgumentException> { codec.decode(codec.encode(CursorPosition(listOf("a"))), 2) }
        assertThrows<IllegalArgumentException> { codec.decode("""{"a":1}""".toByteArray(), 1) }
        assertThrows<IllegalArgumentException> { codec.decode("""[{"a":1}]""".toByteArray(), 1) }
        assertThrows<IllegalArgumentException> { codec.decode("[18446744073709551616]".toByteArray(), 1) }
    }

    @Test
    fun `the exact codec round-trips every number as it is`() {
        val codec = CursorPositionCodec.EXACT
        val big = BigInteger.TWO.pow(70)
        val position =
            CursorPosition(
                listOf(null, "a", true, BigDecimal("12.340"), 5, 6L, big, BigDecimal("1.00000000000000000001"))
            )
        codec.decode(codec.encode(position), 8).values.assert().containsExactly(
            null,
            "a",
            true,
            BigDecimal("12.340"),
            BigDecimal.valueOf(5),
            BigDecimal.valueOf(6),
            BigDecimal(big),
            BigDecimal("1.00000000000000000001"),
        )
        assertThrownBy<IllegalArgumentException> { codec.encode(CursorPosition(listOf(listOf(1)))) }
        assertThrownBy<IllegalArgumentException> { codec.encode(CursorPosition(listOf(1.5))) }
        assertThrownBy<IllegalArgumentException> { codec.decode("[1]".toByteArray(), 2) }
        assertThrownBy<IllegalArgumentException> { codec.decode("[{}]".toByteArray(), 1) }
        assertThrownBy<IllegalArgumentException> { codec.decode("{}".toByteArray(), 1) }
    }

    @Test
    fun `the exact codec refuses cursor numbers whose digits exceed stored limits`() {
        val codec = CursorPositionCodec.EXACT
        // Values at the bounds round-trip cleanly.
        val atScale = BigDecimal.ONE.movePointLeft(MAX_OPERAND_SCALE)
        val atInt = BigDecimal.valueOf(1L, -(MAX_OPERAND_INTEGER_DIGITS - 1))
        codec.decode(codec.encode(CursorPosition(listOf(atScale, atInt))), 2).values.assert()
            .containsExactly(atScale, atInt)
        // Plain literals wider than Jackson's default 1,000-digit request cap round-trip up to stored limits (#9235).
        for (digits in listOf(999, 1000, 1001, 2000)) {
            val wide = BigDecimal("1" + "0".repeat(digits - 1))
            codec.decode(codec.encode(CursorPosition(listOf(wide))), 1).values.assert().containsExactly(wide)
        }
        val widestPlain = BigDecimal("-" + "9".repeat(MAX_OPERAND_INTEGER_DIGITS) + "." + "9".repeat(MAX_OPERAND_SCALE))
        codec.decode(codec.encode(CursorPosition(listOf(widestPlain))), 1).values.assert().containsExactly(widestPlain)
        // Encoding a number past stored limits is refused before issuing a token that decode would reject.
        assertThrownBy<IllegalArgumentException> {
            codec.encode(CursorPosition(listOf(BigDecimal.ONE.movePointLeft(MAX_OPERAND_SCALE + 1))))
        }
        assertThrownBy<IllegalArgumentException> {
            codec.encode(CursorPosition(listOf(BigInteger("1" + "0".repeat(MAX_OPERAND_INTEGER_DIGITS)))))
        }
        // Huge exponents and out-of-range scales are rejected as invalid cursors before reaching any store.
        listOf(
            "[1e-${MAX_OPERAND_SCALE + 1}]",
            "[1e$MAX_OPERAND_INTEGER_DIGITS]",
            "[1e-500000000]",
            "[1e500000000]",
            "[1e2147483647]",
            "[1234567890e2147483640]",
        ).forEach { raw ->
            assertThrownBy<IllegalArgumentException> { codec.decode(raw.toByteArray(), 1) }
            val prefix = Base64.getUrlDecoder().decode(
                CursorTokens.encode(CursorPosition(listOf(1)), aggregate, schema, sort, codec),
            ).copyOf(17)
            val forged = Base64.getUrlEncoder().withoutPadding().encodeToString(prefix + raw.toByteArray())
            assertThrows<QueryRequestException> {
                CursorTokens.decode(forged, aggregate, schema, sort, codec)
            }.code.assert().isEqualTo(QueryErrorCodes.INVALID_CURSOR)
        }
    }

    @Test
    fun `a token decodes for the same model and effective sort`() {
        val position = CursorPosition(listOf("aggregate-1"))
        val token = CursorTokens.encode(position, aggregate, schema, sort, codec)
        token.assert().doesNotContain("=", "+", "/")
        CursorTokens.decode(token, aggregate, schema, sort, codec).assert().isEqualTo(position)
    }

    @Test
    fun `a token for another aggregate, model, sort or in another version is the invalid cursor`() {
        val token = CursorTokens.encode(CursorPosition(listOf("aggregate-1")), aggregate, schema, sort, codec)
        val bytes = Base64.getUrlDecoder().decode(token)
        val otherVersion = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(bytes.copyOf().also { it[0] = 1 })
        val tooShort = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.copyOf(17))
        listOf(
            { CursorTokens.decode(token, AggregateType("context", "other"), schema, sort, codec) },
            { CursorTokens.decode(token, AggregateType("other", "aggregate"), schema, sort, codec) },
            { CursorTokens.decode(token, aggregate, gatewaySchema(QueryModel("custom")), sort, codec) },
            {
                CursorTokens.decode(
                    token,
                    aggregate,
                    schema,
                    listOf(Sort(QueryField("aggregateId"), Sort.Direction.DESC)),
                    codec,
                )
            },
            {
                CursorTokens.decode(
                    token,
                    aggregate,
                    schema,
                    listOf(Sort(QueryField("tenantId"), Sort.Direction.ASC)) + sort,
                    codec,
                )
            },
            { CursorTokens.decode(token, aggregate, schema, emptyList(), codec) },
            { CursorTokens.decode(otherVersion, aggregate, schema, sort, codec) },
            { CursorTokens.decode(tooShort, aggregate, schema, sort, codec) },
            { CursorTokens.decode("not base64 !", aggregate, schema, sort, codec) },
        ).forEach { decode ->
            assertThrows<QueryRequestException> { decode() }.apply {
                code.assert().isEqualTo(QueryErrorCodes.INVALID_CURSOR)
                message.assert().isEqualTo("Invalid cursor.")
            }
        }
    }

    @Test
    fun `a codec that answers a position of another size is the invalid cursor`() {
        val lying = object : CursorPositionCodec {
            override fun encode(position: CursorPosition): ByteArray = byteArrayOf(1)
            override fun decode(payload: ByteArray, size: Int): CursorPosition = CursorPosition(listOf(1, 2))
        }
        val token = CursorTokens.encode(CursorPosition(listOf("a")), aggregate, schema, sort, lying)
        assertThrows<QueryRequestException> { CursorTokens.decode(token, aggregate, schema, sort, lying) }
            .code.assert().isEqualTo(QueryErrorCodes.INVALID_CURSOR)
    }

    @Test
    fun `cursor paging over sort values wider than 1000 digits should resume from each nextCursor`(): Unit =
        runBlocking {
            val storage = InMemoryDatasetStorage()
            val rows = listOf(
                WowJson.mapper.createObjectNode().put("id", "small").put("tenant_id", "t1")
                    .put("value", BigDecimal.ONE),
                WowJson.mapper.createObjectNode().put("id", "wide").put("tenant_id", "t1")
                    .put("value", BigDecimal("1" + "0".repeat(1000))),
                WowJson.mapper.createObjectNode().put("id", "huge").put("tenant_id", "t1")
                    .put("value", BigDecimal("2" + "0".repeat(1000))),
            )
            val dataset = QueryDataset.of(AggregateType("memory", "cursor-wide")) {
                tenant("tenant_id")
                identity("id")
                storage(storage.put("wide", rows))
                field("tenant_id") { types(QueryValueType.STRING) }
                field("id") { types(QueryValueType.STRING) }
                field("value") { types(QueryValueType.DECIMAL) }
            }
            val datasets = QueryDatasets(listOf(dataset))
            val catalog = QuerySchemaCatalog(
                storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
                compiler = QueryModelCompiler.of(datasets = datasets),
                datasets = datasets,
            )
            val gateway = DefaultDatasetQueryGateway(
                dataset = dataset,
                backend = storage.binding(dataset)!!.backend,
                schemaProvider = catalog.provider(dataset.name, QueryModel.DATASET),
            )
            val sort = listOf(Sort(QueryField("value"), Sort.Direction.ASC))
            val ids = mutableListOf<String>()
            var cursor: String? = null
            do {
                val page = gateway.cursor(
                    CursorQuery(MatchAllFilter, sort = sort, size = 1, cursor = cursor),
                    QueryCaller.IN_PROCESS,
                )
                ids += page.list.map { it["id"].asString() }
                cursor = page.nextCursor
            } while (cursor != null)
            ids.assert().containsExactly("small", "wide", "huge")
        }

    @Test
    fun `a position the codec cannot encode is a server fault`() {
        assertThrows<QueryExecutionException> {
            CursorTokens.encode(CursorPosition(listOf(Any())), aggregate, schema, sort, codec)
        }.apply {
            message.assert().isEqualTo("Cursor position could not be encoded.")
            errorCode.assert().isEqualTo(QueryErrors.FAILED)
            cause.assert().isInstanceOf(IllegalArgumentException::class.java)
        }
    }
}
