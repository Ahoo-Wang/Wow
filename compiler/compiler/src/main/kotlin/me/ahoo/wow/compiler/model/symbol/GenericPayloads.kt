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

package me.ahoo.wow.compiler.model.symbol

import com.google.devtools.ksp.symbol.KSClassDeclaration

/**
 * A class the kernel finds by its class takes no type parameters (#9062): an event, a command, an aggregate's state
 * and its root. The log, the codecs and the Manifest name a payload by its raw class, one name and one schema for
 * every instantiation, so a type argument does not survive the way back: a replayed `Envelope<Money>` would hold a
 * map where the decision held a `Money`. A generic base class whose concrete subclasses are bound stays valid, as
 * does a concrete class with generic properties: the class found is concrete.
 */
internal object GenericPayloads {
    private const val GENERIC = "a class with type parameters"

    private const val EVENT = "an event is stored and read back by its class alone, so a type argument is lost on " +
        "replay: give each payload type an event class of its own, with no type parameters (a generic base class " +
        "whose concrete subclasses are the events stays valid)"

    private const val COMMAND = "a command's body is read by its class alone, at the endpoint and on every hop, " +
        "so a type argument is lost: give each payload type a command class of its own, with no type parameters " +
        "(a generic base class whose concrete subclasses are the commands stays valid)"

    /** Whether [declaration] has type parameters, which a class the kernel finds by its class cannot have. */
    fun isGeneric(declaration: KSClassDeclaration): Boolean = declaration.typeParameters.isNotEmpty()

    /** [site] takes [taken], an event class with type parameters, or whose event class [generic] has them. */
    fun eventProblem(site: String, taken: String, generic: KSClassDeclaration?): String {
        val what = generic?.let { "whose event class ${it.sourceName()} has type parameters" } ?: GENERIC
        return "$site takes $taken, $what: $EVENT"
    }

    /** [site] takes [taken], a command class with type parameters. */
    fun commandProblem(site: String, taken: String): String = "$site takes $taken, $GENERIC: $COMMAND"

    /** The `@MountedCommand` class [name] has type parameters. */
    fun mountedProblem(name: String): String = "mounted command $name has type parameters: $COMMAND"

    /** The aggregate's state [name] has type parameters. */
    fun stateProblem(name: String): String =
        "the state $name has type parameters: a state is read back from its snapshot by its class alone, so a " +
            "type argument is lost: declare the state without type parameters (a generic base class with a " +
            "concrete subclass as the state stays valid)"

    /** The aggregate root [name], built from a state of its own, has type parameters. */
    fun rootProblem(name: String): String =
        "the aggregate root $name has type parameters, which the generated model, constructing it by its class " +
            "alone, cannot give: declare the root without type parameters (a generic base class with a concrete " +
            "subclass as the root stays valid)"
}
