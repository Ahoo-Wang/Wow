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

package me.ahoo.wow.manifest.tools.schema

import me.ahoo.wow.manifest.tools.model.ValueMember
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import kotlin.reflect.KClass

/**
 * Auto-derived JSON Schemas for `@JsonValue` scalar classes and numeric/boolean `@JsonValue` enumerations, shared by
 * `DeclaredSchemas` and `ValueWriter` so every constant and value class matches the exact JSON written by [WowJson].
 */
internal object JsonValueSchemas {
    private const val TYPE = "type"
    private const val NULL = "null"
    private const val ENUM = "enum"
    private const val CONST = "const"

    /**
     * Derives the JSON Schema for an enumeration whose `@JsonValue` [member] returns a non-string scalar (such as
     * `Short`, `Int`, `Long`, `BigDecimal`, or `Boolean`), or a nullable/chained scalar, using the exact wire JSON
     * values written by [WowJson]. Returns `null` for plain non-null string-serialized `@JsonValue` enums so the
     * Jackson module handles them unchanged.
     */
    fun nonStringScalarEnumOf(
        rawClass: Class<*>,
        member: ValueMember,
        mapper: JsonMapper,
        hasCustomEncoding: (Class<*>) -> Boolean,
        onNonScalar: () -> Nothing,
    ): ObjectNode? {
        val scalarClass = scalarClassOf(member, hasCustomEncoding, onNonScalar)
        val constants = rawClass.enumConstants?.map { it as Enum<*> }.orEmpty()
        val exactReader = WowJson.mapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        val written = constants.map { exactReader.readTree(WowJson.mapper.writeValueAsString(it)) }
        if (scalarClass == null) return plainChainEnumSchema(written, mapper, onNonScalar)
        val scalar = WireTypes.SCALARS.getValue(scalarClass)
        if (written.isEmpty() && scalar.type == WireTypes.JsonType.STRING) return null
        if (written.isNotEmpty() && written.all { it.isString }) return null
        if (written.any { !it.isNull && !matchesType(it, scalar.type) }) onNonScalar()
        return buildEnumSchema(scalar, written, mapper)
    }

    private fun plainChainEnumSchema(
        written: List<JsonNode>,
        mapper: JsonMapper,
        onNonScalar: () -> Nothing,
    ): ObjectNode? {
        if (written.any { !it.isNull && !it.isString }) onNonScalar()
        return if (written.any { it.isNull }) {
            buildEnumSchema(WireTypes.SCALARS.getValue(String::class.java), written, mapper)
        } else {
            null
        }
    }

    private fun buildEnumSchema(
        scalar: WireTypes.Scalar,
        written: List<JsonNode>,
        mapper: JsonMapper,
    ): ObjectNode {
        val hasNull = written.any { it.isNull }
        val hasNonNull = written.any { !it.isNull }
        val schema = mapper.createObjectNode()
        when {
            hasNull && !hasNonNull -> schema.put(TYPE, NULL)
            hasNull -> {
                schema.putArray(TYPE).add(scalar.type.keyword).add(NULL)
                scalar.format?.let { schema.put(WireTypes.FORMAT, it) }
            }
            else -> {
                schema.put(TYPE, scalar.type.keyword)
                scalar.format?.let { schema.put(WireTypes.FORMAT, it) }
            }
        }
        when (written.size) {
            0 -> Unit
            1 -> schema.set(CONST, written.single())
            else -> schema.putArray(ENUM).apply { written.forEach(::add) }
        }
        return schema
    }

    /**
     * The scalar JSON Schema auto-derived for a concrete class written by an enabled `@JsonValue` member whose return
     * type is a known platform scalar ([WireTypes.SCALARS], #9052). Sensitive value types also carry their
     * `x-wow-sensitive` and `x-wow-mask` keywords (#9389).
     */
    fun scalarClassSchemaOf(rawClass: Class<*>, mapper: JsonMapper): ObjectNode? {
        val member = ValueMember.of(rawClass)?.takeIf { it.byJsonValue } ?: return null
        val scalarClass = directScalarClassOf(member) ?: return null
        val scalar = WireTypes.SCALARS.getValue(scalarClass)
        val schema = mapper.createObjectNode().put(TYPE, scalar.type.keyword)
        scalar.format?.let { schema.put(WireTypes.FORMAT, it) }
        WireTypes.BOUNDS[scalarClass]?.let { WireTypes.putBounds(schema, it) }
        QueryFieldKeywords.writeSensitiveValueType(schema, rawClass)
        return schema
    }

    private fun directScalarClassOf(member: ValueMember): Class<*>? =
        (member.kotlinType?.classifier as? KClass<*>)?.java?.takeIf { it in WireTypes.SCALARS }
            ?: member.rawType.takeIf { it in WireTypes.SCALARS }

    /**
     * Resolves the scalar wire type of [member], unwrapping chained `@JsonValue` enum return types with cycle
     * protection; returns `null` when a plain string enum is reached, or invokes [onNonScalar] on a cycle or nested
     * non-scalar `@JsonValue`.
     */
    private fun scalarClassOf(
        member: ValueMember,
        hasCustomEncoding: (Class<*>) -> Boolean,
        onNonScalar: () -> Nothing,
    ): Class<*>? {
        var current = member
        val seen = HashSet<Class<*>>()
        while (true) {
            directScalarClassOf(current)?.let { return it }
            val nextClass = current.rawType
            if (!nextClass.isEnum) {
                if (current !== member) onNonScalar()
                return null
            }
            if (!seen.add(nextClass) || hasCustomEncoding(nextClass)) onNonScalar()
            current = ValueMember.of(nextClass) ?: return null
        }
    }

    private fun matchesType(node: JsonNode, type: WireTypes.JsonType): Boolean = when (type) {
        WireTypes.JsonType.INTEGER -> node.isIntegralNumber
        WireTypes.JsonType.NUMBER -> node.isNumber
        WireTypes.JsonType.BOOLEAN -> node.isBoolean
        WireTypes.JsonType.STRING -> node.isString
    }
}
