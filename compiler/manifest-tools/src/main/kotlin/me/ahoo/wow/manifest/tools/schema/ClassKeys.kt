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

package me.ahoo.wow.manifest.tools.schema

import me.ahoo.wow.api.annotation.Name
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.manifest.tools.model.WrittenShapes

/**
 * The keys of the classes the context [context] holds as values, by their JVM binary names:
 *
 * - A class of Wow's programming model (`me.ahoo.wow.api.*`) is `wow.` and its path below that package, the same in
 *   every context: `wow.result.CommandResult`, `wow.schedule.JobRule`.
 * - Any other class is `<context>.<name>`: its `@Name`, else its simple name, after the name of the class that encloses
 *   it when one does (`shop.Money`, `shop.Payment.Card`).
 * - A parameterized class (`a.Page(a.Item?)`) is its class's key and its arguments' in parentheses, each followed by `?`
 *   where it is nullable (`shop.Page(shop.Item?)`). An argument of Java's or Kotlin's is its simple name
 *   (`shop.Page(String)`), an array `Array` of its element's (`shop.Page(Array(shop.Item))`).
 *
 * [loadOrNull] finds a class, which its `@Name` and its enclosing class are read from; one it does not find is named by
 * its binary name.
 */
internal class ClassKeys(private val context: String, private val loadOrNull: (String) -> Class<*>?) {
    /** The key of the class [binary]; [held] gives an argument the key it has otherwise, a payload's or a system command's. */
    fun keyOf(binary: String, held: (String) -> String?): String = keyOf(binary, held, ::classKey)

    /**
     * The key [raw] gives the class of [binary], with its arguments' when it has any. The generator numbers a class it
     * describes twice, a recursive subtype, after its arguments (`a.Tree$Node(a.Item)-1`); its key does after its name.
     */
    private fun keyOf(binary: String, held: (String) -> String?, raw: (String) -> String): String {
        val number = NUMBER.find(binary)?.value.orEmpty()
        val type = binary.removeSuffix(number)
        val open = type.indexOf('(')
        if (open < 0) return raw(type) + number
        val arguments = argumentsOf(type.substring(open + 1, type.length - 1))
        return raw(type.substring(0, open)) + number + arguments.joinToString(",", "(", ")") { argumentKey(it, held) }
    }

    private fun argumentKey(argument: String, held: (String) -> String?): String {
        val binary = argument.removeSuffix("?")
        val key = when {
            isPlatform(binary) -> keyOf(binary, held) { it.substringAfterLast('.').substringAfterLast('$') }
            isArray(binary) -> "Array(${argumentKey(binary.drop(1), held)})"
            else -> held(binary) ?: keyOf(binary, held)
        }
        return key + argument.removePrefix(binary)
    }

    /** Whether [binary] is what the generator leaves of an array's binary name: `La.Item` of `[La.Item;`. */
    private fun isArray(binary: String): Boolean =
        binary.startsWith('L') && loadOrNull(binary) == null && loadOrNull(binary.drop(1)) != null

    private fun isPlatform(binary: String): Boolean = WrittenShapes.PLATFORM_PACKAGES.any(binary::startsWith)

    private fun classKey(binary: String): String {
        if (binary.startsWith(WOW_PACKAGE)) return WOW + binary.removePrefix(WOW_PACKAGE).replace('$', '.')
        val name = loadOrNull(binary)?.let(::nameOf) ?: binary.substringAfterLast('.').replace('$', '.')
        return "$context.$name"
    }

    /** The name of [type]; a `@Name` that is no name ([NameRules]) stops the build, as it does on a command. */
    private fun nameOf(type: Class<*>): String {
        val declared = type.getAnnotation(Name::class.java)?.value
            ?: return listOfNotNull(type.enclosingClass?.let(::nameOf), type.simpleName).joinToString(".")
        val problem = NameRules.nameProblem(declared)
        check(problem == null) { "@Name(\"$declared\") of ${type.name} $problem. Write a name of that form." }
        return declared
    }

    private companion object {
        /** The packages of Wow's programming model, and the prefix their classes' keys take in their place. */
        const val WOW_PACKAGE = "me.ahoo.wow.api."
        const val WOW = "wow."

        val NUMBER = Regex("-\\d+$")

        /** The arguments of `raw(a.B,c.D(e.F,g.H)?)`, from the text in its parentheses: those of nested ones left whole. */
        fun argumentsOf(text: String): List<String> {
            var depth = 0
            val starts = text.indices.filter { at ->
                when (text[at]) {
                    '(' -> depth++
                    ')' -> depth--
                }
                depth == 0 && text[at] == ','
            }
            return (listOf(-1) + starts).zip(starts + text.length) { from, to -> text.substring(from + 1, to) }
        }
    }
}
