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

package me.ahoo.wow.manifest.tools.codegen

import com.fasterxml.jackson.annotation.JsonProperty
import com.github.victools.jsonschema.generator.MemberScope
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.model.DescribedMember
import me.ahoo.wow.manifest.tools.schema.described
import java.lang.reflect.AnnotatedElement
import java.math.BigDecimal
import java.math.BigInteger
import kotlin.reflect.KClass

/**
 * Renders JSON Schema `default` values into safe, deterministic Kotlin default expressions for generated
 * `@StateView` constructor parameters, and resolves `@JsonProperty(defaultValue = …)` into typed JSON Schema
 * `default` values during schema introspection (#9049).
 */
internal object StateViewDefaults {
    private const val DEFAULT = "default"
    private const val REF = "\$ref"
    private const val TYPE = "type"
    private const val ENUM = "enum"
    private const val NULL = "null"
    private const val HEX = 16
    private const val UNICODE_DIGITS = 4
    private val IDENTIFIER = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val MAX_ULONG = BigInteger(ULong.MAX_VALUE.toString())

    private val PARSERS: Map<Class<*>, (String) -> Any?> = buildMap {
        put(String::class.java) { it }
        val charParser: (String) -> Any? = { raw -> raw.takeIf { it.length == 1 } }
        put(Char::class.javaPrimitiveType!!, charParser)
        put(Char::class.javaObjectType, charParser)
        val boolParser: (String) -> Any? = { it.toBooleanStrictOrNull() }
        put(Boolean::class.javaPrimitiveType!!, boolParser)
        put(Boolean::class.javaObjectType, boolParser)
        val intParser: (String) -> Any? = { it.toIntOrNull() }
        listOf(
            Byte::class.javaPrimitiveType!!,
            Byte::class.javaObjectType,
            Short::class.javaPrimitiveType!!,
            Short::class.javaObjectType,
            Int::class.javaPrimitiveType!!,
            Int::class.javaObjectType,
        ).forEach { put(it, intParser) }
        val longParser: (String) -> Any? = { it.toLongOrNull() }
        put(Long::class.javaPrimitiveType!!, longParser)
        put(Long::class.javaObjectType, longParser)
        val bigIntParser: (String) -> Any? = { it.toBigIntegerOrNull() }
        listOf(
            BigInteger::class.java,
            UByte::class.java,
            UShort::class.java,
            UInt::class.java,
            ULong::class.java,
        ).forEach { put(it, bigIntParser) }
        val doubleParser: (String) -> Any? = { raw -> raw.toDoubleOrNull()?.takeIf { it.isFinite() } }
        listOf(
            Float::class.javaPrimitiveType!!,
            Float::class.javaObjectType,
            Double::class.javaPrimitiveType!!,
            Double::class.javaObjectType,
        ).forEach { put(it, doubleParser) }
        put(BigDecimal::class.java) { it.toBigDecimalOrNull() }
    }

    private val SCALAR_RENDERERS: Map<String, (Any, (String) -> String) -> String?> = mapOf(
        "kotlin.String" to { raw, literal -> (raw as? String)?.let(literal) },
        "kotlin.Boolean" to { raw, _ -> (raw as? Boolean)?.toString() },
        "kotlin.Char" to { raw, _ -> (raw as? String)?.takeIf { it.length == 1 }?.let { charLiteral(it[0]) } },
        "kotlin.Int" to { raw, _ ->
            integralOf(raw)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()?.toString()
        },
        "kotlin.Long" to { raw, _ -> integralOf(raw)?.let(::longLiteral) },
        "kotlin.Short" to { raw, _ ->
            integralOf(raw)?.takeIf { it in Short.MIN_VALUE..Short.MAX_VALUE }?.toInt()?.let { "${operand(it)}.toShort()" }
        },
        "kotlin.Byte" to { raw, _ ->
            integralOf(raw)?.takeIf { it in Byte.MIN_VALUE..Byte.MAX_VALUE }?.toInt()?.let { "${operand(it)}.toByte()" }
        },
        "kotlin.UByte" to { raw, _ ->
            integralOf(raw)?.takeIf { it in 0L..UByte.MAX_VALUE.toLong() }?.toInt()?.let { "$it.toUByte()" }
        },
        "kotlin.UShort" to { raw, _ ->
            integralOf(raw)?.takeIf { it in 0L..UShort.MAX_VALUE.toLong() }?.toInt()?.let { "$it.toUShort()" }
        },
        "kotlin.UInt" to { raw, _ ->
            integralOf(raw)?.takeIf { it in 0L..UInt.MAX_VALUE.toLong() }?.let { "${it}u" }
        },
        "kotlin.ULong" to { raw, _ ->
            bigIntegerOf(raw)?.takeIf { it >= BigInteger.ZERO && it <= MAX_ULONG }?.let { "${it}uL" }
        },
        "kotlin.Float" to { raw, _ ->
            finiteDoubleOf(raw)?.toFloat()?.takeIf { it.isFinite() }?.let { "${it}f" }
        },
        "kotlin.Double" to { raw, _ -> finiteDoubleOf(raw)?.toString() },
        "java.math.BigInteger" to { raw, literal ->
            bigIntegerOf(raw)?.let { "java.math.BigInteger(${literal(it.toString())})" }
        },
        "java.math.BigDecimal" to { raw, literal ->
            bigDecimalOf(raw)?.let { "java.math.BigDecimal(${literal(it.toPlainString())})" }
        },
    )

    /** The `default` of the property [member] is ([jsonPropertyDefault]). */
    fun jsonPropertyDefault(member: MemberScope<*, *>): Any? =
        jsonPropertyDefault(member.described(), member.type.erasedType)

    /**
     * Extracts a typed JSON Schema `default` value from `@JsonProperty(defaultValue = …)` on [member] (field,
     * getter, or Kotlin constructor parameter), which the JVM holds as [type]; null when no non-empty `defaultValue`
     * is declared or when the declared text does not parse as the member's type.
     */
    fun jsonPropertyDefault(member: DescribedMember, type: Class<*>): Any? {
        val raw = defaultValueAnnotationOf(member) ?: return null
        return parseDefault(raw, (member.kotlinType?.classifier as? KClass<*>)?.java ?: type)
    }

    private fun defaultValueAnnotationOf(member: DescribedMember): String? {
        val sites = sequenceOf<AnnotatedElement?>(member.field, member.beanGetter) + member.getters +
            sequence { yield(member.field?.let { constructorParameterOf(member.declaring, it.name) }) }
        return sites.filterNotNull()
            .firstNotNullOfOrNull { site ->
                site.getAnnotation(JsonProperty::class.java)?.defaultValue?.takeIf { it.isNotEmpty() }
            }
    }

    private fun constructorParameterOf(declaring: Class<*>, name: String): AnnotatedElement? =
        declaring.declaredConstructors.asSequence().flatMap { it.parameters.asSequence() }
            .firstOrNull { it.name == name }

    private fun parseDefault(raw: String, type: Class<*>): Any? =
        PARSERS[type]?.invoke(raw) ?: when {
            type.isEnum -> raw
            Collection::class.java.isAssignableFrom(type) -> if (raw == "[]") emptyList<Any>() else null
            Map::class.java.isAssignableFrom(type) -> if (raw == "{}") emptyMap<String, Any>() else null
            else -> null
        }

    /** Whether [schema] declares an explicit `default` keyword (whose value may or may not be renderable). */
    fun hasDefault(schema: Any?): Boolean = (schema as? Map<*, *>)?.containsKey(DEFAULT) == true

    /**
     * Fallback Kotlin default expression when [schema] has no renderable explicit `default`: `"null"` for [nullable]
     * fields, none when [schema] declares an unrenderable explicit `default`, or an empty collection default for
     * non-null `List`, `Set`, and `Map` fields (#9487).
     */
    fun fallback(schema: Any?, type: StateViewSources.Type, nullable: Boolean): String? = when {
        nullable -> "null"
        hasDefault(schema) -> null
        else -> emptyCollectionDefault(type.name)
    }

    /**
     * The empty-collection default expression for a non-null `List`, `Set`, or `Map` type [typeName]; null for any
     * other type (#9487).
     */
    private fun emptyCollectionDefault(typeName: String): String? = when {
        typeName.startsWith("kotlin.collections.List<") -> "kotlin.collections.emptyList()"
        typeName.startsWith("kotlin.collections.Set<") -> "kotlin.collections.emptySet()"
        typeName.startsWith("kotlin.collections.Map<") -> "kotlin.collections.emptyMap()"
        else -> null
    }

    /**
     * Renders the `default` keyword of [schema] as a Kotlin expression for [type] (resolving `$ref` against [defs]);
     * null when [schema] has no `default`, its `default` is `null`, or the value cannot be safely rendered for [type].
     */
    fun render(
        schema: Any?,
        type: StateViewSources.Type,
        defs: Map<String, Any?>,
        keywords: Set<String>,
        literal: (String) -> String,
    ): String? {
        val node = schema as? Map<*, *> ?: return null
        val raw = node[DEFAULT] ?: return null
        val resolved = resolveTarget(node, defs)
        return renderValue(raw, type.name, resolved, keywords, literal)
    }

    private fun renderValue(
        raw: Any,
        typeName: String,
        resolved: Map<*, *>,
        keywords: Set<String>,
        literal: (String) -> String,
    ): String? = SCALAR_RENDERERS[typeName]?.invoke(raw, literal) ?: when {
        typeName.startsWith("kotlin.collections.List<") ->
            if (raw is List<*> && raw.isEmpty()) "kotlin.collections.emptyList()" else null
        typeName.startsWith("kotlin.collections.Set<") ->
            if (raw is List<*> && raw.isEmpty()) "kotlin.collections.emptySet()" else null
        typeName.startsWith("kotlin.collections.Map<") ->
            if (raw is Map<*, *> && raw.isEmpty()) "kotlin.collections.emptyMap()" else null
        else -> renderEnum(raw, typeName, resolved, keywords)
    }

    private fun renderEnum(
        raw: Any,
        typeName: String,
        resolved: Map<*, *>,
        keywords: Set<String>,
    ): String? {
        val values = resolved[ENUM] as? List<*> ?: return null
        val constant = raw as? String ?: return null
        return if (constant in values && IDENTIFIER.matches(constant) && constant !in keywords) {
            "$typeName.$constant"
        } else {
            null
        }
    }

    private fun resolveTarget(node: Map<*, *>, defs: Map<String, Any?>, seen: Set<String> = emptySet()): Map<*, *> {
        val ref = node[REF] as? String
        if (ref != null && ref !in seen && Manifest.isSchemaRef(ref)) {
            val target = defs[Manifest.schemaKey(ref)] as? Map<*, *>
            if (target != null) return resolveTarget(target, defs, seen + ref)
        }
        val alternatives = (node["anyOf"] ?: node["oneOf"]) as? List<*>
        if (alternatives != null) {
            val nonNull = alternatives.filterNot { (it as? Map<*, *>)?.get(TYPE) == NULL }
            val single = nonNull.singleOrNull() as? Map<*, *>
            if (single != null) return resolveTarget(single, defs, seen)
        }
        return node
    }

    private fun integralOf(raw: Any): Long? = when (raw) {
        is Byte, is Short, is Int, is Long -> (raw as Number).toLong()
        is BigInteger -> raw.takeIf { it >= BigInteger.valueOf(Long.MIN_VALUE) && it <= BigInteger.valueOf(Long.MAX_VALUE) }
            ?.toLong()
        else -> null
    }

    private fun bigIntegerOf(raw: Any): BigInteger? = when (raw) {
        is BigInteger -> raw
        is Byte, is Short, is Int, is Long -> BigInteger.valueOf((raw as Number).toLong())
        else -> null
    }

    private fun finiteDoubleOf(raw: Any): Double? = (raw as? Number)?.toDouble()?.takeIf { it.isFinite() }

    private fun bigDecimalOf(raw: Any): BigDecimal? = when (raw) {
        is BigDecimal -> raw
        is BigInteger -> BigDecimal(raw)
        is Byte, is Short, is Int, is Long -> BigDecimal.valueOf((raw as Number).toLong())
        is Float, is Double -> (raw as Number).toDouble().takeIf { it.isFinite() }?.let(BigDecimal::valueOf)
        else -> null
    }

    /**
     * [value] as the receiver of a call: a negative number between parentheses, since `-1.toShort()` reads as
     * `-(1.toShort())`, an `Int` (#9840).
     */
    private fun operand(value: Int): String = if (value < 0) "($value)" else value.toString()

    /** [value] as a `Long` expression: `Long.MIN_VALUE` by name, since `9223372036854775808L` is out of range (#9840). */
    private fun longLiteral(value: Long): String = if (value == Long.MIN_VALUE) "kotlin.Long.MIN_VALUE" else "${value}L"

    private fun charLiteral(ch: Char): String = when (ch) {
        '\'' -> "'\\''"
        '\\' -> "'\\\\'"
        '\n' -> "'\\n'"
        '\r' -> "'\\r'"
        '\t' -> "'\\t'"
        else -> if (ch.isISOControl()) "'\\u${ch.code.toString(HEX).padStart(UNICODE_DIGITS, '0')}'" else "'$ch'"
    }
}
