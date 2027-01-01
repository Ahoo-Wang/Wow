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
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamWriteConstraints
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.ser.AnyGetterWriter
import tools.jackson.databind.ser.BeanPropertyWriter
import tools.jackson.databind.ser.VirtualBeanPropertyWriter
import tools.jackson.databind.ser.bean.BeanSerializerBase
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Whether what a filter of an event's, a state's or a scheduled command's (`@JsonInclude(CUSTOM)`) leaves out of the JSON
 * [mapper] writes comes back when that is read. A filter is the domain's code: it may leave out a value that is not the
 * one its class gives on construction, and the log would then hold another event than the one decided. The build asks
 * each filter of the values it can make (`CustomInclusionProbe`); this asks it of the value about to be written, before
 * anything is appended.
 *
 * It is asked on every commit: a class that can hold no filter costs a look into a map, and one that can is walked along
 * the members that reach one, no JSON being written of it. Only an object a filter leaves a value of out of is written,
 * alone, read back, and compared in that member, field by field ([SameValues]).
 *
 * An interface or an open class whose subtypes nothing lists counts as holding no filter, unlike in [NegativeScales]:
 * every class that holds one would pay for it, and the JSON of such a value does not name its class.
 */
internal class CustomInclusions(
    private val writer: JsonMapper,
    private val reader: JsonMapper = writer,
) {
    private val roots = ConcurrentHashMap<Class<*>, Plan>()
    private val plans = ConcurrentHashMap<JavaType, Plan>()
    private val members = ConcurrentHashMap<JavaType, List<Member>>()

    /**
     * Fails with a [Misuse.State] when a filter leaves a value of [value], or of what it holds, out of its JSON and the
     * read gives another. The message names the class, the property and the filter, never the value.
     */
    fun requireHeld(value: Any) {
        if (planFor(value.javaClass) !== Plan.None) {
            Walk(value).visit(value, writer.constructType(value.javaClass), depth = 0)
        }
    }

    /** How a value of the class [type] is walked: [Plan.None] where it can hold no filter. */
    fun planFor(type: Class<*>): Plan =
        roots[type] ?: roots.computeIfAbsent(type) { planAt(writer.constructType(it)) }

    private fun planAt(type: JavaType): Plan = plans[type] ?: plans.computeIfAbsent(type, ::planOf)

    private fun planOf(type: JavaType): Plan = try {
        if (Reach().isAt(type)) planWithin(type) else Plan.None
    } catch (_: JacksonException) {
        // Jackson keeps a serializer it failed to resolve, half built. The value's own writing tells what is wrong.
        writer.clearCaches()
        Plan.None
    }

    private fun planWithin(type: JavaType): Plan {
        if (type.isContainerType || type.isReferenceType) return Plan.Items(type.contentType)
        insideOf(type)?.let { return it }
        val anyEntries = anyEntriesOf(type)?.takeIf { Reach().isAt(it.contentType) }
        val walked = membersOf(type).map { member ->
            val listed = Reach().hasListedBelow(member)
            Plan.Step(member, listed || Reach().isDirectBelow(member), listed)
        }.filter { it.goesOn || it.member.value != null || it.member.content != null }
        return if (walked.isEmpty() && anyEntries == null) Plan.None else Plan.Bean(walked, anyEntries)
    }

    /** How a value of [type] gives the one written in its place: a value class's, a `@JsonValue` class's; else null. */
    private fun insideOf(type: JavaType): Plan.Inside? {
        val raw = type.rawClass
        if (raw.isAnnotationPresent(JvmInline::class.java)) {
            val field = raw.declaredFields.first { !Modifier.isStatic(it.modifiers) }
            val held = writer.typeFactory.resolveMemberType(field.genericType, type.bindings)
            return Plan.Inside(held) { if (field.trySetAccessible()) field.get(it) else null }
        }
        if (StateJson.isPlatform(raw)) return null
        val accessor = writer._serializationContext().introspectBeanDescription(type).findJsonValueAccessor()
            ?: return null
        accessor.fixAccess(true)
        return Plan.Inside(accessor.type) { accessor.getValue(it) }
    }

    private fun membersOf(type: JavaType): List<Member> = members[type] ?: members.computeIfAbsent(type, ::describe)

    /** The properties of [type] that [writer] writes and may read back; none of a class it writes otherwise. */
    private fun describe(type: JavaType): List<Member> {
        val context = writer._serializationContext()
        val serializer = context.findValueSerializer(type) as? BeanSerializerBase ?: return emptyList()
        val computed = context.introspectBeanDescription(type).findProperties()
            .filter { it.isComputed() }.mapTo(HashSet()) { it.name }
        return serializer.properties().asSequence().filterIsInstance<BeanPropertyWriter>()
            .filterNot { it is AnyGetterWriter || it is VirtualBeanPropertyWriter || it.name in computed }
            .map { memberOf(it, context) }.toList()
    }

    /** The `@JsonAnyGetter` map entries of [type], when its writer writes one; null otherwise. */
    private fun anyEntriesOf(type: JavaType): AnyEntries? {
        val context = writer._serializationContext()
        if (context.findValueSerializer(type) !is BeanSerializerBase) return null
        val accessor = context.introspectBeanDescription(type).findAnyGetter() ?: return null
        val content = accessor.type.contentType ?: return null
        return AnyEntries(accessor, content)
    }

    private fun memberOf(writer: BeanPropertyWriter, context: SerializationContext): Member {
        val inclusion: JsonInclude.Value? = writer.findPropertyInclusion(context.config, writer.type.rawClass)
        return Member(
            writer,
            filterOf(inclusion?.valueInclusion, inclusion?.valueFilter, context, content = false),
            filterOf(inclusion?.contentInclusion, inclusion?.contentFilter, context, content = true),
        )
    }

    /**
     * The filter of the class [type], made as Jackson makes it: for [content], no class leaves out nulls alone
     * (`MapSerializer`); for a property value, no class omits nothing (`BeanPropertyWriter`).
     */
    private fun filterOf(
        include: JsonInclude.Include?,
        type: Class<*>?,
        context: SerializationContext,
        content: Boolean,
    ): Filter? {
        if (include != JsonInclude.Include.CUSTOM) return null
        if (type == null) return if (content) Filter(null, null, omitsNull = true) else null
        val instance: Any? = context.includeFilterInstance(null, type)
        val omitsNull = if (instance == null) content else context.includeFilterSuppressNulls(instance)
        return Filter(type, instance, omitsNull)
    }

    /** What a value of a type is walked as. */
    internal sealed interface Plan {
        /** It can hold no filter. */
        data object None : Plan

        /** An object, by those of its members that have a filter or lead to one, and any-getter entries if reachable. */
        class Bean(val steps: List<Step>, val anyEntries: AnyEntries? = null) : Plan

        /** A container or a reference of values of the type [content]. */
        class Items(val content: JavaType) : Plan

        /** One written as the value [read] gives, of the type [type]. */
        class Inside(val type: JavaType, val read: (Any) -> Any?) : Plan

        /** A [member]; [goesOn] where what it holds can hold a filter, [hasListedSubtypes] when via `@JsonSubTypes`. */
        class Step(val member: Member, val goesOn: Boolean, val hasListedSubtypes: Boolean = false)
    }

    /** An open object's `@JsonAnyGetter` entries, whose values are declared as [contentType]. */
    internal class AnyEntries(private val accessor: AnnotatedMember, val contentType: JavaType) {
        init {
            accessor.fixAccess(true)
        }

        /** What the any-getter reads of [bean]; [UNREAD] where the getter fails, of which its writing tells. */
        @Suppress("TooGenericExceptionCaught")
        fun of(bean: Any): Any? = try {
            accessor.getValue(bean)
        } catch (_: Exception) {
            UNREAD
        }
    }

    /** A property [writer] writes, with the filter of its [value] and of what that contains, each null for none. */
    internal class Member(private val writer: BeanPropertyWriter, val value: Filter?, val content: Filter?) {
        val name: String get() = writer.name
        val type: JavaType get() = writer.type
        val accessor: AnnotatedMember? get() = writer.member

        /** What the writer reads of [bean]; [UNREAD] where the domain's getter fails, of which its writing tells. */
        @Suppress("TooGenericExceptionCaught")
        fun of(bean: Any): Any? = try {
            writer.get(bean)
        } catch (_: Exception) {
            UNREAD
        }

        /** The filter that leaves [held] out, or an item of it; null for none. */
        fun omitting(held: Any?): Filter? = value?.takeIf { it.omits(held) }
            ?: content?.takeIf { filter -> itemsOf(held).any(filter::omits) }
    }

    /** A filter as Jackson asks it: it equals what it leaves out, and is asked of a null once, for every one. */
    internal class Filter(private val type: Class<*>?, private val instance: Any?, private val omitsNull: Boolean) {
        fun omits(value: Any?): Boolean = if (value == null) omitsNull else instance == value

        override fun toString(): String = type?.name ?: "with no class of its own"
    }

    /** Whether a type can hold a filter: each type is looked at once, whichever way leads to it. */
    private inner class Reach {
        private val context = writer._serializationContext()
        private val config = context.config
        private val introspector = context.annotationIntrospector
        private val met = HashSet<JavaType>()

        fun isAt(type: JavaType): Boolean {
            val raw = type.rawClass
            return when {
                raw.isPrimitive || Enum::class.java.isAssignableFrom(raw) -> false
                JsonNode::class.java.isAssignableFrom(raw) || raw == AggregateRef::class.java -> false
                !met.add(type) -> false
                type.isContainerType || type.isReferenceType -> type.contentType?.let(::isAt) == true
                StateJson.isPlatform(raw) -> type.bindings.typeParameters.any(::isAt)
                else -> isWithin(type) || subtypesOf(type).any(::isAt)
            }
        }

        /** Whether an object of the class [type] itself can; an abstract one is its subtypes' to answer. */
        private fun isWithin(type: JavaType): Boolean {
            if (type.isAbstract) return false
            insideOf(type)?.let { return isAt(it.type) }
            if (anyEntriesOf(type)?.let { isAt(it.contentType) } == true) return true
            return membersOf(type).any { it.value != null || it.content != null || isBelow(it) }
        }

        /** Whether what [member] holds can, where it is written by its class and by no serializer of its own. */
        fun isBelow(member: Member): Boolean = isDirectBelow(member) || hasListedBelow(member)

        fun isDirectBelow(member: Member): Boolean {
            val accessor = member.accessor
            if (accessor != null && isWrittenByItsOwn(accessor)) return false
            return isAt(member.type)
        }

        fun hasListedBelow(member: Member): Boolean {
            val accessor = member.accessor ?: return false
            if (isWrittenByItsOwn(accessor)) return false
            return listedOn(accessor, member.type).any(::isAt)
        }

        /** Converters as [NegativeScales] tells them: one the Kotlin module gives to box a value class is no class. */
        private fun isWrittenByItsOwn(accessor: AnnotatedMember): Boolean =
            introspector.findSerializer(config, accessor) != null ||
                introspector.findSerializationConverter(config, accessor) is Class<*> ||
                introspector.findContentSerializer(config, accessor) != null ||
                introspector.findSerializationContentConverter(config, accessor) != null

        /** The subtypes [type] lists or, sealed, permits, keeping any generic type arguments [type] binds. */
        private fun subtypesOf(type: JavaType): List<JavaType> =
            introspector.findSubtypes(config, context.introspectClassAnnotations(type)).orEmpty()
                .map { it.type }.filter { it != type.rawClass && type.rawClass.isAssignableFrom(it) }
                .map { specialize(type, it) }

        /** The subtypes the property itself lists, specialized against the base element type. */
        private fun listedOn(accessor: AnnotatedMember, memberType: JavaType): List<JavaType> {
            val base = elementTypeOf(memberType)
            return introspector.findSubtypes(config, accessor).orEmpty().map { specialize(base, it.type) }
        }

        private fun elementTypeOf(type: JavaType): JavaType {
            var current = type
            while (current.isContainerType || current.isReferenceType) {
                current = current.contentType ?: break
            }
            return current
        }

        private fun specialize(base: JavaType, sub: Class<*>): JavaType = try {
            writer.typeFactory.constructSpecializedType(base, sub)
        } catch (_: IllegalArgumentException) {
            writer.constructType(sub)
        }
    }

    /** One look at [root]: each object of it once, so one its parts refer back to ends it. */
    private inner class Walk(private val root: Any) {
        private val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        private val rootBack by lazy(LazyThreadSafetyMode.NONE) {
            roundTrip(root, writer.constructType(root.javaClass))
        }

        fun visit(value: Any?, declared: JavaType, depth: Int, forceContainers: Boolean = false) {
            // Nothing deeper is ever written.
            if (value == null || value === UNREAD || depth > StreamWriteConstraints.DEFAULT_MAX_DEPTH) return
            val type = typeOf(value, declared)
            when (val plan = planAt(type)) {
                Plan.None -> if (forceContainers && (type.isContainerType || type.isReferenceType)) {
                    visitItems(value, type.contentType, depth, forceContainers = true)
                }
                is Plan.Items -> visitItems(value, plan.content, depth, forceContainers)
                is Plan.Inside -> visit(plan.read(value), plan.type, depth + 1, forceContainers)
                is Plan.Bean -> if (seen.add(value)) visitObject(value, type, plan, depth)
            }
        }

        private fun visitItems(value: Any, content: JavaType?, depth: Int, forceContainers: Boolean) {
            if (content != null) itemsOf(value).forEach { visit(it, content, depth + 1, forceContainers) }
        }

        private fun visitObject(owner: Any, type: JavaType, plan: Plan.Bean, depth: Int) {
            val back by lazy(LazyThreadSafetyMode.NONE) { roundTrip(owner, type) }
            for (step in plan.steps) {
                val member = step.member
                val held = member.of(owner)
                if (held === UNREAD) continue
                member.omitting(held)?.let { filter ->
                    if (!isHeld(owner, back, member, held)) throw Misuse.State(lost(type, member, filter))
                }
                if (step.goesOn) visit(held, member.type, depth + 1, forceContainers = step.hasListedSubtypes)
            }
            plan.anyEntries?.let { entries ->
                itemsOf(entries.of(owner)).forEach { visit(it, entries.contentType, depth + 1) }
            }
        }

        /**
         * Whether [back], what the JSON of [owner] alone gives, holds what [member] held. When a nested object cannot
         * be read alone, preservation must be proven by comparing the reconstructed [root] field by field; otherwise
         * the commit is refused.
         */
        private fun isHeld(owner: Any, back: Any?, member: Member, held: Any?): Boolean = if (back == null) {
            owner !== root && rootBack?.let { SameValues().areSame(root, it) } == true
        } else {
            SameValues().areSame(held, member.of(back))
        }

        private fun lost(type: JavaType, member: Member, filter: Filter): String =
            "${type.rawClass.name}#${member.name} holds a value that its @JsonInclude(CUSTOM) filter $filter leaves " +
                "out of the JSON, and the class reads another in its place, so neither the log nor a snapshot would " +
                "give back what was decided. Nothing is written. Have the filter leave out only the value the class " +
                "gives the property when the JSON has none, or write the property always."
    }

    /** The type of [value], declared as [declared], with the type arguments that one gives it. */
    private fun typeOf(value: Any, declared: JavaType): JavaType {
        if (declared.rawClass == value.javaClass || declared.isContainerType || declared.isReferenceType) return declared
        return try {
            writer.typeFactory.constructSpecializedType(declared, value.javaClass)
        } catch (_: IllegalArgumentException) {
            // Its class binds the arguments otherwise than it is declared: its own type still has its properties.
            writer.constructType(value.javaClass)
        }
    }

    /** What reading the JSON of [value] gives; null where it is not written or does not read. */
    private fun roundTrip(value: Any, type: JavaType): Any? = try {
        reader.readerFor(type).readValue<Any?>(writer.writerFor(type).writeValueAsString(value))
    } catch (_: JacksonException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        /** What a getter that fails gives: no value, and equal to none. */
        val UNREAD = Any()

        /** The values a container or a reference holds, its nulls among them; none of any other value. */
        fun itemsOf(value: Any?): Collection<Any?> = when (value) {
            is Map<*, *> -> value.values
            is Collection<*> -> value
            is Array<*> -> value.asList()
            is Optional<*> -> listOf(value.orElse(null))
            is AtomicReference<*> -> listOf(value.get())
            else -> emptyList()
        }

        /** Whether this property is a getter alone, which Wow's JSON writes and reads nothing into. */
        fun BeanPropertyDefinition.isComputed(): Boolean =
            hasGetter() && !hasField() && !hasSetter() && !hasConstructorParameter()
    }
}
