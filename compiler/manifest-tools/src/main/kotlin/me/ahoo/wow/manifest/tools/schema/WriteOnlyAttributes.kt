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

import me.ahoo.wow.api.annotation.Access
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.model.DescribedClass
import me.ahoo.wow.manifest.tools.model.OverriddenMembers
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.introspect.AnnotatedMethod
import java.lang.reflect.Field
import java.lang.reflect.Method
import kotlin.reflect.KCallable
import kotlin.reflect.KClass
import kotlin.reflect.KProperty
import kotlin.reflect.KVisibility
import kotlin.reflect.full.declaredMemberFunctions
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.hasAnnotation
import kotlin.reflect.full.memberFunctions
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaMethod

/**
 * The `@Access` members of a state whose value Wow's JSON reads and never writes, which generating the Manifest
 * refuses (#7849): an access attribute is answered raw as `access.<name>` by every read of its state and on the
 * state's published stream, and is stamped on the stored records, while no read answers a write-only value.
 *
 * This is the generation's half of the refusal, for what no mark on the member shows. The model processor refuses at
 * compile time a member marked write-only, on itself or on a declaration it overrides, as the source holds the marks,
 * which Jackson's view of the compiled class may have dropped (a value class's mangled getter, a synthetic method, an
 * ignored property). Here the answer is Jackson's for the state's class, as Wow's JSON reads and writes it
 * ([DescribedClass], the class's `@JsonIgnoreProperties` and `@JsonIncludeProperties` taken), whatever the marks.
 *
 * A member's properties are Jackson's, by the member's compiled accessors ([Described.propertiesOf]): of a property,
 * the one Jackson's naming makes its getter the getter of and the one of its field's name; of a function, the one it
 * is the getter of, by a `get` or an `is` name or by a `@JsonProperty` of its own or of a function it overrides. A
 * member is a write-only value when Wow's JSON reads one of its properties and writes none of them: an ignored getter
 * beside a named setter or a named creator parameter, a getter Jackson does not detect, a secondary or factory
 * `@JsonCreator`'s `WRITE_ONLY` parameter, `@JsonIgnoreProperties(value = [...], allowSetters = true)`, a getter
 * function beside a `WRITE_ONLY` setter. A member Wow's JSON writes under one of its names is not, the name being
 * another than its Kotlin one or not (`@get:JvmName("getPinCode") var pin`, written as `pinCode`; an `internal val
 * region`, written as `region$main`); nor is one it neither reads nor writes (`@JsonIgnore`, `fun orgPath()`).
 *
 * What the descriptions do not say, this cannot see:
 * - a member Wow's JSON writes no value of while another member's getter writes under its name
 *   (`@get:JsonIgnore @set:JsonProperty var region` beside `@get:JsonProperty("region") val shown`) builds, as does a
 *   function returning a write-only value under a name of its own (`fun keptOf()`): what a member derives no
 *   description says;
 * - a member an any-getter writes the name of (`@get:JsonIgnore @set:JsonProperty var pin` beside an `@JsonAnyGetter`
 *   whose map holds `"pin"`) is refused, the any-getter's keys being no description's.
 *
 * The members are those of the state class Kotlin reflection finds: a property or a function with no parameters that
 * carries `@Access`, or overrides a declaration of any supertype that does, a superset of the members the processor
 * takes as attributes, so no name is compared with the fragment's. A state the fragment lists access attributes of
 * and whose class Kotlin reflection finds no such member in, or cannot read, stops the generation: it cannot be
 * checked.
 */
internal object WriteOnlyAttributes {
    private val PLATFORM = WrittenShapes.PLATFORM_PACKAGES

    /**
     * Fails when a state of [aggregates], loaded by [load], has an `@Access` member that is a write-only value, naming
     * each with its state and the properties Wow's JSON reads it as, or when a state that lists access attributes
     * cannot be checked.
     */
    fun require(aggregates: List<AggregateManifest>, load: (String) -> Class<*>) {
        val unchecked = mutableListOf<String>()
        val writeOnly = mutableListOf<String>()
        aggregates.groupBy({ Manifest.schemaKey(it.state.schema) }, { it.access.isNotEmpty() })
            .forEach { (key, listing) ->
                val state = load(key)
                val members = runCatching { membersOf(state) }
                if (members.getOrNull().isNullOrEmpty()) {
                    if (true in listing) unchecked += unchecked(state, members.exceptionOrNull())
                    return@forEach
                }
                val described = Described(state)
                writeOnly += members.getOrThrow().mapNotNull { member ->
                    described.writeOnly(member)?.let { "${state.name}'s $member, $it" }
                }
            }
        check(unchecked.isEmpty()) { uncheckedProblem(unchecked.sorted()) }
        check(writeOnly.isEmpty()) { problem(writeOnly.sorted()) }
    }

    /** The failure of [problems]: each member, its state and why, then the ways out. */
    fun problem(problems: List<String>): String =
        "Access attributes that are write-only values: ${problems.joinToString("; ")}. An access attribute is " +
            "answered raw as access.<name> by every read of its state and on its published stream, and is stamped on " +
            "the stored records, while no read answers a write-only value. Remove @Access, or derive the " +
            "attribute from a value Wow's JSON writes."

    private fun unchecked(state: Class<*>, cause: Throwable?): String = cause
        ?.let { "${state.name}, which Kotlin reflection cannot read: $it" }
        ?: "${state.name}, in which Kotlin reflection finds no @Access member"

    private fun uncheckedProblem(problems: List<String>): String =
        "States whose access attributes cannot be checked for write-only values, their classes not read as " +
            "compiled: ${problems.joinToString("; ")}. A class a member's type names, missing from the " +
            "module's runtime class path, is one cause."

    /**
     * The `@Access` members of [type], properties before functions: a property, or a function with no parameters, that
     * carries `@Access` or overrides a non-private declaration of any of its supertypes that does.
     */
    private fun membersOf(type: Class<*>): List<Member> {
        val supertypes = OverriddenMembers.supertypes(type)
            .filter { supertype -> PLATFORM.none { supertype.name.startsWith(it) } }
            .map { it.kotlin }
        val properties = type.kotlin.memberProperties.filter { property ->
            accessed(property, supertypes) { it.declaredMemberProperties.firstOrNull { it.name == property.name } }
        }.map { Member(it, it.javaGetter, it.javaField) }
        val functions = type.kotlin.memberFunctions.filter { it.parameters.size == 1 }.filter { function ->
            accessed(function, supertypes) { supertype ->
                supertype.declaredMemberFunctions.firstOrNull { it.name == function.name && it.parameters.size == 1 }
            }
        }.map { Member(it, it.javaMethod, null) }
        return properties + functions
    }

    /**
     * Whether [member] carries `@Access`, or a declaration of it one of [supertypes] has ([declared]) does; a private
     * declaration is none, as no member overrides it.
     */
    private fun accessed(
        member: KCallable<*>,
        supertypes: List<KClass<*>>,
        declared: (KClass<*>) -> KCallable<*>?,
    ): Boolean = member.hasAnnotation<Access>() || supertypes.any { supertype ->
        declared(supertype)?.takeIf { it.visibility != KVisibility.PRIVATE }?.hasAnnotation<Access>() == true
    }

    /**
     * An `@Access` member of a state: the Kotlin [callable], a property or a function, the [method] Jackson would read
     * its value by, its getter or the function (null for a property without a getter, `@JvmField`), and the [field]
     * of a property that has one.
     */
    private class Member(val callable: KCallable<*>, val method: Method?, val field: Field?) {
        override fun toString(): String =
            "@Access ${if (callable is KProperty<*>) "property" else "function"} ${callable.name}"
    }

    /** What Wow's JSON reads and writes of [type], as Jackson's descriptions of it say. */
    private class Described(type: Class<*>) {
        private val described = DescribedClass(type)
        private val classInfo = described.writing.classInfo
        private val config = WowJson.mapper.serializationConfig()
        private val introspector = config.annotationIntrospector
        private val naming = config.accessorNaming.forPOJO(config, classInfo)

        /**
         * Why [member] is a write-only value: Wow's JSON reads one of its properties and writes none of them; null
         * when it is none.
         */
        fun writeOnly(member: Member): String? {
            val properties = propertiesOf(member)
            if (properties.any(described::writes)) return null
            val read = properties.filter(described::reads).ifEmpty { return null }
            return "which Wow's JSON reads as ${read.joinToString(" and ")} and writes under none of its names " +
                "(${properties.joinToString(", ")})"
        }

        /**
         * The internal names of the properties Jackson's collector puts [member]'s compiled accessors in: its getter's
         * or the function's ([getterName]), when Jackson holds it, and its field's name, which is the internal name of
         * the property Jackson puts the field in.
         */
        fun propertiesOf(member: Member): Set<String> {
            val getter = member.method
                ?.let { method ->
                    classInfo.memberMethods().firstOrNull { it.name == method.name && it.parameterCount == 0 }
                }
                ?.let(::getterName)
            return setOfNotNull(getter, member.field?.name)
        }

        /**
         * The property Jackson's collector names [method] the getter of, as it names a method with no parameters: the
         * introspector's implicit name, else a `get` or an `is` name by the accessor naming of the class, else, when a
         * `@JsonProperty` names the method explicitly, its own name; null when it is no getter.
         */
        private fun getterName(method: AnnotatedMethod): String? =
            introspector.findImplicitPropertyName(config, method)
                ?: naming.findNameForRegularGetter(method, method.name)
                ?: naming.findNameForIsGetter(method, method.name)
                ?: method.name.takeIf { introspector.findNameForSerialization(config, method) != null }
    }
}
