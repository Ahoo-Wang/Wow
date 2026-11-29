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

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree

/**
 * The rule that no reference of a Manifest dangles (#7294): every `#/$defs/<key>` a document holds, anywhere (a
 * command's schema, a subscription's reference by class, an event taken by type, a schema's own `$ref`), has its
 * schema under `<key>` in the same document's `$defs`. The writers of a module's completed fragment and of a context's
 * contract hold their output to it, as the merge holds the service's Manifest ([ManifestTools.merge]).
 */
internal object SchemaReferences {
    /** The `#/$defs/` references [manifest] holds whose schema its `$defs` does not, distinct and sorted. */
    fun dangling(manifest: Manifest): List<String> {
        val references = sortedSetOf<String>()
        fun visit(node: Any?) {
            when (node) {
                is Map<*, *> -> node.values.forEach(::visit)
                is List<*> -> node.forEach(::visit)
                is String -> if (Manifest.isSchemaRef(node) && Manifest.schemaKey(node) !in manifest.defs) {
                    references += node
                }
            }
        }
        visit(ManifestTree.write(manifest))
        return references.toList()
    }

    /** Fails, naming [document] and each reference of [manifest] that dangles, when one does. */
    fun check(manifest: Manifest, document: String) {
        val dangling = dangling(manifest)
        check(dangling.isEmpty()) {
            "$document refers to schemas it does not hold: ${dangling.joinToString()}. Every #/\$defs/ reference of a " +
                "Manifest keeps its schema in the document: rebuild the module with this version of the Wow Gradle " +
                "plugin (a fragment completed by an earlier one may lack the schema of a peer's event a subscription " +
                "takes by type), and refer only to definitions the fragment holds in a schema declared in " +
                "wow { schemaOverrides }."
        }
    }
}
