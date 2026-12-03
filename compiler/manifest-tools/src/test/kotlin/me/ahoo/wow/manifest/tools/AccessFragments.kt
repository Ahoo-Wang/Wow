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

/** [accessRefusal] of one [state] listing [attributes]. */
internal fun accessRefusal(state: Class<*>, vararg attributes: String): String? =
    accessRefusal(state.name to attributes.toList())

/** What the access attribute rows expect of a refusal's words. */
internal object AccessFragments {
    const val REFUSED = "Access attributes that are write-only values:"
    const val READ = "which Wow's JSON reads and writes none of"
    const val WAY_OUT = "Remove @Access, or derive the attribute from a value Wow's JSON writes."
    const val UNMATCHED = "The access attributes of the fragment do not match the @Access members of their states' classes:"

    /** The words naming [state]'s [attribute], its [member] (`property region`), and why. */
    fun named(state: Class<*>, attribute: String, member: String, why: String = READ): String =
        "${state.name}'s attribute $attribute, @Access $member, $why"

    /** The words of a getter-only member marked `WRITE_ONLY` on [owner]'s [method]. */
    fun marked(owner: Class<*>, method: String): String =
        "marked WRITE_ONLY on the method ${owner.name}.$method or one it overrides, which Wow's JSON writes none of"
}

private val AGGREGATES = listOf("document", "folder", "binder")
