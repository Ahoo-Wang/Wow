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

package me.ahoo.wow.elasticsearch.query

import co.elastic.clients.elasticsearch._types.FieldValue
import co.elastic.clients.json.JsonData
import me.ahoo.test.asserts.assert
import me.ahoo.wow.query.backend.CursorKey
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ElasticsearchCursorCodecTest {
    private fun key(
        type: QueryValueType,
        temporal: Temporal? = null,
        mayHoldNull: Boolean = true,
    ): CursorKey = CursorKey(setOf(type), temporal, mayHoldNull)

    @Test
    fun `positions should round trip scalar sort values`() {
        val values = listOf(
            FieldValue.NULL,
            FieldValue.of(true),
            FieldValue.of("x"),
            FieldValue.of(1L),
            FieldValue.of(1.5),
            FieldValue.of(1735689600000L),
        )
        val keys = listOf(
            key(QueryValueType.STRING, mayHoldNull = true),
            key(QueryValueType.BOOLEAN, mayHoldNull = false),
            key(QueryValueType.STRING, mayHoldNull = false),
            key(QueryValueType.INTEGER, mayHoldNull = false),
            key(QueryValueType.DECIMAL, mayHoldNull = false),
            key(QueryValueType.STRING, temporal = Temporal.Date, mayHoldNull = false),
        )

        val decoded = ElasticsearchCursorCodec.decode(ElasticsearchCursorCodec.encode(CursorPosition(values)), keys)
            .values

        decoded[0].assert().isNull()
        val nonNull = decoded.drop(1).map { it as FieldValue }
        nonNull.map(FieldValue::_kind).assert().containsExactly(
            FieldValue.Kind.Boolean,
            FieldValue.Kind.String,
            FieldValue.Kind.Long,
            FieldValue.Kind.Double,
            FieldValue.Kind.Long,
        )
        nonNull[0].booleanValue().assert().isTrue()
        nonNull[1].stringValue().assert().isEqualTo("x")
        nonNull[2].longValue().assert().isEqualTo(1L)
        nonNull[3].doubleValue().assert().isEqualTo(1.5)
        nonNull[4].longValue().assert().isEqualTo(1735689600000L)
        // Re-encoding decoded values (including Kotlin null) round-trips cleanly.
        val roundTripped = ElasticsearchCursorCodec.decode(
            ElasticsearchCursorCodec.encode(CursorPosition(decoded)),
            keys,
        ).values
        roundTripped.map { (it as? FieldValue)?._get() }.assert()
            .isEqualTo(decoded.map { (it as? FieldValue)?._get() })
    }

    @Test
    fun `positions should reject malformed arity, mismatched kinds, never-null nulls, and non scalar values`() {
        val intKey = listOf(key(QueryValueType.INTEGER, mayHoldNull = false))
        val strKey = listOf(key(QueryValueType.STRING, mayHoldNull = false))
        listOf("not-json", "{}", "[{\"nested\":1}]", """["abc"]""", "[null]", "[true]", "[1.5]").forEach { payload ->
            assertThrows<Exception> { ElasticsearchCursorCodec.decode(payload.toByteArray(), intKey) }
        }
        listOf("[1]", "[null]", "[false]").forEach { payload ->
            assertThrows<IllegalArgumentException> { ElasticsearchCursorCodec.decode(payload.toByteArray(), strKey) }
        }
        assertThrows<IllegalArgumentException> {
            ElasticsearchCursorCodec.decode("[1]".toByteArray(), intKey + strKey)
        }
        assertThrows<IllegalArgumentException> {
            ElasticsearchCursorCodec.encode(CursorPosition(listOf(FieldValue.of(JsonData.of(mapOf("nested" to 1))))))
        }
        assertThrows<IllegalArgumentException> {
            ElasticsearchCursorCodec.encode(CursorPosition(listOf("not-a-field-value")))
        }
        // Elasticsearch missing-float sentinels are accepted only on nullable DECIMAL keys.
        val nullableDec = listOf(key(QueryValueType.DECIMAL, mayHoldNull = true))
        val nonNullDec = listOf(key(QueryValueType.DECIMAL, mayHoldNull = false))
        listOf("-Infinity", "Infinity").forEach { sentinel ->
            val decoded = ElasticsearchCursorCodec.decode("""["$sentinel"]""".toByteArray(), nullableDec)
            (decoded.values.single() as FieldValue).stringValue().assert().isEqualTo(sentinel)
            assertThrows<IllegalArgumentException> {
                ElasticsearchCursorCodec.decode("""["$sentinel"]""".toByteArray(), nonNullDec)
            }
            assertThrows<IllegalArgumentException> {
                ElasticsearchCursorCodec.decode("""["$sentinel"]""".toByteArray(), intKey)
            }
        }
        assertThrows<IllegalArgumentException> {
            ElasticsearchCursorCodec.decode("""["NaN"]""".toByteArray(), nullableDec)
        }
    }

    @Test
    fun `positions enforce Elasticsearch null, date, and boolean sort-value rules`() {
        val nullableInt = listOf(key(QueryValueType.INTEGER, mayHoldNull = true))
        val nullableDec = listOf(key(QueryValueType.DECIMAL, mayHoldNull = true))
        val nullableDate = listOf(key(QueryValueType.STRING, temporal = Temporal.Date, mayHoldNull = true))
        val nullableBool = listOf(key(QueryValueType.BOOLEAN, mayHoldNull = true))
        listOf(nullableInt, nullableDec, nullableDate, nullableBool).forEach { targetKeys ->
            assertThrows<IllegalArgumentException> {
                ElasticsearchCursorCodec.decode("[null]".toByteArray(), targetKeys)
            }
        }
        // Date keys accept epoch millis and ISO dates, rejecting non-date strings/booleans/floats.
        ElasticsearchCursorCodec.decode("""["2025-01-01T00:00:00Z"]""".toByteArray(), nullableDate).values.single()
            .assert().isNotNull()
        listOf("""["not-a-date"]""", "[true]", "[1.5]").forEach { payload ->
            assertThrows<IllegalArgumentException> {
                ElasticsearchCursorCodec.decode(payload.toByteArray(), nullableDate)
            }
        }
        // Boolean keys accept booleans, 0/1, and missing-long sentinels when nullable, rejecting other values.
        listOf("[0]", "[1]", "[${Long.MIN_VALUE}]", "[${Long.MAX_VALUE}]").forEach { payload ->
            ElasticsearchCursorCodec.decode(payload.toByteArray(), nullableBool).values.single().assert().isNotNull()
        }
        listOf("""["not-a-bool"]""", "[42]", "[1.5]").forEach { payload ->
            assertThrows<IllegalArgumentException> {
                ElasticsearchCursorCodec.decode(payload.toByteArray(), nullableBool)
            }
        }
        assertThrows<IllegalArgumentException> {
            ElasticsearchCursorCodec.decode(
                "[${Long.MIN_VALUE}]".toByteArray(),
                listOf(key(QueryValueType.BOOLEAN, mayHoldNull = false)),
            )
        }
    }
}
