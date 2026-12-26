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

import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.annotation.QueryAlias
import me.ahoo.wow.api.query.annotation.QueryIndex
import me.ahoo.wow.api.query.annotation.QueryText
import me.ahoo.wow.manifest.tools.model.Declared
import me.ahoo.wow.manifest.tools.model.DescribedMember
import me.ahoo.wow.manifest.tools.model.KotlinMembers
import me.ahoo.wow.manifest.tools.model.OverriddenMember
import me.ahoo.wow.manifest.tools.model.OverriddenMembers
import me.ahoo.wow.manifest.tools.model.agreed
import me.ahoo.wow.manifest.tools.model.declaration
import me.ahoo.wow.manifest.tools.schema.QueryFieldKeywords.Companion.heldGenerically
import me.ahoo.wow.manifest.tools.schema.QueryFieldKeywords.Companion.valueClass
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.Method
import kotlin.reflect.KClass
import kotlin.reflect.KType

/** A `@QueryIndex` a state property leads: [path] is the property's logical path, `state.<its JSON name>`. */
internal data class PropertyIndex(val path: String, val index: QueryIndex)

/**
 * The JVM type of a property as the query keywords read it: its class [raw], the class [leaf] of its values through
 * its containers, and the classes [keys] of the maps that hold them, at any depth.
 */
internal class HeldType(val raw: Class<*>, val leaf: Class<*>, val keys: List<Class<*>>)

/**
 * Writes the query keywords of a property ([QueryKeywords]), whichever generator describes it, and collects the
 * `@QueryIndex` declarations of the [states] properties.
 */
internal class PropertyKeywords(private val states: Set<Class<*>>) {
    /** The property indexes of each state class, keyed by the property path to collect each field once. */
    private val propertyIndexes = mutableMapOf<Class<*>, MutableMap<String, List<PropertyIndex>>>()

    fun propertyIndexes(state: Class<*>): List<PropertyIndex> = propertyIndexes[state].orEmpty().values.flatten()

    /**
     * The query keywords of the property [member] is, its JVM type [held]: a field, read with its getter's
     * annotations, or the getter of a computed property, and the members it overrides ([OverriddenMembers]):
     * `@Sensitive` of any of them holds, and every other annotation is the property's own when it declares one, else
     * the one the overridden members agree on.
     */
    fun write(attributes: ObjectNode, member: DescribedMember, held: HeldType) {
        val overridden = OverriddenMembers.of(member)
        val own = ownAnnotations(member) { it.annotations.asList() }
        val field = "${member.declaring.name}.${member.name}"
        val annotations = own + INHERITED.flatMap { kind -> inheritedAnnotations(kind, own, overridden, field) }
        writeSensitive(attributes, member, held, own, overridden, field)
        val aliases = annotations.filterIsInstance<QueryAlias>().flatMap { it.value.asList() }.distinct()
        aliases.forEach { alias ->
            check(QueryField.isPath(alias)) {
                "$field declares the alias [$alias], which is no query path: a @QueryAlias value is a full query " +
                    "path, segments joined by dots, each a name (an optional `@`, then a letter or `_` followed by " +
                    "letters, digits, `_` and `-`) or, after the first, an index of digits."
            }
        }
        if (aliases.isNotEmpty()) {
            attributes.putArray(QueryKeywords.ALIAS_KEYWORD).apply { aliases.forEach(::add) }
        }
        SemanticTypes.write(attributes, annotations, field)
        writeText(attributes, member, held, annotations, field)
        // A repeated @QueryIndex is held by its Kotlin-generated container, which getAnnotationsByType unwraps.
        val indexes = ownAnnotations(member) { it.getAnnotationsByType(QueryIndex::class.java).asList() }
            .ifEmpty { inherited("@QueryIndex", field, overridden) { it.indexes } }
        collectIndexes(member, indexes, field)
    }

    /**
     * Collects [read] from [member]'s field and all of its getters ([DescribedMember.getters]), merging equal
     * annotations copied by `javac` onto both a Java record component's backing field and its canonical accessor.
     */
    private fun <T : Annotation> ownAnnotations(
        member: DescribedMember,
        read: (AnnotatedElement) -> List<T>,
    ): List<T> {
        val held = member.field ?: return read(member.member as Method)
        val fieldAnnotations = read(held)
        val recordAccessor = KotlinMembers.recordAccessorOf(member.declaring, held.name)
        val getters = member.getters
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

    /**
     * `x-wow-text` for a `@QueryText` property: a `String`, or a list or array of them, which no semantic type and no
     * sensitivity also describe. A map's values are matched by their key, a semantic type's values exactly, and a
     * sensitive value's words are what a search would reveal.
     */
    private fun writeText(
        attributes: ObjectNode,
        member: DescribedMember,
        held: HeldType,
        annotations: List<Annotation>,
        field: String,
    ) {
        if (annotations.none { it is QueryText }) return
        check(!holdsMap(member, held)) {
            "@QueryText on $field: a map's values are matched by key, not searched by words."
        }
        check(valueTypeOf(member, held) == String::class.java) {
            "@QueryText on $field: a text field must have the String JVM type, or be a list or array of String."
        }
        val semantic = annotations.firstOrNull { annotation -> SemanticTypes.TYPES.any { it.isInstance(annotation) } }
        check(semantic == null) {
            "@QueryText on $field: a field of a semantic type (@${semantic?.annotationClass?.java?.simpleName}) is " +
                "matched exactly, not searched by words."
        }
        check(!attributes.has(QueryKeywords.SENSITIVE_KEYWORD)) {
            "@QueryText on $field: a sensitive field is not searched by words."
        }
        attributes.putObject(QueryKeywords.TEXT_KEYWORD)
    }

    /**
     * `x-wow-sensitive` and `x-wow-mask` of the property: the `@Sensitive` it declares (on the property or an
     * annotation class it carries, in [annotations]), else the one of the [overridden] members, else its value type's.
     * An overridden member's holds: the property may tighten the level and choose the mask, never loosen the level.
     */
    private fun writeSensitive(
        attributes: ObjectNode,
        member: DescribedMember,
        held: HeldType,
        annotations: List<Annotation>,
        overridden: List<OverriddenMember>,
        field: String,
    ) {
        member.kotlinType?.heldGenerically()?.let { (wrapper, sensitive) ->
            error(
                "$field holds the sensitive value type ${sensitive.name} through the type parameter of the generic " +
                    "value class ${wrapper.name}, which the schema describes as any value, so no read could mask it: " +
                    "hold ${sensitive.simpleName} itself, or a value class that is not generic."
            )
        }
        val keyed = annotations + MapKeys.parameterAnnotationsOf(member)
        MapKeys.stopOf(held.keys, keyed) { it.sensitiveValueType() != null }
            ?.let { error("$field keys a map by $it") }
        val valueType = valueTypeOf(member, held)
        val inherited = valueType.sensitiveValueType()
        val declared = sensitivityOf(annotations, overridden, field)
        if (declared != null) {
            check(held.raw == String::class.java || inherited != null) {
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

    private fun collectIndexes(member: DescribedMember, indexes: List<QueryIndex>, field: String) {
        if (indexes.isEmpty()) return
        val declaringType = member.declaring
        check(declaringType in states) {
            "@QueryIndex on $field: only a property of an aggregate state class leads a query index; declare it on " +
                "the state class instead, with on = \"state.<path>\"."
        }
        indexes.forEach { index ->
            check(index.on.isEmpty()) {
                "@QueryIndex on $field: the property leads the index, so on stays empty; list further keys in with."
            }
        }
        val path = "state.${member.schemaName}"
        propertyIndexes.getOrPut(declaringType, ::linkedMapOf)[path] = indexes.map { PropertyIndex(path, it) }
    }

    /** The annotations of one kind a property inherits as a whole: its aliases, its semantic type or its text. */
    private class InheritedKind(val label: String, private val types: List<Class<out Annotation>>) {
        fun declares(annotation: Annotation): Boolean = types.any { it.isInstance(annotation) }
    }

    private companion object {
        /**
         * What a property takes from the members it overrides when it declares none of the kind (`@Sensitive` and
         * `@QueryIndex` aside).
         */
        private val INHERITED = listOf(
            InheritedKind("@QueryAlias", listOf(QueryAlias::class.java)),
            InheritedKind("A semantic type", SemanticTypes.TYPES),
            InheritedKind("@QueryText", listOf(QueryText::class.java)),
        )

        /**
         * The class the property's values are declared with, unwrapped through maps, collections, sequences, optionals
         * and arrays down to their values: by its Kotlin type (a value class erases to its underlying type on the JVM),
         * else by the JVM's generics as the generator resolved them where the type is used, for a Java field and for a
         * type parameter (`items: List<T>` of a `Box<Code>`), which Kotlin's type leaves unresolved.
         */
        fun valueTypeOf(member: DescribedMember, held: HeldType): Class<*> =
            member.kotlinType?.valueClass() ?: held.leaf

        /**
         * Whether the property's values are a map's, at any depth of its collections: by its Kotlin type, else, for a
         * Java field and where a type parameter stands in the way, by its type as the generator resolved it.
         */
        fun holdsMap(member: DescribedMember, held: HeldType): Boolean {
            var current: KType = member.kotlinType ?: return held.keys.isNotEmpty()
            while (true) {
                val declared = (current.classifier as? KClass<*>)?.java ?: return held.keys.isNotEmpty()
                if (Map::class.java.isAssignableFrom(declared)) return true
                if (!Iterable::class.java.isAssignableFrom(declared) && !declared.isArray) return false
                current = current.arguments.singleOrNull()?.type ?: return false
            }
        }
    }
}
