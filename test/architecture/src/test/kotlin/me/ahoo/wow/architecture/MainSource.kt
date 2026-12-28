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

import me.ahoo.wow.architecture.SourceLexer.blankCommentsAndStringsPreserveLines
import me.ahoo.wow.architecture.SourceLexer.stripCommentsPreserveLines
import java.io.File

/**
 * A main source file as [KeyAndStorageReachabilityRules] reads it. Every text of it is as long as the file, so that an
 * offset means the same place in each. The `package` and `import` lines are blank in all of them: a name that is only
 * imported is not used, and `import me.ahoo.wow.store.Foo` reads no `.store`.
 */
internal class MainSource(val path: String, val moduleRoot: String, raw: String) {
    /** The source without its comments. */
    val noComments: String

    /** The source without its comments, and with the contents of its strings blank. */
    val code: String

    /** The package it is in, empty for none. */
    val pkg: String

    /** What it imports, in full: `me.ahoo.wow.mongo.log.MongoEventLog`, or `me.ahoo.wow.mongo.log.*`. */
    val imports: List<String>

    init {
        val commentless = stripCommentsPreserveLines(raw)
        val directives = DIRECTIVE.findAll(commentless).toList()
        pkg = directives.firstOrNull { it.groupValues[1] == "package" }?.groupValues?.get(2).orEmpty()
        imports = directives.filter { it.groupValues[1] == "import" }.map { it.groupValues[2] }
        noComments = blank(commentless, directives.map { it.range })
        code = blank(blankCommentsAndStringsPreserveLines(raw), directives.map { it.range })
    }

    /** [code] with the names a string template reads (`"$NAME"`) put back, which are uses as any other. */
    val templated: String by lazy {
        val text = StringBuilder(code)
        TEMPLATE_NAME.findAll(noComments)
            .map { it.groups[1]!! }
            .forEach { text.replace(it.range.first, it.range.last + 1, it.value) }
        text.toString()
    }

    /** How often each name stands in [templated]. */
    val identifiers: Map<String, Int> by lazy { IDENTIFIER.findAll(templated).groupingBy { it.value }.eachCount() }

    /** The types it declares, in the order they start. */
    val types: List<DeclaredType> by lazy { KotlinOutline.of(code) }

    /** The innermost `{` around each offset ([KotlinOutline.blocks]). */
    val blocks: IntArray by lazy { KotlinOutline.blocks(code) }

    /** The functions with a body it declares, in the order they start. */
    val functions: List<DeclaredFunction> by lazy { DeclaredFunction.of(code) }

    /** The types that hold [offset], by their paths, from the inside out; then null, the top level. */
    fun ownersAt(offset: Int): List<String?> =
        KotlinOutline.innermost(types, offset)?.outwards().orEmpty().mapNotNull { it.owner?.path }.distinct().toList() + null

    companion object {
        private val DIRECTIVE = Regex("""(?m)^[ \t]*(package|import)[ \t]+(?:static[ \t]+)?([\w.*]+)[^\n]*""")
        private val TEMPLATE_NAME = Regex("""(?<!\\)\$([A-Za-z_]\w*)""")
        private val IDENTIFIER = Regex("""\b[A-Za-z_]\w*\b""")

        /** The main sources of [projects], in the order of their paths. */
        fun load(repositoryRoot: File, projects: List<WowProject>): List<MainSource> = projects.flatMap { project ->
            listOf("src/main/kotlin", "src/main/java").map { File(repositoryRoot, "${project.dir}/$it") }
                .filter { it.isDirectory }
                .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") } }
                .map { MainSource(it.relativeTo(repositoryRoot).invariantSeparatorsPath, project.dir, it.readText()) }
        }.sortedBy { it.path }

        /** [text] with every line of [ranges] blank, as long as before. */
        fun blank(text: String, ranges: List<IntRange>): String {
            val result = StringBuilder(text)
            for (range in ranges) {
                for (i in range) if (result[i] != '\n') result[i] = ' '
            }
            return result.toString()
        }
    }
}
