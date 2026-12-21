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

package me.ahoo.wow.compiler.model.subscription

import com.google.devtools.ksp.symbol.KSClassDeclaration
import me.ahoo.wow.api.annotation.Revision
import me.ahoo.wow.compiler.model.aggregate.UpgradeBinding
import me.ahoo.wow.compiler.model.aggregate.UpgradeResolver
import me.ahoo.wow.compiler.model.symbol.AnnotationArguments
import me.ahoo.wow.compiler.model.symbol.argumentsOf
import me.ahoo.wow.compiler.model.symbol.sourceName

/**
 * The upgrades an event class of another context's api carries on itself, as a handler that takes it binds them
 * (`ProcessorBinding.upgrading`, #7644): the class as Kotlin source, its `@Revision`, and its `@Upgrade` functions in
 * order of the revision they upgrade from.
 */
internal data class PeerChain(val event: String, val revision: Int, val upgrades: List<UpgradeBinding>)

/** Reads the chains of the event classes a handler of another context's stream takes. */
internal object PeerChains {
    /**
     * The chains of [classes], the concrete event classes of another context a handler takes, those that carry an
     * upgrade; a class compiled in this module carries none. What the producer's compiler refuses of a function on
     * the class (its signature, its visibility, a revision out of range, two from one revision) is one of [problems]
     * here too, since the generated binding would call it; one written on the class for another event is that
     * event's, and left out.
     */
    fun of(classes: List<KSClassDeclaration>, problems: MutableList<String>): List<PeerChain> =
        classes.mapNotNull { declaration ->
            val event = declaration.sourceName() ?: return@mapNotNull null
            val functions = UpgradeResolver.travelling(declaration).filter { it.event == event }
            if (functions.isEmpty()) return@mapNotNull null
            val revision = declaration.argumentsOf(Revision::class, problems)?.int(AnnotationArguments.VALUE) ?: 1
            val name = declaration.simpleName.asString()
            val outOfRange = functions.filter { it.from !in 1 until revision }.map {
                "upgrade ${it.name} of $name from revision ${it.from}: $name is at revision $revision"
            }
            val twice = functions.groupBy { it.from }.filterValues { it.size > 1 }.map { (from, two) ->
                "two upgrades of $name from revision $from: ${two.joinToString { it.name }}"
            }
            val found = functions.flatMap { it.problems } + outOfRange + twice
            problems += found
            if (found.isNotEmpty()) return@mapNotNull null
            PeerChain(event, revision, functions.sortedBy { it.from }.map { it.binding.copy(event = event) })
        }
}
