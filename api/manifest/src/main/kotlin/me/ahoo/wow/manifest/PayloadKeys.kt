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
package me.ahoo.wow.manifest

/**
 * The definitions a fragment that only adds service routes to a context has of the context's states, commands and
 * events. Its module does not see that a class it answers is an aggregate's state, so it keys the class by its name
 * (`shop.CartState`) where the module that declares the context keys it by what it is (`shop.cart`).
 */
internal object PayloadKeys {
    /** The key of a class, or the name of a platform's, in a parameterized key. */
    private val NAME = Regex("[^(),?]+")

    /**
     * [fragments], each definition of those that is also a state's, a command's or an event's of the context, and says
     * the same ([SchemaEquivalence.equivalent]), under that entry's key, with every reference to it and every key of a
     * parameterized class that names it. The class of several entries keeps its own key, as in the module that declares
     * them, and so does a definition that says something else: a subtype as its base's alternative, or a class another
     * version of the module describes. A key the fragment holds already is given to no other definition of it.
     */
    fun aligned(fragments: List<ManifestFragment>): List<ManifestFragment> {
        val entries = fragments.flatMap { fragment ->
            fragment.manifest.contexts.map { it.name to entriesOf(it, fragment.manifest) }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, held) -> single(held.flatten()) }
        return fragments.map { aligned(it, entries) }
    }

    /** The definition of a state, a command or an event: its [key] in [manifest], and its class [type]. */
    private class Entry(val key: String, val type: String, val manifest: Manifest) {
        /** Whether the definition [other] of [schemas] describes the class as this one does. */
        fun saysTheSame(other: String, schemas: Schemas): Boolean =
            SchemaEquivalence.equivalent(manifest.defs[key], manifest.defs, schemas.defs[other], schemas.defs)
    }

    private fun entriesOf(context: ContextManifest, manifest: Manifest): List<Entry> =
        context.aggregates.flatMap { aggregate ->
            listOf(aggregate.state.schema) + aggregate.domainCommands.map { it.schema } + aggregate.events.map { it.schema }
        }.distinct().mapNotNull { ref ->
            manifest.schemas.classNameAt(ref)?.let { Entry(Manifest.schemaKey(ref), it, manifest) }
        }

    /** The one entry of each class of [entries] that has one, by the class. */
    private fun single(entries: List<Entry>): Map<String, Entry> =
        entries.groupBy { it.type }.filterValues { it.size == 1 }.mapValues { it.value.single() }

    private fun aligned(fragment: ManifestFragment, entries: Map<String, Map<String, Entry>>): ManifestFragment {
        val manifest = fragment.manifest
        val schemas = manifest.schemas
        val contexts = manifest.contexts.mapTo(HashSet()) { it.name }
        val held = schemas.keys.mapNotNull { key ->
            val type = schemas.classNameOf(key) ?: return@mapNotNull null
            val entry = key.substringBefore('.').takeIf(contexts::contains)?.let(entries::get)?.get(type)
            entry?.takeIf { it.key !in schemas && it.saysTheSame(key, schemas) }?.let { key to it.key }
        }.toMap()
        if (held.isEmpty()) return fragment
        // A parameterized class's key names its arguments by theirs: `shop.Page(shop.CartState)`.
        val keys = held + schemas.keys.filter { '(' in it }.associateWith { key ->
            NAME.replace(key) { name -> held[name.value] ?: name.value }
        }
        return ManifestFragment(
            fragment.source,
            manifest.copyWith(
                contexts = manifest.contexts.map { context ->
                    context.copyWith(routes = context.routes.map { it.renamed(keys) })
                },
                defs = manifest.defs.entries.associate { (key, schema) ->
                    (keys[key] ?: key) to SchemaWalk.renamed(schema, keys)
                },
            ),
        )
    }
}
