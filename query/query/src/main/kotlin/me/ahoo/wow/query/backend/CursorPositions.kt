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

package me.ahoo.wow.query.backend

import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.Sort
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.resolve.withinStoredDigits
import me.ahoo.wow.query.schema.BuiltInQueryModelProfile
import me.ahoo.wow.query.schema.DeclarationValue
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.operationValues
import me.ahoo.wow.query.schema.sharedTemporal
import me.ahoo.wow.query.schema.uniqueKey
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.json.query.QueryProtocolJson
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections

/**
 * A record's position in a cursor sort: one native value per sort field, in sort order, exactly as the storage
 * orders them (BSON values for MongoDB, `hit.sort()` values for Elasticsearch). Only the backend that produced it
 * interprets the values.
 */
@WowSpi
class CursorPosition(values: List<Any?>) {
    val values: List<Any?> = Collections.unmodifiableList(ArrayList(values))

    override fun equals(other: Any?): Boolean = other is CursorPosition && values == other.values
    override fun hashCode(): Int = values.hashCode()

    // The sort values counted, never shown: a sort field can hold domain data (#8124).
    override fun toString(): String = "CursorPosition(size=${values.size})"
}

/**
 * The backend half of a cursor token: native position values to bytes and back. [decode] throws on any payload it
 * did not produce for [keys]; the core reports every such failure as the invalid cursor error.
 */
@WowSpi
interface CursorPositionCodec {
    fun encode(position: CursorPosition): ByteArray

    fun decode(payload: ByteArray, keys: List<CursorKey>): CursorPosition

    companion object {
        /** Positions of JSON scalars: `null`, booleans, strings, integral numbers as longs and finite doubles. */
        @JvmField
        val JSON: CursorPositionCodec = JsonCursorPositionCodec

        /**
         * Positions of JSON scalars with every number exact: `null`, booleans, strings, and numbers of any width,
         * a decimal or a big integer as it is, each read back as a [BigDecimal]. For a backend whose order compares a
         * number by its exact value, so a position is the value its row held, not the nearest double.
         */
        @JvmField
        val EXACT: CursorPositionCodec = ExactCursorPositionCodec
    }
}

private object ExactCursorPositionCodec : CursorPositionCodec {
    override fun encode(position: CursorPosition): ByteArray {
        val values = position.values.map { value ->
            when (value) {
                null, is String, is Boolean -> value
                is BigDecimal -> value.requireStoredDigits()
                is Int, is Long -> BigDecimal.valueOf((value as Number).toLong())
                is BigInteger -> BigDecimal(value).requireStoredDigits()
                else -> throw IllegalArgumentException("Cursor values must be JSON scalars.")
            }
        }
        // A decimal's exponent kept, where WowJson would write its every digit into the token (#10418).
        return QueryProtocolJson.mapper.writeValueAsBytes(values)
    }

    override fun decode(payload: ByteArray, keys: List<CursorKey>): CursorPosition {
        require(keys.size in 1..Sort.MAX_FIELDS)
        val values = WowJson.mapper.readTree(payload)
        require(values.isArray && values.size() == keys.size)
        return CursorPosition(
            keys.indices.map { index ->
                values[index].scalar().also { require(keys[index].holds(it)) }
            },
        )
    }

    private fun JsonNode.scalar(): Any? = when {
        isNull -> null
        isBoolean -> booleanValue()
        isString -> stringValue()
        isIntegralNumber -> BigDecimal(bigIntegerValue()).requireStoredDigits()
        isNumber -> decimalValue().requireStoredDigits()
        else -> throw IllegalArgumentException("Cursor values must be JSON scalars.")
    }

    private fun BigDecimal.requireStoredDigits(): BigDecimal {
        require(withinStoredDigits()) { "Cursor numeric value exceeds stored digit limits." }
        return this
    }
}

private object JsonCursorPositionCodec : CursorPositionCodec {
    override fun encode(position: CursorPosition): ByteArray {
        require(position.values.all { it.isJsonCursorScalar() }) { "Cursor values must be JSON scalars." }
        return WowJson.mapper.writeValueAsBytes(position.values)
    }

    override fun decode(payload: ByteArray, keys: List<CursorKey>): CursorPosition {
        require(keys.size in 1..Sort.MAX_FIELDS)
        val values = WowJson.mapper.readTree(payload)
        require(values.isArray && values.size() == keys.size)
        return CursorPosition(
            keys.indices.map { index ->
                val key = keys[index]
                values[index].toCursorScalar().also { value ->
                    val valid = if (value is String && key.temporal == Temporal.Date) {
                        key.holds(value) && key.acceptsDateText(value)
                    } else {
                        key.holds(value) || (value is String && key.acceptsNumericText(value))
                    }
                    require(valid)
                }
            },
        )
    }

    private fun Any?.isJsonCursorScalar(): Boolean = when (this) {
        null, is Boolean, is String, is Int, is Long -> true
        is Double -> isFinite()
        else -> false
    }

    private fun JsonNode.toCursorScalar(): Any? = when {
        isNull -> null
        isBoolean -> booleanValue()
        isString -> asString()
        isIntegralNumber && canConvertToLong() -> longValue()
        isFloatingPointNumber -> doubleValue().also { require(it.isFinite()) }
        else -> throw IllegalArgumentException()
    }
}

/**
 * The core half of a cursor token: a version, the query fingerprint and the backend's payload, in
 * unpadded Base64URL. The fingerprint is the model (aggregate and read model) with the effective sort's canonical
 * field names and directions; it deliberately leaves out the filter and the schema version, so a caller that
 * recomputes a time bound per page, or a next page served by a node of another version (a rolling update), does not
 * invalidate a cursor. The token is not signed: every page is admitted again and the keyset condition is ANDed with
 * the full admitted filter.
 */
internal object CursorTokens {
    private const val VERSION: Byte = 2
    private const val FINGERPRINT_BYTES = 16
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    fun encode(
        position: CursorPosition,
        ref: QueryModelRef,
        schema: QueryModelSchema,
        sort: List<Sort>,
        codec: CursorPositionCodec,
    ): String = of(ref, schema, sort, codec).encode(position)

    /** Decodes a token issued for the same model and effective sort, or throws the invalid cursor error. */
    fun decode(
        token: String,
        ref: QueryModelRef,
        schema: QueryModelSchema,
        sort: List<Sort>,
        codec: CursorPositionCodec,
    ): CursorPosition = of(ref, schema, sort, codec).decode(token)

    /**
     * The tokens of one model and effective sort, its fingerprint and [CursorKey]s computed once: a stream encodes the
     * position of every record it emits.
     */
    fun of(ref: QueryModelRef, schema: QueryModelSchema, sort: List<Sort>, codec: CursorPositionCodec): Bound =
        Bound(fingerprint(ref, schema, sort), keysOf(schema, sort), codec)

    class Bound internal constructor(
        private val fingerprint: ByteArray,
        private val keys: List<CursorKey>,
        private val codec: CursorPositionCodec,
    ) {
        @Suppress("TooGenericExceptionCaught")
        fun encode(position: CursorPosition): String {
            val payload = try {
                codec.encode(position)
            } catch (error: Exception) {
                throw QueryExecutionException("Cursor position could not be encoded.", error)
            }
            val token = ByteBuffer.allocate(1 + FINGERPRINT_BYTES + payload.size)
                .put(VERSION)
                .put(fingerprint)
                .put(payload)
                .array()
            return encoder.encodeToString(token)
        }

        /** Decodes a token issued for the same model and effective sort, or throws the invalid cursor error. */
        @Suppress("TooGenericExceptionCaught")
        fun decode(token: String): CursorPosition = try {
            require(keys.size in 1..Sort.MAX_FIELDS)
            val bytes = decoder.decode(token)
            require(bytes.size > 1 + FINGERPRINT_BYTES && bytes[0] == VERSION)
            require(MessageDigest.isEqual(bytes.copyOfRange(1, 1 + FINGERPRINT_BYTES), fingerprint))
            codec.decode(bytes.copyOfRange(1 + FINGERPRINT_BYTES, bytes.size), keys).also { decoded ->
                require(decoded.values.size == keys.size)
                keys.indices.forEach { index ->
                    require(keys[index].mayHoldNull || decoded.values[index] != null)
                }
            }
        } catch (_: Exception) {
            throw QueryViolation.InvalidCursor.rejection()
        }
    }

    private fun keysOf(schema: QueryModelSchema, sort: List<Sort>): List<CursorKey> {
        val builtIn = schema.profile as? BuiltInQueryModelProfile
        val uniqueKey = if (schema.model == QueryModel.DATASET) emptySet() else schema.uniqueKey().toSet()
        return sort.map { order ->
            val nonNullSystemField =
                builtIn?.systemDeclaration?.fields?.get(order.field)?.nullable == DeclarationValue.Set(false)
            val field = schema.field(order.field)
            if (field == null) {
                CursorKey(emptySet(), temporal = null, mayHoldNull = order.field !in uniqueKey && !nonNullSystemField)
            } else {
                val scalars = field.value.operationValues().filter { it.kind != QueryValueKind.NULL }
                val valueTypes = if (
                    scalars.isEmpty() || scalars.any { it.kind == QueryValueKind.UNKNOWN || it.valueTypes.isEmpty() }
                ) {
                    emptySet()
                } else {
                    scalars.flatMapTo(LinkedHashSet()) { it.valueTypes }
                }
                val mayHoldNull =
                    QueryCapability.PRESENCE in field.capabilities && order.field !in uniqueKey && !nonNullSystemField
                CursorKey(valueTypes, field.value.sharedTemporal(), mayHoldNull)
            }
        }
    }

    private fun fingerprint(ref: QueryModelRef, schema: QueryModelSchema, sort: List<Sort>): ByteArray {
        val targetName = when (ref) {
            is QueryModelRef.Snapshot -> ref.type.name
            is QueryModelRef.Events -> ref.type.name
            is QueryModelRef.Dataset -> ref.name.name
        }
        val canonical = buildString {
            append(ref.context).append('\n')
            append(targetName).append('\n')
            append(schema.model.value).append('\n')
            sort.forEach { append(it.field.path).append(' ').append(it.direction.name).append('\n') }
        }
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            .copyOf(FINGERPRINT_BYTES)
    }
}
