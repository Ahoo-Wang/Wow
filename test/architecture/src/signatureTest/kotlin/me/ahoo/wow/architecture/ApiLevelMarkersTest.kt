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
    fun `dataset client declarations should be public without ExperimentalWowApi`() {
        listOf(
            "me/ahoo/wow/client/DatasetDirectory",
            "me/ahoo/wow/client/DatasetEntry",
            "me/ahoo/wow/client/DatasetList",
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
    fun `PostgresDatasetOptions and MongoPoolGauge should carry WowSpi alone`() {
        listOf(
            ArchitectureRules.POSTGRES to "me/ahoo/wow/postgres/query/PostgresDatasetOptions",
            ArchitectureRules.MONGO to "me/ahoo/wow/mongo/MongoPoolGauge",
        ).forEach { (module, internalName) ->
            classAnnotations(module, internalName)
                .assert().describedAs(internalName).contains(WOW_SPI).doesNotContain(EXPERIMENTAL, INTERNAL)
        }
    }

    @Test
    fun `host-side dataset declarations should carry ExperimentalWowApi, and QueryDatasetLineage DECLARED WowSpi`() {
        listOf(
            "me/ahoo/wow/query/dataset/DatasetAccessSourceRole",
            "me/ahoo/wow/query/dataset/DatasetJoinAccessMode",
            "me/ahoo/wow/query/dataset/QueryDataset",
            "me/ahoo/wow/query/dataset/QueryDatasetAccess",
            "me/ahoo/wow/query/dataset/QueryDatasetAccessSource",
            "me/ahoo/wow/query/dataset/QueryDatasetBuilder",
            "me/ahoo/wow/query/dataset/QueryDatasetChange",
            "me/ahoo/wow/query/dataset/QueryDatasetFiles",
            "me/ahoo/wow/query/dataset/QueryDatasetLineage",
            "me/ahoo/wow/query/dataset/QueryDatasetListener",
            "me/ahoo/wow/query/dataset/QueryDatasetScope",
            "me/ahoo/wow/query/dataset/QueryDatasetSource",
            "me/ahoo/wow/query/dataset/QueryDatasets",
            "me/ahoo/wow/query/schema/DeclarationValue",
            "me/ahoo/wow/query/schema/QueryFieldDeclaration",
            "me/ahoo/wow/query/schema/QueryFieldDeclarationBuilder",
            "me/ahoo/wow/query/schema/QuerySchemaDeclaration",
        ).forEach { internalName ->
            classAnnotations(ArchitectureRules.QUERY, internalName)
                .assert().describedAs(internalName).contains(EXPERIMENTAL).doesNotContain(WOW_SPI, INTERNAL)
        }

        val lineages = fieldAnnotations(ArchitectureRules.QUERY, "me/ahoo/wow/query/dataset/QueryDatasetLineage")
        lineages.getValue("DECLARED").assert().contains(WOW_SPI)
        lineages.getValue("SOURCE").assert().doesNotContain(WOW_SPI)
        lineages.getValue("NONE").assert().doesNotContain(WOW_SPI)
    }

    @Test
    fun `every MemoryQueries dataset overload should carry ExperimentalWowApi`() {
        val overloads = overloadAnnotations(ArchitectureRules.TEST_QUERY, "me/ahoo/wow/test/query/MemoryQueries")
            .getValue("dataset")
        overloads.size.assert().isGreaterThanOrEqualTo(3)
        overloads.forEach { it.assert().contains(EXPERIMENTAL).doesNotContain(WOW_SPI, INTERNAL) }
    }

    @Test
    fun `DatasetVisibility should carry WowSpi alone`() {
        classAnnotations(ArchitectureRules.QUERY, "me/ahoo/wow/query/dataset/DatasetVisibility")
            .assert().contains(WOW_SPI).doesNotContain(EXPERIMENTAL, INTERNAL)
    }

    @Test
    fun `the query vocabulary an application reads should be stable public API`() {
        listOf(
            "me/ahoo/wow/query/descriptor/SemanticMetricDescriptor",
            "me/ahoo/wow/query/schema/QueryModelRef",
            "me/ahoo/wow/query/schema/QuerySemanticType",
            "me/ahoo/wow/query/schema/QueryValueType",
            "me/ahoo/wow/query/schema/Temporal",
        ).forEach { internalName ->
            classAnnotations(ArchitectureRules.QUERY, internalName)
                .assert().describedAs(internalName).doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
        }
    }

    @Test
    fun `the ClickHouse declarations should carry WowSpi alone, and the host's client auto-configuration none`() {
        listOf(
            "me/ahoo/wow/clickhouse/ClickHouseClients",
            "me/ahoo/wow/clickhouse/query/ClickHouseDatasetBindings",
            "me/ahoo/wow/clickhouse/query/ClickHouseDatasetOptions",
            "me/ahoo/wow/clickhouse/sink/AggregateSinkOptions",
            "me/ahoo/wow/clickhouse/sink/ClickHouseSinkOptions",
            "me/ahoo/wow/clickhouse/sink/ClickHouseSinkProvider",
        ).forEach { internalName ->
            classAnnotations(ArchitectureRules.CLICKHOUSE, internalName)
                .assert().describedAs(internalName).contains(WOW_SPI).doesNotContain(EXPERIMENTAL, INTERNAL)
        }
        classAnnotations(
            ArchitectureRules.SPRING_BOOT,
            "me/ahoo/wow/spring/boot/store/ClickHouseClientAutoConfiguration",
        ).assert().doesNotContain(EXPERIMENTAL, WOW_SPI, INTERNAL)
    }

    @Test
    fun `the analytics catalog's publication wire types and codec should carry InternalWowApi`() {
        listOf(
            "me/ahoo/wow/analytics/catalog/client/DecodedPublication",
            "me/ahoo/wow/analytics/catalog/client/DecodedPublication\$Servable",
            "me/ahoo/wow/analytics/catalog/client/DecodedPublication\$Withheld",
            "me/ahoo/wow/analytics/catalog/client/Publication",
            "me/ahoo/wow/analytics/catalog/client/PublicationCodec",
            "me/ahoo/wow/analytics/catalog/client/PublicationFeed",
        ).forEach { internalName ->
            classAnnotations(ArchitectureRules.ANALYTICS_CATALOG_CLIENT, internalName)
                .assert().describedAs(internalName).contains(INTERNAL).doesNotContain(EXPERIMENTAL, WOW_SPI)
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

    /** The annotations of a class's methods by name, those of a name's overloads together. */
    private fun methodAnnotations(module: WowProject, internalName: String): Map<String, Set<String>> =
        overloadAnnotations(module, internalName).mapValues { (_, overloads) -> overloads.flatten().toSet() }

    /** The annotations of each of a class's methods, by name: one set per overload. */
    private fun overloadAnnotations(module: WowProject, internalName: String): Map<String, List<Set<String>>> {
        val found = linkedMapOf<String, MutableList<Set<String>>>()
        ClassReader(classBytes(module, internalName)).accept(
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor {
                    val marks = linkedSetOf<String>()
                    found.getOrPut(name) { mutableListOf() } += marks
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
