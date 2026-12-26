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

package me.ahoo.wow.query.resolve

import me.ahoo.wow.api.query.AggregateIdFilter
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.IdsFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.QueryViolation
import me.ahoo.wow.query.schema.Temporal
import me.ahoo.wow.query.schema.operationValues
import tools.jackson.databind.JsonNode

/**
 * Shared operand validation and integer-key canonicalization for system-field filters (`id`, `ids`, `tenant_id`,
 * `owner_id`, `space_id`).
 */
internal object SystemOperands {
    /**
     * Whether [text] is a canonical ASCII integer literal matching `0|-?[1-9][0-9]*` (arbitrary precision, so unsigned
     * 64-bit keys are accepted while leading zeros, `+`, `-0`, whitespace, decimals, exponents, and non-ASCII digits
     * are rejected).
     */
    fun isCanonicalInteger(text: String): Boolean {
        if (text.isEmpty()) return false
        if (text == "0") return true
        val start = if (text[0] == '-') 1 else 0
        if (start >= text.length) return false
        val first = text[start]
        if (first !in '1'..'9') return false
        for (i in (start + 1) until text.length) {
            if (text[i] !in '0'..'9') return false
        }
        return true
    }

    /**
     * Coerces [fresh] against [value]'s declared key type:
     * - non-temporal string (or untyped) keys keep [fresh] unchanged;
     * - integer keys retain only canonical integer operands, collapsing impossible filters to [MatchNoneFilter];
     * - any other key type (boolean, decimal/float, temporal) is refused with [QueryViolation.StorageUnsupported].
     */
    fun coerce(fresh: FilterExpression, value: QueryValueSchema, logical: QueryField<*>): FilterExpression {
        if (fresh is DeletionFilter) return fresh
        val scalars = value.operationValues().filter { it.kind != QueryValueKind.NULL }
        if (scalars.isEmpty()) return fresh
        if (scalars.all { it.kind == QueryValueKind.SCALAR && it.valueTypes == setOf(QueryValueType.INTEGER) }) {
            return coerceInteger(fresh)
        }
        val acceptsString = scalars.any {
            it.kind == QueryValueKind.SCALAR && it.semanticType != Temporal.Date &&
                (it.valueTypes.isEmpty() || QueryValueType.STRING in it.valueTypes)
        }
        if (acceptsString) return fresh
        throw QueryViolation.StorageUnsupported(
            "filtering non-string, non-integer key [${logical.path}] with a system filter",
            logical,
        ).rejection()
    }

    private fun coerceInteger(filter: FilterExpression): FilterExpression = when (filter) {
        is IdFilter -> keepIfCanonical(filter, filter.value)
        is AggregateIdFilter -> keepIfCanonical(filter, filter.value)
        is TenantIdFilter -> keepIfCanonical(filter, filter.value)
        is OwnerIdFilter -> keepIfCanonical(filter, filter.value)
        is SpaceIdFilter -> keepIfCanonical(filter, filter.value)
        is IdsFilter -> keepCanonical(filter.values, ::IdsFilter)
        is AggregateIdsFilter -> keepCanonical(filter.values, ::AggregateIdsFilter)
        else -> filter
    }

    private fun keepIfCanonical(filter: FilterExpression, value: String): FilterExpression =
        if (isCanonicalInteger(value)) filter else MatchNoneFilter

    private fun keepCanonical(values: List<String>, build: (List<String>) -> FilterExpression): FilterExpression {
        val canonical = values.filter(::isCanonicalInteger)
        return if (canonical.isEmpty()) MatchNoneFilter else build(canonical)
    }

    /** The texts a system-field filter compares its column with, checked for well-formed UTF-16. */
    fun systemValues(filter: FilterExpression): List<String> = when (filter) {
        is IdFilter -> listOf(filter.value)
        is IdsFilter -> filter.values
        is AggregateIdFilter -> listOf(filter.value)
        is AggregateIdsFilter -> filter.values
        is TenantIdFilter -> listOf(filter.value)
        is OwnerIdFilter -> listOf(filter.value)
        is SpaceIdFilter -> listOf(filter.value)
        else -> emptyList()
    }

    fun holdsUnpairedSurrogate(value: Any?): Boolean = when (value) {
        is String -> value.hasUnpairedSurrogate()
        is JsonNode -> when {
            value.isString -> value.stringValue().hasUnpairedSurrogate()
            value.isContainer -> value.values().any(::holdsUnpairedSurrogate)
            else -> false
        }
        else -> false
    }

    fun String.hasUnpairedSurrogate(): Boolean {
        var index = 0
        while (index < length) {
            val char = this[index]
            when {
                Character.isHighSurrogate(char) && index + 1 < length && Character.isLowSurrogate(this[index + 1]) ->
                    index += 2
                Character.isSurrogate(char) -> return true
                else -> index++
            }
        }
        return false
    }
}
