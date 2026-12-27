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

@file:OptIn(ExperimentalCompilerApi::class)

package me.ahoo.wow.compiler.model

import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import tools.jackson.module.kotlin.jacksonObjectMapper

// The documents the `@Access` tests compile ([AccessTest], [AccessWriteOnlyTest]) and what they read of the result.

/** A document whose state, of [supertypes], declares [members] (Kotlin source inside it), and [extra] beside it. */
internal fun document(members: String, root: String = "", extra: String = "", supertypes: String = ""): SourceFile =
    SourceFile.kotlin(
        "Document.kt",
        """
        package sample

        import me.ahoo.wow.api.annotation.Access
        import me.ahoo.wow.api.annotation.AggregateRoot
        import me.ahoo.wow.api.annotation.Blocking
        import me.ahoo.wow.api.annotation.BoundedContext
        import me.ahoo.wow.api.annotation.CreateAggregate

        @BoundedContext(name = "office")
        object OfficeContext

        enum class Level { LOW, HIGH }

        @CreateAggregate
        data class Draft(val department: String, val sharedWith: Set<String>)
        data class Drafted(val department: String, val sharedWith: Set<String>)

        @AggregateRoot
        class Document(private val state: DocumentState) {
            fun onCommand(command: Draft): Drafted = Drafted(command.department, command.sharedWith)
            $root
        }

        class DocumentState$supertypes {
            var department: String = ""
            var sharedWith: Set<String> = emptySet()
            var orgPath: String? = null
            var level: Level = Level.HIGH
            fun onSourcing(event: Drafted) {
                department = event.department
                sharedWith = event.sharedWith
            }
            $members
        }

        $extra
        """.trimIndent(),
    )

internal class Compiled(val compilation: KotlinCompilation, val result: JvmCompilationResult) {
    fun source(name: String): String = compilation.workingDir.walkTopDown().single { it.name == name }.readText()

    fun fragment(): Manifest {
        val file = compilation.workingDir.walkTopDown()
            .filter { it.isFile && it.extension == "json" && "/${Manifest.FRAGMENT_DIRECTORY}/" in it.invariantSeparatorsPath }
            .single()
        return ManifestTree.read(jacksonObjectMapper().readValue(file, Map::class.java), ManifestTree.REFUSE)
    }
}

internal fun compiled(vararg sources: SourceFile): Compiled {
    val (compilation, result) = compileModel("generate", *sources)
    result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
    return Compiled(compilation, result)
}

internal fun failing(members: String, root: String = "", extra: String = "", supertypes: String = ""): String {
    val (_, result) = compileModel("generate", document(members, root, extra, supertypes))
    result.exitCode.assert().withFailMessage { members }.isEqualTo(KotlinCompilation.ExitCode.COMPILATION_ERROR)
    return result.messages
}

internal const val SENSITIVE_FIX = "an access attribute is answered raw on every read and published stream, and " +
    "queries compare and group it, so it holds no sensitive value: remove @Access, or derive the attribute " +
    "from a value that is not sensitive"
internal const val WRITE_ONLY_FIX = "an access attribute is answered raw on every read and published stream, and " +
    "queries compare and group it, so it holds no write-only value: remove @Access, or derive the " +
    "attribute from a value that is not write-only"
