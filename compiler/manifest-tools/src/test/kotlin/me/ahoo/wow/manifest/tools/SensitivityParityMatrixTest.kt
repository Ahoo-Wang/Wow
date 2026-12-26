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

package me.ahoo.wow.manifest.tools

import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import me.ahoo.test.asserts.assert
import me.ahoo.wow.compiler.model.ModelSymbolProcessorProvider
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.QueryKeywords
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.io.File
import java.net.URLClassLoader

/**
 * Sensitivity parity matrix between the KSP processor (`AccessResolver` / `Overrides`) and the schema generator
 * (`SchemaIntrospector` / `QueryKeywords` / `ValueMember` / `OverriddenMembers`) (#7554).
 *
 * One shared list of shapes ([sensitivityParityShapes]: annotation site x carrier x position, plus non-sensitive
 * controls) is compiled once for the schema generator (without `@Access`) and once through KSP (with `@Access` on the
 * exact same declaration). Every shape must yield a verdict on both sides, both verdicts must match the expected
 * sensitivity, and any disagreement between KSP and the schema generator fails the build.
 */
@OptIn(ExperimentalCompilerApi::class)
class SensitivityParityMatrixTest {
    @Test
    fun `every shape produces a verdict on both KSP and the schema generator`() {
        val ids = SHAPES.map { it.id }.toSet()
        ids.size.assert().describedAs("unique shape ids").isEqualTo(SHAPES.size)
        RESULTS.kspVerdicts.keys.assert().isEqualTo(ids)
        RESULTS.generatorVerdicts.keys.assert().isEqualTo(ids)
    }

    @TestFactory
    fun `KSP and schema generator agree on every sensitivity shape`(): List<DynamicTest> =
        SHAPES.map { shape ->
            DynamicTest.dynamicTest("${shape.id}: ${shape.description} (sensitive=${shape.sensitive})") {
                val ksp = RESULTS.kspVerdicts.getValue(shape.id)
                val generator = RESULTS.generatorVerdicts.getValue(shape.id)
                ksp.assert()
                    .describedAs("${shape.id} (${shape.description}) KSP verdict")
                    .isEqualTo(shape.sensitive)
                generator.assert()
                    .describedAs("${shape.id} (${shape.description}) schema generator verdict")
                    .isEqualTo(shape.sensitive)
                ksp.assert()
                    .describedAs("${shape.id} (${shape.description}) KSP vs schema generator parity")
                    .isEqualTo(generator)
            }
        }

    private data class MatrixResults(
        val kspVerdicts: Map<String, Boolean>,
        val generatorVerdicts: Map<String, Boolean>,
    )

    companion object {
        private const val ACCESS_ANNOTATION = "@Access"
        private val SHAPES: List<SensitivityParityShape> = sensitivityParityShapes()
        private val RESULTS: MatrixResults by lazy { runMatrix() }

        private fun runMatrix(): MatrixResults {
            val libraryDir = compileLibrary()
            return MatrixResults(
                kspVerdicts = runKsp(libraryDir),
                generatorVerdicts = runGenerator(libraryDir),
            )
        }

        private fun compileLibrary(): File {
            val result = KotlinCompilation().apply {
                inheritClassPath = true
                sources = listOf(parityLibrarySource())
                jvmTarget = "21"
            }.compile()
            result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
            return result.outputDirectory
        }

        @Suppress("UNCHECKED_CAST")
        private fun runGenerator(libraryDir: File): Map<String, Boolean> {
            val result = compile(libraryDir, withKsp = false, statesSource(SHAPES, withAccess = false))
            result.exitCode.assert().withFailMessage { result.messages }.isEqualTo(KotlinCompilation.ExitCode.OK)
            val loader = URLClassLoader(
                arrayOf(libraryDir.toURI().toURL(), result.outputDirectory.toURI().toURL()),
                SensitivityParityMatrixTest::class.java.classLoader,
            )
            val overrides = (SHAPES.flatMap { it.overrideTypes } + PARITY_VALUE_CLASS_OVERRIDES)
                .distinct()
                .associateWith { """{"type":"string"}""" }
            val introspector = SchemaIntrospector(loader, overrides)
            return SHAPES.associate { shape ->
                val stateClass = loader.loadClass("$PARITY_PKG.State_${shape.id}")
                val completed = introspector.complete(stateFragment(stateClass))
                val properties = defOf(completed, stateClass)["properties"] as Map<String, Map<String, Any?>>
                val schema = requireNotNull(properties[shape.propertyName]) {
                    "Schema generator produced no property '${shape.propertyName}' for ${shape.id}; got ${properties.keys}"
                }
                shape.id to schema.containsKey(QueryKeywords.SENSITIVE_KEYWORD)
            }
        }

        private fun runKsp(libraryDir: File): Map<String, Boolean> {
            val (sensitiveShapes, controlShapes) = SHAPES.partition { it.sensitive }
            val verdicts = linkedMapOf<String, Boolean>()
            verdicts += sensitiveKspVerdicts(libraryDir, sensitiveShapes)
            verdicts += controlKspVerdicts(libraryDir, controlShapes)
            return verdicts
        }

        private fun sensitiveKspVerdicts(
            libraryDir: File,
            shapes: List<SensitivityParityShape>,
        ): Map<String, Boolean> {
            val result = compile(libraryDir, withKsp = true, statesSource(shapes, withAccess = true))
            return kspErrorVerdicts(shapes, result.messages)
        }

        private fun controlKspVerdicts(
            libraryDir: File,
            shapes: List<SensitivityParityShape>,
        ): Map<String, Boolean> {
            val (compilation, result) = compileWithDir(
                libraryDir,
                withKsp = true,
                statesSource(shapes, withAccess = true),
            )
            if (result.exitCode != KotlinCompilation.ExitCode.OK) {
                return kspErrorVerdicts(shapes, result.messages)
            }
            val fragmentFile = compilation.workingDir.walkTopDown()
                .single { it.isFile && it.extension == "json" && "/${Manifest.FRAGMENT_DIRECTORY}/" in it.invariantSeparatorsPath }
            val aggregates = ManifestJson.read(fragmentFile).contexts.single().aggregates.associateBy { it.name }
            return shapes.associate { shape ->
                val aggregate = requireNotNull(aggregates["Root_${shape.id}"]) {
                    "Missing aggregate Root_${shape.id} in Manifest fragment"
                }
                aggregate.access.any { it.name == shape.memberName }.assert()
                    .describedAs("${shape.id} control attribute '${shape.memberName}' must be emitted in Manifest")
                    .isTrue()
                shape.id to false
            }
        }

        private fun kspErrorVerdicts(
            shapes: List<SensitivityParityShape>,
            messages: String,
        ): Map<String, Boolean> = shapes.associate { shape ->
            val kind = if (shape.isFunction) "function" else "property"
            val prefix = "@Access $kind ${shape.memberName} "
            val matchingErrors = messages.lineSequence().filter { prefix in it }.toList()
            val unexpectedErrors = matchingErrors.filterNot { "@Sensitive" in it }
            unexpectedErrors.assert()
                .describedAs("${shape.id} had non-@Sensitive KSP errors: $unexpectedErrors")
                .isEmpty()
            shape.id to matchingErrors.any { "@Sensitive" in it }
        }

        private fun compile(libraryDir: File, withKsp: Boolean, states: SourceFile): JvmCompilationResult =
            compileWithDir(libraryDir, withKsp, states).second

        private fun compileWithDir(
            libraryDir: File,
            withKsp: Boolean,
            states: SourceFile,
        ): Pair<KotlinCompilation, JvmCompilationResult> {
            val compilation = KotlinCompilation().apply {
                inheritClassPath = true
                classpaths = listOf(libraryDir)
                sources = parityCommonSources() + states
                if (withKsp) {
                    configureKsp {
                        symbolProcessorProviders += ModelSymbolProcessorProvider()
                        processorOptions["wow.model"] = "generate"
                    }
                }
                jvmTarget = "21"
            }
            return compilation to compilation.compile()
        }

        private fun statesSource(shapes: List<SensitivityParityShape>, withAccess: Boolean): SourceFile {
            val marker = if (withAccess) ACCESS_ANNOTATION else ""
            val declarations = shapes.joinToString("\n\n") { shape ->
                val header = shape.stateHeader.replace(PARITY_ACCESS_MARKER, marker)
                val body = shape.stateBody.replace(PARITY_ACCESS_MARKER, marker)
                """
                @AggregateRoot
                class Root_${shape.id}(private val state: State_${shape.id}) {
                    fun onCommand(command: Draft): Drafted = Drafted(command.department)
                }

                class State_${shape.id}$header {
                    var department: String = ""
                    fun onSourcing(event: Drafted) {
                        department = event.department
                    }
                    $body
                }
                """.trimIndent()
            }
            return SourceFile.kotlin(
                "ParityStates.kt",
                """
                package $PARITY_PKG

                import me.ahoo.wow.api.annotation.Access
                import me.ahoo.wow.api.annotation.AggregateRoot
                import me.ahoo.wow.api.query.annotation.Sensitive
                import me.ahoo.wow.api.query.annotation.SensitivityLevel

                open class PlainAccessBaseS53 { $marker open val s53: String = "" }

                $declarations
                """.trimIndent(),
            )
        }
    }
}
