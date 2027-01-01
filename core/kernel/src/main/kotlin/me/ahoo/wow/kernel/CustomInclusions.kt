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

package me.ahoo.wow.kernel

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.AnnotationIntrospector
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.exc.InvalidDefinitionException
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.NopAnnotationIntrospector
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.util.Converter
import java.lang.reflect.Modifier
import java.time.ZoneId
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Whether what a filter of an event's, a state's or a scheduled command's (`@JsonInclude(CUSTOM)`) leaves out of the JSON
 * [writer] writes comes back when [reader] reads that. A filter is the domain's code: it may leave out a value that is
 * not the one its class gives on construction, and the log would then hold another event than the one decided. The build
 * asks each filter of the values it can make (`CustomInclusionProbe`); this asks it of the value about to be written,
 * before anything is appended.
 *
 * Jackson itself is asked, and nothing of it is imitated: the value is written as it is stored, and once more with every
 * `CUSTOM` mark switched off. Where the two texts are one, no filter left anything out. Where they differ, the stored
 * one is read back whole, by the reader of the value's own class, and nothing is lost when that gives the value
 * ([SameValues]), or what the other text gives: then what differs from the value is no filter's doing, such as the region
 * of a `ZonedDateTime`, which no JSON of Wow's holds.
 *
 * It is asked on every commit, and a class that provably holds no filter costs a look into a map ([mayHoldFilter]). Any
 * other is written the two times.
 */
internal class CustomInclusions(
    private val writer: JsonMapper,
    private val reader: JsonMapper = writer,
) {
    private val looked = ConcurrentHashMap<Class<*>, Boolean>()

    /** Each `CUSTOM` mark of a class written so far, by the member or the class it stands on. */
    private val marks = ConcurrentHashMap<Annotated, JsonInclude.Value>()

    /** Writes as [writer] does, and what every filter leaves out as well; it notes each mark it meets. */
    private val unfiltered: JsonMapper by lazy {
        writerWithout { place, mark ->
            marks[place] = mark
            true
        }
    }

    /** The mapper that writes as [writer] does but for the one mark, by where that stands. */
    private val restoring = ConcurrentHashMap<Annotated, JsonMapper>()

    /**
     * Verifies [value] against any `CUSTOM` filter and returns the value to carry onward together with its exact
     * verified JSON text (null when the class provably holds no filter or writing failed). When [value] carries a
     * non-Collection [Iterable] (which may be single-pass), the single unfiltered writing is decoded once into a
     * repeatable copy so neither encoding nor evolving sees a drained iterator.
     */
    fun verifiedTextOf(value: Any): Pair<Any, String?> {
        val type = value.javaClass
        if (!mayHoldFilter(type)) return value to null
        val firstWhole = textOf(unfiltered, value)
        val probe = if (firstWhole != null && hasNonCollectionIterable(value)) {
            readOf(firstWhole, type) ?: value
        } else {
            value
        }
        if (firstWhole != null && marks.isEmpty()) return probe to firstWhole
        val written = textOf(writer, probe) ?: firstWhole?.let { textOf(writer, probe) }
        if (written == null) {
            if (firstWhole != null) throw Misuse.State(refusalOf(listOf(type.name)))
            return probe to null
        }
        val whole = firstWhole ?: textOf(unfiltered, probe)
        if (written == whole) return probe to written
        val back = readOf(written, type)
        if (!isHeld(probe, type, back, whole)) throw Misuse.State(lost(probe, written, back))
        return probe to written
    }

    /** Whether [root] holds any [Iterable] that is not a [Collection] or [JsonNode] (so may be single-pass). */
    private fun hasNonCollectionIterable(root: Any): Boolean {
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val stack = ArrayDeque<Any>()
        val push: (Any?) -> Unit = { item -> if (item != null && seen.add(item)) stack += item }
        push(root)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            if (cur is Iterable<*> && cur !is Collection<*> && cur !is JsonNode) return true
            pushChildren(cur, push)
        }
        return false
    }

    private fun pushChildren(cur: Any, push: (Any?) -> Unit) {
        when {
            cur is Collection<*> -> cur.forEach(push)
            cur is Map<*, *> -> cur.forEach { (k, v) ->
                push(k)
                push(v)
            }
            cur.javaClass.isArray -> for (i in 0 until java.lang.reflect.Array.getLength(cur)) {
                push(java.lang.reflect.Array.get(cur, i))
            }
            !StateJson.isPlatform(cur.javaClass) -> generateSequence<Class<*>>(cur.javaClass) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .filterNot { Modifier.isStatic(it.modifiers) || Lazy::class.java.isAssignableFrom(it.type) }
                .forEach { if (it.trySetAccessible()) push(it.get(cur)) }
        }
    }

    /**
     * Fails with a [Misuse.State] when a filter leaves a value of [value], or of what it holds, out of its JSON and the
     * read gives another ([lossOf]). [kept] is the JSON already written for [value], where known.
     */
    fun requireHeld(value: Any, kept: String? = null) {
        lossOf(value, kept)?.let { throw Misuse.State(it) }
    }

    /**
     * How a filter loses a value of [value], or of what it holds; null where none does. It names the class, the property
     * and the filter, never the value. [kept] is the JSON that is stored of it, where that is not the writer's own. What
     * is not written is no loss of a filter's: its own writing tells of it.
     */
    fun lossOf(value: Any, kept: String? = null): String? {
        val type = value.javaClass
        if (!mayHoldFilter(type)) return null
        // First, since it is the one that notes the marks.
        val firstWhole = textOf(unfiltered, value)
        if (firstWhole != null && marks.isEmpty()) return null
        val written = kept ?: textOf(writer, value) ?: firstWhole?.let { textOf(writer, value) }
        if (written == null) return if (firstWhole != null) refusalOf(listOf(type.name)) else null
        val whole = firstWhole ?: textOf(unfiltered, value)
        if (written == whole) return null
        val back = readOf(written, type)
        if (isHeld(value, type, back, whole)) return null
        return lost(value, if (kept != null) textOf(writer, value) ?: written else written, back)
    }

    private fun isHeld(value: Any, type: Class<*>, back: Any?, whole: String?): Boolean = back != null &&
        (SameValues().areSame(value, back) || whole != null && SameValues().areSame(readOf(whole, type), back))

    /**
     * Whether a value of the class [type] can hold a filter: false only where that is proven, by what Jackson says of
     * the class without building anything of it. A look that fails proves nothing, and is not kept.
     */
    fun mayHoldFilter(type: Class<*>): Boolean = looked[type] ?: try {
        Reach().isOf(writer.constructType(type)).also { looked[type] = it }
    } catch (_: JacksonException) {
        true
    } catch (_: IllegalArgumentException) {
        true
    }

    /**
     * The loss of [value], [written] without what some filter left out and read [back] as another: named are the filters
     * whose values, written again, change what is read, or, where no reading tells, each that left one out. Null where
     * none did.
     */
    private fun lost(value: Any, written: String, back: Any?): String {
        val type = value.javaClass
        val omitting = marks.keys.map { it to textOf(writerRestoring(it), value) }.filter { (_, text) -> text != written }
        val losing = omitting.filter { (_, text) ->
            text != null && !SameValues().areSame(readOf(text, type), back)
        }
        val named = losing.ifEmpty { omitting }.map { (place, _) -> nameOf(place) }.distinct().sorted()
        return refusalOf(named.ifEmpty { listOf(type.name) })
    }

    private fun refusalOf(named: List<String>): String =
        "An @JsonInclude(CUSTOM) filter leaves a value out of the JSON, and its class reads another in its " +
            "place: ${named.joinToString()}. So neither the log nor a snapshot would give back what was decided, and " +
            "nothing is written. Have the filter leave out only the value the class gives the property when the JSON " +
            "has none, or write the property always."

    /** The mark at [place] as a refusal names it: by its class, its property where it is a property's, and its filters. */
    private fun nameOf(place: Annotated): String {
        val mark = marks.getValue(place)
        val filters = listOfNotNull(
            mark.valueFilter?.name?.takeIf { mark.valueInclusion == JsonInclude.Include.CUSTOM },
            (mark.contentFilter?.name ?: NO_CLASS).takeIf { mark.contentInclusion == JsonInclude.Include.CUSTOM },
        )
        val at = when (place) {
            is AnnotatedMember -> "${place.declaringClass.name}#${propertyOf(place)}"
            else -> place.rawType.name
        }
        return "$at (filter ${filters.joinToString(" and ")})"
    }

    /** The property [member] is written as; its own name where it is none, as an any-getter. */
    private fun propertyOf(member: AnnotatedMember): String = writer._serializationContext()
        .introspectBeanDescription(writer.constructType(member.declaringClass))
        .findProperties().firstOrNull { it.accessor == member }?.name ?: member.name

    private fun writerRestoring(place: Annotated): JsonMapper =
        restoring.computeIfAbsent(place) { one -> writerWithout { other, _ -> other == one } }

    /** A mapper that writes as [writer] does, each `CUSTOM` mark that [isOff] says leaving nothing out. */
    private fun writerWithout(isOff: (Annotated, JsonInclude.Value) -> Boolean): JsonMapper {
        val declared = writer.serializationConfig().annotationIntrospector
        return writer.rebuild().addModule(
            object : SimpleModule("wow-custom-inclusions") {
                override fun setupModule(context: SetupContext) {
                    super.setupModule(context)
                    context.insertAnnotationIntrospector(MarksOff(declared, isOff))
                }
            },
        ).build()
    }

    /** What [mapper] writes of [value]; null where it writes nothing. */
    private fun textOf(mapper: JsonMapper, value: Any): String? = try {
        mapper.writeValueAsString(value)
    } catch (failure: JacksonException) {
        if (isOfClass(failure)) mapper.clearCaches()
        null
    } catch (_: IllegalArgumentException) {
        mapper.clearCaches()
        null
    }

    /**
     * Whether [failure] is of a class, not of a value of it: Jackson then keeps the serializer it failed to resolve, half
     * built, and the next value would be written by that. One of a value is met below a property, and costs no caches.
     */
    private fun isOfClass(failure: JacksonException): Boolean = failure.path.isNullOrEmpty() ||
        generateSequence<Throwable>(failure) { it.cause }.take(16).any { it is InvalidDefinitionException }

    /** What reading [text] as a [type] gives; null where it does not read. */
    private fun readOf(text: String, type: Class<*>): Any? = try {
        reader.readerFor(type).readValue<Any?>(text)
    } catch (_: JacksonException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    /** Has each `CUSTOM` mark that [declared] finds, and [isOff] says, leave nothing out; any other stays as it is. */
    private class MarksOff(
        private val declared: AnnotationIntrospector,
        private val isOff: (Annotated, JsonInclude.Value) -> Boolean,
    ) : NopAnnotationIntrospector() {
        override fun findPropertyInclusion(config: MapperConfig<*>, ann: Annotated): JsonInclude.Value {
            val mark: JsonInclude.Value? = declared.findPropertyInclusion(config, ann)
            return if (mark != null && mark.isCustom() && isOff(ann, mark)) {
                JsonInclude.Value.construct(always(mark.valueInclusion), always(mark.contentInclusion))
            } else {
                JsonInclude.Value.empty()
            }
        }

        private fun always(include: JsonInclude.Include?): JsonInclude.Include =
            if (include == JsonInclude.Include.CUSTOM) JsonInclude.Include.ALWAYS else JsonInclude.Include.USE_DEFAULTS
    }

    /**
     * Whether a type can hold a filter. Whatever the types do not tell can: a class that may be extended, one written by
     * a serializer or a converter of the domain's own, and one that writes names it does not declare.
     */
    private inner class Reach {
        private val context = writer._serializationContext()
        private val config = context.config
        private val introspector = context.annotationIntrospector

        /** The types declared on the way to the one answer: met again, one is answered where it was met first. */
        private val met = HashSet<JavaType>()

        /** Whether a value of the class [type] itself can, of no class that extends it. */
        fun isOf(type: JavaType): Boolean = isOfPlatform(type) ?: isWithin(type)

        /** Whether a value declared as [type] can. */
        private fun isAt(type: JavaType): Boolean {
            isOfPlatform(type)?.let { return it }
            val modifiers = type.rawClass.modifiers
            return when {
                !met.add(type) -> false
                type.rawClass.isSealed ->
                    type.rawClass.permittedSubclasses.any { isAt(specialized(type, it)) } ||
                        !Modifier.isAbstract(modifiers) && isWithin(type)
                else -> !Modifier.isFinal(modifiers) || isWithin(type)
            }
        }

        /** The answer of a type that is no class of the domain's; null of one that is. */
        private fun isOfPlatform(type: JavaType): Boolean? {
            val raw = type.rawClass
            return when {
                raw.isPrimitive -> false
                Enum::class.java.isAssignableFrom(raw) -> isOfEnum(raw)
                JsonNode::class.java.isAssignableFrom(raw) || raw == AggregateRef::class.java -> false
                type.isArrayType -> isAt(type.contentType)
                raw == Iterable::class.java ->
                    type.findTypeParameters(Iterable::class.java).firstOrNull()?.let(::isAt) ?: true
                !StateJson.isPlatform(raw) -> null
                // An `Any` or a `Comparable` may be of any class, where a `List` is written as its items.
                !type.isContainerType && !type.isReferenceType && isOpen(raw) -> true
                else -> (type.bindings.typeParameters + listOfNotNull(type.contentType)).any { isAt(it) }
            }
        }

        private fun isOfEnum(raw: Class<*>): Boolean =
            !StateJson.isPlatform(raw) && isWithin(writer.constructType(if (raw.isEnum) raw else raw.superclass))

        private fun isOpen(raw: Class<*>): Boolean =
            (raw == Any::class.java || Modifier.isAbstract(raw.modifiers)) && raw != ZoneId::class.java

        private fun isWithin(type: JavaType): Boolean {
            if (type.isContainerType || type.isReferenceType) return true
            val annotated = context.introspectClassAnnotations(type)
            val description = context.introspectBeanDescription(type, annotated)
            val value = description.findJsonValueAccessor()
            return when {
                introspector.findSerializer(config, annotated) != null -> true
                introspector.findSerializationConverter(config, annotated) != null -> true
                introspector.findPropertyInclusion(config, annotated).isCustom() -> true
                description.findAnyGetter() != null || annotated.getAnnotation(JsonAppend::class.java) != null -> true
                type.rawClass.isAnnotationPresent(JvmInline::class.java) -> isWithinValueClass(type)
                value != null -> isAt(value)
                type.rawClass.isEnum -> false
                else -> description.findProperties().mapNotNull { it.accessor }.any { isAt(it) }
            }
        }

        /** Of a value class, which is written as what it holds, or as a `@JsonValue` function of it gives. */
        private fun isWithinValueClass(type: JavaType): Boolean =
            type.rawClass.declaredMethods.any { it.isAnnotationPresent(JsonValue::class.java) } ||
                type.rawClass.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }
                    .any { isAt(writer.typeFactory.resolveMemberType(it.genericType, type.bindings)) }

        /** Of the property read by [member]. A converter instance may be Kotlin's value-class boxer; check its boxed class. */
        private fun isAt(member: AnnotatedMember): Boolean =
            introspector.findPropertyInclusion(config, member).isCustom() ||
                introspector.findSerializer(config, member) != null ||
                isConverted(introspector.findSerializationConverter(config, member)) ||
                introspector.findContentSerializer(config, member) != null ||
                introspector.findSerializationContentConverter(config, member) != null ||
                isAt(member.type)

        private fun isConverted(converter: Any?): Boolean = when (converter) {
            null -> false
            is Class<*> -> true
            is Converter<*, *> -> runCatching {
                converter.javaClass.getMethod("getBoxedClass").invoke(converter) as? Class<*>
            }.getOrNull()?.let { isAt(writer.constructType(it)) } ?: true
            else -> true
        }

        private fun specialized(base: JavaType, subtype: Class<*>): JavaType = try {
            writer.typeFactory.constructSpecializedType(base, subtype)
        } catch (_: IllegalArgumentException) {
            writer.constructType(subtype)
        }
    }

    private companion object {
        const val NO_CLASS = "with no class of its own"

        fun JsonInclude.Value?.isCustom(): Boolean = this != null &&
            (valueInclusion == JsonInclude.Include.CUSTOM || contentInclusion == JsonInclude.Include.CUSTOM)
    }
}
