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
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JsonNode

/**
 * Cursor positions as the JSON array of a hit's `sort()` values, decoded back to [FieldValue]s (and `null` for
 * JSON `null`) for `search_after`. Plain text and numeric keys are validated against [CursorKey.holds]; dates and
 * booleans use Elasticsearch's native sort representations and are validated by Elasticsearch itself.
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
        require(key.mayHoldNull)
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

private fun CursorKey.acceptsElasticsearchValue(raw: Any): Boolean {
    if (temporal == Temporal.Date || QueryValueType.BOOLEAN in valueTypes) return true
    // Elasticsearch emits "-Infinity" / "Infinity" as hit.sort() sentinels for missing floating-point values.
    if (mayHoldNull && QueryValueType.DECIMAL in valueTypes && raw in MISSING_FLOAT_SENTINELS) return true
    return holds(raw)
}
