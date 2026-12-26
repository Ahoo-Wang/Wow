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

package me.ahoo.wow.http.matrix.corpus

import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import java.io.File
import java.io.OutputStream
import java.net.URLClassLoader

/**
 * The generated classes, with the build's own classes defined again beside them. `ManifestTools` loads the classes of a
 * fragment by its own loader, as the worker of a build holds both, so what its package holds is taken here first, and
 * every other class is the test's: the Manifest's, the annotations' and Jackson's are one with those the reads use.
 */
internal class CorpusClassLoader(classes: File, private val app: ClassLoader) :
    URLClassLoader(arrayOf(classes.toURI().toURL()), app) {

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (!name.startsWith(TOOLS_PACKAGE)) return super.loadClass(name, resolve)
        return synchronized(getClassLoadingLock(name)) {
            (findLoadedClass(name) ?: redefine(name)).also { if (resolve) resolveClass(it) }
        }
    }

    private fun redefine(name: String): Class<*> {
        val bytes = app.getResourceAsStream(name.replace('.', '/') + ".class")?.use { it.readBytes() }
            ?: throw ClassNotFoundException(name)
        return defineClass(name, bytes, 0, bytes.size)
    }

    private companion object {
        const val TOOLS_PACKAGE = "me.ahoo.wow.manifest.tools."
    }
}

/** Compiles every selected case and every refused shape at once: one compilation costs what a few classes alone do. */
@OptIn(ExperimentalCompilerApi::class)
internal object CorpusCompilation {
    /** The class every fragment names where its own class is not that payload. */
    const val PLAIN_CLASS = "corpus.Plain"

    private const val JVM_TARGET = "21"

    /** The loader of the compiled classes. A failure is kept, so it is told once a test and not compiled again. */
    private val compiled: Result<CorpusClassLoader> by lazy { runCatching { compile() } }

    fun loader(): CorpusClassLoader = compiled.getOrThrow()

    private fun compile(): CorpusClassLoader {
        val compilation = KotlinCompilation().apply {
            sources = listOf(kotlinFile(PLAIN_CLASS, "package corpus\n\ndata class Plain(val note: String)\n")) +
                CorpusSelection.selected.flatMap { sourcesOf(it) } + RefusalCatalog.ALL.flatMap { sourcesOf(it) }
            inheritClassPath = true
            jvmTarget = JVM_TARGET
            // Names of parameters, by which Jackson reads a Java creator that names none itself.
            javacArguments = mutableListOf("--release", JVM_TARGET, "-parameters")
            messageOutputStream = OutputStream.nullOutputStream()
        }
        val result = compilation.compile()
        check(result.exitCode == KotlinCompilation.ExitCode.OK) {
            "The generated classes do not compile:\n${result.messages}"
        }
        return CorpusClassLoader(result.outputDirectory, CorpusClassLoader::class.java.classLoader)
    }

    private fun sourcesOf(case: CorpusCase): List<SourceFile> =
        listOf(kotlinFile("${case.packageName}.Case", KotlinEmitter.sourceOf(case))) +
            JavaEmitter.sourcesOf(case).map { (name, source) -> javaFile("${case.packageName}.$name", source) }

    private fun sourcesOf(refusal: Refusal): List<SourceFile> {
        val head = "package ${refusal.packageName}"
        val declarations = "$head\n\n${KotlinEmitter.IMPORTS}\n\n${refusal.kotlin.trimIndent()}\n"
        return listOfNotNull(
            kotlinFile("${refusal.packageName}.Case", declarations),
            refusal.java?.let { javaFile(refusal.rootClass, "$head;\n\n${it.trimIndent()}\n") },
        )
    }

    private fun kotlinFile(name: String, source: String): SourceFile = SourceFile.new("${pathOf(name)}.kt", source)

    private fun javaFile(name: String, source: String): SourceFile = SourceFile.new("${pathOf(name)}.java", source)

    private fun pathOf(name: String): String = name.replace('.', '/')
}
