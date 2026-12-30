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
import me.ahoo.wow.architecture.ArchitectureFixtures.writeSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Each of the [DependencyRules] catches what it forbids, in a source tree a test writes. */
class DependencyRulesTest {
    @Test
    fun `core rule should catch a Reactor import and a fully-qualified driver reference`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.KERNEL.dir,
            "me/ahoo/wow/kernel/Bad.kt",
            """
            package me.ahoo.wow.kernel

            import reactor.core.publisher.Mono

            // org.postgresql.Driver in a comment does not count
            val client = org.postgresql.Driver()
            """.trimIndent(),
        )
        DependencyRules.CORE_IS_FRAMEWORK_FREE.violations(root).assert().containsExactly(
            "${ArchitectureRules.KERNEL.dir}/src/main/kotlin/me/ahoo/wow/kernel/Bad.kt:3: reactor.core.publisher.Mono",
            "${ArchitectureRules.KERNEL.dir}/src/main/kotlin/me/ahoo/wow/kernel/Bad.kt:6: org.postgresql.Driver",
        )
    }

    @Test
    fun `http read rule should catch the log or the kernel in the query and read packages only`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.HTTP.dir,
            "me/ahoo/wow/http/read/Bad.kt",
            """
            package me.ahoo.wow.http.read

            import me.ahoo.wow.spi.log.EventLog

            val kernel: me.ahoo.wow.kernel.Kernel? = null
            """.trimIndent(),
        )
        root.writeSource(
            ArchitectureRules.HTTP.dir,
            "me/ahoo/wow/http/query/Bad.kt",
            """
            package me.ahoo.wow.http.query

            import me.ahoo.wow.spi.snapshot.SnapshotStore
            """.trimIndent(),
        )
        // The rest of wow-http may read them: the command routes run the kernel's gateway.
        root.writeSource(
            ArchitectureRules.HTTP.dir,
            "me/ahoo/wow/http/command/Fine.kt",
            """
            package me.ahoo.wow.http.command

            import me.ahoo.wow.spi.log.EventLog
            """.trimIndent(),
        )
        DependencyRules.HTTP_READS_ADAPT_ONLY.violations(root).assert().containsExactly(
            "${ArchitectureRules.HTTP.dir}/src/main/kotlin/me/ahoo/wow/http/query/Bad.kt:3: me.ahoo.wow.spi.snapshot.SnapshotStore",
            "${ArchitectureRules.HTTP.dir}/src/main/kotlin/me/ahoo/wow/http/read/Bad.kt:3: me.ahoo.wow.spi.log.EventLog",
            "${ArchitectureRules.HTTP.dir}/src/main/kotlin/me/ahoo/wow/http/read/Bad.kt:5: me.ahoo.wow.kernel.Kernel",
        )
    }

    @Test
    fun `api rule should catch a 9x type, Jackson or kotlinx but Flow anywhere in wow-api`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.API.dir,
            "me/ahoo/wow/api/subscribe/Bad.kt",
            """
            package me.ahoo.wow.api.subscribe

            import me.ahoo.wow.api.messaging.Message
            import tools.jackson.databind.JsonNode
            import me.ahoo.wow.api.naming.TypeNames
            import me.ahoo.wow.api.naming.NamedBoundedContext
            """.trimIndent(),
        )
        root.writeSource(
            ArchitectureRules.API.dir,
            "me/ahoo/wow/api/annotation/Old.kt",
            """
            package me.ahoo.wow.api.annotation

            import kotlinx.coroutines.CoroutineScope
            import me.ahoo.wow.api.messaging.function.FunctionKind
            import kotlinx.coroutines.flow.Flow
            import me.ahoo.wow.api.query.ListQuery
            """.trimIndent(),
        )
        val api = "${ArchitectureRules.API.dir}/src/main/kotlin/me/ahoo/wow/api"
        DependencyRules.API_STANDS_ALONE.violations(root).assert().containsExactly(
            "$api/annotation/Old.kt:3: kotlinx.coroutines.CoroutineScope",
            "$api/annotation/Old.kt:4: me.ahoo.wow.api.messaging.function.FunctionKind",
            "$api/subscribe/Bad.kt:3: me.ahoo.wow.api.messaging.Message",
            "$api/subscribe/Bad.kt:4: tools.jackson.databind.JsonNode",
            "$api/subscribe/Bad.kt:6: me.ahoo.wow.api.naming.NamedBoundedContext",
        )
    }

    @Test
    fun `manifest rule should catch a JSON library`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.MANIFEST.dir,
            "me/ahoo/wow/manifest/Bad.kt",
            """
            package me.ahoo.wow.manifest

            import tools.jackson.databind.JsonNode
            """.trimIndent(),
        )
        val bad = "${ArchitectureRules.MANIFEST.dir}/src/main/kotlin/me/ahoo/wow/manifest/Bad.kt"
        DependencyRules.MANIFEST_IS_PLAIN_DATA.violations(root).assert()
            .containsExactly("$bad:3: tools.jackson.databind.JsonNode")
    }

    @Test
    fun `query-api rule should catch a JSON library`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.QUERY_API.dir,
            "me/ahoo/wow/api/query/Bad.kt",
            """
            package me.ahoo.wow.api.query

            import com.fasterxml.jackson.annotation.JsonProperty
            import kotlinx.serialization.Serializable
            import tools.jackson.databind.JsonNode
            import java.time.Duration
            """.trimIndent(),
        )
        val bad = "${ArchitectureRules.QUERY_API.dir}/src/main/kotlin/me/ahoo/wow/api/query/Bad.kt"
        DependencyRules.QUERY_API_IS_PLAIN_DATA.violations(root).assert().containsExactly(
            "$bad:3: com.fasterxml.jackson.annotation.JsonProperty",
            "$bad:4: kotlinx.serialization.Serializable",
            "$bad:5: tools.jackson.databind.JsonNode",
        )
    }

    @Test
    fun `test module rule should catch Testcontainers or a driver in the TCK`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.TCK.dir,
            "me/ahoo/wow/spi/Bad.kt",
            """
            package me.ahoo.wow.spi

            import org.testcontainers.postgresql.PostgreSQLContainer

            val url = org.postgresql.Driver::class
            """.trimIndent(),
        )
        val bad = "${ArchitectureRules.TCK.dir}/src/main/kotlin/me/ahoo/wow/spi/Bad.kt"
        DependencyRules.TEST_MODULES_ARE_FRAMEWORK_FREE.violations(root).assert().containsExactly(
            "$bad:3: org.testcontainers.postgresql.PostgreSQLContainer",
            "$bad:5: org.postgresql.Driver",
        )
    }

    @Test
    fun `entry rule should catch a state admitted past the read facade`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.HTTP.dir,
            "me/ahoo/wow/http/read/Bad.kt",
            """
            package me.ahoo.wow.http.read

            import me.ahoo.wow.query.engine.ReadFacade
            import me.ahoo.wow.query.state.StateVisibility
            """.trimIndent(),
        )
        DependencyRules.ENTRIES_READ_THROUGH_FACADE.violations(root).assert().containsExactly(
            "${ArchitectureRules.HTTP.dir}/src/main/kotlin/me/ahoo/wow/http/read/Bad.kt:4: me.ahoo.wow.query.state.StateVisibility",
        )
    }

    @Test
    fun `host rule should allow only the listed query types, a new composition among the caught`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.SPRING_BOOT.dir,
            "me/ahoo/wow/spring/boot/Bad.kt",
            """
            package me.ahoo.wow.spring.boot

            import me.ahoo.wow.query.policy.ScopeQueryPolicy
            import me.ahoo.wow.query.engine.QueryEngine
            import me.ahoo.wow.query.store.QueryStores

            val gateway = me.ahoo.wow.query.state.SnapshotPolicyGateway::class
            val builder = QueryEngine.Builder::class
            val bound = me.ahoo.wow.query.SomeNewBulkheadComposition::class
            """.trimIndent(),
        )
        val bad = "${ArchitectureRules.SPRING_BOOT.dir}/src/main/kotlin/me/ahoo/wow/spring/boot/Bad.kt"
        DependencyRules.HOST_ASSEMBLES_THE_READ_SIDE.violations(root).assert().containsExactly(
            "$bad:3: me.ahoo.wow.query.policy.ScopeQueryPolicy",
            "$bad:7: me.ahoo.wow.query.state.SnapshotPolicyGateway",
            "$bad:9: me.ahoo.wow.query.SomeNewBulkheadComposition",
        )
    }

    @Test
    fun `host rule should refuse a backend's own query package, its index classes among them`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.SPRING_BOOT.dir,
            "me/ahoo/wow/spring/boot/Bad.kt",
            """
            package me.ahoo.wow.spring.boot

            import me.ahoo.wow.postgres.query.PostgresQueryIndexes
            import me.ahoo.wow.mongo.MongoPoolGauge

            val indexes = me.ahoo.wow.mongo.query.MongoQueryIndexes::class
            val report = me.ahoo.wow.query.store.QueryIndexReport::class
            """.trimIndent(),
        )
        val bad = "${ArchitectureRules.SPRING_BOOT.dir}/src/main/kotlin/me/ahoo/wow/spring/boot/Bad.kt"
        DependencyRules.HOST_MANAGES_INDEXES_THROUGH_PORTS.violations(root).assert().containsExactly(
            "$bad:3: me.ahoo.wow.postgres.query.PostgresQueryIndexes",
            "$bad:6: me.ahoo.wow.mongo.query.MongoQueryIndexes",
        )
    }

    @Test
    fun `clickhouse layer rules should enforce root before sink before query`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.CLICKHOUSE.dir,
            "me/ahoo/wow/clickhouse/BadRoot.kt",
            """
            package me.ahoo.wow.clickhouse

            import me.ahoo.wow.clickhouse.sink.ClickHouseSink
            import me.ahoo.wow.clickhouse.query.ClickHouseTable
            """.trimIndent(),
        )
        root.writeSource(
            ArchitectureRules.CLICKHOUSE.dir,
            "me/ahoo/wow/clickhouse/sink/BadSink.kt",
            """
            package me.ahoo.wow.clickhouse.sink

            import me.ahoo.wow.clickhouse.ClickHouseSql
            import me.ahoo.wow.clickhouse.query.ClickHouseTable
            """.trimIndent(),
        )
        root.writeSource(
            ArchitectureRules.CLICKHOUSE.dir,
            "me/ahoo/wow/clickhouse/query/FineQuery.kt",
            """
            package me.ahoo.wow.clickhouse.query

            import me.ahoo.wow.clickhouse.ClickHouseSql
            import me.ahoo.wow.clickhouse.sink.ClickHouseSinkSchema
            """.trimIndent(),
        )
        val ch = "${ArchitectureRules.CLICKHOUSE.dir}/src/main/kotlin/me/ahoo/wow/clickhouse"
        DependencyRules.CLICKHOUSE_ROOT_IS_LAYER_FREE.violations(root).assert().containsExactly(
            "$ch/BadRoot.kt:3: me.ahoo.wow.clickhouse.sink.ClickHouseSink",
            "$ch/BadRoot.kt:4: me.ahoo.wow.clickhouse.query.ClickHouseTable",
        )
        DependencyRules.CLICKHOUSE_SINK_IGNORES_QUERY.violations(root).assert().containsExactly(
            "$ch/sink/BadSink.kt:4: me.ahoo.wow.clickhouse.query.ClickHouseTable",
        )
    }

    @Test
    fun `backend rule should catch Spring and Reactor, but not the backend's own driver`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.MONGO.dir,
            "me/ahoo/wow/mongo/Bad.kt",
            """
            package me.ahoo.wow.mongo

            import com.mongodb.kotlin.client.coroutine.MongoClient
            import org.springframework.data.mongodb.core.MongoTemplate
            import reactor.core.publisher.Mono
            """.trimIndent(),
        )
        root.writeSource(
            ArchitectureRules.POSTGRES.dir,
            "me/ahoo/wow/postgres/Bad.kt",
            """
            package me.ahoo.wow.postgres

            import org.postgresql.PGConnection

            val flux = kotlinx.coroutines.reactor.asFlux(events)
            """.trimIndent(),
        )
        val mongo = "${ArchitectureRules.MONGO.dir}/src/main/kotlin/me/ahoo/wow/mongo/Bad.kt"
        val postgres = "${ArchitectureRules.POSTGRES.dir}/src/main/kotlin/me/ahoo/wow/postgres/Bad.kt"
        DependencyRules.BACKENDS_ARE_FRAMEWORK_FREE.violations(root).assert().containsExactlyInAnyOrder(
            "$mongo:4: org.springframework.data.mongodb.core.MongoTemplate",
            "$mongo:5: reactor.core.publisher.Mono",
            "$postgres:5: kotlinx.coroutines.reactor.asFlux",
        )
    }

    @Test
    fun `extension rule should catch Reactor in every extension but Spring Cloud's two`(@TempDir root: File) {
        val withoutReactor = listOf(
            ArchitectureRules.COSID,
            ArchitectureRules.COCACHE,
            ArchitectureRules.COCACHE_API,
            ArchitectureRules.MODELS,
        )
        val withReactor = listOf(ArchitectureRules.SPRING_CLOUD, ArchitectureRules.GATEWAY_AFFINITY)
        (withoutReactor + withReactor).forEach { module ->
            root.writeSource(
                module.dir,
                "me/ahoo/wow/extension/Reactive.kt",
                """
                package me.ahoo.wow.extension

                import reactor.core.publisher.Mono
                """.trimIndent(),
            )
        }
        DependencyRules.EXTENSIONS_WITHOUT_REACTOR.violations(root).assert().containsExactlyInAnyOrderElementsOf(
            withoutReactor.map {
                "${it.dir}/src/main/kotlin/me/ahoo/wow/extension/Reactive.kt:3: reactor.core.publisher.Mono"
            },
        )
    }

    @Test
    fun `Spring Boot rule should catch it in a module that ships no auto-configuration only`(@TempDir root: File) {
        listOf(ArchitectureRules.KERNEL, ArchitectureRules.COSID).forEach { module ->
            root.writeSource(
                module.dir,
                "me/ahoo/wow/boot/Binds.kt",
                """
                package me.ahoo.wow.boot

                import org.springframework.boot.context.properties.bind.Binder
                """.trimIndent(),
            )
        }
        DependencyRules.ONLY_HOST_USES_SPRING_BOOT.violations(root).assert().containsExactly(
            "${ArchitectureRules.KERNEL.dir}/src/main/kotlin/me/ahoo/wow/boot/Binds.kt:3: " +
                "org.springframework.boot.context.properties.bind.Binder",
        )
    }

    @Test
    fun `auto-configuration rule should allow the binder and the conditions alone`(@TempDir root: File) {
        root.writeSource(
            ArchitectureRules.COSID.dir,
            "me/ahoo/wow/cosid/Bad.kt",
            """
            package me.ahoo.wow.cosid

            import org.springframework.boot.actuate.health.HealthIndicator
            import org.springframework.boot.autoconfigure.AutoConfiguration
            import org.springframework.boot.autoconfigure.AutoConfigureAfter
            import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
            import org.springframework.boot.context.properties.bind.Binder

            val factory = org.springframework.boot.web.server.WebServerFactory::class
            """.trimIndent(),
        )
        val bad = "${ArchitectureRules.COSID.dir}/src/main/kotlin/me/ahoo/wow/cosid/Bad.kt"
        DependencyRules.AUTO_CONFIGURATIONS_BIND_AND_CONDITION.violations(root).assert().containsExactly(
            "$bad:3: org.springframework.boot.actuate.health.HealthIndicator",
            "$bad:4: org.springframework.boot.autoconfigure.AutoConfiguration",
            "$bad:5: org.springframework.boot.autoconfigure.AutoConfigureAfter",
            "$bad:9: org.springframework.boot.web.server.WebServerFactory",
        )
    }

    @Test
    fun `an auto-configuration should declare Spring Boot compileOnly or for its tests`(@TempDir root: File) {
        root.writeAutoConfigurationImports(ArchitectureRules.COSID)
        root.writeBuildScript(
            ArchitectureRules.COSID,
            """
            dependencies {
                compileOnly("org.springframework.boot:spring-boot-autoconfigure")
                testImplementation("org.springframework.boot:spring-boot-test")
                // implementation("org.springframework.boot:spring-boot")
                /* api("org.springframework.boot:spring-boot") */
            }
            """.trimIndent(),
        )
        DependencyRules.importedAutoConfigurations(root).assert().containsExactly(ArchitectureRules.COSID)
        DependencyRules.springBootDeclarations(root).assert().isEmpty()

        root.writeBuildScript(
            ArchitectureRules.COSID,
            """
            dependencies {
                implementation("org.springframework.boot:spring-boot")
                api(platform(libs.spring.boot.dependencies))
                runtimeOnly("org.springframework.boot:spring-boot-autoconfigure")
                compileOnlyApi("org.springframework.boot:spring-boot-autoconfigure")
            }
            """.trimIndent(),
        )
        val script = "${ArchitectureRules.COSID.dir}/build.gradle.kts"
        DependencyRules.springBootDeclarations(root).assert().containsExactly(
            "$script: implementation",
            "$script: api",
            "$script: runtimeOnly",
            "$script: compileOnlyApi",
        )
    }

    @Test
    fun `a module without an auto-configuration should declare Spring Boot for its tests only`(@TempDir root: File) {
        root.writeBuildScript(
            ArchitectureRules.KERNEL,
            """
            dependencies {
                compileOnly("org.springframework.boot:spring-boot-autoconfigure")
                testImplementation("org.springframework.boot:spring-boot-test")
                integrationTestImplementation(platform(libs.spring.boot.dependencies))
            }
            """.trimIndent(),
        )
        DependencyRules.springBootDeclarations(root).assert()
            .containsExactly("${ArchitectureRules.KERNEL.dir}/build.gradle.kts: compileOnly")
    }

    private fun File.writeBuildScript(module: WowProject, content: String) {
        File(this, "${module.dir}/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText(content)
        }
    }

    private fun File.writeAutoConfigurationImports(module: WowProject) {
        File(
            this,
            "${module.dir}/src/main/resources/META-INF/spring/" +
                "org.springframework.boot.autoconfigure.AutoConfiguration.imports",
        ).apply {
            parentFile.mkdirs()
            writeText("me.ahoo.wow.Example\n")
        }
    }
}
