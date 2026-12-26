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

import com.fasterxml.classmate.ResolvedType
import com.fasterxml.classmate.TypeResolver
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.SchemaGenerationContext
import com.github.victools.jsonschema.generator.TypeAttributeOverrideV2
import com.github.victools.jsonschema.generator.TypeScope
import me.ahoo.wow.api.query.annotation.QueryIndex
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.tools.model.ValueMember
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.TypeVariable
import kotlin.reflect.KClass
import kotlin.reflect.KType

/**
 * The `x-wow-*` keywords `manifest-tools` writes into `$defs` from the query field annotations of `wow-query-api`,
 * so the query engine builds its query model from the Manifest without introspecting
 * classes at run time.
 *
 * A property carries the annotations of the members it overrides ([OverriddenMembers]) as well as its own: the getters
 * of the interfaces it implements and the properties of its superclasses, transitively. `@Sensitive` of any of them
 * holds, and the property may tighten its level but never loosen it; every other annotation is the property's own
 * when it declares one, else the one the overridden members agree on, and two that differ fail the generation,
 * naming both. A keyword sits on the schema of the property that carries the annotation, in every definition of
 * `$defs` (a state, the types nested in it, an event payload), and keeps the annotation's parameters; a parameter
 * left at its "not given" default is omitted:
 *
 * | Keyword | Shape | From |
 * | --- | --- | --- |
 * | `x-wow-sensitive` | `{"level": "display" \| "confidential"}` | `@Sensitive` on the property, on an annotation class it carries, on a member it overrides, or on its value type |
 * | `x-wow-mask` | `{"keepPrefix": n, "keepSuffix": n}` or `{"strategy": "<binary class name>"}` | `@Sensitive.mask`; always next to `x-wow-sensitive` |
 * | `x-wow-alias` | `["state.oldName", …]` | `@QueryAlias` |
 * | `x-wow-temporal` | `{"unit": "milliseconds"}` (epoch; a `TimeUnit` in lower case) or `{"pattern": "<DateTimeFormatter pattern>"}` | `@QueryTemporal` |
 * | `x-wow-decimal` | `{"scale": n}` | `@QueryDecimal` |
 * | `x-wow-money` | `{"currency": "CNY", "scale"?: n}` or `{"currencyField": "currency", "scale"?: n}` | `@QueryMoney` |
 * | `x-wow-duration` | `{"unit": "seconds"}` (a `TimeUnit` in lower case) | `@QueryDuration` |
 * | `x-wow-reference` | `{"aggregate": "member", "context"?: "shop"}` | `@QueryReference` |
 * | `x-wow-text` | `{}` | `@QueryText`: prose searched by words; not a semantic type |
 *
 * They map 1:1 onto `wow-query`'s query schema: the sensitivity and mask onto its `MaskRule`, the alias paths
 * onto the field's aliases, and the semantic types onto `Temporal.Epoch(timeUnit)`, `Temporal.Formatted(pattern)`,
 * `NumericFormat.Decimal(scale)`, `NumericFormat.Money.of(currency, currencyField, scale)`, `TimeSpan(timeUnit)` and
 * `Reference(contextName, aggregateName)`, an omitted `context` being the declaring model's own context. This build
 * validates those values with the same rules the read side holds (an ISO 4217 currency code, a scale within `0..34`,
 * a `DateTimeFormatter` pattern, a `currencyField` property name, and reference names) as well as what only the
 * classes tell and what a keyword cannot express:
 *
 * - a property has at most one semantic type, and `@QueryTemporal` declares a unit or a pattern, not both;
 * - `@Sensitive` is declared at most once per property (directly or through an annotation class), only on a `String`
 *   property or one of a sensitive value type, never loosens its value type's level, and a class carrying it is a
 *   Kotlin value class or has a `@JsonValue` member, which never loosens the level of the value type it wraps; no
 *   other member of a value type carries it, and no generic value type holds a sensitive one through its type
 *   parameter;
 * - a mask keeps no negative count, a custom strategy keeps none and is a Kotlin `object` or a public class with a
 *   public no-argument constructor;
 * - `@QueryText` marks a `String` property or a list or array of them, never a map, a field of a semantic type or a
 *   sensitive one.
 *
 * The state schema's root carries the declared query indexes, see [QueryIndexes].
 */
internal object QueryKeywords {
    const val SENSITIVE_KEYWORD = SchemaDialect.SENSITIVE
    const val MASK_KEYWORD = SchemaDialect.MASK
    const val ALIAS_KEYWORD = SchemaDialect.ALIAS
    const val TEMPORAL_KEYWORD = SchemaDialect.TEMPORAL
    const val DECIMAL_KEYWORD = SchemaDialect.DECIMAL
    const val MONEY_KEYWORD = SchemaDialect.MONEY
    const val DURATION_KEYWORD = SchemaDialect.DURATION
    const val REFERENCE_KEYWORD = SchemaDialect.REFERENCE
    const val TEXT_KEYWORD = SchemaDialect.TEXT
    const val INDEX_KEYWORD = SchemaDialect.INDEX
}

/**
 * The query keywords of the properties victools describes, which [PropertyKeywords] writes, and the reading of a
 * property's values through its containers. A `@QueryIndex` on a type that is none of [states] fails the generation.
 */
internal class QueryFieldKeywords(private val states: Set<Class<*>>) : TypeAttributeOverrideV2 {
    private val properties = PropertyKeywords(states)

    fun propertyIndexes(state: Class<*>): List<PropertyIndex> = properties.propertyIndexes(state)

    /** The type of the values [type] holds, through its containers, as a property's ([valuesOf]). */
    fun valueTypeOf(type: ResolvedType): ResolvedType = valuesOf(type).resolved

    /**
     * The generic value class among the values [type] holds and the sensitive value type an argument of it holds, as
     * a property of [type] would be refused for ([heldGenerically]); null when there is none.
     */
    fun heldGenericallyIn(type: ResolvedType): Pair<Class<*>, Class<*>>? =
        valuesOf(type).let { values -> heldBy(values.type, values.resolved.typeParameters.map { valuesOf(it).type }) }

    /**
     * The sensitive value type the values [type] holds are, or a map among them is keyed by, as a property of [type]
     * would hold one ([writeSensitive]); null when none is.
     */
    fun sensitiveTypeIn(type: ResolvedType): Class<*>? =
        valuesOf(type).let { values -> (values.keys + values.type).firstOrNull { it.sensitiveValueType() != null } }

    /** Why the maps [type] holds stop for a key, as a property's of [annotations] would ([MapKeys.stopOf]). */
    fun keyStopIn(type: ResolvedType, annotations: List<Annotation>): String? =
        MapKeys.stopOf(valuesOf(type).keys, annotations) { it.sensitiveValueType() != null }

    override fun overrideTypeAttributes(attributes: ObjectNode, scope: TypeScope, context: SchemaGenerationContext) {
        val type = scope.type.erasedType
        check(type in states || type.getAnnotationsByType(QueryIndex::class.java).isEmpty()) {
            "@QueryIndex on ${type.name}: only an aggregate state class declares a query index."
        }
    }

    /** The query keywords of the property [scope] is ([PropertyKeywords.write]). */
    fun overrideMemberAttributes(attributes: ObjectNode, scope: MemberScope<*, *>) {
        if (scope.isFakeContainerItemScope) return
        val values = valuesOf(scope.type)
        properties.write(attributes, scope.described(), HeldType(scope.type.erasedType, values.type, values.keys))
    }

    /**
     * The class of a property's values ([valuesOf]), and the classes of the keys of the maps that hold them, at any
     * depth; [resolved] the values' type, with its arguments.
     */
    internal data class Values(val type: Class<*>, val keys: List<Class<*>>, val resolved: ResolvedType)

    internal companion object {
        /** Writes `x-wow-sensitive` and `x-wow-mask` onto [attributes] when [type] is a sensitive value type. */
        fun writeSensitiveValueType(attributes: ObjectNode, type: Class<*>) {
            val rule = type.sensitiveValueType() ?: return
            writeSensitiveRule(attributes, rule)
        }

        val PLATFORM_PACKAGES = WrittenShapes.PLATFORM_PACKAGES

        /**
         * The types Jackson writes as their elements when a value is declared as one, beside a collection, a reference
         * ([ReferenceTypes]), a map's values and an array's items. A class that merely implements `Iterable` or
         * `Sequence` is not one: Jackson writes it as a bean, and the generator describes it as one
         * ([TypeArguments.Containers.isIterated]).
         */
        val CONTAINERS: Set<Class<*>> = setOf(Iterable::class.java, Sequence::class.java)

        /** Resolves a value member's JVM type, which no generation context resolves where the value type is used. */
        val TYPES = TypeResolver()

        /**
         * The values of [type], unwrapped as [valueClass] unwraps a Kotlin type, a nullable argument as its own type:
         * their class, and the keys of the maps that hold them at any depth. A collection that holds itself
         * (`class Chain : ArrayList<Chain>()`) is its own values, and so is a value class that is a collection or a map.
         */
        fun valuesOf(type: ResolvedType): Values {
            var current = TypeArguments.nullableValue(type) ?: type
            val keys = mutableListOf<Class<*>>()
            val unwrapped = mutableSetOf<ResolvedType>()
            while (unwrapped.add(current) && !current.erasedType.isValueType()) {
                val container = current.erasedType.takeIf { it in CONTAINERS }
                    ?: Collection::class.java.takeIf { current.isInstanceOf(it) }
                val map = current.takeIf { it.isInstanceOf(Map::class.java) }
                    ?.typeParametersFor(Map::class.java)
                map?.firstOrNull()?.let { key -> keys += (TypeArguments.nullableValue(key) ?: key).erasedType }
                val contained = when {
                    current.isArray -> current.arrayElementType
                    map != null -> map.lastOrNull()
                    container != null -> current.typeParametersFor(container).singleOrNull()
                    else -> ReferenceTypes.describedReferentOf(current) { TYPES.resolve(it) }
                } ?: break
                current = TypeArguments.nullableValue(contained) ?: contained
            }
            return Values(current.erasedType, keys, current)
        }

        /**
         * Whether [type], though it may be a collection or a map, is one value: a value class of the application's
         * (`value class Codes(val all: List<String>) : List<String> by all`), which is written as what it holds and
         * whose own marks, and those of the property it holds, are of that value ([sensitiveValueType]).
         */
        private fun Class<*>.isValueType(): Boolean = isAnnotationPresent(JvmInline::class.java) && !name.startsWith("kotlin.")

        /** Whether a value declared as [type] is written as its elements: a collection, a reference of its argument, or one of [CONTAINERS]. */
        private fun isContainer(type: Class<*>): Boolean =
            type in CONTAINERS || Collection::class.java.isAssignableFrom(type) || ReferenceTypes.refersToArgument(type)

        /** The class of this type's values, through its containers; null when a type parameter stands in the way. */
        fun KType.valueClass(): Class<*>? {
            var current: KType = this
            while (true) {
                val declared = (current.classifier as? KClass<*>)?.java ?: return null
                val contained = when {
                    declared.isValueType() -> return declared
                    Map::class.java.isAssignableFrom(declared) -> current.arguments.lastOrNull()?.type
                    isContainer(declared) || declared.isArray ->
                        current.arguments.singleOrNull()?.type ?: return declared.componentType
                    else -> return declared
                }
                current = contained ?: return declared
            }
        }

        /**
         * The generic value type at this type's values, through its containers, whose member a type parameter types,
         * and the sensitive value type an argument holds where it is used (`Wrapper<Code>` of
         * `value class Wrapper<T>(val value: T)`); null when there is none.
         */
        fun KType.heldGenerically(): Pair<Class<*>, Class<*>>? {
            val declared = (classifier as? KClass<*>)?.java ?: return null
            val contained = when {
                declared.isValueType() -> return heldBy(declared)
                Map::class.java.isAssignableFrom(declared) -> arguments.lastOrNull()?.type
                isContainer(declared) || declared.isArray -> arguments.singleOrNull()?.type
                else -> return heldBy(declared)
            }
            return contained?.heldGenerically()
        }

        /** The sensitive value type an argument of this use of [declared] holds, when its value member is generic. */
        private fun KType.heldBy(declared: Class<*>): Pair<Class<*>, Class<*>>? =
            heldBy(declared, arguments.mapNotNull { it.type?.valueClass() })

        /** The sensitive value type among the classes of [arguments] of a use of [declared], when its member is generic. */
        fun heldBy(declared: Class<*>, arguments: List<Class<*>>): Pair<Class<*>, Class<*>>? {
            if (arguments.isEmpty()) return null
            val member = ValueMember.of(declared) ?: return null
            val generic = member.kotlinType?.let { it.valueClass() == null } ?: (member.javaType is TypeVariable<*>)
            if (!generic) return null
            return arguments.firstOrNull { it.sensitiveValueType() != null }?.let { declared to it }
        }
    }
}
