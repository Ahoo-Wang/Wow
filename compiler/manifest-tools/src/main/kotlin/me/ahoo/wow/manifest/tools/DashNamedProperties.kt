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

import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.introspect.BeanPropertyDefinition
import kotlin.reflect.KProperty
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.javaGetter

/**
 * The build's check of a Kotlin property named with a dash (`` val `card-id` ``, #9077). Kotlin compiles its getter as
 * `getCard-id`, and jackson-module-kotlin cuts a getter's implicit name at its first dash (the rule that strips a value
 * class accessor's mangled suffix, `getPhone-eZjBDos`), so Jackson takes the getter as the property `card` and the
 * field and the constructor parameter as the property `card-id`: Wow's JSON writes `{"card": …}`, which the class does
 * not read back, and the schema describes both names.
 *
 * The generation refuses such a property ([problems]) on every class a command, an event, a state or a service route
 * reaches, when Jackson writes its getter under the getter's implicit name: one `@get:JsonProperty` does not name. A
 * computed property is refused too, written silently under the cut name. The property is told by its name in Kotlin's
 * metadata, never by its getter's: a property of a value class's type has a getter of the same shape
 * (`getDept-QAFSK2U` of `dept`). A `@JvmField` property has no getter, and a getter Jackson does not write is not this
 * check's (a value the reader takes and the writer leaves out is refused by [UnwrittenReads]).
 */
internal object DashNamedProperties {
    /** The dash-named properties of the classes [roots] reach, as Wow's JSON writes them ([WrittenTypes]). */
    fun problems(roots: Collection<Class<*>>): List<Found> = buildList {
        val seen = HashSet<Class<*>>()
        val walk = WrittenTypes { step ->
            if (seen.add(step.type)) addAll(of(step.type))
            false
        }
        roots.distinct().forEach(walk::walk)
    }.distinctBy { it.where }

    /** Fails with [problem] when [problems] finds any. */
    fun refuse(roots: Collection<Class<*>>) {
        val found = problems(roots)
        check(found.isEmpty()) { problem(found) }
    }

    /** A dash-named property [name] of [type], which Wow's JSON writes as [written]. */
    class Found(val type: Class<*>, val name: String, val written: String) {
        val where: String get() = "${type.name}#$name"

        override fun toString(): String = "$where (written as '$written')"
    }

    /** The failure of [problems]: each property, the cause and the ways out, named after the first property. */
    fun problem(problems: List<Found>): String {
        val first = problems.first()
        return "Kotlin properties named with a dash, which Jackson names after their getter cut at the dash: " +
            "${problems.joinToString("; ")}. jackson-module-kotlin takes a getter's implicit name up to its first " +
            "dash (as it strips a value class accessor's suffix), so Wow's JSON writes '${first.written}' where the " +
            "class reads '${first.name}', and a payload holding it does not read back. Name the getter: " +
            "@get:JsonProperty(\"${first.name}\"), or give the property a name without a dash and " +
            "@JsonProperty(\"${first.name}\")."
    }

    /** The properties of [type] named with a dash whose getter Wow's JSON writes under its implicit name. */
    private fun of(type: Class<*>): List<Found> {
        val dashed = kotlinPropertiesOf(type).filter { '-' in it.name }
        if (dashed.isEmpty()) return emptyList()
        // A class Jackson cannot describe is another check's to refuse, as it says.
        val written = runCatching { writtenOf(type) }.getOrNull() ?: return emptyList()
        val config = StateJson.mapper.serializationConfig()
        val introspector = config.annotationIntrospector
        return dashed.mapNotNull { property ->
            val getter = runCatching { property.javaGetter }.getOrNull() ?: return@mapNotNull null
            val definition = written.firstOrNull { it.getter?.annotated == getter } ?: return@mapNotNull null
            val named = introspector.findNameForSerialization(config, definition.getter)?.hasSimpleName() == true
            if (named) null else Found(type, property.name, definition.name)
        }
    }

    /** [type]'s Kotlin properties, its own and inherited; none for a class Kotlin reflection does not read. */
    private fun kotlinPropertiesOf(type: Class<*>): Collection<KProperty<*>> =
        if (type.isAnnotationPresent(Metadata::class.java)) {
            runCatching { type.kotlin.memberProperties }.getOrNull().orEmpty()
        } else {
            emptyList()
        }

    /** The properties Wow's JSON writes of [type], as Jackson's description for writing has them. */
    private fun writtenOf(type: Class<*>): List<BeanPropertyDefinition> {
        val config = StateJson.mapper.serializationConfig()
        val introspector = config.classIntrospectorInstance()
        val javaType = config.constructType(type)
        return introspector.introspectForSerialization(javaType, introspector.introspectClassAnnotations(javaType))
            .findProperties()
    }
}
