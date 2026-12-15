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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.FieldVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.io.File

/**
 * Verifies the compiled binary-retention API-level annotations (`@ExperimentalWowApi`, `@WowSpi`, `@InternalWowApi`)
 * on critical pre-GA declarations directly from their class bytecode.
 */
class ApiLevelMarkersTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })
            .canonicalFile

    @Test
    fun `JavaRowQueries aggregate methods should carry ExperimentalWowApi`() {
        val methods = methodAnnotations(ArchitectureRules.CLIENT, "me/ahoo/wow/client/java/JavaRowQueries")
        methods.getValue("aggregate").assert().contains(EXPERIMENTAL)
        methods.getValue("aggregateAsync").assert().contains(EXPERIMENTAL)
    }

    @Test
    fun `CaseFolding should carry WowSpi rather than ExperimentalWowApi`() {
        val annotations = classAnnotations(ArchitectureRules.QUERY_API, "me/ahoo/wow/api/query/CaseFolding")
        annotations.assert().contains(WOW_SPI).doesNotContain(EXPERIMENTAL)
    }

    @Test
    fun `QueryDatasetLineage DECLARED should carry WowSpi while the enum remains ExperimentalWowApi`() {
        val classMarks = classAnnotations(ArchitectureRules.QUERY, "me/ahoo/wow/query/dataset/QueryDatasetLineage")
        classMarks.assert().contains(EXPERIMENTAL).doesNotContain(WOW_SPI)

        val fields = fieldAnnotations(ArchitectureRules.QUERY, "me/ahoo/wow/query/dataset/QueryDatasetLineage")
        fields.getValue("DECLARED").assert().contains(WOW_SPI)
        fields.getValue("SOURCE").assert().doesNotContain(WOW_SPI)
        fields.getValue("NONE").assert().doesNotContain(WOW_SPI)
    }

    @Test
    fun `FrameworkCodes dataset and aggregation error codes should remain public without opt-in markers`() {
        val classMarks = classAnnotations(ArchitectureRules.API, "me/ahoo/wow/api/result/FrameworkCodes")
        classMarks.assert().doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)

        val fields = fieldAnnotations(ArchitectureRules.API, "me/ahoo/wow/api/result/FrameworkCodes")
        listOf(
            "QUERY_DATASET_UNAVAILABLE",
            "QUERY_DATASET_NOT_FOUND",
            "QUERY_TOO_MANY_GROUPS",
            "QUERY_OUT_OF_RANGE",
        ).forEach { name ->
            fields.getValue(name).assert().describedAs(name).doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
        }
    }

    private fun classBytes(module: WowProject, internalName: String): ByteArray =
        requireNotNull(KotlinSignatureRules.compiledClass(repositoryRoot, module, internalName)) {
            "Compiled class $internalName not found in ${module.dir}"
        }

    private fun classAnnotations(module: WowProject, internalName: String): Set<String> {
        val found = linkedSetOf<String>()
        ClassReader(classBytes(module, internalName)).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                    found += descriptor
                    return null
                }
            },
            ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
        )
        return found
    }

    private fun methodAnnotations(module: WowProject, internalName: String): Map<String, Set<String>> {
        val found = linkedMapOf<String, MutableSet<String>>()
        ClassReader(classBytes(module, internalName)).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor {
                    val marks = found.getOrPut(name) { linkedSetOf() }
                    return object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                            marks += descriptor
                            return null
                        }
                    }
                }
            },
            ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
        )
        return found
    }

    private fun fieldAnnotations(module: WowProject, internalName: String): Map<String, Set<String>> {
        val found = linkedMapOf<String, MutableSet<String>>()
        ClassReader(classBytes(module, internalName)).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitField(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    value: Any?,
                ): FieldVisitor {
                    val marks = found.getOrPut(name) { linkedSetOf() }
                    return object : FieldVisitor(Opcodes.ASM9) {
                        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
                            marks += descriptor
                            return null
                        }
                    }
                }
            },
            ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES,
        )
        return found
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
        const val EXPERIMENTAL = "Lme/ahoo/wow/api/annotation/ExperimentalWowApi;"
        const val WOW_SPI = "Lme/ahoo/wow/api/annotation/WowSpi;"
        const val INTERNAL = "Lme/ahoo/wow/api/annotation/InternalWowApi;"
    }
}
