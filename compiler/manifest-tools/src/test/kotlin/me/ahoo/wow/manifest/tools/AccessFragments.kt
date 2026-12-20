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

import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.WriteOnlyAttributes

// The fragments the access attribute rows generate (#7849): states, each with the attributes the compiler lists.

/** A fragment of one aggregate a state of [states], with the access attributes listed beside it, in order. */
internal fun accessFragment(vararg states: Pair<String, List<String>>): Manifest {
    val aggregates = states.mapIndexed { index, (state, attributes) ->
        AggregateManifest(
            AGGREGATES[index],
            state = StateManifest(schemaRef(state)),
            access = attributes.map { AccessAttributeManifest(it, AccessAttributeManifest.Type.STRING) },
        )
    }
    return Manifest(contexts = listOf(ContextManifest("office", aggregates = aggregates)))
}

/**
 * The failure generating [states]' fragment gives, their classes loaded from [classLoader]; null when it builds. Each
 * state lists its attributes.
 */
internal fun accessRefusal(
    vararg states: Pair<String, List<String>>,
    classLoader: ClassLoader = AccessFragments::class.java.classLoader,
): String? = try {
    SchemaIntrospector(classLoader).complete(accessFragment(*states))
    null
} catch (refused: IllegalStateException) {
    refused.message
}

/**
 * What the check of write-only access attributes ([WriteOnlyAttributes]) alone answers of [states], as [accessRefusal]
 * lists them: the generation refuses first a state whose value Wow's JSON writes under no name the class reads it by
 * (#9143), so a row about which members the check reads asks it directly.
 */
internal fun attributeRefusal(
    vararg states: Pair<String, List<String>>,
    classLoader: ClassLoader = AccessFragments::class.java.classLoader,
): String? = try {
    WriteOnlyAttributes.require(accessFragment(*states).contexts.flatMap { it.aggregates }) {
        Class.forName(it, false, classLoader)
    }
    null
} catch (refused: IllegalStateException) {
    refused.message
}

/** [accessRefusal] of one [state] listing [attributes]. */
internal fun accessRefusal(state: Class<*>, vararg attributes: String): String? =
    accessRefusal(state.name to attributes.toList())

/** What the access attribute rows expect of a refusal's words. */
internal object AccessFragments {
    const val REFUSED = "Access attributes that are write-only values:"
    const val WAY_OUT = "Remove @Access, or derive the attribute from a value Wow's JSON writes."
    const val UNCHECKED = "States whose access attributes cannot be checked for write-only values"

    /**
     * The words naming [state]'s [member] (`property region`, `function getVault`), refused as a value Wow's JSON reads
     * as [read], by Jackson's internal name, and writes under none of its names.
     */
    fun named(state: Class<*>, member: String, read: String): String =
        "${state.name}'s @Access $member, which Wow's JSON reads as $read and writes under none of its names"

    /**
     * The words naming the value [state] (a class name) reads as [read] and Wow's JSON writes under no name the class
     * reads it by, refused for the state as a whole, attribute or not, before its attributes are asked of (#9143).
     */
    fun unwritten(state: String, read: String): String =
        "States whose classes read a value Wow's JSON leaves out: office.document state ($state): $read, "
}

private val AGGREGATES = listOf("document", "folder", "binder")
