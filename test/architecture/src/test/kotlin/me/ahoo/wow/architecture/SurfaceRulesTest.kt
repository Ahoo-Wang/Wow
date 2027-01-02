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
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The rules that keep the public surface what Wow promises: the ABI dumps the build checks
 * (`<module>/api/<module>.api`), and the modules that keep no dump.
 */
class SurfaceRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })
            .canonicalFile

    @Test
    fun `the migration tool should declare nothing public but its entry point`() {
        SurfaceRules.migrateDataPublicDeclarations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `a nested class should not outlive its hidden outer class in an ABI dump`() {
        SurfaceRules.hiddenOuterViolations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `hidden outer rule should catch a nested class whose outer class is left out`(@TempDir root: File) {
        val module = ArchitectureRules.KERNEL
        File(root, "${module.dir}/api").mkdirs()
        File(root, "${module.dir}/api/${module.name}.api").writeText(
            """
            public final class me/ahoo/wow/kernel/Shown {
            }

            public final class me/ahoo/wow/kernel/Shown${'$'}Companion {
            }

            public abstract interface class me/ahoo/wow/kernel/Hidden${'$'}Nested : me/ahoo/wow/kernel/Hidden {
            }
            """.trimIndent(),
        )
        SurfaceRules.hiddenOuterViolations(root).assert()
            .containsExactly("${module.dir}/api/${module.name}.api: me/ahoo/wow/kernel/Hidden${'$'}Nested")
    }

    @Test
    fun `the public API should name no type that is not public itself`() {
        SurfaceRules.abiClosureViolations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `closure rule should catch a public signature that names an internal type`(@TempDir root: File) {
        val module = ArchitectureRules.KERNEL
        File(root, "${module.dir}/api").mkdirs()
        File(root, "${module.dir}/api/${module.name}.api").writeText(
            """
            public final class me/ahoo/wow/kernel/Shown {
            	public final fun hidden ()Lme/ahoo/wow/kernel/Hidden;
            	public final fun shown ()Lme/ahoo/wow/kernel/Shown;
            	public synthetic fun <init> (Lme/ahoo/wow/kernel/Bridged;ILkotlin/jvm/internal/DefaultConstructorMarker;)V
            }
            """.trimIndent(),
        )
        SurfaceRules.abiClosureViolations(root).assert().contains(
            "${module.dir}/api/${module.name}.api: me/ahoo/wow/kernel/Shown: me/ahoo/wow/kernel/Hidden",
        ).noneMatch { "Shown: me/ahoo/wow/kernel/Shown" in it || "Bridged" in it }
        // An allowed leak is no violation; an allowed type no dump names any more is a stale entry.
        val allowed = mapOf("me/ahoo/wow/kernel/Hidden" to "a fix", "me/ahoo/wow/kernel/Gone" to "a fix")
        SurfaceRules.abiClosureViolations(root, allowed).assert()
            .containsExactly("stale entry: me/ahoo/wow/kernel/Gone")
    }

    @Test
    fun `API and SPI values should be built with factories, and every leveled module declaration should say what it is`() {
        SurfaceRules.apiPublicConstructors(repositoryRoot).assert().isEmpty()
        SurfaceRules.spiPublicConstructors(repositoryRoot).assert().isEmpty()
        SurfaceRules.unmarkedDeclarations(repositoryRoot).assert().isEmpty()
        SurfaceRules.doublyMarkedDeclarations(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `API constructor rule should catch a public constructor of a value and a stale exception`(@TempDir root: File) {
        val api = ArchitectureRules.API
        File(root, "${api.dir}/api").mkdirs()
        val allowed = SurfaceRules.API_PUBLIC_CONSTRUCTORS.keys.toList()
        File(root, "${api.dir}/api/${api.name}.api").writeText(
            (
                allowed.drop(1).map { name ->
                    """
                    public final class $name {
                    	public fun <init> ()V
                    }
                    """.trimIndent()
                } + listOf(
                    """
                    public final class me/ahoo/wow/api/access/LeakedValue {
                    	public fun <init> (Ljava/lang/String;)V
                    }
                    """.trimIndent(),
                    """
                    public final class me/ahoo/wow/api/Built {
                    	public static final fun of (I)Lme/ahoo/wow/api/Built;
                    }
                    """.trimIndent(),
                    """
                    public final class me/ahoo/wow/api/Failed : java/lang/RuntimeException {
                    	public fun <init> (Ljava/lang/String;)V
                    }
                    """.trimIndent(),
                )
                ).joinToString("\n\n"),
        )
        SurfaceRules.apiPublicConstructors(root).assert()
            .containsExactly("me/ahoo/wow/api/access/LeakedValue", "stale entry: ${allowed.first()}")
    }

    @Test
    fun `doubly marked rule should catch @InternalWowApi alongside @ExperimentalWowApi or @WowSpi`(
        @TempDir root: File
    ) {
        val http = ArchitectureRules.HTTP
        File(root, "${http.dir}/src/main/kotlin/me/ahoo/wow/http").mkdirs()
        File(root, "${http.dir}/src/main/kotlin/me/ahoo/wow/http/Routes.kt").writeText(
            """
            package me.ahoo.wow.http

            @ExperimentalWowApi
            @InternalWowApi
            fun hiddenExperimental() = Unit

            @WowSpi
            class PublicWithInternalCtor @InternalWowApi constructor(val x: Int)
            """.trimIndent(),
        )
        SurfaceRules.doublyMarkedDeclarations(root).assert()
            .containsExactly(
                "${http.dir}/src/main/kotlin/me/ahoo/wow/http/Routes.kt:5: fun hiddenExperimental() = Unit"
            )
    }

    @Test
    fun `SPI rules should catch a public constructor of a value and an unmarked port`(@TempDir root: File) {
        val spi = ArchitectureRules.SPI
        File(root, "${spi.dir}/api").mkdirs()
        File(root, "${spi.dir}/api/${spi.name}.api").writeText(
            """
            public final class me/ahoo/wow/spi/Value {
            	public fun <init> (I)V
            	public final fun getSize ()I
            }

            public final class me/ahoo/wow/spi/Built {
            	public static final fun of (I)Lme/ahoo/wow/spi/Built;
            }

            public final class me/ahoo/wow/spi/Failed : java/lang/RuntimeException {
            	public fun <init> (Ljava/lang/String;)V
            }

            public final class me/ahoo/wow/spi/log/LogPosition {
            	public fun <init> (IJ)V
            }
            """.trimIndent(),
        )
        SurfaceRules.spiPublicConstructors(root).assert()
            .containsExactly("me/ahoo/wow/spi/Value", "stale entry: me/ahoo/wow/spi/schema/EnsuredOnce")
        File(root, "${spi.dir}/src/main/kotlin/me/ahoo/wow/spi").mkdirs()
        File(root, "${spi.dir}/src/main/kotlin/me/ahoo/wow/spi/Ports.kt").writeText(
            listOf(
                "package me.ahoo.wow.spi",
                "@WowSpi\ninterface Marked",
                "sealed interface Outcome",
                "/** A record. */\n@InternalWowApi\nabstract class Inner",
                "class Built @InternalWowApi constructor(val size: Int)",
                "fun Marked.helper(): Int = 1",
                "internal fun hidden() = Unit",
                "private val secret = 1",
            ).joinToString("\n\n"),
        )
        val query = ArchitectureRules.QUERY
        File(root, "${query.dir}/src/main/kotlin/me/ahoo/wow/query").mkdirs()
        File(root, "${query.dir}/src/main/kotlin/me/ahoo/wow/query/Reads.kt").writeText(
            "package me.ahoo.wow.query\n\ninterface ReadHook\n\n@ExperimentalWowApi\nclass Trial\n",
        )
        val allowed = mapOf("me.ahoo.wow.query.ReadHook" to "an application bean", "me.ahoo.wow.query.Gone" to "gone")
        SurfaceRules.unmarkedDeclarations(root, allowed).assert().containsExactly(
            "${spi.dir}/src/main/kotlin/me/ahoo/wow/spi/Ports.kt:6: sealed interface Outcome",
            "${spi.dir}/src/main/kotlin/me/ahoo/wow/spi/Ports.kt:12: class Built @InternalWowApi constructor(val size: Int)",
            "${spi.dir}/src/main/kotlin/me/ahoo/wow/spi/Ports.kt:14: fun Marked.helper(): Int = 1",
            "stale entry: me.ahoo.wow.query.Gone",
        )
    }

    @Test
    fun `unmarked rule should catch @file OptIn files and same-line annotated declarations`(@TempDir root: File) {
        val http = ArchitectureRules.HTTP
        File(root, "${http.dir}/src/main/kotlin/me/ahoo/wow/http").mkdirs()
        File(root, "${http.dir}/src/main/kotlin/me/ahoo/wow/http/OptInFile.kt").writeText(
            listOf(
                "@file:OptIn(InternalWowApi::class)",
                "package me.ahoo.wow.http",
                "class UnmarkedOptIn",
                "@JvmInline value class UnmarkedInline(val x: Int)",
                "@InternalWowApi fun inlineMarked() = Unit",
                "fun unmarkedAfterInline() = Unit",
                "@WowSpi private val privateMarked = 1",
                "fun unmarkedAfterPrivate() = Unit",
            ).joinToString("\n"),
        )
        SurfaceRules.unmarkedDeclarations(root, emptyMap()).assert().containsExactly(
            "${http.dir}/src/main/kotlin/me/ahoo/wow/http/OptInFile.kt:3: class UnmarkedOptIn",
            "${http.dir}/src/main/kotlin/me/ahoo/wow/http/OptInFile.kt:4: @JvmInline value class UnmarkedInline(val x: Int)",
            "${http.dir}/src/main/kotlin/me/ahoo/wow/http/OptInFile.kt:6: fun unmarkedAfterInline() = Unit",
            "${http.dir}/src/main/kotlin/me/ahoo/wow/http/OptInFile.kt:8: fun unmarkedAfterPrivate() = Unit",
        )
    }

    @Test
    fun `unmarked rule should hold the backends, the extensions, the edge modules, the TCKs, the compiler and the catalog client`(
        @TempDir root: File,
    ) {
        val modules = listOf(
            ArchitectureRules.POSTGRES,
            ArchitectureRules.MONGO,
            ArchitectureRules.KAFKA,
            ArchitectureRules.CLICKHOUSE,
            ArchitectureRules.ELASTICSEARCH,
            ArchitectureRules.OBSERVABILITY,
            ArchitectureRules.SPRING_CLOUD,
            ArchitectureRules.TCK,
            ArchitectureRules.QUERY_TCK,
            ArchitectureRules.REACTOR,
            ArchitectureRules.OPENAPI,
            ArchitectureRules.COSID,
            ArchitectureRules.COCACHE,
            ArchitectureRules.COMPILER,
            ArchitectureRules.ANALYTICS_CATALOG_CLIENT,
        )
        modules.forEach { module ->
            File(root, "${module.dir}/src/main/kotlin").mkdirs()
            File(root, "${module.dir}/src/main/kotlin/Surface.kt").writeText(
                "package me.ahoo.wow.leveled\n\n@WowSpi\nclass Marked\n\nclass Unmarked\n",
            )
        }
        SurfaceRules.unmarkedDeclarations(root, emptyMap()).assert().containsExactlyInAnyOrderElementsOf(
            modules.map { "${it.dir}/src/main/kotlin/Surface.kt:6: class Unmarked" },
        )
    }

    @Test
    fun `the test matrix and the ops and view store APIs should be unpublished, without an ABI dump or an exception`() {
        val unpublished = listOf(
            ArchitectureRules.TEST_MATRIX,
            ArchitectureRules.OPS_API,
            ArchitectureRules.VIEW_STORE_API,
        )
        val buildScript = File(repositoryRoot, "build.gradle.kts").readText()
        val abi = Regex("""val abiProjects = includedProjects\(([\s\S]*?)\)""").find(buildScript)
            ?.groupValues?.get(1).orEmpty()
        val extraPublished = Regex("""val publishedLibraries = abiProjects \+ includedProjects\(([\s\S]*?)\)""")
            .find(buildScript)?.groupValues?.get(1).orEmpty()
        val projectRef = Regex("""":([\w-]+)"""")
        val buildRelease = (projectRef.findAll(abi) + projectRef.findAll(extraPublished))
            .map { it.groupValues[1] }.toSet() + "bom"
        buildRelease.assert().isEqualTo(ArchitectureRules.RELEASE_PROJECTS)
        ArchitectureRules.RELEASE_PROJECTS.assert().doesNotContainAnyElementsOf(unpublished.map { it.name })
        unpublished.map { File(repositoryRoot, "${it.dir}/api/${it.name}.api") }.filter { it.exists() }
            .assert().isEmpty()
        SurfaceRules.DATA_CLASS_EXCEPTIONS.keys.assert()
            .noneMatch { it.startsWith("me/ahoo/wow/ops/api/") || it.startsWith("me/ahoo/wow/viewstore/api/") }
    }

    @Test
    fun `the ABI of the api, spi and manifest modules should hold no data class but the listed exceptions`() {
        SurfaceRules.dataClassMembers(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `data class rule should catch a copy or componentN and a stale exception`(@TempDir root: File) {
        val exceptions = SurfaceRules.DATA_CLASS_EXCEPTIONS.keys.toList()
        SurfaceRules.PLAIN_CLASS_MODULES.forEach { module ->
            File(root, "${module.dir}/api").mkdirs()
            File(root, "${module.dir}/api/${module.name}.api").writeText("")
        }
        File(root, "${ArchitectureRules.API.dir}/api/${ArchitectureRules.API.name}.api").writeText(
            (exceptions.drop(1) + "me/ahoo/wow/api/Record").joinToString("\n") { owner ->
                """
                public final class $owner {
                	public final fun component1 ()Ljava/lang/String;
                	public final fun copy (Ljava/lang/String;)L$owner;
                	public static synthetic fun copy${'$'}default (L$owner;Ljava/lang/String;ILjava/lang/Object;)L$owner;
                	public fun equals (Ljava/lang/Object;)Z
                }
                """.trimIndent()
            },
        )
        SurfaceRules.dataClassMembers(root).assert().containsExactlyInAnyOrder(
            "api/api/api/api.api: me/ahoo/wow/api/Record: public final fun component1 ()Ljava/lang/String;",
            "api/api/api/api.api: me/ahoo/wow/api/Record: public final fun copy (Ljava/lang/String;)Lme/ahoo/wow/api/Record;",
            "api/api/api/api.api: me/ahoo/wow/api/Record: public static synthetic fun copy${'$'}default " +
                "(Lme/ahoo/wow/api/Record;Ljava/lang/String;ILjava/lang/Object;)Lme/ahoo/wow/api/Record;",
            "stale exception: ${exceptions.first()}",
        )
    }

    @Test
    fun `the test DSL's ABI should name no SPI type`() {
        SurfaceRules.testDslSpiReferences(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `test DSL SPI rule should catch any SPI type in a public signature`(@TempDir root: File) {
        val dsl = ArchitectureRules.TEST_DSL
        File(root, "${dsl.dir}/api").mkdirs()
        File(root, "${dsl.dir}/api/${dsl.name}.api").writeText(
            """
            public final class me/ahoo/wow/test/AggregateSpec {
            	public final fun givenRecords ([Lme/ahoo/wow/spi/log/EventRecord;)V
            	public static synthetic fun givenRecords${'$'}default (Lme/ahoo/wow/test/AggregateSpec;[Lme/ahoo/wow/spi/log/EventRecord;ILjava/lang/Object;)V
            	public final fun timer (Ljava/lang/String;)Lme/ahoo/wow/spi/timer/Timer;
            }
            """.trimIndent(),
        )
        SurfaceRules.testDslSpiReferences(root).assert().containsExactly(
            "${dsl.dir}/api/${dsl.name}.api: me/ahoo/wow/test/AggregateSpec: me/ahoo/wow/spi/log/EventRecord",
            "${dsl.dir}/api/${dsl.name}.api: me/ahoo/wow/test/AggregateSpec: me/ahoo/wow/spi/timer/Timer",
        )
    }

    @Test
    fun `FrameworkCodes dataset and aggregation codes should be stable without experimental KDoc`() {
        val path = "api/api/src/main/kotlin/me/ahoo/wow/api/result/FrameworkCodes.kt"
        val source = File(repositoryRoot, path).readLines()
        listOf(
            "QUERY_DATASET_UNAVAILABLE",
            "QUERY_DATASET_NOT_FOUND",
            "QUERY_TOO_MANY_GROUPS",
            "QUERY_OUT_OF_RANGE",
        ).forEach { code ->
            val declarationLine = source.indexOfFirst { "const val $code:" in it }
            declarationLine.assert().describedAs(code).isGreaterThan(0)
            val preceding = source.subList(0, declarationLine).asReversed()
                .takeWhile { it.trim().startsWith("@") || it.trim().startsWith("*") || it.trim().startsWith("/**") }
                .asReversed()
                .joinToString("\n")
            preceding.assert().describedAs("$code annotations")
                .doesNotContain("@ExperimentalWowApi")
                .doesNotContain("@WowSpi")
                .doesNotContain("@InternalWowApi")
            preceding.assert().describedAs("$code KDoc").contains("/**")
            preceding.assert().describedAs("$code KDoc").doesNotContain("experimental")
        }
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
