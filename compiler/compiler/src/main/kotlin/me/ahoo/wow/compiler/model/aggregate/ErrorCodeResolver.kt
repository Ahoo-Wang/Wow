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

import com.google.devtools.ksp.symbol.FileLocation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Origin
import me.ahoo.wow.api.annotation.AggregateRoot
import me.ahoo.wow.api.annotation.ErrorCode
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.compiler.model.symbol.argumentsOf
import me.ahoo.wow.compiler.model.symbol.isOf
import me.ahoo.wow.compiler.model.symbol.sourceName
import me.ahoo.wow.manifest.ErrorManifest
import java.io.File

/** A rejection code of the module: `@ErrorCode` on a `const val`, and its problems. */
internal data class ErrorCodeBinding(
    /** The property's qualified name. */
    val property: String,
    /** The code as written: a local name without a dot, or a full code. */
    val error: ErrorManifest?,
    val problems: List<String>,
    /**
     * The `@AggregateRoot` class the property is declared in, if any, named as Kotlin source names it ([sourceName]):
     * as the module's aggregate bindings are keyed, each segment quoted where Kotlin needs it.
     */
    val aggregateRoot: String? = null,
) {
    /**
     * The code as the Manifest names it: a local name qualified with its aggregate's context and name
     * (`context.aggregate.code`, [aggregates] giving each `@AggregateRoot` class's name), a code with a dot as written;
     * null when it has problems or its aggregate is unknown.
     */
    fun qualified(context: String, aggregates: Map<String, String>): ErrorManifest? {
        val error = error ?: return null
        if (ErrorCodeResolver.isFull(error.code)) {
            return error
        }
        val aggregate = aggregates[aggregateRoot] ?: return null
        return ErrorManifest("$context.$aggregate.${error.code}", error.status, error.description)
    }
}

/**
 * Reads `@ErrorCode` properties: a Kotlin `const val`, or a Java `static final String` field.
 * KSP has no API for a property's value, so the code is read from the source: the initializer must be one
 * string literal, without templates.
 *
 * A code without a dot is a local name: it is declared within its `@AggregateRoot` class (in a Kotlin
 * `object` nested in it, its companion included, or as a Java field of it or of a class nested in it), and the
 * Manifest names it `context.aggregate.code` ([ErrorCodeBinding.qualified]). A code with a dot is a full code, as
 * written: one the context shares (`context.code`), or one declared outside an aggregate. Either is a code by the one
 * rule of a code ([NameRules.codeProblem]): one that ends in a dot, or has an empty segment, is a problem here, not an
 * exception of the contract generated from the Manifest.
 */
internal object ErrorCodeResolver {
    val ERROR_CODE: String = ErrorCode::class.java.name
    private val AGGREGATE_ROOT: String = AggregateRoot::class.java.name

    /** Whether [code] is a full code: it has a dot. Otherwise it is a local name within an aggregate. */
    fun isFull(code: String): Boolean = '.' in code

    private val STATUSES = 400..599
    private const val DESCRIPTION = "description"
    private const val STATUS = "status"

    /**
     * The binding of [property], annotated `@ErrorCode`; one whose `@ErrorCode` has an argument without a value has
     * no code, and that problem.
     */
    fun resolve(property: KSPropertyDeclaration, stringType: KSType): ErrorCodeBinding {
        val name = property.qualifiedName?.asString() ?: property.simpleName.asString()
        val unread = mutableListOf<String>()
        val annotation = property.argumentsOf(ErrorCode::class, unread)
            ?: return ErrorCodeBinding(name, null, unread)
        val status = annotation.int(STATUS)
        val java = property.origin == Origin.JAVA
        if (!isConstant(property, java) || property.type.resolve().makeNotNullable() != stringType) {
            val form = if (java) "a static final String field" else "a const val of type String"
            return ErrorCodeBinding(name, null, listOf("@ErrorCode property $name must be $form"))
        }
        // A property of the module's sources has a file location.
        val location = property.location as FileLocation
        val source = File(location.filePath).readText()
        val code = literal(source, location.lineNumber, property.simpleName.asString(), java)
            ?: return ErrorCodeBinding(
                name,
                null,
                listOf(
                    "@ErrorCode property $name must be initialized with a string literal without templates: the " +
                        "compiler reads the code from the source",
                ),
            )
        val aggregateRoot = aggregateRootOf(property)
        val codeProblem = NameRules.codeProblem(code)
        val problems = buildList {
            if (code.isBlank()) {
                add("@ErrorCode property $name holds a blank code")
            } else if (codeProblem != null) {
                add("error code \"$code\" of $name $codeProblem. Write a code of that form.")
            } else if (!isFull(code) && aggregateRoot == null) {
                add(
                    "error code $code of $name is a local name, but $name is not declared within an @AggregateRoot " +
                        "class: declare it in an object nested in its aggregate root, which names its context and " +
                        "aggregate, or write the full code (context.aggregate.code, or context.code for one the " +
                        "context shares)",
                )
            }
            if (code.startsWith(FrameworkCodes.PREFIX)) {
                add("error code $code of $name takes the framework's prefix ${FrameworkCodes.PREFIX}")
            }
            if (status !in STATUSES) {
                add("error code $code of $name has status $status: a status is 400 to 599")
            }
        }
        return ErrorCodeBinding(
            name,
            ErrorManifest(code, status, annotation.string(DESCRIPTION).ifBlank { null }),
            problems,
            aggregateRoot,
        )
    }

    /**
     * The nearest `@AggregateRoot` class [property] is declared in, as Kotlin source names it ([sourceName]); null when
     * none is.
     */
    private fun aggregateRootOf(property: KSPropertyDeclaration): String? =
        generateSequence<KSDeclaration>(property.parentDeclaration) { it.parentDeclaration }
            .filterIsInstance<KSClassDeclaration>()
            .firstOrNull { declaration ->
                declaration.annotations.any { it.isOf(AGGREGATE_ROOT) }
            }?.sourceName()

    /** A Kotlin `const val`, or a Java field that is `static final`. */
    private fun isConstant(property: KSPropertyDeclaration, java: Boolean): Boolean =
        if (java) {
            Modifier.JAVA_STATIC in property.modifiers && Modifier.FINAL in property.modifiers
        } else {
            Modifier.CONST in property.modifiers
        }

    /**
     * The string literal that initializes the property [name] declared at or after line [line] (1-based) of [source],
     * a Kotlin `val` or, when [java], a Java `String` field; null when the initializer is not one string literal
     * without templates. A Java literal has no templates: `$` is itself.
     */
    fun literal(source: String, line: Int, name: String, java: Boolean = false): String? {
        var index = initializer(source, line, name, java) ?: return null
        if (source.getOrNull(index) != '"' || source.startsWith("\"\"\"", index)) {
            return null
        }
        index++
        val literal = StringBuilder()
        while (index < source.length) {
            when (val char = source[index]) {
                '"' -> return literal.toString().takeIf { endsDeclaration(source, index + 1, java) }
                '\\' -> index += escape(source, index, literal) ?: return null
                '\n', '\r' -> return null
                '$' -> if (java) literal.append(char) else return null
                else -> literal.append(char)
            }
            index++
        }
        return null
    }

    /**
     * Appends the escape sequence at [index] of [source] (its backslash) to [literal]; how many characters past the
     * backslash it took, or null when it is not one.
     */
    private fun escape(source: String, index: Int, literal: StringBuilder): Int? {
        val escaped = source.getOrNull(index + 1) ?: return null
        return if (escaped == 'u') {
            val hex = source.substring(index + 2, (index + 6).coerceAtMost(source.length))
            literal.append(hex.toIntOrNull(HEX)?.toChar() ?: return null)
            UNICODE_ESCAPE_LENGTH
        } else {
            literal.append(ESCAPES[escaped] ?: return null)
            1
        }
    }

    /** Where the initializer of [name] declared at or after line [line] of [source] starts; null when not found. */
    private fun initializer(source: String, line: Int, name: String, java: Boolean): Int? {
        val start = lineStart(source, line)
        if (java) {
            return javaInitializer(source, start, name)
        }
        val pattern = """\bval\s+`?${Regex.escape(name)}`?\s*(:\s*[\w.]+\s*)?=\s*"""
        return Regex(pattern).find(source, start.coerceAtMost(source.length))?.let { it.range.last + 1 }
    }

    /**
     * Where the initializer of the Java field [name] declared at or after [start] of [source] starts; null when not
     * found. Skips comments, quoted literals and parenthesized expressions (such as `@ErrorCode(description = …)` or
     * call arguments) so every declarator of a multi-declarator field (`String A = "a", B = "b";`) is located by its
     * own `name =` without matching inside trivia, literals or calls.
     */
    private fun javaInitializer(source: String, start: Int, name: String): Int? {
        var i = start.coerceAtMost(source.length)
        var depth = 0
        while (i < source.length) {
            i = skipJavaTrivia(source, i) ?: return null
            if (i >= source.length) return null
            val ch = source[i]
            when {
                isQuote(ch) -> i = skipQuoted(source, i, ch) ?: return null
                ch == '(' -> {
                    depth++
                    i++
                }
                ch == ')' -> {
                    depth = (depth - 1).coerceAtLeast(0)
                    i++
                }
                depth == 0 && Character.isJavaIdentifierStart(ch) -> {
                    val end = identifierEnd(source, i)
                    val found = matchDeclarator(source, i, end, name)
                    if (found != NOT_A_DECLARATOR) return found.takeIf { it >= 0 }
                    i = end
                }
                else -> i++
            }
        }
        return null
    }

    private fun isQuote(ch: Char): Boolean = ch == '"' || ch == '\''

    /**
     * Checks whether the Java identifier at `[start, end)` matches [name] as a field declarator: returns the start
     * index of its initializer after `=`, [NO_INITIALIZER] when the declarator ends without `=` (`;` or `,`) or hits
     * an unclosed block comment, or [NOT_A_DECLARATOR] to keep scanning.
     */
    private fun matchDeclarator(source: String, start: Int, end: Int, name: String): Int {
        if (end - start != name.length || !source.regionMatches(start, name, 0, name.length)) {
            return NOT_A_DECLARATOR
        }
        val after = skipJavaTrivia(source, end) ?: return NO_INITIALIZER
        return when (source.getOrNull(after)) {
            '=' -> skipJavaTrivia(source, after + 1) ?: NO_INITIALIZER
            ';', ',' -> NO_INITIALIZER
            else -> NOT_A_DECLARATOR
        }
    }

    private fun identifierEnd(source: String, start: Int): Int {
        var i = start + 1
        while (i < source.length && Character.isJavaIdentifierPart(source[i])) {
            i++
        }
        return i
    }

    /** Advances past a Java string literal, text block or char literal starting at [start]; null when unclosed. */
    private fun skipQuoted(source: String, start: Int, quote: Char): Int? {
        if (quote == '"' && source.startsWith("\"\"\"", start)) {
            var i = start + 3
            while (i < source.length) {
                when {
                    source[i] == '\\' -> i += 2
                    source.startsWith("\"\"\"", i) -> return i + 3
                    else -> i++
                }
            }
            return null
        }
        var i = start + 1
        while (i < source.length) {
            when (source[i]) {
                '\\' -> i += 2
                quote -> return i + 1
                else -> i++
            }
        }
        return null
    }

    /**
     * Advances [from] past Java trivia (whitespace, `//` line comments and `/* ... */` block comments); null when a
     * block comment is unclosed.
     */
    private fun skipJavaTrivia(source: String, from: Int): Int? {
        var i = from
        while (i < source.length) {
            when {
                source[i] == ' ' || source[i] == '\t' || source[i] == '\n' || source[i] == '\r' -> i++
                source.startsWith("//", i) -> i = skipLine(source, i + 2)
                source.startsWith("/*", i) -> {
                    val close = source.indexOf("*/", i + 2)
                    if (close < 0) return null
                    i = close + 2
                }
                else -> return i
            }
        }
        return i
    }

    /**
     * Where line [line] (1-based) of [source] starts, its line breaks counted as the compiler counts them: `\r\n`,
     * `\n` or `\r`, each one break, so a source checked out with Windows line endings is read as any other.
     */
    private fun lineStart(source: String, line: Int): Int {
        var index = 0
        repeat((line - 1).coerceAtLeast(0)) {
            while (index < source.length && source[index] != '\n' && source[index] != '\r') {
                index++
            }
            if (index >= source.length) {
                return index
            }
            index += if (source.startsWith("\r\n", index)) 2 else 1
        }
        return index
    }

    /**
     * Whether the literal ending at [from] terminates the initializer: for Java, the next non-trivia token (skipping
     * whitespace and comments across lines) is `;` or `,` (before another declarator of the same field); for Kotlin,
     * nothing but horizontal whitespace, comments, `;` or `}` precedes the end of the line (or file).
     */
    private fun endsDeclaration(source: String, from: Int, java: Boolean): Boolean {
        if (java) {
            val next = skipJavaTrivia(source, from) ?: return false
            val ch = source.getOrNull(next)
            return ch == ';' || ch == ','
        }
        var i = from
        while (i < source.length) {
            when {
                source[i] == ' ' || source[i] == '\t' -> i++
                source[i] == '\n' || source[i] == '\r' || source.startsWith("//", i) -> return true
                source.startsWith("/*", i) -> {
                    val close = source.indexOf("*/", i + 2)
                    if (close < 0) return false
                    i = close + 2
                }
                else -> return source[i] == ';' || source[i] == '}'
            }
        }
        return true
    }

    /** The index of the line break ending the line at [from], or [source.length] at end of file. */
    private fun skipLine(source: String, from: Int): Int {
        var i = from
        while (i < source.length && source[i] != '\n' && source[i] != '\r') {
            i++
        }
        return i
    }

    private const val NO_INITIALIZER = -1
    private const val NOT_A_DECLARATOR = -2
    private const val HEX = 16

    /** `\uXXXX` is six characters; the loop moves past the last. */
    private const val UNICODE_ESCAPE_LENGTH = 5
    private val ESCAPES = mapOf(
        't' to '\t',
        'b' to '\b',
        'n' to '\n',
        'r' to '\r',
        '\'' to '\'',
        '"' to '"',
        '\\' to '\\',
        '$' to '$',
    )
}
