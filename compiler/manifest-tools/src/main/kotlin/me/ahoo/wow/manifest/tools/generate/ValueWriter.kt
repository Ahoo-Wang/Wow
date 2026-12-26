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

package me.ahoo.wow.manifest.tools.generate

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.manifest.tools.model.DescribedMember
import me.ahoo.wow.manifest.tools.model.OverriddenMembers
import me.ahoo.wow.manifest.tools.model.ValueMember
import me.ahoo.wow.manifest.tools.schema.JsonValueSchemas
import me.ahoo.wow.manifest.tools.schema.WireTypes
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowEnums
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Writes the types Wow's JSON writes as one value: scalars, enumerations, Jackson trees and value types. */
internal class ValueWriter(private val writer: SchemaWriter) {
    /**
     * An enumeration of the application's whose schema the module declares, or whose `@JsonValue` writes another value
     * than text; null for any other type.
     */
    fun enumValuesOf(type: Class<*>): Written? {
        if (!type.isEnum || !DeclaredSchemas.isOwn(type) || type in WowEnums.TYPES) return null
        writer.declared.of(type)?.let { return Written(it) }
        val member = ValueMember.of(type) ?: return null
        return JsonValueSchemas.nonStringScalarEnumOf(
            type,
            member,
            Json.mapper,
            { SchemaGuards.hasOwnSerializer(it) || SchemaGuards.hasObjectIdentity(it) },
        ) {
            error(SchemaGuards.valueTypeStop(type, member))
        }?.let(::Written)
    }

    /**
     * An enumeration whose constants `@EnumNaming`, a `@JsonValue` method or a `@JsonProperty` on each gives the text
     * they are written as; null for any other type.
     */
    fun enumNamesOf(type: Class<*>): Written? {
        val constants = type.enumConstants?.takeIf { it.isNotEmpty() } ?: return null
        if (ValueMember.of(type) == null && isNamedByStrategy(type)) {
            (declaredOf(type) ?: givenOf(type))?.let { return it }
            val names = constants.map { StateJson.mapper.valueToTree<JsonNode>(it) }
            if (names.all { it.isString }) return Written(textOf(names.map { it.asString() }))
        }
        return (valuesOf(type, constants) ?: propertyNamesOf(type, constants))?.let { Written(textOf(it)) }
    }

    /** A class whose schema the module declares; null for any other. */
    fun declaredOf(type: Class<*>): Written? = writer.declared.of(type)?.let(::Written)

    /** A Jackson tree, an enumeration of Wow's, or a class of one scalar by its `@JsonValue`; null for any other. */
    fun givenOf(type: Class<*>): Written? = when {
        JsonNode::class.java.isAssignableFrom(type) -> Written(treeOf(type), inline = true, described = false)
        type in WowEnums.TYPES -> {
            val names = type.enumConstants.map { it as Enum<*> }.filter { it.name != UNKNOWN }.map(WireNames::of)
            Written(Json.node().put(SchemaMerging.TYPE, SchemaWriter.STRING).also { list(it, names) })
        }
        else -> writer.declared.scalarOf(type)?.let(::Written)
    }

    /** A scalar, any value at all, or an enumeration by its constants' names; null for any other type. */
    fun scalarOf(type: SchemaType): Written? {
        val raw = type.raw
        val scalar = WireTypes.SCALARS[raw].takeIf { type.arguments.isEmpty() }
        return when {
            scalar != null -> Written(Json.node().put(SchemaMerging.TYPE, scalar.type.keyword), inline = true)
            type.isAny -> Written(Json.node(), inline = true)
            raw == CharSequence::class.java ->
                Written(Json.node().put(SchemaMerging.TYPE, SchemaWriter.STRING), inline = true)
            raw.isEnum -> Written(textOf(raw.enumConstants.map { (it as Enum<*>).name }))
            else -> null
        }
    }

    /** A property the JVM holds as a primitive of a Kotlin duration's or unsigned number's; null for any other. */
    fun unboxedOf(member: DescribedMember, type: Class<*>): Written? {
        val declared = (member.kotlinType?.classifier as? kotlin.reflect.KClass<*>)?.java ?: return null
        val bounds = WireTypes.BOUNDS[declared]
        if (!type.isPrimitive || declared != kotlin.time.Duration::class.java && bounds == null) return null
        val scalar = WireTypes.SCALARS.getValue(declared)
        val schema = Json.node().put(SchemaMerging.TYPE, scalar.type.keyword).put(WireTypes.FORMAT, scalar.format)
            .put(WireTypes.CLASS_KEYWORD, declared.name)
        bounds?.let { WireTypes.putBounds(schema, it) }
        return Written(schema)
    }

    private fun treeOf(type: Class<*>): ObjectNode = when {
        ObjectNode::class.java.isAssignableFrom(type) -> Json.node().put(SchemaMerging.TYPE, SchemaWriter.OBJECT)
        ArrayNode::class.java.isAssignableFrom(type) -> Json.node().put(SchemaMerging.TYPE, SchemaWriter.ARRAY)
        else -> Json.node()
    }

    private fun isNamedByStrategy(type: Class<*>): Boolean {
        val config = StateJson.mapper.serializationConfig()
        val annotated = config.classIntrospectorInstance().introspectClassAnnotations(config.constructType(type))
        return config.annotationIntrospector.findEnumNamingStrategy(config, annotated) != null
    }

    /** What the one `@JsonValue` method of [type] gives each of its [constants]; null when it has none to call. */
    private fun valuesOf(type: Class<*>, constants: Array<*>): List<Any?>? {
        val named = methodsOf(type).filter {
            Annotations.of(it, JsonValue::class.java, Annotations.JACKSON)?.value == true
        }
        val method = named.singleOrNull() ?: return null
        return runCatching { constants.map { method.invoke(it) } }.getOrNull()
    }

    private fun methodsOf(type: Class<*>): List<Method> =
        (listOf(type) + OverriddenMembers.supertypes(type)).flatMap { it.declaredMethods.asList() }
            .filter { it.parameterCount == 0 && !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
            .distinctBy { it.name }

    /** The text the `@JsonProperty` of each of the [constants] of [type] gives; null when one has none. */
    private fun propertyNamesOf(type: Class<*>, constants: Array<*>): List<String>? = constants.map { constant ->
        val name = (constant as Enum<*>).name
        val property = Annotations.of(type.getDeclaredField(name), JsonProperty::class.java, Annotations.JACKSON)
            ?: return null
        property.value.ifEmpty { name }
    }

    private fun textOf(names: List<Any?>): ObjectNode {
        val schema = Json.node().put(SchemaMerging.TYPE, SchemaWriter.STRING)
        val values = names.map<Any?, JsonNode> { Json.mapper.valueToTree(it) }
        when (values.size) {
            0 -> Unit
            1 -> schema.set(SchemaMerging.CONST, values.single())
            else -> schema.putArray(SchemaMerging.ENUM).apply { values.forEach(::add) }
        }
        return schema
    }

    private fun list(schema: ObjectNode, names: List<String>) {
        schema.putArray(SchemaMerging.ENUM).apply { names.forEach(::add) }
    }

    private companion object {
        /** The constant Wow's enumerations read a name of a later version as, which none is written as. */
        const val UNKNOWN = "UNKNOWN"
    }
}
