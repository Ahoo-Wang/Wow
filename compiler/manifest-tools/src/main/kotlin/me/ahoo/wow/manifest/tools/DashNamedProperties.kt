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
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.ser.bean.BeanSerializerBase
import kotlin.reflect.KProperty
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.javaField
import kotlin.reflect.jvm.javaGetter

/**
 * The build's check of a Kotlin property named with a dash (`` val `card-id` ``, #9077). Kotlin compiles its getter as
 * `getCard-id`, and jackson-module-kotlin cuts a getter's implicit name at its first dash (the rule that strips a value
 * class accessor's mangled suffix, `getPhone-eZjBDos`), so Jackson takes the getter as the property `card` and the
 * field and the constructor parameter as the property `card-id`: Wow's JSON writes `{"card": …}`, which the class does
 * not read back, and the schema describes both names.
 *
 * The generation refuses such a property ([problems]) on every class a command, an event, a state or a service route's
 * response reaches, a member's class it unwraps included, when Jackson writes its getter under another name than it
 * reads the property by: the getter's implicit name, which no `@get:JsonProperty` names, or a name its field and its
 * constructor parameter do not share. A computed property is refused unless its getter is named, written silently
 * under the cut name otherwise. The property is told by its name in Kotlin's metadata, never by its getter's: a
 * property of a value class's type has a getter of the same shape (`getDept-QAFSK2U` of `dept`). A `@JvmField`
 * property has no getter, a getter Jackson does not write is not this check's (a value the reader takes and the writer
 * leaves out is refused by [UnwrittenReads]), and neither is a class Jackson does not write as an object of its
 * properties: an enumeration, a value class, a class with a `@JsonValue`, or one Jackson writes with a serializer of
 * its own (#9179).
 */
internal object DashNamedProperties {
    /** The dash-named properties of the classes [roots] reach, as Wow's JSON writes them ([WrittenTypes]). */
    fun problems(roots: Collection<Class<*>>): List<Found> = buildList {
        val seen = HashSet<Class<*>>()
        lateinit var walk: WrittenTypes
        walk = WrittenTypes { step ->
            if (seen.add(step.type)) {
                // A class Jackson cannot describe is another check's to refuse, as it says.
                runCatching { describedOf(step.type) }.getOrNull()?.takeIf { writtenAsObject(step.type, it) }?.let {
                    addAll(of(step.type, it.findProperties()))
                    // An unwrapped member's class is written into this one's, which the walk does not step into.
                    unwrappedOf(it).forEach(walk::walk)
                }
            }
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

    /**
     * The properties of [type], whose properties Wow's JSON writes are [written], named with a dash whose getter Wow's
     * JSON writes under another name than it reads them by: its implicit name, or a name that leaves out the
     * property's field and constructor parameter, which keep the property's own.
     */
    private fun of(type: Class<*>, written: List<BeanPropertyDefinition>): List<Found> {
        val config = StateJson.mapper.serializationConfig()
        val introspector = config.annotationIntrospector
        return kotlinPropertiesOf(type).filter { '-' in it.name }.mapNotNull { property ->
            val getter = runCatching { property.javaGetter }.getOrNull() ?: return@mapNotNull null
            val definition = written.firstOrNull { it.getter?.annotated == getter } ?: return@mapNotNull null
            val named = introspector.findNameForSerialization(config, definition.getter)?.hasSimpleName() == true
            val backed = runCatching { property.javaField }.getOrNull() != null
            val readAsWritten = !backed || definition.hasField() || definition.hasConstructorParameter()
            if (named && readAsWritten) null else Found(type, property.name, definition.name)
        }
    }

    /** Whether Wow's JSON writes a value of [type], described as [described], as an object of its properties. */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private fun writtenAsObject(type: Class<*>, described: BeanDescription): Boolean {
        if (type.isEnum || described.findJsonValueAccessor() != null) return false
        if (type.isAnnotationPresent(Metadata::class.java) && runCatching { type.kotlin.isValue }.getOrDefault(false)) {
            return false
        }
        val writing = StateJson.mapper._serializationContext()
        val serializer = try {
            writing.findValueSerializer(writing.constructType(type))
        } catch (_: Exception) {
            StateJson.mapper.clearCaches()
            return false
        } catch (_: StackOverflowError) {
            StateJson.mapper.clearCaches()
            return false
        }
        return serializer is BeanSerializerBase
    }

    /** The classes of the members [described] writes unwrapped, as their properties among its own. */
    private fun unwrappedOf(described: BeanDescription): List<Class<*>> {
        val config = StateJson.mapper.serializationConfig()
        return described.findProperties().mapNotNull { property ->
            property.accessor?.takeIf { config.annotationIntrospector.findUnwrappingNameTransformer(config, it) != null }
                ?.let { property.rawPrimaryType }
        }
    }

    /** [type]'s Kotlin properties, its own and inherited; none for a class Kotlin reflection does not read. */
    private fun kotlinPropertiesOf(type: Class<*>): Collection<KProperty<*>> =
        if (type.isAnnotationPresent(Metadata::class.java)) {
            runCatching { type.kotlin.memberProperties }.getOrNull().orEmpty()
        } else {
            emptyList()
        }

    /** [type] as Jackson's description for writing has it. */
    private fun describedOf(type: Class<*>): BeanDescription {
        val config = StateJson.mapper.serializationConfig()
        val introspector = config.classIntrospectorInstance()
        val javaType = config.constructType(type)
        return introspector.introspectForSerialization(javaType, introspector.introspectClassAnnotations(javaType))
    }
}
