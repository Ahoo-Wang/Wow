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

package me.ahoo.wow.query.mask

import me.ahoo.wow.api.query.QueryValueKind
import me.ahoo.wow.api.query.annotation.SensitiveValue
import me.ahoo.wow.query.backend.single
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.schema.MaskRule
import me.ahoo.wow.query.schema.QueryMask
import me.ahoo.wow.query.schema.QueryMaskDefinition
import me.ahoo.wow.query.schema.QueryMaskValue
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QueryValueSchema
import me.ahoo.wow.query.schema.QueryValueType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/**
 * Masks a response record of a schema in place: first removes what the schema marks write-only, what it does not
 * declare and what is of another JSON kind than it admits (its `declared` walk, [DeclaredOnly]), then replaces each
 * sensitive value by its mask (its `definition`, [QueryMaskDefinition]), checking the kind of each value on a mask's
 * path against its schema: a value a mask lies at or below that is of another kind fails the read.
 */
internal class SchemaMasker private constructor(
    private val definition: QueryMaskDefinition?,
    private val declared: DeclaredOnly.Walk?,
) {
    fun mask(node: ObjectNode): ObjectNode {
        changes(node)
        return node
    }

    /**
     * [node] masked in place, as [mask] masks it: whether that changed it. The walk says whether it left something out
     * ([DeclaredOnly.Walk.prune]); a schema that masks a value is taken to change every record, as a writer rewrote
     * such a record before (#7827).
     */
    fun changes(node: ObjectNode): Boolean {
        val leftOut = declared?.prune(node) == true
        definition?.let { visitSingle(node, it.root) }
        return leftOut || definition != null
    }

    /**
     * Whether [payloadType] serialized by [mapper] is guaranteed to pass this masker unchanged: no active sensitive
     * masks ([definition] is null) and its [declared] walk admits every property and JSON kind [mapper] can emit.
     */
    fun conforms(payloadType: Class<*>, mapper: JsonMapper): Boolean =
        definition == null && checkNotNull(declared).conforms(payloadType, mapper)

    private fun visit(node: JsonNode, group: QueryMaskDefinition.MaskGroup): JsonNode =
        group.single?.let { visitSingle(node, it) } ?: visitMany(node, group)

    private fun visitSingle(node: JsonNode, mask: QueryMaskDefinition.MaskNode): JsonNode {
        if (node.isNull) return node
        if (mask.plainObject) {
            if (!node.isObject) fail("Masked response has an undeclared container shape.")
            maskNamedProperties(node as ObjectNode, mask.properties)
            return node
        }
        mask.stringMask?.let { rule ->
            if (!node.isString) fail("Masked value must contain strings.")
            return applyMask(node, rule)
        }
        if (node.isArray || mask.keys.isNotEmpty()) return visitMany(node, mask.group)
        val rule = selectMask(node, mask.shapes, mask.values, true)
        if (node.isObject) {
            if (rule != null) fail("Masked value must contain strings.")
            maskNamedProperties(node as ObjectNode, mask.properties)
        } else if (rule != null) {
            return applyMask(node, rule)
        }
        return node
    }

    private fun visitMany(node: JsonNode, group: QueryMaskDefinition.MaskGroup): JsonNode {
        if (node.isNull) return node
        val rule = selectMask(node, group.shapes, group.values, group.nodes.isNotEmpty())
        when {
            node.isString -> return if (rule == null) node else applyMask(node, rule)
            node.isArray -> {
                val items = group.items
                node.forEachIndexed { index, child ->
                    (node as ArrayNode).set(index, visit(child, items))
                }
                if (group.foldsArray && !node.isEmpty) (node as ArrayNode).removeAll()
            }
            node.isObject -> {
                if (rule != null) fail("Masked value must contain strings.")
                maskObject(node as ObjectNode, group)
                if (group.foldsMap && !node.isEmpty) (node as ObjectNode).removeAll()
            }
            rule != null -> return applyMask(node, rule)
        }
        return node
    }

    private fun applyMask(node: JsonNode, rule: MaskRule): JsonNode = when (rule.mask) {
        QueryMask.Redact -> JsonNodeFactory.instance.nullNode()
        else -> {
            if (!node.isString) fail("Masked value must contain strings.")
            JsonNodeFactory.instance.stringNode(rule.apply(node.stringValue()))
        }
    }

    private fun selectMask(
        node: JsonNode,
        shapes: List<QueryValueSchema>,
        domains: List<QueryMaskValue>,
        requiresContainer: Boolean,
    ): MaskRule? {
        validateShape(node, shapes, domains, requiresContainer)
        var rule: MaskRule? = null
        domains.forEach { domain ->
            if (domain.masked.matchesShape(node)) {
                val candidate = domain.masked.maskRule
                if (rule != null && candidate != null && rule != candidate) {
                    fail(
                        "Conflicting masks for a response value."
                    )
                }
                if (candidate != null) rule = candidate
            }
        }
        return rule
    }

    private fun validateShape(
        node: JsonNode,
        shapes: List<QueryValueSchema>,
        domains: List<QueryMaskValue>,
        requiresContainer: Boolean,
    ) {
        if (shapes.isNotEmpty() && shapes.none { it.matchesShape(node) }) {
            fail("Masked response has an undeclared container shape.")
        }
        val hasKnownShape = shapes.isNotEmpty() || domains.isNotEmpty()
        if (!hasKnownShape && requiresContainer && node.isScalarValue()) {
            fail("Masked response requires an object or array.")
        }
        if (domains.isNotEmpty() && domains.none { it.allowed.matchesShape(node) }) {
            fail("Masked response has an undeclared JSON value shape.")
        }
    }

    private fun maskObject(objectNode: ObjectNode, group: QueryMaskDefinition.MaskGroup) {
        group.namedOnly?.let {
            maskNamedProperties(objectNode, it.properties)
            return
        }
        if (group.walksObject(objectNode.size())) {
            objectNode.forEachEntry { name, child ->
                group.property(name)?.let { objectNode.set(name, visit(child, it)) }
            }
        } else {
            group.names.forEach { name ->
                objectNode.get(
                    name
                )?.let { child -> objectNode.set(name, visit(child, group.property(name)!!)) }
            }
        }
    }

    private fun maskNamedProperties(objectNode: ObjectNode, properties: Map<String, QueryMaskDefinition.MaskNode>) {
        if (properties.size <= objectNode.size()) {
            properties.forEach { (name, mask) ->
                objectNode.get(name)?.let { objectNode.set(name, visitSingle(it, mask)) }
            }
        } else {
            objectNode.forEachEntry { name, child ->
                properties[name]?.let { objectNode.set(name, visitSingle(child, it)) }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun MaskRule.apply(value: String): String = try {
        val masked: String? = compiled.mask(SensitiveValue(value, level))
        masked ?: fail("Mask strategy returned null.")
    } catch (error: Exception) {
        throw QueryExecutionException("Mask strategy execution failed.", error)
    }

    private fun fail(message: String): Nothing = throw QueryExecutionException(message)

    companion object {
        /**
         * The masker of [schema]'s responses, or `null` when they mask and leave out nothing; with [revealsDisplay], of
         * a query that reveals `DISPLAY` values, which masks `CONFIDENTIAL` ones alone. A read's masker and a writer's,
         * which stores or publishes what a reader takes as a read, are one (#7827): each answers only what the schema
         * describes and removes a write-only property ([QueryModelSchema.declaredOnly]), telling [drops] what it leaves
         * out (a [Drops.writer] tells of the undeclared names it leaves out too).
         */
        fun create(
            schema: QueryModelSchema,
            revealsDisplay: Boolean = false,
            drops: Drops = Drops("the ${schema.model} model", writer = false),
        ): SchemaMasker? {
            val definition = if (revealsDisplay) schema.revealedMaskDefinition else schema.maskDefinition
            val declared = (if (revealsDisplay) schema.revealedDeclaredOnly else schema.declaredOnly)?.walk(drops)
            return if (definition == null && declared == null) null else SchemaMasker(definition, declared)
        }
    }
}

private fun QueryValueSchema.matchesShape(node: JsonNode): Boolean {
    if (node.isNull) return nullable
    return when (kind) {
        QueryValueKind.UNKNOWN -> true
        QueryValueKind.NULL -> false
        QueryValueKind.OBJECT -> node.isObject
        QueryValueKind.ARRAY -> node.isArray && node.all { items!!.matchesShape(it) }
        QueryValueKind.UNION -> alternatives.any { it.matchesShape(node) }
        QueryValueKind.SCALAR -> matchesScalarShape(node)
    }
}

private fun QueryValueSchema.matchesScalarShape(node: JsonNode): Boolean = when {
    node.isString -> QueryValueType.STRING in valueTypes
    node.isIntegralNumber -> QueryValueType.INTEGER in valueTypes || QueryValueType.DECIMAL in valueTypes
    node.isNumber -> QueryValueType.DECIMAL in valueTypes
    node.isBoolean -> QueryValueType.BOOLEAN in valueTypes
    else -> false
}

private fun JsonNode.isScalarValue(): Boolean = !isObject && !isArray
