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

package me.ahoo.wow.mongo.query.pipeline

import me.ahoo.wow.query.schema.QueryViolation
import org.bson.BsonArray
import org.bson.BsonDocument
import org.bson.BsonRegularExpression
import org.bson.BsonValue
import org.bson.Document
import org.bson.conversions.Bson

/**
 * MongoDB evaluates a match document in expression position as a truthy object literal,
 * so a `$cond` guard must re-express the compiled predicate with aggregation operators.
 * The translation covers every shape [me.ahoo.wow.mongo.query.MongoMatchCompiler]
 * emits — admission has already rejected, as [me.ahoo.wow.query.schema.QueryViolation.MetricFilterArrayField] and its peers,
 * the filters it cannot express — and preserves its null-versus-missing match semantics.
 */
internal fun Bson.toGuardCondition(): Any = toGuardCondition(toBsonDocument())

private fun toGuardCondition(document: BsonDocument): Any =
    if (document.size == 0) {
        Document("\$literal", true)
    } else {
        toGuardCondition(document.entries.single())
    }

private fun toGuardCondition(entry: Map.Entry<String, BsonValue>): Any {
    val path = entry.key
    val condition = entry.value
    return when {
        path == "\$and" -> andGuard(condition.asArray())
        path == "\$or" -> Document(path, condition.asArray().map { toGuardCondition(it.asDocument()) })

        // An EXPRESSION filter is already an aggregation expression.
        path == "\$expr" -> condition

        path == "\$nor" -> Document(
            "\$not",
            listOf(
                Document(
                    "\$or",
                    condition.asArray().map { toGuardCondition(it.asDocument()) },
                ),
            ),
        )

        else -> toGuardCondition(path, condition)
    }
}

private fun toGuardCondition(path: String, condition: BsonValue): Any {
    if (condition.isNull) {
        return matchesNull(path)
    }
    if (condition.isRegularExpression) {
        return regexGuard(path, condition.asRegularExpression())
    }
    if (!condition.isDocument) {
        return Document("\$eq", listOf(fieldRef(path), condition.literalOperand()))
    }
    return condition.asDocument().entries.single().let { (operator, value) -> toGuardCondition(path, operator, value) }
}

private fun toGuardCondition(path: String, operator: String, value: BsonValue): Any = when (operator) {
    "\$ne" -> if (value.isNull) {
        Document("\$and", listOf(Document("\$ne", listOf(fieldRef(path), null)), isPresent(path)))
    } else {
        Document("\$ne", listOf(fieldRef(path), value.literalOperand()))
    }

    "\$gt", "\$gte", "\$lt", "\$lte" -> Document(
        "\$and",
        listOf(sameType(path, value), Document(operator, listOf(fieldRef(path), value.literalOperand()))),
    )
    "\$in" -> inGuard(path, value.asArray())
    "\$nin" -> Document("\$not", listOf(inGuard(path, value.asArray())))
    "\$exists" -> if (value.asBoolean().value) {
        isPresent(path)
    } else {
        Document("\$eq", listOf(typeOf(path), "missing"))
    }

    else -> throw QueryViolation.StorageUnsupported("operator [$operator] in a metric filter").rejection()
}

/**
 * A range in a match document compares only values of the operand's type (type bracketing: a number never orders
 * against a string, and a missing field orders against nothing), where an aggregation comparison orders every BSON
 * value; so a range guard also requires a value of the operand's type, any number for a number.
 */
private fun sameType(path: String, value: BsonValue): Document = if (value.isNumber || value.isDecimal128) {
    Document("\$isNumber", fieldRef(path))
} else {
    Document("\$eq", listOf(typeOf(path), Document("\$type", value.literalOperand())))
}

private fun matchesNull(path: String): Any = Document(
    "\$or",
    listOf(
        Document("\$eq", listOf(fieldRef(path), null)),
        Document("\$eq", listOf(typeOf(path), "missing")),
    ),
)

/**
 * A string operand starting with `$` would be parsed as a field reference in expression
 * position, so such operands are pinned with `$literal`; every other operand keeps its shape.
 */
private fun BsonValue.literalOperand(): BsonValue =
    if (isString && asString().value.startsWith("$")) {
        BsonDocument("\$literal", this)
    } else {
        this
    }

private fun inGuard(path: String, values: BsonArray): Any = Document(
    "\$in",
    listOf(fieldRef(path), BsonArray(values.map { it.literalOperand() })),
)

/**
 * `$regexMatch` errors on non-string input while `$match` regex semantics never match one,
 * so the guard applies only to string values; null and missing inputs never match.
 */
private fun regexGuard(path: String, regex: BsonRegularExpression): Document {
    val input = fieldRef(path)
    val condition = Document("input", input).append("regex", regex.pattern)
    regex.options?.takeIf { it.isNotEmpty() }?.let { condition.append("options", it) }
    return Document(
        "\$cond",
        listOf(
            Document("\$eq", listOf(typeOf(path), "string")),
            Document("\$regexMatch", condition),
            false,
        ),
    )
}

private fun fieldRef(path: String): String = "\$$path"

private fun typeOf(path: String): Document = Document("\$type", fieldRef(path))

private fun isPresent(path: String): Document = Document("\$ne", listOf(typeOf(path), "missing"))

/**
 * Translates an `$and` match document into an aggregation guard that strictly evaluates non-`$expr` conjuncts before
 * any `$expr` conjunct via `$cond`, so records excluded by ordinary predicates never trigger expression guards.
 */
private fun andGuard(operands: BsonArray): Any {
    val flattened = mutableListOf<BsonDocument>()
    fun collect(item: BsonDocument) {
        if (item.size == 1 && item.containsKey("\$and")) {
            item.getArray("\$and").forEach { collect(it.asDocument()) }
        } else {
            flattened += item
        }
    }
    operands.forEach { collect(it.asDocument()) }
    val (computed, immediate) = flattened.partition(::containsExpr)
    if (computed.isEmpty() || immediate.isEmpty()) {
        return Document("\$and", flattened.map(::toGuardCondition))
    }
    val immediateCond = immediate.singleOrNull()?.let(::toGuardCondition)
        ?: Document("\$and", immediate.map(::toGuardCondition))
    val computedCond = computed.singleOrNull()?.let(::toGuardCondition)
        ?: Document("\$and", computed.map(::toGuardCondition))
    return Document("\$cond", listOf(immediateCond, computedCond, false))
}

private fun containsExpr(document: BsonDocument): Boolean = document.entries.any { (key, value) ->
    key == "\$expr" || when {
        value.isDocument -> containsExpr(value.asDocument())
        value.isArray -> value.asArray().any { it.isDocument && containsExpr(it.asDocument()) }
        else -> false
    }
}
