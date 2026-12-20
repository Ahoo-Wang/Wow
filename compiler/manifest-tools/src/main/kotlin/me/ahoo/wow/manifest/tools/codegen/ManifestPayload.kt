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

package me.ahoo.wow.manifest.tools.codegen

import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest

/**
 * A payload of a Manifest's contexts that Wow reads by its schema: an aggregate's [state][Kind.STATE], one of its
 * [events][Kind.EVENT], or a [command][Kind.COMMAND] of the context or of an aggregate (any command may be the body of
 * a schedule's event). [owner] is the aggregate (`shop.order`) or, for a context's own command, the context (`shop`);
 * [ref] is its schema, a definition of `$defs`. The build's checks of what a read takes walk these ([of]).
 */
internal class ManifestPayload(val kind: Kind, val owner: String, val name: String, val ref: String) {
    enum class Kind { STATE, EVENT, COMMAND }

    /** How a build's message names it: `shop.order state`, `shop.order event Placed`, `shop command Open`. */
    val label: String
        get() = when (kind) {
            Kind.STATE -> "$owner state"
            Kind.EVENT -> "$owner event $name"
            Kind.COMMAND -> "$owner command $name"
        }

    companion object {
        /** The payloads of [contexts] that have a schema of `$defs`, each context's commands before its aggregates'. */
        fun of(contexts: List<ContextManifest>): List<ManifestPayload> = contexts.flatMap { context ->
            context.commands.map { ManifestPayload(Kind.COMMAND, context.name, it.name, it.schema) } +
                context.aggregates.flatMap { aggregate ->
                    val owner = "${context.name}.${aggregate.name}"
                    listOf(ManifestPayload(Kind.STATE, owner, aggregate.name, aggregate.state.schema)) +
                        aggregate.events.map { ManifestPayload(Kind.EVENT, owner, it.name, it.schema) } +
                        aggregate.commands.map { ManifestPayload(Kind.COMMAND, owner, it.name, it.schema) }
                }
        }.filter { Manifest.isSchemaRef(it.ref) }
    }
}
