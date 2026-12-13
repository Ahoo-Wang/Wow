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

package me.ahoo.wow.manifest.tools

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import kotlin.reflect.KClass
import kotlin.reflect.KMutableProperty1
import kotlin.reflect.KType
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.isAccessible
import kotlin.reflect.jvm.javaField

/**
 * The check against the snapshot's own round trip (#9181): for each state of the matrix ([UnheldMatrixFixtures]),
 * every member a sourcing function can assign, of the state and of each object it holds, is set to a value its class
 * does not give it, and the state is written by Wow's JSON and read back. A member whose value comes back is held: the
 * check must not refuse it. One whose value does not come back must be refused, by this check or by the unwritten-reads
 * check (#9143), unless the row names it a known miss, with why the build cannot tell; a known miss must still be one.
 * A new shape of a member is one more row.
 */
class UnheldMatrixTest {
    /** A row: the state [create]d at its construction values, and its known misses, each `Class#member` to why. */
    class Row(private val name: String, val create: () -> Any, val knownMisses: Map<String, String> = emptyMap()) {
        override fun toString(): String = name
    }

    /** A member set by the test: where it is (`Class#member`), its name, how to read it, and the value it was set to. */
    private class Slot(val where: String, val name: String, val value: Any?, val read: (Any) -> Any?)

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `the check should refuse exactly the members a snapshot does not hold`(row: Row) {
        val state = row.create()
        val slots = mutableListOf<Slot>()
        assign(state, { it }, slots)
        slots.assert().describedAs("$row assigns members").isNotEmpty()
        val back = runCatching {
            StateJson.mapper.readValue(StateJson.mapper.writeValueAsString(state), state.javaClass)
        }.getOrNull()
        back.assert().describedAs("$row reads back").isNotNull()
        val refused = UnheldStateMembers.problems("s", state.javaClass, WrittenModels())
            .mapTo(HashSet()) { "${it.type.name}#${it.name}" }
        val other = runCatching {
            val introspector = SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels())
            introspector.complete(stateFragment(state.javaClass))
        }.exceptionOrNull()?.message.orEmpty()
        val wrong = slots.mapNotNull { slot ->
            val held = back != null && runCatching { slot.read(back) == slot.value }.getOrDefault(false)
            val isRefused = slot.where in refused
            val byOther = "): ${slot.name}," in other || ".${slot.name}," in other
            val known = row.knownMisses[slot.where]
            when {
                held && isRefused -> "${slot.where}: its snapshot holds it, and the check refuses it"
                known != null && (held || isRefused) -> "${slot.where}: a known miss ($known), but held or refused"
                held || isRefused || known != null || byOther -> null
                else -> "${slot.where}: its snapshot loses it, and no check refuses it"
            }
        }
        wrong.assert().describedAs("$row: ${slots.map { it.where }}").isEmpty()
        refused.assert().describedAs("$row refuses only members it sets").isSubsetOf(slots.map { it.where })
    }

    /**
     * Sets every member of [target] a sourcing function can assign, and walks the objects it holds. A Kotlin property a
     * subclass overrides is assigned through the override alone: its own accessors dispatch there.
     */
    private fun assign(target: Any, at: (Any) -> Any?, slots: MutableList<Slot>) {
        val overridden = HashSet<String>()
        generateSequence<Class<*>>(target.javaClass) { it.superclass }.takeWhile { !isPlatform(it) }.forEach { level ->
            if (level.isAnnotationPresent(Metadata::class.java)) {
                assignKotlin(level, target, at, slots, overridden)
                overridden += level.kotlin.declaredMemberProperties.map { it.name }
            } else {
                assignJava(level, target, at, slots)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun assignKotlin(
        level: Class<*>,
        target: Any,
        at: (Any) -> Any?,
        slots: MutableList<Slot>,
        overridden: Set<String>,
    ) {
        level.kotlin.declaredMemberProperties.forEach { property ->
            val field = property.javaField ?: return@forEach
            if (property.visibility != KVisibility.PRIVATE && property.name in overridden) return@forEach
            property.isAccessible = true
            if (property is KMutableProperty1<*, *>) {
                val mutable = property as KMutableProperty1<Any, Any?>
                val current = runCatching { mutable.get(target) }.getOrNull()
                val value = sample(property.returnType, current)
                mutable.set(target, value)
                val read: (Any) -> Any? = { root -> at(root)?.let(mutable::get) }
                slots += Slot("${level.name}#${property.name}", property.name, value, read)
            } else {
                field.isAccessible = true
                holdings(field.get(target), field, at, slots)
            }
        }
    }

    private fun assignJava(level: Class<*>, target: Any, at: (Any) -> Any?, slots: MutableList<Slot>) {
        level.declaredFields.filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }.forEach { field ->
            field.isAccessible = true
            if (Modifier.isFinal(field.modifiers)) {
                holdings(field.get(target), field, at, slots)
            } else {
                val value = javaSample(field, field.get(target))
                field.set(target, value)
                slots += Slot("${level.name}#${field.name}", field.name, value) { root -> at(root)?.let(field::get) }
            }
        }
    }

    /** Walks the object [held] in [field], a list's first element for a list. */
    private fun holdings(held: Any?, field: Field, at: (Any) -> Any?, slots: MutableList<Slot>) {
        when {
            held is List<*> -> held.firstOrNull()?.takeIf { !isPlatform(it.javaClass) }?.let { element ->
                assign(element, { root -> (at(root)?.let(field::get) as? List<*>)?.firstOrNull() }, slots)
            }
            held != null && !isPlatform(held.javaClass) -> assign(held, { root -> at(root)?.let(field::get) }, slots)
        }
    }

    private fun sample(type: KType, current: Any?): Any? {
        val arguments = type.arguments.map { it.type }
        return when (val kind = type.classifier as KClass<*>) {
            Int::class -> ((current as? Int) ?: 0) + SHIFT
            Boolean::class -> !((current as? Boolean) ?: false)
            String::class -> "${current ?: ""}-set"
            List::class, MutableList::class -> mutableListOf(sample(checkNotNull(arguments[0]), null))
            Map::class, MutableMap::class -> linkedMapOf("k" to sample(checkNotNull(arguments[1]), null))
            else -> {
                val creator = checkNotNull(kind.primaryConstructor) { "no sample of $kind" }
                creator.isAccessible = true
                creator.call(*creator.parameters.map { sample(it.type, null) }.toTypedArray())
            }
        }
    }

    private fun javaSample(field: Field, current: Any?): Any? = when (field.type) {
        Int::class.javaPrimitiveType -> (current as Int) + SHIFT
        Boolean::class.javaPrimitiveType -> !(current as Boolean)
        String::class.java -> "${current ?: ""}-set"
        else -> error("no sample of ${(field.genericType as? ParameterizedType) ?: field.type}")
    }

    private fun isPlatform(type: Class<*>): Boolean = PLATFORM.any { type.name.startsWith(it) }

    companion object {
        private const val SHIFT = 7
        private val PLATFORM = listOf("java.", "javax.", "kotlin.")

        private fun row(name: String, knownMisses: Map<String, String> = emptyMap(), create: () -> Any) =
            Row(name, create, knownMisses)

        private const val CREATOR_MISS = "a creator's parameter of no field of its own may set any member of its class"
        private const val UNSEEN_MISS = "Jackson does not see it, and the member does not declare it ignored: #9213"

        private fun unseen(type: Class<*>, member: String) = mapOf("${type.name}#$member" to UNSEEN_MISS)

        @JvmStatic
        fun rows(): List<Row> = listOf(
            row("Boolean is-names") { MxIsFlags() },
            row("has- and get-prefixed names") { MxPrefixed() },
            row("acronyms, digits, underscores", unseen(MxAcronyms::class.java, "_under")) { MxAcronyms() },
            row("renamed and aliased") { MxRenamed() },
            row("a renamed constructor parameter") { MxParamRenamed() },
            row("ignored at each site") { MxIgnoredSites() },
            row("setter visibility") { MxSetVisibility() },
            row("whole-property visibility", unseen(MxWholeVisibility::class.java, "whole")) { MxWholeVisibility() },
            row("lateinit, nullable, @JvmField, @JvmName, delegated, @Transient, value class") { MxKinds() },
            row("constructor and body properties") { MxCtor() },
            row("an inherited var") { MxSub() },
            row("an overridden var") { MxOverrider() },
            row("an interface's var") { MxFaceImpl() },
            row("an abstract base's accessor pair over a subclass's member") { MxTally() },
            row("a base class's private var a subclass's hides", unseen(MxHiddenBase::class.java, "shadowed")) {
                MxHider()
            },
            row("a backing var behind a setter") { MxBackedSetter() },
            row("a backing var behind a creator") { MxBackedCreator() },
            row(
                "an ignored var beside a creator-backed property",
                mapOf("${MxBackedCreatorBeside::class.java.name}#ignoredBeside" to CREATOR_MISS),
            ) { MxBackedCreatorBeside() },
            row("a backing list behind a getter", unseen(MxBackedList::class.java, "lines")) { MxBackedList() },
            row("a backing map behind a getter", unseen(MxBackedMap::class.java, "tags")) { MxBackedMap() },
            row("a backing number behind a getter", unseen(MxBackedCount::class.java, "counted")) { MxBackedCount() },
            row("a list with a private setter") { MxPrivateSetList() },
            row("a held value object") { MxBox() },
            row("an unwrapped member") { MxUnwrapping() },
            row("a list's element") { MxListing() },
            row("an ignored field whose named getter and setter hold it") { MxMarkedButHeld() },
            row("an ignored backing var behind a setter") { MxIgnoredBacking() },
            row("an ignored map behind an any-getter and an any-setter") { MxIgnoredEntries() },
            row("a Java bean") { JavaMxBean() },
            row("Java: a getter alone, an m-prefixed field, an is-getter, a public field") { JavaMxShapes() },
        )
    }
}
