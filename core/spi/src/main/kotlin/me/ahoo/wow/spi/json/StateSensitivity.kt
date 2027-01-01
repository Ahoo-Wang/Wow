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

package me.ahoo.wow.spi.json

import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.annotation.MaskStrategy
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.wire.WireNames
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.TreeMap
import java.util.TreeSet
import java.util.stream.BaseStream
import kotlin.reflect.KClass
import kotlin.reflect.KProperty1
import kotlin.reflect.KType
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter

/**
 * Which values of a state's JSON a read masks, how, and which it leaves out, as one text ([textOf]) whose hash is the
 * state's sensitivity fingerprint ([fingerprintOf], [StateJson.sensitivityFingerprint]). It stands beside the
 * fingerprint of the JSON's shape ([StateJson.fingerprint]), which no `@Sensitive` changes: a value that becomes
 * sensitive leaves every snapshot as it is, and a copy written by the rules of before no longer is one to keep.
 *
 * The text is made from [Place]s, so what describes a state in another way than its class gives the same one: the
 * Manifest's schema, which names by `$ref` what a class holds, or holds it in place. It tells only what a reader of
 * the JSON can tell: the paths that lead to a masked or a left out value, each with its rule. A path runs through a
 * property by its JSON name ([property]), an array's elements ([ITEMS]) and a map's values ([VALUES]). Descriptions of
 * one state differ in where they begin a type again and in what they name, never in those paths, however many a
 * recursive type has; so the text is of the smallest automaton that takes them, its states numbered from the root by
 * the names of the steps. A state without such a value has the empty text.
 *
 * - A rule declared on a value that holds others, a list or a map, is the rule of each value in it.
 * - Of two rules on one value, its property's and its type's, the outer one holds: a property may only tighten.
 * - Below a value that is left out nothing is told, nor its own rule: it is never given.
 */
@InternalWowApi
object StateSensitivity {
    /** The step from an array to its elements, whatever their position. */
    const val ITEMS: String = "[]"

    /** The step from a map to its values, whatever their key. */
    const val VALUES: String = "{}"

    /** The label of a value no read answers. */
    private const val LEFT_OUT = "writeOnly"

    /** The step from an object to its property of the JSON [name]. */
    fun property(name: String): String = ".$name"

    /**
     * The rule of a value masked at [level], a sensitivity's wire name, keeping [keepPrefix] leading and [keepSuffix]
     * trailing characters, or by [strategy], the binary name of a mask strategy's class.
     */
    fun ruleOf(level: String, keepPrefix: Int = 0, keepSuffix: Int = 0, strategy: String? = null): String =
        if (strategy == null) "$level keep $keepPrefix $keepSuffix" else "$level strategy $strategy"

    /** The rule of a value at [level] a read answers as `null`. */
    fun redacted(level: String): String = "$level redact"

    /**
     * A place of a state's JSON as one description of it tells it. Two that are equal describe the same values: a
     * recursive type comes back to an equal place.
     */
    @InternalWowApi
    interface Place {
        /** The rule ([ruleOf]) declared here, of the value here or of each value in it; null for none. */
        val rule: String?

        /** Whether it is a property a client sends and no read answers. */
        val isLeftOut: Boolean

        /** What describes the same value besides: what a reference names, each alternative of a polymorphic value. */
        val alike: List<Place>

        /** What the value here holds, each by its step: a [property], [ITEMS] or [VALUES]. */
        val held: List<Pair<String, Place>>
    }

    /** The fingerprint of the state whose JSON's root is [root]: 16 hex characters, as [StateJson.fingerprint] has. */
    fun fingerprintOf(root: Place): String = StateJson.fingerprintOf(textOf(root))

    /** The text [fingerprintOf] hashes. */
    fun textOf(root: Place): String = Automaton(root).text()

    /** A [place] met where the rule [rule] holds, declared around it or by itself. */
    private data class At(val place: Place, val rule: String?)

    /** The paths from [root], as an automaton whose states are the sets of places one path leads to. */
    private class Automaton(root: Place) {
        private val numbers = HashMap<Set<At>, Int>()
        private val states = ArrayList<Set<At>>()
        private val labels = ArrayList<String>()
        private val steps = ArrayList<Map<String, Int>>()

        init {
            numberOf(setOf(At(root, null)))
            // Each state adds those its steps lead to, until there is no new one.
            while (labels.size < states.size) {
                val here = states[labels.size]
                labels += labelOf(here)
                steps += stepsOf(here)
            }
        }

        private fun numberOf(places: Set<At>): Int {
            val all = withAlike(places)
            return numbers.getOrPut(all) {
                states.add(all)
                states.size - 1
            }
        }

        /** [places] and every place alike to one, each with the rule that holds there: the outer one's, else its own. */
        private fun withAlike(places: Set<At>): Set<At> {
            val found = LinkedHashSet<At>()
            val left = ArrayDeque(places)
            while (left.isNotEmpty()) {
                val (place, outer) = left.removeFirst()
                val rule = outer ?: place.rule
                if (found.add(At(place, rule)) && !place.isLeftOut) {
                    place.alike.forEach { left += At(it, rule) }
                }
            }
            return found
        }

        /** What a read makes of the value at [places]: its rules, each once, where it holds no other value. */
        private fun labelOf(places: Set<At>): String {
            if (places.any { it.place.isLeftOut }) return LEFT_OUT
            return places.filter { it.place.held.isEmpty() && it.place.alike.isEmpty() }
                .mapNotNullTo(TreeSet<String>()) { it.rule }
                .joinToString("|")
        }

        private fun stepsOf(places: Set<At>): Map<String, Int> {
            if (places.any { it.place.isLeftOut }) return emptyMap()
            val next = TreeMap<String, MutableSet<At>>()
            places.forEach { at ->
                at.place.held.forEach { (step, place) ->
                    val rule = at.rule.takeIf { step == ITEMS || step == VALUES }
                    next.getOrPut(step) { LinkedHashSet() } += At(place, rule)
                }
            }
            return next.mapValues { (_, reached) -> numberOf(reached) }
        }

        /** The states from which a path leads to a value with a label. */
        private fun marked(): Set<Int> {
            val marked = labels.indices.filterTo(HashSet()) { labels[it].isNotEmpty() }
            do {
                val more = labels.indices.filter { it !in marked && steps[it].values.any(marked::contains) }
                marked += more
            } while (more.isNotEmpty())
            return marked
        }

        /** The class of each of [marked]: two states are of one when the same paths lead from both to the same labels. */
        private fun classesOf(marked: Set<Int>): Map<Int, Int> {
            var classes = marked.associateWith { 0 }
            var count = 0
            while (true) {
                val found = HashMap<Any, Int>()
                val next = marked.associateWith { state ->
                    val reached = steps[state].filterValues { it in marked }.mapValues { classes.getValue(it.value) }
                    found.getOrPut(Triple(classes.getValue(state), labels[state], reached)) { found.size }
                }
                if (found.size == count) return next
                classes = next
                count = found.size
            }
        }

        fun text(): String {
            val marked = marked()
            if (0 !in marked) return ""
            val classes = classesOf(marked)
            val order = LinkedHashMap<Int, Int>().apply { put(classes.getValue(0), 0) }
            val written = arrayListOf(0)
            val lines = ArrayList<String>()
            while (lines.size < written.size) {
                val state = written[lines.size]
                val reached = steps[state].filterValues { it in marked }.map { (step, to) ->
                    val number = order.getOrPut(classes.getValue(to)) {
                        written += to
                        order.size
                    }
                    "${sized(step)}>$number"
                }
                lines += (listOf(sized(labels[state])) + reached).joinToString(" ")
            }
            return lines.joinToString("\n")
        }

        /** [text] with its length before it, so that no name reads as another text. */
        private fun sized(text: String): String = "${text.length}:$text"
    }
}

/**
 * The places of a state's JSON as [mapper] writes its class ([of]), with what `@Sensitive` declares there:
 * - of a property: on its field or getter (directly or via a meta-annotation), else on an overridden supertype member.
 *   A Java getter's field is the one [mapper] joins it to in the written type, else the nearest of its name there;
 * - of a value type (Kotlin value class or `@JsonValue` type): on the class, else on that member, unwrapping nested
 *   value types.
 *
 * Written properties, subtypes and type ids follow [StateShape]; properties read but not written are left out.
 */
internal class StatePlaces(private val mapper: JsonMapper) {
    private val shape = StateShape(mapper)
    private val context = shape.context
    private val valuePlaces = HashMap<Triple<StateShape.TypeKey, StateShape.Position, Boolean>, ValuePlace>()
    private val propertyPlaces = HashMap<PropertyKey, PropertyPlace>()
    private val properties = HashMap<StateShape.TypeKey, List<BeanPropertyDefinition>>()

    fun of(type: Class<*>): StateSensitivity.Place = valuePlace(mapper.constructType(type), StateShape.Position.PLAIN)

    private fun valuePlace(declared: JavaType, position: StateShape.Position, alt: Boolean = false): ValuePlace {
        val type = shape.unwrapRecursive(declared)
        return valuePlaces.getOrPut(Triple(shape.typeKey(type), position, alt)) { ValuePlace(type, position, alt) }
    }

    private fun propertyPlace(owner: JavaType, property: BeanProperty): PropertyPlace {
        val key = PropertyKey(shape.typeKey(owner), property.member, property.name, shape.typeKey(property.type))
        return propertyPlaces.getOrPut(key) { PropertyPlace(owner, property) }
    }

    private data class PropertyKey(
        val owner: StateShape.TypeKey,
        val member: AnnotatedMember?,
        val name: String,
        val type: StateShape.TypeKey,
    )

    /** What a place is alike to, and what it holds. */
    private class Parts(
        val alike: List<StateSensitivity.Place> = emptyList(),
        val held: List<Pair<String, StateSensitivity.Place>> = emptyList(),
    )

    /** A value of the type [type] at [position]; [isAlternative] when it is one of a polymorphic value's. */
    private inner class ValuePlace(
        private val type: JavaType,
        position: StateShape.Position,
        isAlternative: Boolean = false,
    ) : StateSensitivity.Place {
        private val parts by lazy(LazyThreadSafetyMode.NONE) {
            val union = if (isAlternative) null else shape.unionOf(type, position)
            if (union == null) bodyOf(type, position) else alternativesOf(union, type, position)
        }

        override val rule: String? by lazy(LazyThreadSafetyMode.NONE) { ruleOfType(type) }
        override val isLeftOut: Boolean get() = false
        override val alike: List<StateSensitivity.Place> get() = parts.alike
        override val held: List<Pair<String, StateSensitivity.Place>> get() = parts.held
    }

    /** The value of the [property] that [owner] writes, with what the property itself declares. */
    private inner class PropertyPlace(owner: JavaType, property: BeanProperty) : StateSensitivity.Place {
        private val member: AnnotatedMember? = property.member

        override val rule: String? by lazy(LazyThreadSafetyMode.NONE) { member?.let { ruleOfMember(it, owner) } }
        override val isLeftOut: Boolean get() = false
        override val alike: List<StateSensitivity.Place> by lazy(LazyThreadSafetyMode.NONE) {
            // The JVM holds a value class as what it wraps: the Kotlin property still names it.
            val type = member?.let { valueClassOf(kotlinPropertyOf(it.member)?.returnType) }
                ?.let { mapper.constructType(it) } ?: property.type
            listOf(valuePlace(type, member?.let(shape::positionOf) ?: StateShape.Position.PLAIN))
        }
        override val held: List<Pair<String, StateSensitivity.Place>> get() = emptyList()
    }

    /** A property that is read and not written. */
    private object LeftOut : StateSensitivity.Place {
        override val rule: String? get() = null
        override val isLeftOut: Boolean get() = true
        override val alike: List<StateSensitivity.Place> get() = emptyList()
        override val held: List<Pair<String, StateSensitivity.Place>> get() = emptyList()
    }

    private fun alternativesOf(union: StateShape.Union, type: JavaType, position: StateShape.Position): Parts {
        val bodies = union.alternatives.map { alternative ->
            val at = if (alternative.type == type.rawClass) position else StateShape.Position.PLAIN
            alternative.id to valuePlace(shape.specialized(type, alternative.type), at, alt = true)
        }
        return when {
            union.where.startsWith(JsonTypeInfo.As.WRAPPER_OBJECT.name) ->
                Parts(held = bodies.map { (id, body) -> StateSensitivity.property(id.orEmpty()) to body })
            union.where.startsWith(JsonTypeInfo.As.WRAPPER_ARRAY.name) ->
                Parts(held = bodies.map { (_, body) -> StateSensitivity.ITEMS to body })
            else -> Parts(alike = bodies.map { it.second })
        }
    }

    /** What a value written as [type] itself holds, or is held in. */
    private fun bodyOf(type: JavaType, position: StateShape.Position): Parts {
        val wrapped = if (position.isWhole) null else wrappedBy(type)
        return when {
            wrapped != null -> alike(wrapped, position.held)
            type.isReferenceType -> alike(type.contentType, position.content)
            type.isArrayType -> holding(StateSensitivity.ITEMS, type.contentType, position.content)
            type.isContainerType && shape.isNamed(type) ->
                holding(
                    if (type.isMapLikeType) StateSensitivity.VALUES else StateSensitivity.ITEMS,
                    type.contentType,
                    position.content,
                )
            StateJson.isPlatform(type.rawClass) -> platformBodyOf(type, position)
            else -> jsonValueOf(type)?.let { alike(it.type, StateShape.Position.PLAIN) } ?: objectOf(type)
        }
    }

    private fun alike(type: JavaType, position: StateShape.Position) = Parts(alike = listOf(valuePlace(type, position)))

    private fun holding(step: String, type: JavaType, position: StateShape.Position) =
        Parts(held = listOf(step to valuePlace(type, position)))

    /** A class of the JDK's or Kotlin's own holds a domain's value only by its type arguments. */
    private fun platformBodyOf(type: JavaType, position: StateShape.Position): Parts {
        val argument = type.containedType(0)
        return when {
            argument == null -> Parts()
            ELEMENTS.any { it.isAssignableFrom(type.rawClass) } ->
                holding(StateSensitivity.ITEMS, argument, position.content)
            else -> Parts(held = writtenOf(visitObject(type)))
        }
    }

    private fun objectOf(type: JavaType): Parts {
        val visitor = visitObject(type)
        if (!visitor.isObject) return Parts()
        val leftOut = leftOutOf(type, visitor.properties.keys).map { StateSensitivity.property(it) to LeftOut }
        return Parts(held = writtenOf(visitor) + leftOut)
    }

    private fun writtenOf(visitor: ObjectVisitor): List<Pair<String, StateSensitivity.Place>> =
        visitor.properties.map { (n, e) -> StateSensitivity.property(n) to propertyPlace(e.first, e.second) }

    private fun visitObject(type: JavaType): ObjectVisitor =
        ObjectVisitor().also { mapper.acceptJsonFormatVisitor(type, it) }

    /** Collects an object's written properties together with the type its serializer writes them for. */
    private class ObjectVisitor : JsonFormatVisitorWrapper.Base() {
        val properties = TreeMap<String, Pair<JavaType, BeanProperty>>()
        var isObject = false

        override fun expectObjectFormat(type: JavaType): JsonObjectFormatVisitor {
            isObject = true
            return object : JsonObjectFormatVisitor.Base(context) {
                override fun property(prop: BeanProperty) = add(type, prop)
                override fun optionalProperty(prop: BeanProperty) = add(type, prop)
            }
        }

        private fun add(type: JavaType, prop: BeanProperty) {
            properties[prop.name] = type to prop
        }
    }

    /** Properties of [type] that [mapper] reads (with a backing field) and does not write. */
    private fun leftOutOf(type: JavaType, written: Set<String>): List<String> = runCatching {
        val writing = mapper.serializationConfig().let { config ->
            val introspector = config.classIntrospectorInstance()
            introspector.introspectForSerialization(type, introspector.introspectClassAnnotations(type))
        }
        val writtenInternally = writing.findProperties().filter { it.name in written }
            .mapTo(HashSet()) { it.internalName }
        val config = mapper.deserializationConfig()
        val introspector = config.classIntrospectorInstance()
        val reading: BeanDescription =
            introspector.introspectForDeserialization(type, introspector.introspectClassAnnotations(type))
        val ignored = config.getDefaultPropertyIgnorals(reading.beanClass, reading.classInfo)
            ?.findIgnoredForDeserialization().orEmpty()
        reading.findProperties().filter { property ->
            property.name !in written && property.internalName !in writtenInternally && property.name !in ignored &&
                isSet(property) && fieldOf(type.rawClass, property.internalName) != null
        }.map { it.name }
    }.getOrDefault(emptyList())

    private fun isSet(property: BeanPropertyDefinition): Boolean =
        property.hasConstructorParameter() || property.hasSetter() || property.hasField()

    /** The field [name] of [type] or of the nearest superclass that declares one. */
    private fun fieldOf(type: Class<*>, name: String): Field? = generateSequence(type) { it.superclass }
        .firstNotNullOfOrNull { declaredFieldOf(it, name) }

    private fun declaredFieldOf(type: Class<*>, name: String): Field? =
        type.declaredFields.firstOrNull { it.name == name && !Modifier.isStatic(it.modifiers) }

    /** The type of the value that [type], a value class, is written as; null for any other type, and for a scalar's. */
    private fun wrappedBy(type: JavaType): JavaType? {
        if (!isValueClass(type.rawClass) || jsonValueOf(type) != null) return null
        // One that wraps another holds, for the JVM, what that one wraps: the Kotlin property still names it.
        return valueClassOf(wrappedPropertyOf(type.rawClass)?.returnType)?.let { mapper.constructType(it) }
            ?: ValueClasses.writtenAs(type, context)
    }

    private fun jsonValueOf(type: JavaType): AnnotatedMember? =
        context.introspectBeanDescription(type, context.introspectClassAnnotations(type)).findJsonValueAccessor()

    private fun ruleOfType(type: JavaType): String? {
        val raw = type.rawClass
        if (raw.isPrimitive || raw.isArray || StateJson.isPlatform(raw)) return null
        sensitiveOf(listOf(raw))?.let { return told(it) }
        jsonValueOf(type)?.let { return ruleOfMember(it, type) }
        val wrapped = if (isValueClass(raw)) wrappedPropertyOf(raw) else null
        return wrapped?.let { ruleOf(raw, it.name, it.javaGetter, listOfNotNull(it.javaField, it.javaGetter)) }
    }

    /** The rule of the property, or of the `@JsonValue` member, that [annotated] writes of a value of [owner]. */
    private fun ruleOfMember(annotated: AnnotatedMember, owner: JavaType): String? {
        val member = annotated.member ?: return null
        val property = kotlinPropertyOf(member)
        if (property == null && annotated is AnnotatedMethod) return ruleOfMethod(annotated, owner)
        val name = property?.name ?: annotated.name
        val getter = member as? Method ?: property?.javaGetter
        val field = property?.javaField ?: declaredFieldOf(member.declaringClass, name)
        return ruleOf(member.declaringClass, name, getter, listOfNotNull(member as? AnnotatedElement, field, getter))
    }

    /** The rule of a method [annotated] written for [owner] (a Java getter or a plain Kotlin function). */
    private fun ruleOfMethod(annotated: AnnotatedMethod, owner: JavaType): String? {
        val getter = annotated.member
        val declaring = getter.declaringClass
        if (isKotlinClass(declaring)) {
            val type = mapper.constructType(declaring)
            val joined = joinedPropertyOf(type, getter)
            val name = joined?.internalName ?: implicitNameOf(annotated, type)
            val field = fieldOf(joined)?.takeIf { it.declaringClass == declaring } ?: declaredFieldOf(declaring, name)
            return ruleOf(declaring, name, getter, listOfNotNull(getter, field))
        }
        val written = writtenBy(declaring, owner)
        val joined = joinedPropertyOf(written, getter)
            ?: if (written.rawClass == declaring) null else joinedPropertyOf(mapper.constructType(declaring), getter)
        val name = joined?.internalName ?: implicitNameOf(annotated, written)
        val field = fieldOf(joined) ?: fieldOf(written.rawClass, name)
        val own = listOfNotNull(getter, field, declaredFieldOf(declaring, name))
        return ruleOf(declaring, name, getter, own, annotated)
    }

    private fun fieldOf(joined: BeanPropertyDefinition?): Field? = runCatching { joined?.field?.annotated }.getOrNull()

    /** The type a getter of [declaring] reads where [owner] is written: converter output, refined type, or [owner]. */
    private fun writtenBy(declaring: Class<*>, owner: JavaType): JavaType {
        val refined = refinedOf(owner)
        val annotated = context.introspectClassAnnotations(refined)
        if (context.annotationIntrospector.findSerializer(context.config, annotated) != null) {
            return mapper.constructType(declaring)
        }
        val converter = context.annotationIntrospector.findSerializationConverter(context.config, annotated)
        val converted = context.converterInstance(annotated, converter)?.getOutputType(context.typeFactory)
            ?.let(::refinedOf)
        return listOfNotNull(converted, refined, owner).firstOrNull { declaring.isAssignableFrom(it.rawClass) }
            ?: mapper.constructType(declaring)
    }

    /** What [type] is written as by its class (`@JsonSerialize(as = ...)`), with its type arguments; else itself. */
    private fun refinedOf(type: JavaType): JavaType = runCatching {
        val annotated = context.introspectClassAnnotations(type)
        context.annotationIntrospector.refineSerializationType(context.config, annotated, type)
    }.getOrDefault(type)

    /** The property of [type] that [mapper] writes by [getter]; null for none. */
    private fun joinedPropertyOf(type: JavaType, getter: Method): BeanPropertyDefinition? =
        propertiesOf(type).firstOrNull { runCatching { it.getter?.member }.getOrNull() == getter }

    /** The rule [own] or [annotated] declare for [name] of [owner], else that of an overridden supertype member. */
    private fun ruleOf(
        owner: Class<*>,
        name: String,
        getter: Method?,
        own: List<AnnotatedElement>,
        annotated: AnnotatedMember? = null,
    ): String? {
        val declared = sensitiveOf(own)
            ?: annotated?.let { sensitiveIn(it.annotations().toList()) }
            ?: getter?.let { overriddenOf(owner, name, it) }
        return declared?.let { told(it) }
    }

    private fun told(sensitive: Sensitive): String {
        val mask = sensitive.mask
        val strategy = mask.strategy.java.takeIf { it != MaskStrategy::class.java }?.name
        return StateSensitivity.ruleOf(WireNames.of(sensitive.level), mask.keepPrefix, mask.keepSuffix, strategy)
    }

    /** The `@Sensitive` on the nearest supertype member that [getter] overrides (property, getter, or backing field). */
    private fun overriddenOf(owner: Class<*>, name: String, getter: Method): Sensitive? =
        supertypesOf(owner).firstNotNullOfOrNull { type ->
            val getters = listOfNotNull(
                kotlinPropertiesOf(type).firstOrNull { it.name == name && it.visibility != KVisibility.PRIVATE }
                    ?.javaGetter,
                type.declaredMethods.firstOrNull {
                    it.name == getter.name && it.parameterCount == 0 && !it.isBridge &&
                        !Modifier.isStatic(it.modifiers) && !Modifier.isPrivate(it.modifiers)
                },
            )
            if (getters.isEmpty()) null else sensitiveOf(listOfNotNull(declaredFieldOf(type, name)) + getters)
        }

    /** The superclasses and interfaces of [type], the nearest first, each once. */
    private fun supertypesOf(type: Class<*>): Set<Class<*>> {
        val found = LinkedHashSet<Class<*>>()
        val left = ArrayDeque(listOf(type))
        while (left.isNotEmpty()) {
            val cur = left.removeFirst()
            (listOfNotNull(cur.superclass) + cur.interfaces).filter { it != Any::class.java && found.add(it) }
                .forEach(left::addLast)
        }
        return found
    }

    /** The first `@Sensitive` of [elements], directly or via a meta-annotation. */
    private fun sensitiveOf(elements: List<AnnotatedElement>): Sensitive? =
        sensitiveIn(elements.flatMap { it.annotations.asList() })

    private fun sensitiveIn(annotations: Iterable<Annotation>): Sensitive? =
        annotations.firstNotNullOfOrNull { annotation ->
            annotation as? Sensitive ?: annotation.annotationClass.java.getAnnotation(Sensitive::class.java)
        }

    private fun isValueClass(type: Class<*>): Boolean =
        type.isAnnotationPresent(JvmInline::class.java) && !type.name.startsWith("kotlin.")

    /** The value class [type] names, one of the domain's without type parameters; null for any other type. */
    private fun valueClassOf(type: KType?): Class<*>? = (type?.classifier as? KClass<*>)
        ?.takeIf { isValueClass(it.java) && it.typeParameters.isEmpty() }?.java

    /** The one property [valueClass] wraps. */
    private fun wrappedPropertyOf(valueClass: Class<*>): KProperty1<*, *>? =
        kotlinPropertiesOf(valueClass).firstOrNull { it.javaField != null }

    /** The Kotlin property [member] is the getter or the field of; null for a Java class's. */
    private fun kotlinPropertyOf(member: Member?): KProperty1<*, *>? = member?.let {
        kotlinPropertiesOf(it.declaringClass).firstOrNull { property ->
            property.javaGetter == member || property.javaField == member
        }
    }

    private fun isKotlinClass(type: Class<*>): Boolean = type.isAnnotationPresent(Metadata::class.java)

    /** The properties [type] declares, a Kotlin class; none of any other, nor of one Kotlin reflection cannot read. */
    private fun kotlinPropertiesOf(type: Class<*>): Collection<KProperty1<*, *>> = when {
        !isKotlinClass(type) -> emptyList()
        else -> runCatching { type.kotlin.declaredMemberProperties }.getOrDefault(emptyList())
    }

    /** The properties [mapper] has of [type], each a getter with the field behind it, whichever class declares them. */
    private fun propertiesOf(type: JavaType): List<BeanPropertyDefinition> = properties.getOrPut(shape.typeKey(type)) {
        context.introspectBeanDescription(type, context.introspectClassAnnotations(type)).findProperties()
    }

    /** The name [mapper] gives [getter] of [type] by itself, falling back to [getter]'s own name. */
    private fun implicitNameOf(getter: AnnotatedMethod, type: JavaType): String {
        val config = context.config
        val annotated = context.introspectClassAnnotations(type)
        val naming = config.accessorNaming.let {
            if (type.isRecordType) it.forRecord(config, annotated) else it.forPOJO(config, annotated)
        }
        return context.annotationIntrospector.findImplicitPropertyName(config, getter)
            ?: naming.findNameForRegularGetter(getter, getter.name)
            ?: naming.findNameForIsGetter(getter, getter.name)
            ?: getter.name
    }

    private companion object {
        /** The platform's types, beside its collections and arrays, that are written as an array of their elements. */
        val ELEMENTS: List<Class<*>> =
            listOf(Iterable::class.java, Iterator::class.java, Sequence::class.java, BaseStream::class.java)
    }
}
