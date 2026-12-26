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
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.query.backend.CursorKey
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
import me.ahoo.wow.query.schema.QueryModelRef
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
    private val ref = QueryModelRef.Snapshot(aggregate)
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

    private val anyKey = CursorKey(emptySet(), temporal = null, mayHoldNull = true)
    private fun anyKeys(size: Int): List<CursorKey> = List(size) { anyKey }
    private fun key(type: QueryValueType, mayHoldNull: Boolean = true): CursorKey =
        CursorKey(setOf(type), temporal = null, mayHoldNull = mayHoldNull)

    @Test
    fun `the JSON codec round-trips every JSON scalar`() {
        val keys = listOf(
            key(QueryValueType.STRING, mayHoldNull = true),
            key(QueryValueType.BOOLEAN, mayHoldNull = false),
            key(QueryValueType.STRING, mayHoldNull = false),
            key(QueryValueType.INTEGER, mayHoldNull = false),
            key(QueryValueType.DECIMAL, mayHoldNull = false),
        )
        val position = CursorPosition(listOf(null, true, "text", 7L, 2.5))
        codec.decode(codec.encode(position), keys).assert().isEqualTo(position)
        // An Int is written as a JSON integer and read back as a long.
        codec.decode(codec.encode(CursorPosition(listOf(7))), listOf(key(QueryValueType.INTEGER)))
            .assert().isEqualTo(CursorPosition(listOf(7L)))
        // ClickHouse-style numeric text and date/datetime text round-trip under JSON codec, while invalid forms fail.
        val decKey = listOf(key(QueryValueType.DECIMAL, mayHoldNull = false))
        val intKey = listOf(key(QueryValueType.INTEGER, mayHoldNull = false))
        val dateKey = listOf(CursorKey(setOf(QueryValueType.STRING), me.ahoo.wow.query.schema.Temporal.Date, false))
        codec.decode("""["123.45"]""".toByteArray(), decKey).values.assert().containsExactly("123.45")
        codec.decode("""["18446744073709551615"]""".toByteArray(), intKey).values.assert()
            .containsExactly("18446744073709551615")
        codec.decode("""["2025-01-01"]""".toByteArray(), dateKey).values.assert().containsExactly("2025-01-01")
        codec.decode("""["2025-01-01 12:34:56.123456"]""".toByteArray(), dateKey).values.assert()
            .containsExactly("2025-01-01 12:34:56.123456")
        codec.decode("""["2025-01-01T12:34:56Z"]""".toByteArray(), dateKey).values.assert()
            .containsExactly("2025-01-01T12:34:56Z")
        listOf(
            """["1e999999999"]""" to decKey,
            """["1e-999999999"]""" to decKey,
            """["123.45"]""" to intKey,
            """["abc"]""" to intKey,
            """["\u0661"]""" to intKey,
            """[" 1 "]""" to intKey,
            """[null]""" to intKey,
            """[true]""" to intKey,
            """["not-a-date"]""" to dateKey,
            """["2025-01-01 99:99:99"]""" to dateKey,
        ).forEach { (raw, targetKeys) ->
            assertThrows<IllegalArgumentException> { codec.decode(raw.toByteArray(), targetKeys) }
        }
    }

    @Test
    fun `the JSON codec refuses what it did not produce`() {
        listOf(CursorPosition(listOf(Any())), CursorPosition(listOf(Double.NaN)), CursorPosition(listOf(1.5f)))
            .forEach { position -> assertThrows<IllegalArgumentException> { codec.encode(position) } }
        assertThrows<IllegalArgumentException> { codec.decode(codec.encode(CursorPosition(listOf("a"))), anyKeys(2)) }
        assertThrows<IllegalArgumentException> { codec.decode("""{"a":1}""".toByteArray(), anyKeys(1)) }
        assertThrows<IllegalArgumentException> { codec.decode("""[{"a":1}]""".toByteArray(), anyKeys(1)) }
        assertThrows<IllegalArgumentException> { codec.decode("[18446744073709551616]".toByteArray(), anyKeys(1)) }
    }

    @Test
    fun `the exact codec round-trips every number as it is`() {
        val codec = CursorPositionCodec.EXACT
        val big = BigInteger.TWO.pow(70)
        val keys = listOf(
            key(QueryValueType.STRING, mayHoldNull = true),
            key(QueryValueType.STRING, mayHoldNull = false),
            key(QueryValueType.BOOLEAN, mayHoldNull = false),
            key(QueryValueType.DECIMAL, mayHoldNull = false),
            key(QueryValueType.INTEGER, mayHoldNull = false),
            key(QueryValueType.INTEGER, mayHoldNull = false),
            key(QueryValueType.INTEGER, mayHoldNull = false),
            key(QueryValueType.DECIMAL, mayHoldNull = false),
        )
        val position =
            CursorPosition(
                listOf(null, "a", true, BigDecimal("12.340"), 5, 6L, big, BigDecimal("1.00000000000000000001"))
            )
        codec.decode(codec.encode(position), keys).values.assert().containsExactly(
            null,
            "a",
            true,
            BigDecimal("12.340"),
            BigDecimal.valueOf(5),
            BigDecimal.valueOf(6),
            BigDecimal(big),
            BigDecimal("1.00000000000000000001"),
        )
        // Exact codec refuses numeric text (unlike JSON codec for ClickHouse), non-integral decimals on INTEGER, and
        // nulls on never-null keys.
        assertThrownBy<IllegalArgumentException> {
            codec.decode("""["123.45"]""".toByteArray(), listOf(key(QueryValueType.DECIMAL, mayHoldNull = false)))
        }
        assertThrownBy<IllegalArgumentException> {
            codec.decode("""[1.5]""".toByteArray(), listOf(key(QueryValueType.INTEGER, mayHoldNull = false)))
        }
        assertThrownBy<IllegalArgumentException> {
            codec.decode("""[null]""".toByteArray(), listOf(key(QueryValueType.STRING, mayHoldNull = false)))
        }
        assertThrownBy<IllegalArgumentException> { codec.encode(CursorPosition(listOf(listOf(1)))) }
        assertThrownBy<IllegalArgumentException> { codec.encode(CursorPosition(listOf(1.5))) }
        assertThrownBy<IllegalArgumentException> { codec.decode("[1]".toByteArray(), anyKeys(2)) }
        assertThrownBy<IllegalArgumentException> { codec.decode("[{}]".toByteArray(), anyKeys(1)) }
        assertThrownBy<IllegalArgumentException> { codec.decode("{}".toByteArray(), anyKeys(1)) }
    }

    @Test
    fun `CursorKey holds validates every scalar kind, nullability, and surrogates`() {
        val strKey = key(QueryValueType.STRING, mayHoldNull = false)
        strKey.holds("ok").assert().isTrue()
        strKey.holds(null).assert().isFalse()
        strKey.holds(1L).assert().isFalse()
        strKey.holds(true).assert().isFalse()
        strKey.holds("\uD800").assert().isFalse()

        val intKey = key(QueryValueType.INTEGER, mayHoldNull = true)
        intKey.holds(null).assert().isTrue()
        intKey.holds(1.toByte()).assert().isTrue()
        intKey.holds(2.toShort()).assert().isTrue()
        intKey.holds(3).assert().isTrue()
        intKey.holds(4L).assert().isTrue()
        intKey.holds(BigInteger.TEN).assert().isTrue()
        intKey.holds(BigDecimal("10.0")).assert().isTrue()
        intKey.holds(10.0).assert().isTrue()
        intKey.holds(10.0f).assert().isTrue()
        intKey.holds(BigDecimal("10.5")).assert().isFalse()
        intKey.holds(10.5).assert().isFalse()
        intKey.holds(10.5f).assert().isFalse()
        intKey.holds(Double.NaN).assert().isFalse()
        intKey.holds(Float.POSITIVE_INFINITY).assert().isFalse()
        intKey.holds("10").assert().isFalse()
        intKey.holds(Any()).assert().isFalse()

        val decKey = key(QueryValueType.DECIMAL, mayHoldNull = false)
        decKey.holds(BigDecimal("10.5")).assert().isTrue()
        decKey.holds(10.5).assert().isTrue()
        decKey.holds(10.5f).assert().isTrue()
        decKey.holds(Double.NEGATIVE_INFINITY).assert().isFalse()
        decKey.holds(BigDecimal.ONE.movePointLeft(MAX_OPERAND_SCALE + 1)).assert().isFalse()

        val boolKey = key(QueryValueType.BOOLEAN, mayHoldNull = false)
        boolKey.holds(true).assert().isTrue()
        boolKey.holds("true").assert().isFalse()

        anyKey.holds("ok").assert().isTrue()
        anyKey.holds(true).assert().isTrue()
        anyKey.holds(1L).assert().isTrue()
        anyKey.holds(1.5).assert().isTrue()
        anyKey.holds(null).assert().isTrue()
        anyKey.holds("\uDC00").assert().isFalse()
        anyKey.holds(Double.NaN).assert().isFalse()
        anyKey.holds(Float.NEGATIVE_INFINITY).assert().isFalse()
        anyKey.holds(BigDecimal.ONE.movePointLeft(MAX_OPERAND_SCALE + 1)).assert().isFalse()
        anyKey.holds(BigInteger.TEN.pow(MAX_OPERAND_INTEGER_DIGITS)).assert().isFalse()
        intKey.holds(BigInteger.TEN.pow(MAX_OPERAND_INTEGER_DIGITS)).assert().isFalse()
        anyKey.holds(Any()).assert().isFalse()
    }

    @Test
    fun `CursorKey numeric text, equality, and unknown sort fields behave consistently`() {
        val strKey = key(QueryValueType.STRING, mayHoldNull = false)
        val intKey = key(QueryValueType.INTEGER, mayHoldNull = true)
        val decKey = key(QueryValueType.DECIMAL, mayHoldNull = false)
        val dateKey = CursorKey(setOf(QueryValueType.STRING), me.ahoo.wow.query.schema.Temporal.Date, false)
        strKey.acceptsNumericText("123").assert().isFalse()
        intKey.acceptsNumericText("").assert().isFalse()
        intKey.acceptsNumericText("1".repeat(MAX_OPERAND_INTEGER_DIGITS + MAX_OPERAND_SCALE + 20)).assert().isFalse()
        decKey.holds(Float.NaN).assert().isFalse()
        strKey.assert().isEqualTo(key(QueryValueType.STRING, mayHoldNull = false))
        strKey.equals("other").assert().isFalse()
        strKey.assert().isNotEqualTo(key(QueryValueType.INTEGER, mayHoldNull = false))
        strKey.assert().isNotEqualTo(key(QueryValueType.STRING, mayHoldNull = true))
        strKey.assert().isNotEqualTo(dateKey)
        dateKey.hashCode().assert().isNotEqualTo(0)
        strKey.hashCode().assert().isEqualTo(key(QueryValueType.STRING, mayHoldNull = false).hashCode())
        strKey.toString().assert().contains("string")

        // Unknown sort field resolves to unconstrained CursorKey (allowing scalar decode).
        val unknownSort = listOf(Sort(QueryField("state.undeclared"), Sort.Direction.ASC))
        val unknownToken = CursorTokens.encode(CursorPosition(listOf("v")), ref, schema, unknownSort, codec)
        CursorTokens.decode(unknownToken, ref, schema, unknownSort, codec).values.assert().containsExactly("v")

        // Never-null built-in system metadata fields (`version`, `deleted`, `firstEventTime`) reject null positions.
        listOf("version", "deleted", "firstEventTime").forEach { meta ->
            val metaSort = listOf(Sort(QueryField(meta), Sort.Direction.ASC))
            val nullToken = CursorTokens.encode(CursorPosition(listOf(null)), ref, schema, metaSort, codec)
            assertThrows<QueryRequestException> {
                CursorTokens.decode(nullToken, ref, schema, metaSort, codec)
            }.code.assert().isEqualTo(QueryErrorCodes.INVALID_CURSOR)
        }
    }

    @Test
    fun `the exact codec refuses cursor numbers whose digits exceed stored limits`() {
        val codec = CursorPositionCodec.EXACT
        // Values at the bounds round-trip cleanly.
        val atScale = BigDecimal.ONE.movePointLeft(MAX_OPERAND_SCALE)
        val atInt = BigDecimal.valueOf(1L, -(MAX_OPERAND_INTEGER_DIGITS - 1))
        val decKeys2 = List(2) { key(QueryValueType.DECIMAL, mayHoldNull = false) }
        val decKey = listOf(key(QueryValueType.DECIMAL, mayHoldNull = false))
        codec.decode(codec.encode(CursorPosition(listOf(atScale, atInt))), decKeys2).values.assert()
            .containsExactly(atScale, atInt)
        // Plain literals wider than Jackson's default 1,000-digit request cap round-trip up to stored limits (#9235).
        for (digits in listOf(999, 1000, 1001, 2000)) {
            val wide = BigDecimal("1" + "0".repeat(digits - 1))
            codec.decode(codec.encode(CursorPosition(listOf(wide))), decKey).values.assert().containsExactly(wide)
        }
        val widestPlain = BigDecimal("-" + "9".repeat(MAX_OPERAND_INTEGER_DIGITS) + "." + "9".repeat(MAX_OPERAND_SCALE))
        codec.decode(codec.encode(CursorPosition(listOf(widestPlain))), decKey).values.assert()
            .containsExactly(widestPlain)
        // Encoding a number past stored limits is refused before issuing a token that decode would reject.
        assertThrownBy<IllegalArgumentException> {
            codec.encode(CursorPosition(listOf(BigDecimal.ONE.movePointLeft(MAX_OPERAND_SCALE + 1))))
        }
        assertThrownBy<IllegalArgumentException> {
            codec.encode(CursorPosition(listOf(BigInteger("1" + "0".repeat(MAX_OPERAND_INTEGER_DIGITS)))))
        }
        // Huge exponents and out-of-range scales are rejected as invalid cursors before reaching any store.
        val amountSort = listOf(Sort(QueryField("amount"), Sort.Direction.ASC))
        listOf(
            "[1e-${MAX_OPERAND_SCALE + 1}]",
            "[1e$MAX_OPERAND_INTEGER_DIGITS]",
            "[1e-500000000]",
            "[1e500000000]",
            "[1e2147483647]",
            "[1234567890e2147483640]",
        ).forEach { raw ->
            assertThrownBy<IllegalArgumentException> { codec.decode(raw.toByteArray(), decKey) }
            val prefix = Base64.getUrlDecoder().decode(
                CursorTokens.encode(CursorPosition(listOf(1)), ref, schema, amountSort, codec),
            ).copyOf(17)
            val forged = Base64.getUrlEncoder().withoutPadding().encodeToString(prefix + raw.toByteArray())
            assertThrows<QueryRequestException> {
                CursorTokens.decode(forged, ref, schema, amountSort, codec)
            }.code.assert().isEqualTo(QueryErrorCodes.INVALID_CURSOR)
        }
    }

    @Test
    fun `a token decodes for the same model and effective sort`() {
        val position = CursorPosition(listOf("aggregate-1"))
        val token = CursorTokens.encode(position, ref, schema, sort, codec)
        token.assert().doesNotContain("=", "+", "/")
        CursorTokens.decode(token, ref, schema, sort, codec).assert().isEqualTo(position)
    }

    @Test
    fun `a token of each model matches its frozen wire encoding byte for byte`() {
        val position = CursorPosition(listOf("aggregate-1"))
        val golden = listOf(
            Triple(
                QueryModelRef.Snapshot(aggregate),
                QueryModel.SNAPSHOT,
                "AsZTEHfQNsYT7UoXdT0FEelbImFnZ3JlZ2F0ZS0xIl0"
            ),
            Triple(QueryModelRef.Events(aggregate), QueryModel.EVENTS, "Am4qiO0CpHY-lpfdhW6hHipbImFnZ3JlZ2F0ZS0xIl0"),
            Triple(
                QueryModelRef.Dataset(DatasetName.of("context", "aggregate")),
                QueryModel.DATASET,
                "AoLENg9PcnLtr2YJVsGi1WNbImFnZ3JlZ2F0ZS0xIl0",
            ),
        )
        golden.forEach { (modelRef, model, expected) ->
            val modelSchema = gatewaySchema(model)
            CursorTokens.encode(position, modelRef, modelSchema, sort, codec).assert().isEqualTo(expected)
            CursorTokens.decode(expected, modelRef, modelSchema, sort, codec).assert().isEqualTo(position)
        }
    }

    @Test
    fun `a token for another aggregate, model, sort or in another version is the invalid cursor`() {
        val token = CursorTokens.encode(CursorPosition(listOf("aggregate-1")), ref, schema, sort, codec)
        val bytes = Base64.getUrlDecoder().decode(token)
        val otherVersion = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(bytes.copyOf().also { it[0] = 1 })
        val tooShort = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.copyOf(17))
        listOf(
            {
                CursorTokens.decode(
                    token,
                    QueryModelRef.Snapshot(AggregateType("context", "other")),
                    schema,
                    sort,
                    codec,
                )
            },
            {
                CursorTokens.decode(
                    token,
                    QueryModelRef.Snapshot(AggregateType("other", "aggregate")),
                    schema,
                    sort,
                    codec,
                )
            },
            { CursorTokens.decode(token, ref, gatewaySchema(QueryModel("custom")), sort, codec) },
            {
                CursorTokens.decode(
                    token,
                    ref,
                    schema,
                    listOf(Sort(QueryField("aggregateId"), Sort.Direction.DESC)),
                    codec,
                )
            },
            {
                CursorTokens.decode(
                    token,
                    ref,
                    schema,
                    listOf(Sort(QueryField("tenantId"), Sort.Direction.ASC)) + sort,
                    codec,
                )
            },
            { CursorTokens.decode(token, ref, schema, emptyList(), codec) },
            { CursorTokens.decode(otherVersion, ref, schema, sort, codec) },
            { CursorTokens.decode(tooShort, ref, schema, sort, codec) },
            { CursorTokens.decode("not base64 !", ref, schema, sort, codec) },
        ).forEach { decode ->
            assertThrows<QueryRequestException> { decode() }.apply {
                code.assert().isEqualTo(QueryErrorCodes.INVALID_CURSOR)
                message.assert().isEqualTo("Invalid cursor.")
            }
        }
    }

    @Test
    fun `a codec that answers a position of another size or null for a never-null key is the invalid cursor`() {
        val lyingSize = object : CursorPositionCodec {
            override fun encode(position: CursorPosition): ByteArray = byteArrayOf(1)
            override fun decode(payload: ByteArray, keys: List<CursorKey>): CursorPosition =
                CursorPosition(listOf(1, 2))
        }
        val token = CursorTokens.encode(CursorPosition(listOf("a")), ref, schema, sort, lyingSize)
        assertThrows<QueryRequestException> { CursorTokens.decode(token, ref, schema, sort, lyingSize) }
            .code.assert().isEqualTo(QueryErrorCodes.INVALID_CURSOR)

        val lyingNull = object : CursorPositionCodec {
            override fun encode(position: CursorPosition): ByteArray = byteArrayOf(1)
            override fun decode(payload: ByteArray, keys: List<CursorKey>): CursorPosition =
                CursorPosition(listOf(null))
        }
        val nullToken = CursorTokens.encode(CursorPosition(listOf("a")), ref, schema, sort, lyingNull)
        assertThrows<QueryRequestException> { CursorTokens.decode(nullToken, ref, schema, sort, lyingNull) }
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
            val dataset = QueryDataset.of(DatasetName.of("memory", "cursor-wide")) {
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
                schemaProvider = catalog.provider(QueryModelRef.Dataset(dataset.name)),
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
            CursorTokens.encode(CursorPosition(listOf(Any())), ref, schema, sort, codec)
        }.apply {
            message.assert().isEqualTo("Cursor position could not be encoded.")
            errorCode.assert().isEqualTo(QueryErrors.FAILED)
            cause.assert().isInstanceOf(IllegalArgumentException::class.java)
        }
    }
}
