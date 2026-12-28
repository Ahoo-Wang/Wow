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

package me.ahoo.wow.architecture

import me.ahoo.wow.architecture.SourceLexer.balanced
import me.ahoo.wow.architecture.SourceLexer.skipWhitespace

/**
 * A class, interface or object that a Kotlin file declares.
 *
 * @param simpleName its name, null for a companion or an anonymous object.
 * @param parent the type whose body it stands in.
 * @param header the offsets between its name and its body: type parameters, constructor and supertypes.
 * @param body the offsets inside its braces, null when it has none.
 */
internal class DeclaredType(
    val simpleName: String?,
    val parent: DeclaredType?,
    val header: IntRange,
    val body: IntRange?,
) {
    /** The named type members of this one are called by: itself, or for a companion the class that holds it. */
    val owner: DeclaredType? get() = if (simpleName != null) this else parent?.owner

    /** Its name within its package, nested ones joined by dots: `Outer.Inner`. */
    val path: String
        get() = listOfNotNull(parent?.owner?.path, simpleName).joinToString(".")

    /** This type and those that hold it, from the inside out. */
    fun outwards(): Sequence<DeclaredType> = generateSequence(this) { it.parent }
}

/** The types of a Kotlin file by its braces, so that a member is attributed to the very type that holds it. */
internal object KotlinOutline {
    private val DECLARATION =
        Regex("""(?<![:\w.])(companion[ \t]+)?(?:class|interface|object)\b(?:[ \t]+(\w+))?""")
    private val HEADER_GOES_ON = Regex("""[:{(]|where\b|constructor\b|(?:private|internal|protected)\s+constructor\b""")

    /** The types [code], whose comments and strings are blanked, declares, in the order they start. */
    fun of(code: String): List<DeclaredType> {
        val types = ArrayList<DeclaredType>()
        for (match in DECLARATION.findAll(code)) {
            val named = match.groupValues[1].isEmpty() && match.groupValues[2].isNotEmpty()
            val headerEnd = headerEnd(code, match.range.last + 1)
            val hasBody = headerEnd < code.length && code[headerEnd] == '{'
            types += DeclaredType(
                simpleName = match.groupValues[2].takeIf { named },
                parent = innermost(types, match.range.first),
                header = match.range.last + 1 until headerEnd,
                body = if (hasBody) headerEnd + 1 until balanced(code, headerEnd, '{', '}') else null,
            )
        }
        return types
    }

    /** The innermost of [types] whose body holds [offset], null at the top level. */
    fun innermost(types: List<DeclaredType>, offset: Int): DeclaredType? =
        types.lastOrNull { it.body != null && offset in it.body }

    /** For each offset of [code] and its end, that of the innermost `{` around it, -1 at the top level. */
    fun blocks(code: String): IntArray {
        val open = ArrayDeque<Int>()
        return IntArray(code.length + 1) { i ->
            if (i > 0 && code[i - 1] == '{') open.addLast(i - 1)
            if (i > 0 && code[i - 1] == '}') open.removeLastOrNull()
            open.lastOrNull() ?: -1
        }
    }

    private fun headerEnd(code: String, from: Int): Int {
        var depth = 0
        for (i in from until code.length) {
            when (code[i]) {
                '(' -> depth++
                ')' -> depth--
                '{' -> if (depth == 0) return i
                '}', ';' -> if (depth == 0) return i
                '\n' -> if (depth == 0 && !headerGoesOn(code, from, i)) return i
            }
        }
        return code.length
    }

    private fun headerGoesOn(code: String, from: Int, newline: Int): Boolean =
        HEADER_GOES_ON.matchesAt(code, skipWhitespace(code, newline)) ||
            code.substring(from, newline).trimEnd().let { it.endsWith(",") || it.endsWith(":") }
}
