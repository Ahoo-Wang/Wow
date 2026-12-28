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
import me.ahoo.wow.architecture.SourceLexer.openingOf
import me.ahoo.wow.architecture.SourceLexer.skipWhitespace
import me.ahoo.wow.architecture.SourceLexer.statementEnd

/**
 * Finds which property of which class main code reads, by following the receiver of each read to the class that declares
 * it: `aggregate.query.snapshot.store` reads `AggregateQuerySnapshotProperties.store`, and nothing of any other `store`,
 * `snapshot.store` or `Manifest`, however alike the names are.
 *
 * It knows as much of Kotlin's types as the configuration code needs: declared types, constructor calls, lambda
 * parameters, scope functions, and the receivers of extension functions. A container (`Map`, `List`, `ObjectProvider`,
 * ...) stands for its element. A receiver it cannot follow is not taken for a read, so that a key fails rather than
 * passes unseen.
 */
internal class PropertyReads(private val sources: List<MainSource>) {
    /** A type of the sources, in the file that declares it. */
    class TypeRef(val source: MainSource, val type: DeclaredType) {
        val name: String = listOf(source.pkg, type.path).filter { it.isNotEmpty() }.joinToString(".")

        override fun equals(other: Any?): Boolean = other is TypeRef && other.name == name

        override fun hashCode(): Int = name.hashCode()
    }

    private val types: Map<String, TypeRef> = sources.flatMap { source ->
        source.types.filter { it.simpleName != null }.map { TypeRef(source, it) }
    }.associateBy { it.name }
    private val members = HashMap<TypeRef, Map<String, TypeRef?>>()
    private val reads = HashMap<Pair<TypeRef, String>, Boolean>()

    /** The type of the binary name [name] (`pkg.Outer$Inner`), or null. */
    fun typeOf(name: String): TypeRef? = types[name.replace('$', '.')]

    /** [type] or the supertype of it that declares [property], or null. */
    fun declarerOf(type: TypeRef, property: String): TypeRef? =
        generateSequence(type, ::supertypeOf).take(MAX_SUPERTYPES).firstOrNull { property in membersOf(it) }

    /** The types with a property [property] that holds [held], itself or as an element. */
    fun holdersOf(property: String, held: TypeRef): List<TypeRef> =
        types.values.filter { property in it.source.identifiers && membersOf(it)[property] == held }

    /** Whether main code reads [property], which [declarer] declares; its declaration and what sets it are no reads. */
    fun isRead(declarer: TypeRef, property: String): Boolean = reads.getOrPut(declarer to property) {
        val word = Regex("""\b${Regex.escape(property)}\b""")
        // Most properties are read where they are declared, or near it: the other modules come last.
        sources.sortedBy { distance(it, declarer.source) }.asSequence().filter { property in it.identifiers }
            .any { source ->
                val scope = Scope(source)
                word.findAll(source.code).any { scope.readAt(it.range, property) == declarer }
            }
    }

    private fun distance(source: MainSource, from: MainSource): Int = when {
        source === from -> 0
        source.pkg == from.pkg -> 1
        source.moduleRoot == from.moduleRoot -> 2
        else -> 3
    }

    private fun supertypeOf(type: TypeRef): TypeRef? {
        val header = type.source.code.substring(type.type.header)
        val colon = topLevelColon(header)
        if (colon < 0) return null
        return header.substring(colon + 1).split(',').firstNotNullOfOrNull { supertype ->
            Scope(type.source).resolve(supertype.trim().substringBefore('('), type.type.header.first)
        }
    }

    private fun topLevelColon(header: String): Int {
        var depth = 0
        header.forEachIndexed { i, ch ->
            when (ch) {
                '(' -> depth++
                ')' -> depth--
                ':' -> if (depth == 0) return i
            }
        }
        return -1
    }

    /** The properties and functions of [type], its constructor's parameters and its companion's members, by name. */
    private fun membersOf(type: TypeRef): Map<String, TypeRef?> = members[type] ?: run {
        val found = LinkedHashMap<String, TypeRef?>()
        // Seen before it is complete by a type that leads back to itself.
        members[type] = found
        val scope = Scope(type.source)
        val companions = type.source.types.filter { it.simpleName == null && it.parent === type.type }
        PARAMETER.findAll(type.source.code.substring(type.type.header)).forEach {
            found.putIfAbsent(it.groupValues[1], scope.typeWrittenAt(type.type.header.first + it.range.last + 1))
        }
        for (holder in listOf(type.type) + companions) {
            val body = holder.body ?: continue
            MEMBER.findAll(type.source.code.substring(body)).forEach { match ->
                val offset = body.first + match.range.first
                if (scope.blockAt(offset) != body.first - 1) return@forEach
                found.putIfAbsent(match.groupValues[2], scope.declaredTypeAt(body.first + match.range.last + 1))
            }
        }
        found
    }

    /** What the names of one file mean. */
    private inner class Scope(private val source: MainSource) {
        private val code = source.code

        /** The type whose [property] the word at [at] reads; null when it reads none that is known. */
        fun readAt(at: IntRange, property: String): TypeRef? {
            val before = lastVisible(at.first)
            val after = skipWhitespace(code, at.last + 1)
            val sets = code.startsWith("=", after) && !code.startsWith("==", after)
            if (sets || DECLARING_KEYWORD.containsMatchIn(leadingTo(at.first))) {
                return null
            }
            if (isAccess(before)) return expressionType(before)?.let { declarerOf(it, property) }
            if (localDeclaration(property, at.first) != null || isParameterName(before, after)) return null
            return implicitReceivers(at.first).firstNotNullOfOrNull { declarerOf(it, property) }
        }

        private fun leadingTo(offset: Int): String = code.substring(maxOf(0, offset - KEYWORD_WINDOW), offset)

        /** `(name: Type` and `, name: Type`: a parameter, not a use. */
        private fun isParameterName(before: Int, after: Int): Boolean =
            before >= 0 && code[before] in "(," && code.startsWith(":", after) && !code.startsWith("::", after)

        /** The last character before [offset] that is no space. */
        private fun lastVisible(offset: Int): Int {
            var i = offset - 1
            while (i >= 0 && code[i].isWhitespace()) i--
            return i
        }

        /** Whether the character at [index] ends `.`, `?.` or `::`, and so stands between a receiver and its member. */
        private fun isAccess(index: Int): Boolean =
            index >= 0 && (code[index] == '.' || (code[index] == ':' && index > 0 && code[index - 1] == ':'))

        /** The type of the expression that ends before the access at [access], or before [access] itself. */
        private fun expressionType(access: Int, fuel: Int = MAX_STEPS): TypeRef? {
            var end = access
            while (end >= 0 && (code[end].isWhitespace() || code[end] in "?!.:")) end--
            if (end < 0 || fuel == 0) return null
            return when (code[end]) {
                ']' -> expressionType(openingOf(code, end) - 1, fuel - 1)
                ')' -> callType(openingOf(code, end), end, fuel - 1)
                '}' -> {
                    val lambda = openingOf(code, end)
                    val callee = lastVisible(lambda)
                    val arguments = if (callee >= 0 && code[callee] == ')') openingOf(code, callee) else lambda
                    callType(arguments, end, fuel - 1)
                }
                else -> nameType(end, fuel - 1)
            }
        }

        private fun wordStart(end: Int): Int {
            var start = end + 1
            while (start > 0 && code[start - 1].isJavaIdentifierPart()) start--
            return start
        }

        private fun nameType(end: Int, fuel: Int): TypeRef? {
            val start = wordStart(end)
            val name = code.substring(start, end + 1)
            val before = lastVisible(start)
            if (!isAccess(before)) return variableType(name, start, fuel)
            val receiver = expressionType(before, fuel) ?: return null
            return declarerOf(receiver, name)?.let { membersOf(it)[name] } ?: receiver.takeIf { name in CONTAINER_VIEWS }
        }

        /** The type of the call whose arguments open at [open], or of the expression in parentheses there. */
        private fun callType(open: Int, close: Int, fuel: Int): TypeRef? {
            var end = lastVisible(open)
            if (end >= 0 && code[end] == '>') end = lastVisible(code.lastIndexOf('<', end))
            if (end < 0 || !code[end].isJavaIdentifierPart()) return expressionType(close - 1, fuel)
            val start = wordStart(end)
            val name = code.substring(start, end + 1)
            val before = lastVisible(start)
            if (!isAccess(before)) {
                if (name in PASS_THROUGH) return expressionType(close - 1, fuel)
                return resolve(name, start) ?: implicitReceivers(start).firstNotNullOfOrNull { receiver ->
                    declarerOf(receiver, name)?.let { membersOf(it)[name] }
                }
            }
            val receiver = expressionType(before, fuel) ?: return null
            val declarer = declarerOf(receiver, name)
            // A function the type does not declare is a container's or a scope function: `getValue(key)`, `takeIf {}`.
            return if (declarer != null) membersOf(declarer)[name] else receiver.takeIf { name !in TRANSFORMS }
        }

        private fun variableType(name: String, at: Int, fuel: Int): TypeRef? {
            if (name == "this") return implicitReceivers(at).firstOrNull()
            if (name == "it") return implicitParameter(at, fuel)
            localDeclaration(name, at)?.let { return declarationType(it, name, fuel) }
            val inherited = implicitReceivers(at).firstNotNullOfOrNull { receiver -> declarerOf(receiver, name) }
            return if (inherited != null) membersOf(inherited)[name] else resolve(name, at)
        }

        private fun implicitParameter(at: Int, fuel: Int): TypeRef? =
            blocksAround(at).filter(::isLambda).filter { lambdaParameters(it) == null }
                .firstNotNullOfOrNull { lambdaReceiver(it, fuel) }

        /** Where [name], as used at [at], is declared by a parameter, a local `val`, a lambda or a loop; else null. */
        private fun localDeclaration(name: String, at: Int): Int? {
            val scopes = blocksAround(at).toList()
            val function = enclosingFunctions(at).firstOrNull()
            return Regex("""\b${Regex.escape(name)}\b""").findAll(code.substring(0, at)).map { it.range.first }.toList()
                .asReversed().firstOrNull { declared ->
                    val before = lastVisible(declared)
                    val after = skipWhitespace(code, declared + name.length)
                    when {
                        isAccess(before) -> false
                        isParameterName(before, after) ->
                            enclosingFunctions(at).any { declared in it.parameters } || inLambdaHeader(declared, scopes)
                        inLambdaHeader(declared, scopes) || LOOP_VARIABLE.containsMatchIn(leadingTo(declared)) ->
                            blockAt(declared) in scopes
                        LOCAL_VALUE.containsMatchIn(leadingTo(declared)) ->
                            blockAt(declared).let { it in scopes && function != null && it >= function.start }
                        else -> false
                    }
                }
        }

        private fun inLambdaHeader(declared: Int, scopes: List<Int>): Boolean {
            val block = blockAt(declared)
            if (block < 0 || block !in scopes) return false
            return lambdaParameters(block)?.let { declared in it } ?: false
        }

        /** The parameters the lambda at [block] names, null when it names none. */
        private fun lambdaParameters(block: Int): IntRange? =
            LAMBDA_PARAMETERS.matchAt(code, skipWhitespace(code, block + 1))?.range

        private fun declarationType(declared: Int, name: String, fuel: Int): TypeRef? {
            val block = blockAt(declared)
            val after = skipWhitespace(code, declared + name.length)
            if (code.startsWith(":", after)) return typeWrittenAt(after + 1)
            if (block >= 0 && lambdaParameters(block)?.contains(declared) == true) {
                return lambdaReceiver(block, fuel)
            }
            val assigned = ASSIGNED.matchAt(code, declared + name.length) ?: return null
            return expressionTypeFrom(assigned.range.last + 1, fuel)
        }

        /** The type of the expression that starts at [start]: of its first chain of accesses and calls. */
        private fun expressionTypeFrom(start: Int, fuel: Int): TypeRef? {
            var end = skipWhitespace(code, start)
            while (end < code.length) {
                val next = when {
                    code[end].isJavaIdentifierPart() -> end + 1
                    code[end] == '(' -> balanced(code, end, '(', ')') + 1
                    code[end] == '[' -> balanced(code, end, '[', ']') + 1
                    code[end] == '{' -> balanced(code, end, '{', '}') + 1
                    CHAIN_LINK.matchesAt(code, end) -> CHAIN_LINK.matchAt(code, end)!!.range.last + 1
                    else -> break
                }
                end = if (code.startsWith(" {", next) && isAccess(lastVisible(wordStart(next - 1)))) next + 1 else next
            }
            return expressionType(end - 1, fuel)
        }

        /** What a member's type is, by what follows its name at [offset]: `: Type`, `(...): Type` or `= value`. */
        fun declaredTypeAt(offset: Int): TypeRef? {
            var at = skipWhitespace(code, offset)
            if (code.startsWith("(", at)) at = skipWhitespace(code, balanced(code, at, '(', ')') + 1)
            return when {
                code.startsWith(":", at) -> typeWrittenAt(at + 1)
                code.startsWith("=", at) -> expressionTypeFrom(at + 1, MAX_STEPS)
                else -> null
            }
        }

        /** The type written at [offset], a container's element for the container. */
        fun typeWrittenAt(offset: Int): TypeRef? {
            var depth = 0
            var end = offset
            while (end < code.length) {
                val ch = code[end]
                if (ch in "<(") depth++
                if (depth == 0 && ch in "=,){}\n") break
                if (ch == ')' || (ch == '>' && code[end - 1] != '-')) depth--
                end++
            }
            return resolveWritten(code.substring(offset, end), offset)
        }

        private fun resolveWritten(text: String, at: Int): TypeRef? {
            val written = text.substringAfterLast("->").trim().trimEnd('?', ')')
            val name = written.substringBefore('<').trim()
            return resolve(name, at) ?: written.takeIf { '<' in it }?.let { generic ->
                resolveWritten(lastArgument(generic.substringAfter('<').substringBeforeLast('>')), at)
            }
        }

        private fun lastArgument(arguments: String): String {
            var depth = 0
            var start = 0
            arguments.forEachIndexed { i, ch ->
                if (ch == '<') depth++
                if (ch == '>') depth--
                if (ch == ',' && depth == 0) start = i + 1
            }
            return arguments.substring(start)
        }

        /** The type [name] names at [at]: one nested in a type around it, of the file, imported, or of the package. */
        fun resolve(name: String, at: Int): TypeRef? {
            if (name.isEmpty() || !name[0].isUpperCase()) return null
            val first = name.substringBefore('.')
            val rest = name.substringAfter('.', "").let { if (it.isEmpty()) "" else ".$it" }
            // A constructor names the types nested in its class as the body does.
            val nested = source.types.asReversed().filter { at in it.header || (it.body != null && at in it.body) }
                .mapNotNull { it.owner }.map { "${source.pkg}.${it.path}.$first" }
            val imported = source.imports.filter { it.endsWith(".$first") }
            val starred = source.imports.filter { it.endsWith(".*") }.map { it.removeSuffix("*") + first }
            return (nested + imported + "${source.pkg}.$first" + starred).firstNotNullOfOrNull { types[it + rest] }
        }

        /** The types `this` may be at [at], from the inside out: of scope functions, extension functions and classes. */
        private fun implicitReceivers(at: Int): Sequence<TypeRef> {
            val scoped = blocksAround(at).filter(::isLambda).map { it to scopedReceiver(it) }
            val extended = enclosingFunctions(at).map { it.start to it.receiver?.let { type -> resolve(type, at) } }
            val holding = KotlinOutline.innermost(source.types, at)?.outwards().orEmpty()
                .map { it.header.first to it.owner?.let { owner -> TypeRef(source, owner) } }
            return (scoped + extended + holding).sortedByDescending { it.first }.mapNotNull { it.second }
        }

        private fun scopedReceiver(block: Int): TypeRef? {
            val (callee, open) = calleeOf(block) ?: return null
            return when (callee) {
                "apply", "run" -> lambdaReceiver(block, MAX_STEPS)
                "with" -> expressionType(lastVisible(block) - 1).takeIf { open != block }
                else -> null
            }
        }

        /** The type a lambda's parameter has: that of what the function it is given to is called on. */
        private fun lambdaReceiver(block: Int, fuel: Int): TypeRef? {
            val open = calleeOf(block)?.second ?: return null
            val before = lastVisible(wordStart(lastVisible(open)))
            return if (isAccess(before)) expressionType(before, fuel) else null
        }

        /** The function the lambda at [block] is given to, and where its arguments open; [block] when it has none. */
        private fun calleeOf(block: Int): Pair<String, Int>? {
            val last = lastVisible(block)
            if (last < 0) return null
            val open = if (code[last] == ')') openingOf(code, last) else block
            val end = lastVisible(open)
            if (end < 0 || !code[end].isJavaIdentifierPart()) return null
            return code.substring(wordStart(end), end + 1) to open
        }

        private fun isLambda(block: Int): Boolean {
            val callee = calleeOf(block)?.first ?: return false
            val isBody = enclosingFunctions(block + 1).any { it.bodyStart == block } ||
                source.types.any { it.body != null && it.body.first == block + 1 }
            return callee !in CONTROL_KEYWORDS && !isBody
        }

        /** The innermost `{` around [offset], -1 at the top level. */
        fun blockAt(offset: Int): Int = source.blocks[offset]

        private fun blocksAround(offset: Int): Sequence<Int> =
            generateSequence(blockAt(offset).takeIf { it >= 0 }) { block -> blockAt(block).takeIf { it >= 0 } }

        /** The functions of the file whose body holds [offset], from the inside out. */
        private fun enclosingFunctions(offset: Int): Sequence<DeclaredFunction> =
            source.functions.asReversed().asSequence().filter { offset in it.extent }
    }

    private companion object {
        private const val MAX_STEPS = 24
        private const val MAX_SUPERTYPES = 5
        private const val KEYWORD_WINDOW = 80

        private val PARAMETER = Regex("""(?<=[(,]|va[lr])\s*(\w+)\s*:(?!:)""")
        private val MEMBER = Regex("""\b(va[lr]|fun)\s+(\w+)""")
        private val DECLARING_KEYWORD = Regex("""\b(?:va[lr]|fun)\s+(?:[\w.?<>]+\.)?$""")
        private val LOCAL_VALUE = Regex("""\bva[lr]\s+(?:\([\w\s,]*)?$""")
        private val LOOP_VARIABLE = Regex("""\bfor\s*\(\s*(?:\([\w\s,]*)?$""")
        private val LAMBDA_PARAMETERS =
            Regex("""\(?\s*\w+(?:\s*:\s*[\w.<>?]+)?(?:\s*,\s*\(?\s*\w+(?:\s*:\s*[\w.<>?]+)?)*\s*\)?\s*->""")
        private val ASSIGNED = Regex("""[\w\s,]*\)?\s*(?:=(?!=)|\bin\b)""")
        private val CHAIN_LINK = Regex("""\s*(?:\?\.|\.|!!|::)\s*""")

        /** Functions that answer something other than what they are called on, or an element of it. */
        private val TRANSFORMS = setOf(
            "all", "any", "associate", "associateWith", "contains", "containsKey", "count", "flatMap", "fold", "getOrNull",
            "isEmpty", "isNotEmpty", "joinToString", "let", "map", "mapNotNull", "none", "run", "sumOf", "toString",
        )
        private val PASS_THROUGH = setOf("checkNotNull", "requireNotNull")
        private val CONTAINER_VIEWS = setOf("entries", "ifAvailable", "ifUnique", "value", "values")
        private val CONTROL_KEYWORDS = setOf("catch", "do", "else", "finally", "for", "if", "try", "when", "while")
    }
}

/**
 * A function a Kotlin file declares.
 *
 * @param start the offset of its `fun`.
 * @param receiver the type it extends, null for none.
 * @param parameters the offsets of its parameter list.
 * @param bodyStart the offset of the `{` or `=` of its body.
 * @param extent the offsets its parameters' names mean something in.
 */
internal class DeclaredFunction(
    val start: Int,
    val receiver: String?,
    val parameters: IntRange,
    val bodyStart: Int,
    val extent: IntRange,
) {
    companion object {
        private val FUNCTION = Regex("""\bfun\s+(?:<[^>]*>\s*)?(?:([\w.]+)(?:<[^>]*>)?\??\.)?\w+\s*\(""")

        /** The functions with a body that [code], whose comments and strings are blanked, declares. */
        fun of(code: String): List<DeclaredFunction> = FUNCTION.findAll(code).mapNotNull { match ->
            val close = balanced(code, match.range.last, '(', ')')
            val body = bodyAfter(code, close + 1) ?: return@mapNotNull null
            val end = if (code[body] == '{') balanced(code, body, '{', '}') else statementEnd(code, body + 1)
            DeclaredFunction(
                start = match.range.first,
                receiver = match.groupValues[1].takeIf { it.isNotEmpty() },
                parameters = match.range.last..close,
                bodyStart = body,
                extent = match.range.last..end,
            )
        }.toList()

        /** Where the body starts after the parameters: past `: Type`; null for a function without one. */
        private fun bodyAfter(code: String, from: Int): Int? {
            var at = skipWhitespace(code, from)
            if (code.startsWith(":", at)) {
                at = code.indexOfAny(charArrayOf('=', '{', '\n'), at)
                while (at > 0 && code[at] == '\n' && code.substring(from, at).trimEnd().endsWith(",")) {
                    at = code.indexOfAny(charArrayOf('=', '{', '\n'), at + 1)
                }
                if (at < 0) return null
                at = skipWhitespace(code, at)
            }
            return at.takeIf { it < code.length && code[it] in "={" }
        }
    }
}
