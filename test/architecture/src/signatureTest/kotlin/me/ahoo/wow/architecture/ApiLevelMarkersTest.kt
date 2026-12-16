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
    fun `JavaRowQueries and dataset client declarations should be public without ExperimentalWowApi`() {
        val methods = methodAnnotations(ArchitectureRules.CLIENT, "me/ahoo/wow/client/java/JavaRowQueries")
        methods.getValue("aggregate").assert().doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
        methods.getValue("aggregateAsync").assert().doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
        val modelMethods = methodAnnotations(ArchitectureRules.CLIENT, "me/ahoo/wow/client/java/JavaQueryModels")
        modelMethods.getValue("datasets").assert().doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
        listOf(
            "me/ahoo/wow/client/java/JavaDatasetQueries",
            "me/ahoo/wow/client/DatasetDirectory",
            "me/ahoo/wow/client/DatasetEntry",
        ).forEach { internalName ->
            classAnnotations(ArchitectureRules.CLIENT, internalName)
                .assert().describedAs(internalName).doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
        }
        val clientMethods = methodAnnotations(ArchitectureRules.CLIENT, "me/ahoo/wow/client/WowClient")
        clientMethods.getValue("datasetsOf").assert().doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
    }

    @Test
    fun `RowQueries aggregate, dataset, and aggregation protocol declarations should be public without ExperimentalWowApi`() {
        val rowMethods = methodAnnotations(ArchitectureRules.API, "me/ahoo/wow/api/read/RowQueries")
        rowMethods.getValue("aggregate").assert().doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
        val modelMethods = methodAnnotations(ArchitectureRules.API, "me/ahoo/wow/api/read/QueryModels")
        modelMethods.getValue("datasets").assert().doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
        classAnnotations(ArchitectureRules.API, "me/ahoo/wow/api/read/DatasetName")
            .assert().doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
        classAnnotations(ArchitectureRules.API, "me/ahoo/wow/api/read/DatasetQueries")
            .assert().doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)

        listOf(
            "me/ahoo/wow/api/query/AggregationQuery",
            "me/ahoo/wow/api/query/AggregationQuery\$Builder",
            "me/ahoo/wow/api/query/AggregationElement",
            "me/ahoo/wow/api/query/AggregationGroup",
            "me/ahoo/wow/api/query/AggregationMetric",
            "me/ahoo/wow/api/query/AggregationExpression",
            "me/ahoo/wow/api/query/DerivedExpression",
            "me/ahoo/wow/api/query/HavingExpression",
            "me/ahoo/wow/api/query/ComparisonOperator",
            "me/ahoo/wow/api/query/ExpressionFilter",
            "me/ahoo/wow/api/query/dsl/AggregationQueryDsl",
            "me/ahoo/wow/api/query/dsl/AggregationExpressionDsl",
            "me/ahoo/wow/api/query/dsl/ExpressionFilterDsl",
            "me/ahoo/wow/api/query/dsl/DerivedExpressionDsl",
            "me/ahoo/wow/api/query/dsl/HavingDsl",
        ).forEach { internalName ->
            classAnnotations(ArchitectureRules.QUERY_API, internalName)
                .assert().describedAs(internalName).doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
        }

        val operators = fieldAnnotations(ArchitectureRules.QUERY_API, "me/ahoo/wow/api/query/FilterOperator")
        operators.getValue("EXPRESSION").assert().doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)

        val errorCodes = fieldAnnotations(ArchitectureRules.QUERY_API, "me/ahoo/wow/api/query/QueryErrorCodes")
        listOf(
            "RESIDUAL_GROUPS_EXCEEDED",
            "TOO_MANY_GROUPS",
            "PROTECTED_AGGREGATION",
            "MISSING_KEY_REQUIRES_STRING",
            "ANY_REQUIRES_SINGLE_VALUE",
            "METRIC_FILTER_SEARCH",
            "METRIC_FILTER_ELEMENT_MATCH",
            "METRIC_FILTER_ARRAY_FIELD",
            "FIRST_LAST_REQUIRES_SINGLE_VALUE",
            "FIRST_LAST_REQUIRES_ORDER_BY",
            "TEMPORAL_AGGREGATION_UNSUPPORTED",
            "PREVIOUS_UNSHIFTABLE",
        ).forEach { name ->
            errorCodes.getValue(name).assert().describedAs(name).doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
        }
    }

    @Test
    fun `CaseFolding should carry WowSpi rather than ExperimentalWowApi`() {
        val annotations = classAnnotations(ArchitectureRules.QUERY_API, "me/ahoo/wow/api/query/CaseFolding")
        annotations.assert().contains(WOW_SPI).doesNotContain(EXPERIMENTAL)
    }

    @Test
    fun `QueryDatasetLineage DECLARED should carry WowSpi while the enum and dataset declarations are stable public API`() {
        val classMarks = classAnnotations(ArchitectureRules.QUERY, "me/ahoo/wow/query/dataset/QueryDatasetLineage")
        classMarks.assert().doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)

        val fields = fieldAnnotations(ArchitectureRules.QUERY, "me/ahoo/wow/query/dataset/QueryDatasetLineage")
        fields.getValue("DECLARED").assert().contains(WOW_SPI)
        fields.getValue("SOURCE").assert().doesNotContain(WOW_SPI)
        fields.getValue("NONE").assert().doesNotContain(WOW_SPI)

        listOf(
            "me/ahoo/wow/query/dataset/QueryDataset",
            "me/ahoo/wow/query/dataset/QueryDatasets",
            "me/ahoo/wow/query/dataset/DatasetVisibility",
            "me/ahoo/wow/query/schema/QuerySchemaDeclaration",
            "me/ahoo/wow/query/schema/QuerySemanticType",
        ).forEach { internalName ->
            classAnnotations(ArchitectureRules.QUERY, internalName)
                .assert().describedAs(internalName).doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
        }
        classAnnotations(ArchitectureRules.HTTP, "me/ahoo/wow/http/bff/FederatedDatasetBffOptions")
            .assert().doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
        listOf(
            "me/ahoo/wow/spring/boot/http/DatasetBffAutoConfiguration",
            "me/ahoo/wow/spring/boot/store/ClickHouseClientAutoConfiguration",
        ).forEach { internalName ->
            classAnnotations(ArchitectureRules.SPRING_BOOT, internalName)
                .assert().describedAs(internalName).doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
        }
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
