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

package me.ahoo.wow.manifest.tools.compat

import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.tools.ManifestTools

/**
 * The rule that no reference of a Manifest dangles (#7294): every `#/$defs/<key>` a document refers to, wherever a
 * reference can be (a command's schema, a subscription's reference by class, an event taken by type, a schema's
 * `$ref`, `$dynamicRef` or `$recursiveRef` wherever it sits), has its schema under `<key>` in the same document's
 * `$defs`; a string in a schema that no reference keyword holds is a value, though it reads like one (a `const`, a
 * `default`, a `description`; #7697). The writers of a module's completed fragment and of a context's contract hold
 * their output to it, and the merge each fragment on the class path ([ManifestTools.merge]), as a node's start holds
 * its own.
 */
internal object SchemaReferences {
    /**
     * The `#/$defs/` references [manifest] holds whose schema its `$defs` does not, distinct and sorted
     * ([Manifest.danglingSchemaRefs], which a node's start holds its own fragments to as well).
     */
    fun dangling(manifest: Manifest): List<String> = manifest.danglingSchemaRefs

    /** Fails, naming [document] and each reference of [manifest] that dangles, when one does. */
    fun check(manifest: Manifest, document: String) {
        val dangling = dangling(manifest)
        check(dangling.isEmpty()) {
            "$document refers to schemas it does not hold: ${dangling.joinToString()}. Every #/\$defs/ reference of a " +
                "Manifest keeps its schema in the document: rebuild the module with this version of the Wow Gradle " +
                "plugin (a fragment an earlier one completed may lack the schema of a peer's event a subscription " +
                "takes by type, or of a command its subscriptions or aggregates schedule; apply the me.ahoo.wow " +
                "plugin to a module whose fragment is not completed), and refer only to definitions the fragment " +
                "holds in a schema declared in wow { schemaOverrides }."
        }
    }

    /**
     * Fails when any state or event schema of [manifest] refers where no walk follows, including a `$defs` value (its
     * own or one it reaches) that is not a schema object ([SensitiveSchemas.unfollowedFrom], #7764). Command schemas
     * are not held to it, and non-`#/$defs/` schema names are left to
     * [me.ahoo.wow.manifest.ManifestMerger].
     */
    fun checkPayloadSchemas(manifest: Manifest, document: String) {
        val problems = manifest.contexts.flatMap { context ->
            context.aggregates.flatMap { aggregate ->
                val owner = "${context.name}.${aggregate.name}"
                val payloads = listOf("the state of $owner" to aggregate.state.schema) +
                    aggregate.events.map { "the body of event ${it.name} of $owner" to it.schema }
                payloads.flatMap { (payload, schema) ->
                    if (!Manifest.isSchemaRef(schema)) {
                        emptyList()
                    } else {
                        SensitiveSchemas.unfollowedFrom(Manifest.refSchema(Manifest.schemaKey(schema)), manifest.defs)
                            .map { reference -> "$payload ($schema): $reference" }
                    }
                }
            }
        }
        check(problems.isEmpty()) {
            "$document holds payload schemas that refer where no walk follows:\n" +
                problems.joinToString("\n") { "- $it" }
        }
    }
}
