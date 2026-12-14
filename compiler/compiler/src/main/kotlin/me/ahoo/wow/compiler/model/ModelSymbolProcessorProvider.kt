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

package me.ahoo.wow.compiler.model

import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import me.ahoo.wow.compiler.model.subscription.PeerTargets
import me.ahoo.wow.compiler.model.symbol.QueryLeaves

/**
 * Creates the [ModelSymbolProcessor] of a module's KSP run, as its options say.
 *
 * It does not opt the processor in to KSP's new features (backing fields and context parameters,
 * `SymbolProcessorEnvironment.registerProcessorForNewFeatures`), for which KSP 2.3 warns that the processor "has not
 * opted in for upcoming features yet". Opted in, KSP gives a property's `@field:` annotations (`@field:AggregateId`,
 * `@field:JsonProperty`) to its backing field and no longer to the property, where the compiler reads them: opted in,
 * a command's, a state's and an inherited property's `@field:` annotations (KSP 2.3.14) are no longer seen. The
 * processor opts in once the compiler reads a property's annotations from its backing field too, and its symbols are
 * validated without the new features ([me.ahoo.wow.compiler.model.symbol.isValid]) until then.
 */
class ModelSymbolProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor {
        val mode = when (environment.options[OPTION]) {
            "generate" -> ModelSymbolProcessor.Mode.GENERATE
            "report" -> ModelSymbolProcessor.Mode.REPORT
            else -> ModelSymbolProcessor.Mode.OFF
        }
        val manifest = ModelSymbolProcessor.ManifestOptions(
            module = environment.options[MODULE_OPTION]?.ifBlank { null },
            context = environment.options[CONTEXT_OPTION]?.ifBlank { null },
            language = environment.kotlinVersion,
        )
        val leaves = QueryLeaves.parse(environment.options[QUERY_LEAVES_OPTION])
        val peers = PeerTargets.parse(environment.options[PEER_CONTRACTS_OPTION])
        return ModelSymbolProcessor(mode, environment.codeGenerator, environment.logger, manifest, leaves, peers)
    }

    internal companion object {
        /** The KSP option: `generate`, `report`, or absent for nothing. */
        const val OPTION = "wow.model"

        /** The KSP option naming the module's Manifest fragment, `META-INF/wow/manifest/<module>.json`. */
        internal const val MODULE_OPTION = "wow.manifest.module"

        /** The KSP option naming the bounded context of the module's aggregates and subscriptions. */
        internal const val CONTEXT_OPTION = "wow.context"

        /**
         * The KSP option listing the module's query leaves, comma-separated: the classes and properties no query path
         * continues into or below ([QueryLeaves]), `wow { queryLeaves }` and the keys of `wow { schemaOverrides }`.
         */
        internal const val QUERY_LEAVES_OPTION = "wow.query.leaves"

        /**
         * The KSP option listing peer contract files, directories or jars (separated by [java.io.File.pathSeparator]),
         * so the compiler knows which peer aggregate owns each command and event (#7454).
         */
        internal const val PEER_CONTRACTS_OPTION = "wow.peer.contracts"
    }
}
