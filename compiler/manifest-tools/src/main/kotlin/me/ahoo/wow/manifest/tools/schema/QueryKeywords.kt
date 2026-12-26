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
import com.github.victools.jsonschema.generator.FieldScope
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.MethodScope
import com.github.victools.jsonschema.generator.SchemaGenerationContext
import com.github.victools.jsonschema.generator.TypeAttributeOverrideV2
import com.github.victools.jsonschema.generator.TypeScope
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.annotation.QueryAlias
import me.ahoo.wow.api.query.annotation.QueryDecimal
import me.ahoo.wow.api.query.annotation.QueryDuration
import me.ahoo.wow.api.query.annotation.QueryIndex
import me.ahoo.wow.api.query.annotation.QueryMoney
import me.ahoo.wow.api.query.annotation.QueryReference
import me.ahoo.wow.api.query.annotation.QueryTemporal
import me.ahoo.wow.api.query.annotation.QueryText
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.tools.model.Declared
import me.ahoo.wow.manifest.tools.model.KotlinMembers
import me.ahoo.wow.manifest.tools.model.OverriddenMember
import me.ahoo.wow.manifest.tools.model.OverriddenMembers
import me.ahoo.wow.manifest.tools.model.ValueMember
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import me.ahoo.wow.manifest.tools.model.agreed
import me.ahoo.wow.manifest.tools.model.declaration
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.TypeVariable
import java.time.format.DateTimeFormatter
import java.util.Currency
import java.util.concurrent.TimeUnit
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

/** A `@QueryIndex` a state property leads: [path] is the property's logical path, `state.<its JSON name>`. */
internal data class PropertyIndex(val path: String, val index: QueryIndex)

/**
 * Writes the query keywords of each property ([QueryKeywords]) and collects the `@QueryIndex` declarations of the
 * [states] properties. A `@QueryIndex` anywhere else fails the generation.
 */
internal class QueryFieldKeywords(private val states: Set<Class<*>>) : TypeAttributeOverrideV2 {
    /** The property indexes of each state class, keyed by the property path to collect each field once. */
    private val propertyIndexes = mutableMapOf<Class<*>, MutableMap<String, List<PropertyIndex>>>()

    fun propertyIndexes(state: Class<*>): List<PropertyIndex> = propertyIndexes[state].orEmpty().values.flatten()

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

    /**
     * The query keywords of the property [scope] is: a field, read with its getter's annotations, or the getter of a
     * computed property, and the members it overrides ([OverriddenMembers]): `@Sensitive` of any of them holds, and
     * every other annotation is the property's own when it declares one, else the one the overridden members agree on.
     */
    fun overrideMemberAttributes(attributes: ObjectNode, scope: MemberScope<*, *>) {
        if (scope.isFakeContainerItemScope) return
        val overridden = OverriddenMembers.of(scope)
        val own = ownAnnotations(scope) { it.annotations.asList() }
        val field = "${scope.declaringType.erasedType.name}.${KotlinMembers.nameOf(scope)}"
        val annotations = own + INHERITED.flatMap { kind -> inheritedAnnotations(kind, own, overridden, field) }
        writeSensitive(attributes, scope, own, overridden, field)
        val aliases = annotations.filterIsInstance<QueryAlias>().flatMap { it.value.asList() }.distinct()
        aliases.forEach { alias ->
            check(QueryField.isPath(alias)) {
                "$field declares the alias [$alias], which is no query path: a @QueryAlias value is a full query path, " +
                    "segments joined by dots, each a name (an optional `@`, then a letter or `_` followed by letters, " +
                    "digits, `_` and `-`) or, after the first, an index of digits."
            }
        }
        if (aliases.isNotEmpty()) {
            attributes.putArray(QueryKeywords.ALIAS_KEYWORD).apply { aliases.forEach(::add) }
        }
        writeSemanticType(attributes, annotations, field)
        writeText(attributes, scope, annotations, field)
        // A repeated @QueryIndex is held by its Kotlin-generated container, which getAnnotationsByType unwraps.
        val indexes = ownAnnotations(scope) { it.getAnnotationsByType(QueryIndex::class.java).asList() }
            .ifEmpty { inherited("@QueryIndex", field, overridden) { it.indexes } }
        collectIndexes(scope, indexes, field)
    }

    /**
     * Collects [read] from [scope]'s field and all of its getters ([KotlinMembers.gettersOf]), merging equal
     * annotations copied by `javac` onto both a Java record component's backing field and its canonical accessor.
     */
    private fun <T : Annotation> ownAnnotations(
        scope: MemberScope<*, *>,
        read: (AnnotatedElement) -> List<T>,
    ): List<T> {
        if (scope !is FieldScope) return read((scope as MethodScope).rawMember)
        val fieldAnnotations = read(scope.rawMember)
        val recordAccessor = KotlinMembers.recordAccessorOf(scope.declaringType.erasedType, scope.declaredName)
        val getters = KotlinMembers.gettersOf(scope)
        val mergedFieldAndAccessor = if (recordAccessor != null) {
            KotlinMembers.mergeRecordAnnotations(fieldAnnotations, read(recordAccessor))
        } else {
            fieldAnnotations
        }
        val extraGetters = getters.filter { it != recordAccessor }.flatMap(read)
        return mergedFieldAndAccessor + extraGetters
    }

    /** What the property declares of [kind], else what the [overridden] members that declare it agree on. */
    private fun inheritedAnnotations(
        kind: InheritedKind,
        own: List<Annotation>,
        overridden: List<OverriddenMember>,
        field: String,
    ): List<Annotation> =
        if (own.any(kind::declares)) {
            emptyList()
        } else {
            inherited(kind.label, field, overridden) { member -> member.annotations.filter(kind::declares).distinct() }
        }

    /**
     * The annotations of [what] the [overridden] members that [read] one declare, when they agree; none when none
     * declares one.
     */
    private fun <T : Annotation> inherited(
        what: String,
        field: String,
        overridden: List<OverriddenMember>,
        read: (OverriddenMember) -> List<T>,
    ): List<T> {
        val declared = overridden.mapNotNull { member ->
            read(member).takeIf { it.isNotEmpty() }?.let { Declared(member, it) }
        }
        val agreed = declared.agreed(what, field, { values -> values.joinToString(" ") { it.declaration() } }) {
            "Declare it on $field to say which holds."
        }
        return agreed.orEmpty()
    }

    private fun writeSemanticType(attributes: ObjectNode, annotations: List<Annotation>, field: String) {
        val declared = annotations.filter { annotation -> SEMANTIC_TYPES.any { it.isInstance(annotation) } }
        check(declared.size <= 1) {
            "A field has one semantic type: $field declares " +
                "${declared.joinToString(" and ") { "@${it.annotationClass.java.simpleName}" }}."
        }
        when (val annotation = declared.singleOrNull() ?: return) {
            is QueryTemporal -> writeTemporal(attributes, annotation, field)
            is QueryDecimal -> {
                requireScale("@QueryDecimal", field, annotation.scale)
                attributes.putObject(QueryKeywords.DECIMAL_KEYWORD).put("scale", annotation.scale)
            }
            is QueryMoney -> writeMoney(attributes, annotation, field)
            is QueryDuration -> {
                val unit = annotation.unit.name.lowercase()
                attributes.putObject(QueryKeywords.DURATION_KEYWORD).put("unit", unit)
            }
            is QueryReference -> writeReference(attributes, annotation, field)
        }
    }

    private fun writeTemporal(attributes: ObjectNode, annotation: QueryTemporal, field: String) {
        if (annotation.pattern.isEmpty()) {
            attributes.putObject(QueryKeywords.TEMPORAL_KEYWORD).put("unit", annotation.unit.name.lowercase())
            return
        }
        check(annotation.unit == TimeUnit.MILLISECONDS) {
            "@QueryTemporal on $field declares either a unit or a pattern, not both."
        }
        check(annotation.pattern.isNotBlank()) {
            "@QueryTemporal on $field: temporal pattern cannot be blank."
        }
        try {
            DateTimeFormatter.ofPattern(annotation.pattern)
        } catch (invalid: IllegalArgumentException) {
            throw IllegalStateException(
                "@QueryTemporal on $field: invalid pattern [${annotation.pattern}]: ${invalid.message}",
                invalid,
            )
        }
        attributes.putObject(QueryKeywords.TEMPORAL_KEYWORD).put("pattern", annotation.pattern)
    }

    private fun writeMoney(attributes: ObjectNode, annotation: QueryMoney, field: String) {
        val currency = annotation.currency.takeIf { it.isNotEmpty() }
        val currencyField = annotation.currencyField.takeIf { it.isNotEmpty() }
        check((currency == null) != (currencyField == null)) {
            "@QueryMoney on $field names exactly one of currency and currencyField."
        }
        val standardCurrency = currency?.let { standardCurrency(field, it) }
        currencyField?.let {
            check(it.matches(PROPERTY_NAME)) {
                "@QueryMoney on $field: currencyField [$it] must name a sibling property."
            }
        }
        val explicitScale = annotation.scale.takeIf { it != DEFAULT_MONEY_SCALE }
        if (explicitScale == null) {
            check(standardCurrency != null) {
                "@QueryMoney on $field with a currencyField must declare its scale."
            }
            check(standardCurrency.defaultFractionDigits >= 0) {
                "@QueryMoney on $field: currency [$currency] has no standard scale; declare one."
            }
        } else {
            requireScale("@QueryMoney", field, explicitScale)
        }
        attributes.putObject(QueryKeywords.MONEY_KEYWORD).apply {
            currency?.let { put("currency", it) }
            currencyField?.let { put("currencyField", it) }
            explicitScale?.let { put("scale", it) }
        }
    }

    private fun writeReference(attributes: ObjectNode, annotation: QueryReference, field: String) {
        check(annotation.aggregate.matches(AGGREGATE_NAME)) {
            "@QueryReference on $field: aggregate name [${annotation.aggregate}] is invalid."
        }
        val context = annotation.context.takeIf { it.isNotEmpty() }
        context?.let {
            check(it.matches(AGGREGATE_NAME)) {
                "@QueryReference on $field: context name [$it] is invalid."
            }
        }
        attributes.putObject(QueryKeywords.REFERENCE_KEYWORD).apply {
            put("aggregate", annotation.aggregate)
            context?.let { put("context", it) }
        }
    }

    private fun requireScale(annotation: String, field: String, scale: Int) {
        check(scale in 0..MAX_SCALE) {
            "$annotation on $field: numeric scale must be within [0, $MAX_SCALE], but was [$scale]."
        }
    }

    private fun standardCurrency(field: String, code: String): Currency {
        val currency = try {
            Currency.getInstance(code)
        } catch (invalid: IllegalArgumentException) {
            throw IllegalStateException("@QueryMoney on $field: currency [$code] is not an ISO 4217 code.", invalid)
        }
        check(currency.currencyCode == code) {
            "@QueryMoney on $field: currency [$code] is not an ISO 4217 code."
        }
        return currency
    }

    /**
     * `x-wow-text` for a `@QueryText` property: a `String`, or a list or array of them, which no semantic type and no
     * sensitivity also describe. A map's values are matched by their key, a semantic type's values exactly, and a
     * sensitive value's words are what a search would reveal.
     */
    private fun writeText(
        attributes: ObjectNode,
        scope: MemberScope<*, *>,
        annotations: List<Annotation>,
        field: String,
    ) {
        if (annotations.none { it is QueryText }) return
        check(!scope.holdsMap()) { "@QueryText on $field: a map's values are matched by key, not searched by words." }
        check(scope.valueType() == String::class.java) {
            "@QueryText on $field: a text field must have the String JVM type, or be a list or array of String."
        }
        annotations.firstOrNull { annotation -> SEMANTIC_TYPES.any { it.isInstance(annotation) } }?.let { semantic ->
            error(
                "@QueryText on $field: a field of a semantic type (@${semantic.annotationClass.java.simpleName}) is " +
                    "matched exactly, not searched by words."
            )
        }
        check(!attributes.has(QueryKeywords.SENSITIVE_KEYWORD)) {
            "@QueryText on $field: a sensitive field is not searched by words."
        }
        attributes.putObject(QueryKeywords.TEXT_KEYWORD)
    }

    /**
     * `x-wow-sensitive` and `x-wow-mask` of the property: the `@Sensitive` it declares (on the property or an annotation
     * class it carries, in [annotations]), else the one of the [overridden] members, else its value type's. An
     * overridden member's holds: the property may tighten the level and choose the mask, never loosen the level.
     */
    private fun writeSensitive(
        attributes: ObjectNode,
        scope: MemberScope<*, *>,
        annotations: List<Annotation>,
        overridden: List<OverriddenMember>,
        field: String,
    ) {
        KotlinMembers.typeOf(scope)?.heldGenerically()?.let { (wrapper, held) ->
            error(
                "$field holds the sensitive value type ${held.name} through the type parameter of the generic value " +
                    "class ${wrapper.name}, which the schema describes as any value, so no read could mask it: hold " +
                    "${held.simpleName} itself, or a value class that is not generic."
            )
        }
        val keyed = annotations + MapKeys.parameterAnnotationsOf(scope)
        MapKeys.stopOf(valuesOf(scope.type).keys, keyed) { it.sensitiveValueType() != null }
            ?.let { error("$field keys a map by $it") }
        val valueType = scope.valueType()
        val inherited = valueType.sensitiveValueType()
        val declared = sensitivityOf(annotations, overridden, field)
        if (declared != null) {
            check(scope.type.erasedType == String::class.java || inherited != null) {
                "@Sensitive on $field: a sensitive field must have the String JVM type."
            }
            if (inherited != null) {
                check(declared.level >= inherited.level) {
                    "@Sensitive on $field loosens its value type ${valueType.name} from ${inherited.level} to " +
                        "${declared.level}."
                }
            }
        }
        val rule = declared ?: inherited ?: return
        writeSensitiveRule(attributes, rule)
    }

    private fun collectIndexes(scope: MemberScope<*, *>, indexes: List<QueryIndex>, field: String) {
        if (indexes.isEmpty()) return
        val declaringType = scope.declaringType.erasedType
        check(declaringType in states) {
            "@QueryIndex on $field: only a property of an aggregate state class leads a query index; declare it on " +
                "the state class instead, with on = \"state.<path>\"."
        }
        indexes.forEach { index ->
            check(index.on.isEmpty()) {
                "@QueryIndex on $field: the property leads the index, so on stays empty; list further keys in with."
            }
        }
        val path = "state.${scope.schemaPropertyName}"
        propertyIndexes.getOrPut(declaringType, ::linkedMapOf)[path] = indexes.map { PropertyIndex(path, it) }
    }

    /**
     * The class of a property's values ([valuesOf]), and the classes of the keys of the maps that hold them, at any
     * depth; [resolved] the values' type, with its arguments.
     */
    internal data class Values(val type: Class<*>, val keys: List<Class<*>>, val resolved: ResolvedType) {
        /** Whether a map holds the values at any depth. */
        val inMap: Boolean get() = keys.isNotEmpty()
    }

    /** The annotations of one kind a property inherits as a whole: its aliases, its semantic type or its text. */
    private class InheritedKind(val label: String, private val types: List<Class<out Annotation>>) {
        fun declares(annotation: Annotation): Boolean = types.any { it.isInstance(annotation) }
    }

    internal companion object {
        /** Writes `x-wow-sensitive` and `x-wow-mask` onto [attributes] when [type] is a sensitive value type. */
        fun writeSensitiveValueType(attributes: ObjectNode, type: Class<*>) {
            val rule = type.sensitiveValueType() ?: return
            writeSensitiveRule(attributes, rule)
        }

        /** The largest scale a decimal or money field may declare, matching `NumericFormat.MAX_SCALE`. */
        const val MAX_SCALE = 34

        /** The sentinel default of `@QueryMoney.scale` meaning "take the fixed currency's standard fraction digits". */
        const val DEFAULT_MONEY_SCALE = -1

        val PROPERTY_NAME = Regex("^@?[A-Za-z_][A-Za-z0-9_-]*$")
        val AGGREGATE_NAME = Regex("^[A-Za-z0-9_][A-Za-z0-9_.-]*$")

        val SEMANTIC_TYPES = listOf(
            QueryTemporal::class.java,
            QueryDecimal::class.java,
            QueryMoney::class.java,
            QueryDuration::class.java,
            QueryReference::class.java,
        )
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

        /** What a property takes from the members it overrides when it declares none of the kind (`@Sensitive` and `@QueryIndex` aside). */
        private val INHERITED = listOf(
            InheritedKind("@QueryAlias", listOf(QueryAlias::class.java)),
            InheritedKind("A semantic type", SEMANTIC_TYPES),
            InheritedKind("@QueryText", listOf(QueryText::class.java)),
        )

        /**
         * The class the property's values are declared with, unwrapped through maps, collections, sequences, optionals
         * and arrays down to their values: by its Kotlin type (a value class erases to its underlying type on the JVM),
         * else by the JVM's generics as the generator resolved them where the type is used, for a Java field and for a
         * type parameter (`items: List<T>` of a `Box<Code>`), which Kotlin's type leaves unresolved.
         */
        fun MemberScope<*, *>.valueType(): Class<*> = KotlinMembers.typeOf(this)?.valueClass() ?: valuesOf(type).type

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

        /**
         * Whether the property's values are a map's, at any depth of its collections: by its Kotlin type, else, for a
         * Java field and where a type parameter stands in the way, by its type as the generator resolved it.
         */
        fun MemberScope<*, *>.holdsMap(): Boolean {
            var current: KType = KotlinMembers.typeOf(this) ?: return valuesOf(type).inMap
            while (true) {
                val declared = (current.classifier as? KClass<*>)?.java ?: return valuesOf(type).inMap
                if (Map::class.java.isAssignableFrom(declared)) return true
                if (!Iterable::class.java.isAssignableFrom(declared) && !declared.isArray) return false
                current = current.arguments.singleOrNull()?.type ?: return false
            }
        }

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
