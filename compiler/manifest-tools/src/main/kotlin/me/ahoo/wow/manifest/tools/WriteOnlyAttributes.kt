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

import me.ahoo.wow.api.annotation.Access
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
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
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.memberFunctions
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter
import kotlin.reflect.jvm.javaMethod

/**
 * The access attributes (`@Access`) whose member Wow's JSON reads and writes none of, which generating the Manifest
 * refuses (#7849): an attribute is answered raw as `access.<name>` by every read of its state and on the state's
 * published stream, and is stamped on the stored records, while no read answers a write-only value.
 *
 * This is the generation's half of the refusal, for what no mark on the member shows. The model processor refuses at
 * compile time a member marked write-only, on itself or on a declaration it overrides, as the source holds the marks,
 * which Jackson's view of the compiled class may have dropped (a value class's mangled getter, a synthetic method, an
 * ignored property). Here the answer is Jackson's for the state's class, as Wow's JSON reads and writes it
 * ([JacksonReads]), whatever the marks: a member is a write-only value when Wow's JSON reads a property of it and
 * writes none of that property, which the state's schema marks `writeOnly`. That is an ignored getter beside a named
 * setter, a getter Jackson does not detect, an `internal` constructor property, a secondary or factory
 * `@JsonCreator`'s `WRITE_ONLY` parameter, a getter function beside a `WRITE_ONLY` setter.
 *
 * A member's properties are Jackson's, as its collector names the member's compiled accessors ([Described.propertiesOf]),
 * never by the member's Kotlin name: of a property, the one its getter is the getter of (`getXCoord` of `XCoord`, a
 * `@JvmName("getVault")` getter of `vault`) and the one of its field (`region` of an `internal` constructor property,
 * whose getter `getRegion$main` is of another); of a function, the one it is the getter of, by a `get` or an `is` name
 * or by a `@JsonProperty` of its own or of a function it overrides. A function Jackson names no getter
 * (`fun orgPath()`, `gettable()`) has none, nor has an accessor Jackson holds no member of (a synthetic method). What a
 * member derives from a write-only value no description says: a function returning a write-only field's value under a
 * name of its own is past both halves.
 *
 * The members are the state class's, found by Kotlin reflection as the processor takes them: a property or a function
 * with no parameters, its own `@Access` or that of the declaration it overrides, nearest first, named as `@Access`
 * says, else by its Kotlin name ([membersOf]). They match the fragment's attributes one to one, or the generation
 * fails, naming what does not match: a class Kotlin reflection cannot read is refused, not passed.
 */
internal object WriteOnlyAttributes {
    private val PLATFORM = listOf("java.", "javax.", "kotlin.")

    /**
     * Fails when an access attribute of [aggregates] is a write-only value, naming each of them with its state, its
     * member and its property, or when the attributes do not match the `@Access` members of their states' classes
     * ([load]), naming what does not.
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
                        described.writeOnly(member).takeIf { it.isNotEmpty() }?.let { properties ->
                            "${state.name}'s attribute ${member.attribute}, $member, which Wow's JSON reads as " +
                                "${properties.joinToString(" and ") { "the property $it" }} and writes none of"
                        }
                    }
                }
            }
        check(unmatched.isEmpty()) { unmatchedProblem(unmatched.sorted()) }
        check(writeOnly.isEmpty()) { problem(writeOnly.sorted()) }
    }

    /** The failure of [problems]: each attribute, its state, its member and its property, then the ways out. */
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
     * carries `@Access` or overrides the nearest declaration that does, as the processor takes them.
     */
    private fun membersOf(type: Class<*>): List<Member> {
        val supertypes = OverriddenMembers.supertypes(type)
            .filter { supertype -> PLATFORM.none { supertype.name.startsWith(it) } }
            .map { it.kotlin }
        val properties = type.kotlin.memberProperties.mapNotNull { property ->
            accessOf(property, supertypes) { it.declaredMemberProperties.firstOrNull { it.name == property.name } }
                ?.let { Member(it.name.ifEmpty { property.name }, property, property.javaGetter, property.javaField) }
        }
        val functions = type.kotlin.memberFunctions.filter { it.parameters.size == 1 }.mapNotNull { function ->
            accessOf(function, supertypes) { supertype ->
                supertype.declaredMemberFunctions.firstOrNull { it.name == function.name && it.parameters.size == 1 }
            }?.let { Member(it.name.ifEmpty { function.name }, function, function.javaMethod, null) }
        }
        return properties + functions
    }

    /**
     * The `@Access` of [member], else of the declaration of it the nearest of [supertypes] has ([declared]); a private
     * declaration is none, as no member overrides it.
     */
    private fun accessOf(
        member: KCallable<*>,
        supertypes: List<KClass<*>>,
        declared: (KClass<*>) -> KCallable<*>?,
    ): Access? = member.findAnnotation<Access>()
        ?: supertypes.firstNotNullOfOrNull { supertype ->
            declared(supertype)?.takeIf { it.visibility != KVisibility.PRIVATE }?.findAnnotation<Access>()
        }

    /**
     * The member Jackson holds for [method] among [methods]: the method of its name with no parameter that is no
     * bridge, as Jackson holds one member for a name and its parameters, its annotations merged with those of the
     * methods it overrides. Kotlin reflection may give a supertype's declaration where Jackson holds the class's, and
     * the JVM lists a bridge, which Kotlin gives no annotation, in no set order beside the method it bridges.
     */
    internal fun annotatedAmong(methods: Iterable<AnnotatedMethod>, method: Method): AnnotatedMethod? =
        methods.firstOrNull { it.name == method.name && it.parameterCount == 0 && !it.annotated.isBridge }

    /**
     * An `@Access` member of a state: the [attribute] it is, the Kotlin [callable], a property or a function, the
     * [method] Jackson would read its value by, its getter or the function (null for a property without a getter,
     * `@JvmField`), and the [field] of a property that has one.
     */
    private class Member(val attribute: String, val callable: KCallable<*>, val method: Method?, val field: Field?) {
        override fun toString(): String =
            "@Access ${if (callable is KProperty<*>) "property" else "function"} ${callable.name}"
    }

    /** What Wow's JSON reads and writes of [type], as Jackson's descriptions of it say. */
    private class Described(type: Class<*>) {
        private val reading = JacksonReads.reading(type)
        private val writing = JacksonReads.writing(type)
        private val config = WowJson.mapper.serializationConfig()
        private val introspector = config.annotationIntrospector
        private val naming = config.accessorNaming.forPOJO(config, writing.classInfo)

        /** The properties of [member] Wow's JSON reads and writes none of, by their internal names; none for most. */
        fun writeOnly(member: Member): List<String> = propertiesOf(member)
            .filter { JacksonReads.reads(reading, it) && !JacksonReads.writes(writing, it) }

        /**
         * The internal names of the properties Jackson's collector puts [member]'s compiled accessors in: its getter's
         * or the function's ([getterName]), when Jackson holds it, and its field's, the introspector's implicit name of
         * the field or its own, when it has one: fields of one name, a class's and a superclass's, are of one property.
         */
        fun propertiesOf(member: Member): Set<String> {
            val getter = member.method?.let { annotatedAmong(writing.classInfo.memberMethods(), it) }?.let(::getterName)
            val field = member.field?.let { field -> writing.classInfo.fields().firstOrNull { it.name == field.name } }
                ?.let { introspector.findImplicitPropertyName(config, it) ?: it.name }
            return setOfNotNull(getter, field)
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
