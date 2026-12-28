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

import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.Field
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.reflect.KMutableProperty
import kotlin.reflect.KProperty
import kotlin.reflect.KType
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.isSubtypeOf
import kotlin.reflect.full.withNullability
import kotlin.reflect.jvm.javaField
import kotlin.reflect.typeOf
import java.lang.reflect.Array as JvmArray
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The build's check of a state's `val` that holds a mutable collection, map or array (#10405). Nothing assigns it, so
 * [UnheldStateMembers] passes it over, but a sourcing function fills it. Where what is added changes nothing Wow's JSON
 * writes of the state (a private `val` no getter shows, an ignored one), a snapshot loads without a word and the
 * collection is empty, and a decide function reads that.
 *
 * So the build adds an element to the collection of an instance it makes ([StateSnapshotProbe.instantiate]) and refuses
 * the `val` when the instance's JSON stays as it was. One a getter shows is not refused: the JSON changes, a state read
 * back from it writes another, and the kernel replays the log instead (`EventCodec.decodeState`).
 *
 * Not refused, since the build cannot be sure, and told to the caller's `warn`: a val of a class it makes no instance
 * of ([UnprobedClasses]), and one it can neither add to nor take from. Not told: a field of a Java class; a collection
 * inside another mutable object, a delegate's among them; one of a platform type, which Kotlin infers from Java's.
 */
internal object UnheldCollections {
    /** What a val is, to be asked of an instance: declared by [declaring] as [name], in [field], of the type [held]. */
    private class Val(val declaring: Class<*>, val name: String, val field: Field, val held: JavaType)

    /** The vals of the state [model] is of, and of each object read back in it, by the class that declares each. */
    fun of(model: WrittenModel, warn: (String) -> Unit): List<Pair<Class<*>, String>> =
        readBackOf(model).filter { it.readsProperties }.flatMap { owner ->
            valsOf(owner.type).filter { member ->
                when (showsWhatIsAdded(owner, member)) {
                    true -> false
                    false -> true
                    null -> {
                        if (owner.properties.none { it.written && it.internalName == member.name }) {
                            warn(
                                UnprobedClasses.reasonOf(owner.type)?.let { UnprobedClasses.warning(owner.type, it) }
                                    ?: untold(member)
                            )
                        }
                        false
                    }
                }
            }.map { it.declaring to it.name }
        }.distinct()

    /**
     * The objects a state read from its JSON holds, wrapped ones ([WrappedValues]) and the entries its any-setter takes
     * among them (#11158): not one a computed property gives, which is made anew.
     */
    private fun readBackOf(model: WrittenModel): Collection<Node.Object> {
        val held = Collections.newSetFromMap(IdentityHashMap<Node.Object, Boolean>())
        val wrapped = EnteredValues()
        walkReadBack(model, model.root, null, held, wrapped)
        return held
    }

    private fun walkReadBack(
        model: WrittenModel,
        node: Node,
        property: Node.Property?,
        held: MutableSet<Node.Object>,
        wrapped: EnteredValues,
    ) {
        when (node) {
            is Node.Array -> walkReadBack(model, node.element, property, held, wrapped)
            is Node.Map -> walkReadBack(model, node.value, property, held, wrapped)
            is Node.Reference -> walkReadBack(model, node.content, property, held, wrapped)
            is Node.Union -> node.branches.forEach { walkReadBack(model, it.node, property, held, wrapped) }
            is Node.Declared -> walkReadBackDeclared(model, node, property, held, wrapped)
            else -> walkReadBackObject(model, node, held, wrapped)
        }
    }

    private fun walkReadBackDeclared(
        model: WrittenModel,
        node: Node.Declared,
        property: Node.Property?,
        held: MutableSet<Node.Object>,
        wrapped: EnteredValues,
    ) {
        if (wrapped.enter(node) && WrappedValues.isReadBack(node, property)) {
            WrappedValues.insideOf(model, node)?.let { walkReadBack(model, it, null, held, wrapped) }
        }
    }

    private fun walkReadBackObject(
        model: WrittenModel,
        node: Node,
        held: MutableSet<Node.Object>,
        wrapped: EnteredValues,
    ) {
        val owner = model.objectOf(node) ?: return
        if (!held.add(owner)) return
        owner.properties.filter { it.read != null }.forEach { walkReadBack(model, it.node, it, held, wrapped) }
        WrappedValues.readBackEntryOf(model, owner)?.let { walkReadBack(model, it, null, held, wrapped) }
    }

    /** The failure of the vals [found]: each state's, the cause and the ways out. */
    fun problem(found: List<UnheldStateMembers.Found>): String =
        "States with a val whose collection a sourcing function can fill unseen: " +
            found.groupBy { it.label }.entries.joinToString("; ") { (label, members) ->
                "$label: ${members.joinToString(", ")}"
            } + ". A state loaded from a snapshot holds such a collection as its class's construction leaves it, " +
            "not as its events filled it, without a word, and a decide function reads that. Make it a public val " +
            "that is not ignored, or a var with a private setter, so that Wow's JSON writes it and reads it back; " +
            "type one that nothing fills read-only."

    private fun untold(member: Val): String =
        "The build could neither add an element to ${member.declaring.name}#${member.name} nor take one away, so " +
            "it did not check that a snapshot holds what a sourcing function puts into it."

    /**
     * Whether the JSON of an instance of [owner]'s class changes when the collection [member] holds is changed; true
     * where there is none to change, or the writer fails on the element, which it then looks at. Null where the build
     * has no instance or no JSON of it, or can change nothing.
     */
    private fun showsWhatIsAdded(owner: Node.Object, member: Val): Boolean? = attempt {
        val instance = StateSnapshotProbe.instantiate(owner.type) ?: return@attempt null
        member.field.isAccessible = true
        val held = member.field.get(instance) ?: return@attempt true
        if (held.javaClass.isArray && JvmArray.getLength(held) == 0) return@attempt true
        val before = jsonOf(owner, instance) ?: return@attempt null
        if (!change(held, member.held)) return@attempt null
        attempt { jsonOf(owner, instance) } != before
    }

    /** What Wow's JSON writes of [instance] where [owner] stands, whose holder may leave names out. */
    private fun jsonOf(owner: Node.Object, instance: Any): JsonNode? {
        val text = StateJson.mapper.writerFor(owner.type).writeValueAsString(instance)
        val root = StateJson.mapper.readTree(text)
        val target = when {
            root is ObjectNode -> root
            root.isArray && root.size() == 2 && root.get(1) is ObjectNode -> root.get(1) as ObjectNode
            else -> return null
        }
        target.remove(owner.holderWriteIgnored)
        owner.holderIncluded?.let { target.retain(it) }
        return root
    }

    /**
     * Adds an element to [held], a collection, a map or an array of [type], or takes away what it holds where it takes
     * none (a set that is full): whether either was done. An element the build has no sample of is one of another
     * class, which the JVM lets into a collection.
     */
    private fun change(held: Any, type: JavaType): Boolean = when (held) {
        is Collection<*> -> changeCollection(held, type)
        is Map<*, *> -> changeMap(held, type)
        else -> changeArray(held, type)
    }

    @Suppress("UNCHECKED_CAST")
    private fun changeCollection(held: Collection<*>, type: JavaType): Boolean {
        val elements = held as? MutableCollection<Any?> ?: return false
        val current = held.firstOrNull()
        val element = elementOf(type, current) ?: anyBut(current)
        return ProbeContainers.tryMutate { elements.add(element) } == true ||
            ProbeContainers.tryMutate { elements.removeIf { true } } == true
    }

    @Suppress("UNCHECKED_CAST")
    private fun changeMap(held: Map<*, *>, type: JavaType): Boolean {
        val mutable = held as? MutableMap<Any?, Any?> ?: return false
        val key = StateSnapshotProbe.mapKeyFor(type.keyType)
        val existing = ProbeContainers.tryMutate { mutable[key] to true } ?: return false
        val value = elementOf(type, existing.first) ?: anyBut(existing.first)
        return ProbeContainers.tryMutate { mutable.putAll(mapOf(key to value)) } != null
    }

    private fun changeArray(held: Any, type: JavaType): Boolean {
        val current = JvmArray.get(held, 0)
        val other = elementOf(type, current)
        if (other == null && current == null) return false
        JvmArray.set(held, 0, other)
        return true
    }

    /** An element of the container [type] other than [current]; none where the build can make no such value. */
    private fun elementOf(type: JavaType, current: Any?): Any? = attempt {
        StateSnapshotProbe.distinctForJavaType(type.contentType, current, 1)
            ?: StateSnapshotProbe.instantiate(type.contentType, 1)
    }?.takeUnless { StateSnapshotProbe.valuesEqual(it, current) }

    private fun anyBut(current: Any?): Any? = ProbeScalars.distinct(Any::class.java, current)

    /**
     * The vals of [type]'s Kotlin classes, its own and its supertypes', that hold a mutable collection, map or array in
     * a field of their own. One a subclass overrides is not one, as in [UnheldStateMembers]: nothing reads its field.
     */
    private fun valsOf(type: JavaType): List<Val> {
        val overridden = HashSet<String>()
        return generateSequence(type.rawClass) { it.superclass }.takeWhile { !UnheldStateMembers.isPlatform(it) }
            .filter { it.isAnnotationPresent(Metadata::class.java) }
            .flatMap { level ->
                val declared = level.kotlin.declaredMemberProperties
                val vals = declared.filter { it !is KMutableProperty<*> }
                    .filter { it.visibility == KVisibility.PRIVATE || it.name !in overridden }
                    .mapNotNull { valOf(type, level, it) }
                overridden += declared.map { it.name }
                vals
            }.toList()
    }

    private fun valOf(type: JavaType, level: Class<*>, property: KProperty<*>): Val? {
        // A delegated val's field holds its delegate, under another name.
        val field = attempt { property.javaField }?.takeIf { it.name == property.name } ?: return null
        val held = StateSnapshotProbe.resolveKType(property.returnType, StateSnapshotProbe.bindingsOf(type, level))
        return held?.takeIf { isMutable(property.returnType, it.rawClass) }
            ?.let { Val(level, property.name, field, it) }
    }

    /**
     * Whether [type], [raw] on the JVM, is an array or a collection or a map that takes elements: any but Kotlin's
     * read-only ones, which the JVM holds as the same interfaces as its mutable ones. Kotlin's own subtyping tells them
     * apart, through an alias and a type parameter's bound; a platform type is both, and is not taken as mutable.
     */
    private fun isMutable(type: KType, raw: Class<*>): Boolean = when {
        // Reflection tells a platform type by its rendering alone, a `!` after it.
        raw in SHARED -> !type.toString().endsWith("!") &&
            type.withNullability(false).let { it.isSubtypeOf(MUTABLE_COLLECTION) || it.isSubtypeOf(MUTABLE_MAP) }
        else -> raw.isArray || Collection::class.java.isAssignableFrom(raw) || Map::class.java.isAssignableFrom(raw)
    }

    private val SHARED = setOf(Collection::class.java, List::class.java, Set::class.java, Map::class.java)
    private val MUTABLE_COLLECTION = typeOf<MutableCollection<*>>()
    private val MUTABLE_MAP = typeOf<MutableMap<*, *>>()
}
