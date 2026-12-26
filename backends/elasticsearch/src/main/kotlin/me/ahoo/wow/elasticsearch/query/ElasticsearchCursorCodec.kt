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
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.backend.CursorKey
import me.ahoo.wow.query.backend.CursorPosition
import me.ahoo.wow.query.backend.CursorPositionCodec
import me.ahoo.wow.query.backend.parseInstant
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode

/**
 * Cursor positions as the JSON array of a hit's `sort()` values, decoded back to [FieldValue]s (and `null` for
 * JSON `null`) for `search_after`. Plain text and numeric keys are validated against [CursorKey.holds]; dates accept
 * epoch millis or ISO date text, booleans accept booleans or Elasticsearch's native `0`/`1`/missing-long sort values,
 * and JSON `null` is accepted only for nullable non-temporal text or unconstrained keys.
 */
internal object ElasticsearchCursorCodec : CursorPositionCodec {
    override fun encode(position: CursorPosition): ByteArray {
        require(position.values.size <= Sort.MAX_FIELDS)
        return WowJson.mapper.writeValueAsBytes(
            position.values.map { value ->
                when (value) {
                    null -> null
                    is FieldValue -> value.toCursorValue()
                    else -> throw IllegalArgumentException("Cursor values must be Elasticsearch FieldValues.")
                }
            },
        )
    }

    override fun decode(payload: ByteArray, keys: List<CursorKey>): CursorPosition {
        require(keys.size in 1..Sort.MAX_FIELDS)
        val values = WowJson.mapper.readTree(payload)
        require(values.isArray && values.size() == keys.size)
        return CursorPosition(
            keys.indices.map { index ->
                values[index].toCursorFieldValue(keys[index])
            },
        )
    }
}

private fun FieldValue.toCursorValue(): Any? = when {
    isNull -> null
    isBoolean -> booleanValue()
    isString -> stringValue()
    isLong -> longValue()
    isDouble -> doubleValue().also { require(it.isFinite()) }
    else -> throw IllegalArgumentException()
}

private fun JsonNode.toCursorFieldValue(key: CursorKey): FieldValue? {
    if (isNull) {
        require(key.acceptsElasticsearchNull())
        return null
    }
    val (raw, fieldValue) = when {
        isBoolean -> booleanValue() to FieldValue.of(booleanValue())
        isString -> asString().let { it to FieldValue.of(it) }
        isIntegralNumber && canConvertToLong() -> longValue().let { it to FieldValue.of(it) }
        isFloatingPointNumber -> doubleValue().also { require(it.isFinite()) }.let { it to FieldValue.of(it) }
        else -> throw IllegalArgumentException()
    }
    require(key.acceptsElasticsearchValue(raw))
    return fieldValue
}

private val MISSING_FLOAT_SENTINELS: Set<String> = setOf("-Infinity", "Infinity")

/** Elasticsearch emits JSON `null` in `hit.sort()` only for missing keyword/text values, never numbers/dates/booleans. */
private fun CursorKey.acceptsElasticsearchNull(): Boolean =
    mayHoldNull && temporal != Temporal.Date && (valueTypes.isEmpty() || QueryValueType.STRING in valueTypes)

private fun CursorKey.acceptsElasticsearchValue(raw: Any): Boolean = when {
    temporal == Temporal.Date -> raw is Long || (raw is String && parseInstant(raw) != null)
    QueryValueType.BOOLEAN in valueTypes -> acceptsElasticsearchBoolean(raw)
    mayHoldNull && QueryValueType.DECIMAL in valueTypes && raw in MISSING_FLOAT_SENTINELS -> true
    else -> holds(raw)
}

private fun CursorKey.acceptsElasticsearchBoolean(raw: Any): Boolean =
    raw is Boolean || raw == 0L || raw == 1L || (mayHoldNull && (raw == Long.MIN_VALUE || raw == Long.MAX_VALUE))
