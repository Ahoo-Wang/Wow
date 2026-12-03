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

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.wow.api.annotation.Access
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.introspect.AnnotatedMethod
import java.lang.reflect.Method
import kotlin.reflect.KCallable
import kotlin.reflect.KClass
import kotlin.reflect.KProperty
import kotlin.reflect.full.declaredMemberFunctions
import kotlin.reflect.full.declaredMemberProperties
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.memberFunctions
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaMethod

/**
 * The access attributes (`@Access`) that are write-only values, which generating the Manifest refuses (#7849): an
 * attribute is answered raw as `access.<name>` by every read of its state and on the state's published stream, and is
 * stamped on the stored records, while no read answers a write-only value.
 *
 * Whether a member is one is Jackson's answer for the state's class, as Wow's JSON reads and writes it
 * ([JacksonReads]), and its annotation introspector's; no annotation is read by any other path. The member's property
 * is Jackson's of the member's Kotlin name for a property, stored or computed (the name its field, its creator's
 * parameter and its getter imply), and for a function the property Jackson's collector names it the getter of
 * ([getterName]): a `get` or an `is` name (`getVault`, `vault`; a Java `isOpen()`, `open`), or a `@JsonProperty` of
 * its own or of a function it overrides. A function Jackson names no getter (`fun orgPath()`) has none. A member is a
 * write-only value when Wow's JSON writes none of its property and
 *
 * - reads it: the property the state's schema marks `writeOnly` (an ignored getter beside a named setter, a getter
 *   Jackson does not detect, a secondary or factory `@JsonCreator`'s `WRITE_ONLY` parameter, a `WRITE_ONLY` field);
 * - or its getter, or the function, says `WRITE_ONLY` by Jackson's annotation introspector: a getter-only member so
 *   marked, which Jackson reads by nothing and writes none of (`@get:JsonProperty(access = WRITE_ONLY) val pin get()`).
 *
 * A member Jackson writes none of for another reason is not: a `@JsonIgnore`d one, a function Jackson makes no
 * property of. Not being in the state's JSON does not mark a value as one no read may answer. What a member derives
 * from a write-only value no description says: deriving an attribute from one is the author's to avoid.
 *
 * The members are the state class's, found by Kotlin reflection as the compiler took them: a property or a function
 * with no parameters, its own `@Access` or that of the declaration it overrides, nearest first, named as `@Access`
 * says, else by its Kotlin name ([membersOf]). They match the fragment's attributes one to one, or the generation
 * fails, naming what does not match: a class Kotlin reflection cannot read is refused, not passed.
 */
internal object WriteOnlyAttributes {
    private val PLATFORM = listOf("java.", "javax.", "kotlin.")

    /**
     * Fails when an access attribute of [aggregates] is a write-only value, naming each of them with its state and its
     * member, or when the attributes do not match the `@Access` members of their states' classes ([load]), naming what
     * does not.
     */
    fun require(aggregates: List<AggregateManifest>, load: (String) -> Class<*>) {
        val unmatched = mutableListOf<String>()
        val writeOnly = mutableListOf<String>()
        aggregates.groupBy({ Manifest.schemaKey(it.state.schema) }, { it.access.map { attribute -> attribute.name } })
            .forEach { (key, listed) ->
                val state = load(key)
                val members = runCatching { membersOf(state) }.getOrElse {
                    unmatched += "${state.name} cannot be read by Kotlin reflection: $it"
                    return@forEach
                }
                unmatched += unmatched(state, listed.flatten().toSet(), members)
                if (members.isNotEmpty()) {
                    val described = Described(state)
                    writeOnly += members.mapNotNull { member ->
                        described.writeOnly(member)?.let { why ->
                            "${state.name}'s attribute ${member.attribute}, $member, $why"
                        }
                    }
                }
            }
        check(unmatched.isEmpty()) { unmatchedProblem(unmatched.sorted()) }
        check(writeOnly.isEmpty()) { problem(writeOnly.sorted()) }
    }

    /** The failure of [problems]: each attribute, its state, its member and why, then the ways out. */
    fun problem(problems: List<String>): String =
        "Access attributes that are write-only values: ${problems.joinToString("; ")}. An access attribute is " +
            "answered raw as access.<name> by every read of its state and on its published stream, and is stamped on " +
            "the stored records, while no read answers a write-only value (#7849). Remove @Access, or derive the " +
            "attribute from a value Wow's JSON writes."

    private fun unmatchedProblem(problems: List<String>): String =
        "The access attributes of the fragment do not match the @Access members of their states' classes: " +
            "${problems.joinToString("; ")}. The fragment and the classes come from one compilation of the module, " +
            "which the generation reads both of: build the module again (#7849)."

    /** What does not match between the attributes [listed] for [state] and its [members]. */
    private fun unmatched(state: Class<*>, listed: Set<String>, members: List<Member>): List<String> {
        val found = members.map { it.attribute }.toSet()
        return (listed - found).map { "${state.name} lists the attribute $it, which no @Access member of it is" } +
            members.filter { it.attribute !in listed }
                .map { "${state.name}'s $it is the attribute ${it.attribute}, which the fragment does not list" }
    }

    /**
     * The `@Access` members of [type], properties before functions: a property, or a function with no parameters, that
     * carries `@Access` or overrides the nearest declaration that does, as the compiler takes them.
     */
    private fun membersOf(type: Class<*>): List<Member> {
        val supertypes = OverriddenMembers.supertypes(type)
            .filter { supertype -> PLATFORM.none { supertype.name.startsWith(it) } }
            .map { it.kotlin }
        val properties = type.kotlin.memberProperties.mapNotNull { property ->
            accessOf(property, supertypes) { it.declaredMemberProperties.firstOrNull { it.name == property.name } }
                ?.let { Member(it.name.ifEmpty { property.name }, property, property.javaGetter) }
        }
        val functions = type.kotlin.memberFunctions.filter { it.parameters.size == 1 }.mapNotNull { function ->
            accessOf(function, supertypes) { supertype ->
                supertype.declaredMemberFunctions.firstOrNull { it.name == function.name && it.parameters.size == 1 }
            }?.let { Member(it.name.ifEmpty { function.name }, function, function.javaMethod) }
        }
        return properties + functions
    }

    /** The `@Access` of [member], else of the declaration of it the nearest of [supertypes] has ([declared]). */
    private fun accessOf(
        member: KCallable<*>,
        supertypes: List<KClass<*>>,
        declared: (KClass<*>) -> KCallable<*>?,
    ): Access? = member.findAnnotation<Access>()
        ?: supertypes.firstNotNullOfOrNull { declared(it)?.findAnnotation<Access>() }

    /**
     * The member Jackson holds for [method] among [methods]: the method of its name with no parameter that is no
     * bridge, as Jackson holds one member for a name and its parameters, its annotations merged with those of the
     * methods it overrides. Kotlin reflection may give a supertype's declaration where Jackson holds the class's, and
     * the JVM lists a bridge, which Kotlin gives no annotation, in no set order beside the method it bridges.
     */
    internal fun annotatedAmong(methods: Iterable<AnnotatedMethod>, method: Method): AnnotatedMethod? =
        methods.firstOrNull { it.name == method.name && it.parameterCount == 0 && !it.annotated.isBridge }

    /**
     * An `@Access` member of a state: the [attribute] it is, the Kotlin [callable], a property or a function, and the
     * [method] Jackson would read its value by, its getter or the function; null for a property without a getter
     * (`@JvmField`).
     */
    private class Member(val attribute: String, val callable: KCallable<*>, val method: Method?) {
        override fun toString(): String =
            "@Access ${if (callable is KProperty<*>) "property" else "function"} ${callable.name}"
    }

    /** What Wow's JSON reads and writes of [type], as Jackson's descriptions of it and its introspector say. */
    private class Described(type: Class<*>) {
        private val reading = JacksonReads.reading(type)
        private val writing = JacksonReads.writing(type)
        private val config = WowJson.mapper.serializationConfig()
        private val introspector = config.annotationIntrospector
        private val naming = config.accessorNaming.forPOJO(config, writing.classInfo)

        /** Why [member] is a write-only value: what Wow's JSON does with its property; null when it is none. */
        fun writeOnly(member: Member): String? {
            val method = member.method?.let { annotatedAmong(writing.classInfo.memberMethods(), it) }
            val property = if (member.callable is KProperty<*>) member.callable.name else method?.let(::getterName)
            if (property == null || JacksonReads.writes(writing, property)) return null
            if (JacksonReads.reads(reading, property)) return "which Wow's JSON reads and writes none of"
            return method?.takeIf { introspector.findPropertyAccess(config, it) == JsonProperty.Access.WRITE_ONLY }
                ?.let {
                    "marked WRITE_ONLY on the method ${it.declaringClass.name}.${it.name} or one it overrides, " +
                        "which Wow's JSON writes none of"
                }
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
