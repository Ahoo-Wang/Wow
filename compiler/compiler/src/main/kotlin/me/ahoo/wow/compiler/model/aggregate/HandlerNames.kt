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

package me.ahoo.wow.compiler.model.aggregate

import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.compiler.model.symbol.ModelNames.AFTER_COMMAND_ANNOTATION
import me.ahoo.wow.compiler.model.symbol.ModelNames.ON_COMMAND_ANNOTATION
import me.ahoo.wow.compiler.model.symbol.ModelNames.ON_SOURCING_ANNOTATION
import me.ahoo.wow.compiler.model.symbol.annotatedIn

/**
 * `@Name` names nothing on a handler of an aggregate (#7777): a command is named by its class and an event by its, each
 * class's own `@Name` in place of its simple name, and a command function, an after hook or a sourcing function has no
 * name of its own. Only a subscription handler's `@Name` names it, in its subscription. A handler that carries one, on
 * itself or on the function it overrides, is refused by name, once however many kinds it is ([HandlerPairs]).
 */
internal object HandlerNames {
    private val NAME: String = Name::class.java.name

    /** What a kind of handler is called ([handler]), and what names what it handles ([named]). */
    private class Words(val handler: String, val named: String)

    private val WORDS = mapOf(
        ON_COMMAND_ANNOTATION to Words("command function", "a command is named by its class, or by @Name on its class"),
        AFTER_COMMAND_ANNOTATION to Words(
            "after hook",
            "an after hook has no name, and a command is named by its class, or by @Name on its class",
        ),
        ON_SOURCING_ANNOTATION to Words("sourcing function", "an event is named by its class, or by @Name on its class"),
    )

    /**
     * The problems of the handlers of [kinds] that carry `@Name`: a command function and an after hook described as
     * [root]'s (`the aggregate root Account`), a sourcing function as [state]'s (`the state AccountState`).
     */
    fun problems(kinds: List<HandlerPairs.Kind>, root: String, state: String): List<String> {
        val seen = HashSet<KSFunctionDeclaration>()
        return kinds.flatMap { kind ->
            val words = WORDS.getValue(kind.annotation)
            val owner = if (kind.annotation == ON_SOURCING_ANNOTATION) state else root
            kind.functions.filter { seen.add(it) && it.annotatedIn(NAME) != null }.map {
                "$owner's ${words.handler} ${it.simpleName.asString()} is annotated @Name, which names nothing on an " +
                    "aggregate's handler: ${words.named}; @Name on a function names a subscription handler (@OnEvent, " +
                    "@OnRejected, @OnCommitted, @OnSchedule) in its subscription, so remove it"
            }
        }
    }
}
