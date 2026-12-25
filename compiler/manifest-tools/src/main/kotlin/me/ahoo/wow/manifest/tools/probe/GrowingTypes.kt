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

package me.ahoo.wow.manifest.tools.probe

import me.ahoo.wow.manifest.tools.schema.ValueClassJson
import me.ahoo.wow.manifest.tools.schema.ValueClassTypes
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.DatabindContext
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.ser.bean.BeanSerializerBase
import tools.jackson.databind.type.PlaceholderForType
import tools.jackson.databind.util.IgnorePropertiesUtil
import kotlin.reflect.full.memberProperties

/**
 * Which classes Jackson would build an ever deeper type of, told before Jackson is asked to build anything of them:
 * `WmDeep<T>`'s `next: WmDeep<List<T>>`, or the same through another class, a supertype's member or a subtype. Jackson
 * builds `WmDeep<List<List<…>>>` at each level as it resolves such a type, until its stack ends wherever it then is,
 * and a walk of what it writes ([WrittenModelWalk]) would never end.
 *
 * The graph is that of expansive inheritance (Kennedy and Pierce): a node is a class's type parameter, and wherever a
 * type the class holds is `D<…, τ, …>` with its own parameter `X` in `τ`, an edge goes from `X` to `D`'s parameter at
 * `τ`'s place, expanding when `τ` is more than `X` itself. A class grows when one of its parameters lies on a cycle with
 * an expanding edge. A recursive type whose arguments stay the same (a node holding a list of itself, `WoNode<T>`'s
 * `children: List<WoNode<T>>`) has no such cycle, and neither has one whose arguments swap (`next: Pair<B, A>`) or are
 * fixed (`inner: Fixed<List<String>>`).
 *
 * What a class holds is what the walk goes on to: Jackson's own introspection of the class with each parameter bound to
 * a placeholder, through [writing]'s and [reading]'s configurations, so their visibility, ignorals, creators, mix-ins
 * and `@JsonAutoDetect` decide it, and a supertype's members come with the class's arguments. That is a container's or
 * a reference's content, unless the writer writes it as a bean (`Shape.POJO`); what a value class holds, which Wow's
 * JSON writes in its place; what a `@JsonValue` member gives; else the types of the members of each
 * property the writer writes and of each the reader reads (a builder's, where the reader builds the class), unless the
 * property writes or reads it whole ([isWrittenWhole], [isReadWhole]), each also as its annotations refine it and, of a
 * value class, whose type arguments no member keeps, as its source declares it, with the
 * subtypes a property lists, none where the writer writes the class whole; and, where the walk takes a union (an open
 * type, a type id), the classes a value of it is written and read as ([WrittenHierarchies]), bound as the walk binds a
 * branch. A type a class holds is read at any depth, an argument of an argument included. What Jackson builds here, it
 * builds under [lookups]' guard.
 */
internal class GrowingTypes(
    private val writing: SerializationContext,
    private val reading: DeserializationContext,
    private val hierarchies: WrittenHierarchies,
    writer: JsonMapper,
    private val lookups: WrittenLookups,
) {
    /** The writer's serializer factory, its modules' serializers and modifiers applied. */
    private val factory = writer.rebuild().apply { saveStateApplyModules() }.serializerFactory()

    private val growing = HashMap<Class<*>, Boolean>()

    /** Whether Jackson would build an ever deeper type of [type] as it resolves it, judged once and kept. */
    fun isGrowing(type: Class<*>): Boolean {
        if (type !in growing) analyse(type)
        return growing.getValue(type)
    }

    /** A class's type parameter: a node of the graph. */
    private data class Parameter(val owner: Class<*>, val index: Int)

    private data class Edge(val to: Parameter, val expanding: Boolean)

    /** Every class [root]'s declarations reach that is not yet judged, judged at once: a cycle lies within them. */
    private fun analyse(root: Class<*>) {
        val edges = HashMap<Parameter, MutableList<Edge>>()
        val reached = LinkedHashSet<Class<*>>()
        val pending = ArrayDeque(listOf(root))
        while (pending.isNotEmpty()) {
            val type = pending.removeFirst()
            // A class judged before had every class it reaches judged with it, so no cycle passes through it now.
            if (type in growing || !reached.add(type) || isPlatform(type)) continue
            // Each parameter bound to a placeholder of its own: where it stands in a type the class holds is an edge.
            val own = attempt { type.typeParameters.indices.map(::PlaceholderForType) }.orEmpty()
            attempt { heldBy(boundBy(type, own)) }.orEmpty().forEach { occurrences(it, type, own, edges, pending) }
        }
        val grown = grownOf(edges)
        reached.forEach { growing[it] = it in grown }
    }

    private val typeFactory get() = writing.typeFactory

    /** [type] with its parameters bound to [own], or as the type factory builds it where it has none. */
    private fun boundBy(type: Class<*>, own: List<PlaceholderForType>): JavaType =
        own.takeIf { it.isNotEmpty() }
            ?.let { attempt { typeFactory.constructParametricType(type, *it.toTypedArray()) } }
            ?: writing.constructType(type)

    /** The types the walk goes on to from a value of [type], as Jackson reads them. */
    private fun heldBy(type: JavaType): List<JavaType> = buildList {
        // The serializer the writer's factory creates for the type, not yet resolved: by properties, or whole (a
        // serializer of its class's own, a module's, a converter, its `@JsonValue`), which builds none of them.
        val serializer = lookups.built {
            factory.createSerializer(writing, type, writing.lazyIntrospectBeanDescription(type), null)
        }
        serializer?.let { WrittenModelWalkHelpers.heldBy(writing, type, it) }?.let {
            add(it)
            return@buildList
        }
        if ((type.isContainerType || type.isReferenceType) && serializer !is BeanSerializerBase) {
            addAll(listOfNotNull(type.keyType, type.contentType))
            return@buildList
        }
        // One refused is taken as written by properties: the walk may yet find its serializer at a position.
        if (serializer == null || serializer is BeanSerializerBase) addAll(propertiesHeldBy(type))
        // The classes it is written and read as, where the walk takes a union, bound as the walk binds a branch.
        val open = hierarchies.isOpen(type)
        val leaves = if (open || attempt { writing.findTypeSerializer(type) } != null) {
            hierarchies.leavesOf(type.rawClass, null)
        } else {
            emptyList()
        }
        (leaves + if (open) hierarchies.readClassesOf(type, null, null) else emptyList()).distinct()
            .filter { it != type.rawClass }
            .forEach { leaf -> attempt { typeFactory.constructSpecializedType(type, leaf) }?.let(::add) }
    }

    /**
     * The types of [type]'s properties the walk goes on to: each the writer writes and each the reader reads, unless
     * the property writes or reads it whole; each also as its annotations refine it, with the subtypes the property
     * lists. A property read under a written name is read too: at a position whose writer leaves the name out (a
     * property's `@JsonIgnoreProperties`), the walk goes on to it as only read.
     */
    private fun propertiesHeldBy(type: JavaType): List<JavaType> = buildList {
        val written = attempt { writing.introspectBeanDescription(type) }
            ?.let { keptOf(it, writing, forWriter = true) }.orEmpty()
        val description = attempt { reading.introspectBeanDescription(type) }
        val read = (listOfNotNull(description) + listOfNotNull(description?.let(::builderOf)))
            .flatMap { keptOf(it, reading, forWriter = false) }
            .filter {
                it.couldDeserialize() ||
                    it.hasGetter() && (it.primaryType.isCollectionLikeType || it.primaryType.isMapLikeType)
            }
        // Of a class of no parameter, no edge starts: what it holds is read where it is asked for itself.
        if (type.hasGenericTypes()) (written + read).forEach { it.valueClassIn(type)?.let(::add) }
        val writes = written.filterNot { isWrittenWhole(writing, it.accessor) }
        val reads = read.filterNot { isReadWhole(reading, it.primaryMember, it.primaryType) }
        (writes + reads).flatMap(::membersOf).forEach { (member, held) ->
            add(held)
            attempt { writing.annotationIntrospector.refineSerializationType(writing.config, member, held) }?.let(::add)
            attempt { reading.annotationIntrospector.refineDeserializationType(reading.config, member, held) }
                ?.let(::add)
            addAll(listedAt(held, member))
        }
    }

    /**
     * The value class that this property of [type], a Kotlin class, is declared as, with its arguments: the Kotlin
     * module writes it by a converter, and only its author's serializer whole. Null for any other property.
     */
    private fun BeanPropertyDefinition.valueClassIn(type: JavaType): JavaType? {
        if (!type.rawClass.isAnnotationPresent(Metadata::class.java) ||
            ValueClassJson.isWriter(attempt { primaryMember }?.getAnnotation(JsonSerialize::class.java))
        ) {
            return null
        }
        val property = attempt { type.rawClass.kotlin.memberProperties }?.firstOrNull { it.name == internalName }
            ?: return null
        return ValueClassTypes(typeFactory).declaredAs(property.returnType, type).takeIf(ValueClassTypes::isValueClass)
    }

    /** The builder the reader builds a value of [reads]' class with, bound by its arguments as Jackson binds it. */
    private fun builderOf(reads: BeanDescription): BeanDescription? {
        val builder = attempt { reading.annotationIntrospector.findPOJOBuilder(reading.config, reads.classInfo) }
            ?: return null
        val bound = attempt { typeFactory.constructParametricType(builder, reads.type.bindings) }
        return attempt { reading.introspectBeanDescriptionForBuilder(bound ?: reading.constructType(builder), reads) }
    }

    /**
     * The properties of [description] the writer ([forWriter]) or the reader keeps, as its factory does: not those its
     * class's ignorals or inclusions leave out, nor one of a type [context]'s configuration ignores, but for the
     * reader's creator parameter, which its factory keeps of any type (`filterBeanProps`).
     */
    private fun keptOf(
        description: BeanDescription,
        context: DatabindContext,
        forWriter: Boolean,
    ): List<BeanPropertyDefinition> {
        val config = context.config
        val ignorals = attempt { config.getDefaultPropertyIgnorals(description.beanClass, description.classInfo) }
        val ignored = when {
            forWriter -> ignorals?.findIgnoredForSerialization()
            else -> ignorals?.findIgnoredForDeserialization()
        }
        val included = attempt { config.getDefaultPropertyInclusions(description.beanClass, description.classInfo) }
            ?.included
        // Jackson refuses a class whose properties conflict as it collects them: it holds none it goes on to.
        return attempt { description.findProperties() }.orEmpty().filterNot { property ->
            IgnorePropertiesUtil.shouldIgnore(property.name, ignored, included) ||
                (forWriter || !property.hasConstructorParameter()) && attempt { property.rawPrimaryType }?.let { raw ->
                    config.getConfigOverride(raw).isIgnoredType ?: attempt {
                        config.annotationIntrospector.isIgnorableType(config, context.introspectClassAnnotations(raw))
                    }
                } == true
        }
    }

    /** Each member Jackson holds for a property, with the type it holds: a setter's is its parameter's. */
    private fun membersOf(definition: BeanPropertyDefinition): List<Pair<AnnotatedMember, JavaType>> = listOfNotNull(
        attempt { definition.field }?.let { it to it.type },
        attempt { definition.getter }?.let { it to it.type },
        attempt { definition.setter }?.let { setter -> attempt { setter.getParameterType(0) }?.let { setter to it } },
    ) + definition.constructorParameters.asSequence().map { it to it.type }

    /** The subtypes [member] lists for [held] or a container's or reference's content in it, bound as branches. */
    private fun listedAt(held: JavaType, member: AnnotatedMember): List<JavaType> {
        val listed = attempt { writing.annotationIntrospector.findSubtypes(writing.config, member) }.orEmpty()
        if (listed.isEmpty()) return emptyList()
        return generateSequence(held) { it.contentType }.flatMap { at ->
            listed.map { it.type }.filter { at.rawClass != it && at.rawClass.isAssignableFrom(it) }
                .mapNotNull { attempt { typeFactory.constructSpecializedType(at, it) } }
        }.toList()
    }

    /** Each `D<…>` [held] holds at any depth: its edges from [owner]'s parameters, and its class to read next. */
    private fun occurrences(
        held: JavaType,
        owner: Class<*>,
        own: List<PlaceholderForType>,
        edges: MutableMap<Parameter, MutableList<Edge>>,
        pending: ArrayDeque<Class<*>>,
    ) {
        if (held is PlaceholderForType) return
        if (held.isArrayType) return occurrences(held.contentType, owner, own, edges, pending)
        pending += held.rawClass
        held.bindings.typeParameters.forEachIndexed { index, argument ->
            own.forEachIndexed { from, placeholder ->
                if (mentions(argument, placeholder)) {
                    edges.getOrPut(Parameter(owner, from)) { mutableListOf() } +=
                        Edge(Parameter(held.rawClass, index), expanding = argument !== placeholder)
                }
            }
            occurrences(argument, owner, own, edges, pending)
        }
    }

    private fun mentions(held: JavaType, placeholder: PlaceholderForType): Boolean =
        held === placeholder || held.bindings.typeParameters.any { mentions(it, placeholder) } ||
            (held.isArrayType && mentions(held.contentType, placeholder))

    /** The classes with a parameter on a cycle of [edges] that holds an expanding edge: the components' (Tarjan). */
    private fun grownOf(edges: Map<Parameter, List<Edge>>): Set<Class<*>> {
        val component = HashMap<Parameter, Int>()
        val index = HashMap<Parameter, Int>()
        val low = HashMap<Parameter, Int>()
        val stack = ArrayDeque<Parameter>()
        val onStack = HashSet<Parameter>()
        var counter = 0
        fun connect(node: Parameter) {
            index[node] = counter
            low[node] = counter
            counter++
            stack.addLast(node)
            onStack += node
            edges[node].orEmpty().forEach { edge ->
                if (edge.to !in index) {
                    connect(edge.to)
                    low[node] = minOf(low.getValue(node), low.getValue(edge.to))
                } else if (edge.to in onStack) {
                    low[node] = minOf(low.getValue(node), index.getValue(edge.to))
                }
            }
            if (low[node] == index[node]) {
                do {
                    val member = stack.removeLast()
                    onStack -= member
                    component[member] = index.getValue(node)
                } while (member != node)
            }
        }
        edges.keys.forEach { if (it !in index) connect(it) }
        val expanding = edges.flatMap { (from, out) ->
            out.filter { it.expanding && component[it.to] == component[from] }.map { component.getValue(from) }
        }.toSet()
        return component.filterValues { it in expanding }.keys.mapTo(HashSet()) { it.owner }
    }

    /** A class of the platform's, whose declarations hold none of the application's classes. */
    private fun isPlatform(type: Class<*>): Boolean =
        type.isPrimitive || WrittenShapes.UNWALKED_PACKAGES.any { type.name.startsWith(it) }
}
