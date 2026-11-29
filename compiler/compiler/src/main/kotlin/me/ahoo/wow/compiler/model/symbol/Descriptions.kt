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

import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSDeclaration
import me.ahoo.wow.api.annotation.Description
import me.ahoo.wow.api.annotation.Summary

/**
 * What a type of the model says it is, for the Manifest (.1c): its `@Description`, else the summary of its
 * KDoc, else its `@Summary`; null when it says nothing or only blanks. A `@Description` or `@Summary` with no value is
 * one of the problems ([argumentsOf]).
 *
 * Swagger's `@Schema` on the declaration (`io.swagger.v3.oas.annotations.media.Schema`, told by its name: the compiler
 * depends on no swagger artifact) is a second source of the same two words, for code that carried them before Wow 10.
 * Its `description` stands where the `@Description` would, right behind it, and its `title` where the `@Summary`
 * would, right behind it, each when Wow's own annotation is absent or blank: a description is ahead of the KDoc
 * whoever declares it, and a summary behind it. Nothing else of it is read. An argument of the two it writes with no
 * value KSP evaluated is one of the problems, as Wow's own is.
 *
 * KDoc is source text: the compiler reads it only for a type compiled in the module it processes. A type it reads
 * from a dependency (a command of an `-api` module) is described by its annotations alone.
 */
internal object Descriptions {
    /** Swagger's schema annotation, by name. */
    private const val SWAGGER_SCHEMA = "io.swagger.v3.oas.annotations.media.Schema"

    private val BLANK_LINE = Regex("\\n\\s*\\n")
    private val WHITESPACE = Regex("\\s+")

    /** `[label][Target]`, a KDoc link with its own text. */
    private val LABELLED_LINK = Regex("\\[([^\\[\\]]+)]\\[[^\\[\\]]+]")

    /** `[Target]`, a KDoc link written as its target. */
    private val LINK = Regex("\\[([^\\[\\]]+)]")

    fun of(declaration: KSDeclaration, problems: MutableList<String>): String? {
        val described = declaration.argumentsOf(Description::class, problems)
        val summarized = declaration.argumentsOf(Summary::class, problems)
        val schema = declaration.annotations.firstOrNull { it.isOf(SWAGGER_SCHEMA) }
        return described?.string(AnnotationArguments.VALUE)?.trim()?.ifEmpty { null }
            ?: schema?.word("description", declaration, problems)
            ?: summary(declaration.docString)
            ?: summarized?.string(AnnotationArguments.VALUE)?.trim()?.ifEmpty { null }
            ?: schema?.word("title", declaration, problems)
    }

    /**
     * What this swagger `@Schema` of [declaration] says by its argument [name], trimmed; null when it does not write
     * the argument or writes a blank. One written with no value KSP evaluated is null too, and one of [problems].
     */
    private fun KSAnnotation.word(name: String, declaration: KSDeclaration, problems: MutableList<String>): String? {
        // KSP lists the argument whether the annotation writes it or leaves it at its default, of a source and of a
        // class file alike; a value it did not evaluate is null, which only an argument written can be.
        val argument = arguments.firstOrNull { it.name?.asString() == name } ?: return null
        if (argument.value == null) {
            problems += "@Schema of ${declaration.qualifiedName?.asString() ?: declaration.simpleName.asString()}: " +
                "KSP evaluated no value for its argument $name, so the model takes nothing from it; an argument must " +
                "be a constant KSP can read, a literal or a const val"
        }
        return (argument.value as? String)?.trim()?.ifEmpty { null }
    }

    /**
     * The first paragraph of the KDoc [docString], up to a blank line or its first block tag (`@param`), on one line,
     * its links written as their text; null when it has none.
     */
    fun summary(docString: String?): String? {
        if (docString == null) {
            return null
        }
        val lines = docString.removePrefix("/**").removeSuffix("*/").lines()
            .map { it.trim().removePrefix("*").trim() }
            .takeWhile { !it.startsWith("@") }
        val paragraph = lines.joinToString("\n").trim().split(BLANK_LINE).first()
        return paragraph.replace(LABELLED_LINK, "$1").replace(LINK, "$1").replace(WHITESPACE, " ").trim()
            .ifEmpty { null }
    }
}
