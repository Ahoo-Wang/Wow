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
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The key boundaries as positive constraints, and the 9.x names no module carries (review R5.C-10). */
class PositiveRulesTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })

    @TestFactory
    fun `core modules should import only what their allow-list names`(): List<DynamicTest> =
        PositiveRules.CORE_IMPORTS.map { rule ->
            DynamicTest.dynamicTest(rule.name) {
                rule.violations(repositoryRoot).assert().describedAs("Rule violated: ${rule.name}").isEmpty()
            }
        }

    @Test
    fun `an allow-list should catch an import it does not name, aliases and wildcards included`(@TempDir root: File) {
        File(root, "core/spi/src/main/kotlin/Port.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package me.ahoo.wow.spi

                import kotlin.time.Duration
                import java.util.UUID
                import kotlinx.coroutines.flow.Flow
                import me.ahoo.wow.api.aggregate.AggregateRef
                import me.ahoo.wow.runtime.node.ServiceNode
                import reactor.core.publisher.Mono as M
                import org.springframework.context.*
                """.trimIndent(),
            )
        }
        val spi = PositiveRules.CORE_IMPORTS.single { it.modules == listOf(ArchitectureRules.SPI.dir) }
        spi.violations(root).assert().containsExactly(
            "core/spi/src/main/kotlin/Port.kt:7: me.ahoo.wow.runtime.node.ServiceNode",
            "core/spi/src/main/kotlin/Port.kt:8: reactor.core.publisher.Mono",
            "core/spi/src/main/kotlin/Port.kt:9: org.springframework.context",
        )
    }

    @Test
    fun `wow-client allow-list should forbid kernel, query and runtime imports`(@TempDir root: File) {
        File(root, "${ArchitectureRules.CLIENT.dir}/src/main/kotlin/Client.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package me.ahoo.wow.client

                import me.ahoo.wow.api.aggregate.AggregateRef
                import me.ahoo.wow.manifest.Manifest
                import me.ahoo.wow.spi.json.WowJson
                import me.ahoo.wow.kernel.AggregateEngine
                import me.ahoo.wow.query.QueryEngine
                import me.ahoo.wow.runtime.node.ServiceNode
                """.trimIndent(),
            )
        }
        val client = PositiveRules.CORE_IMPORTS.single { it.modules == listOf(ArchitectureRules.CLIENT.dir) }
        client.violations(root).assert().containsExactly(
            "edge/client/src/main/kotlin/Client.kt:6: me.ahoo.wow.kernel.AggregateEngine",
            "edge/client/src/main/kotlin/Client.kt:7: me.ahoo.wow.query.QueryEngine",
            "edge/client/src/main/kotlin/Client.kt:8: me.ahoo.wow.runtime.node.ServiceNode",
        )
    }

    @Test
    fun `no module but the 9x import should name a 9x type`() {
        PositiveRules.nineXNameViolations(repositoryRoot).assert().isEmpty()
        // The detectors are still there, and still the only sources that name 9.x packages.
        PositiveRules.NINE_X_DETECTORS.forEach { File(repositoryRoot, it).isFile.assert().describedAs(it).isTrue() }
        PositiveRules.NINE_X_NAMES.violations(repositoryRoot).map { it.substringBefore(':') }.toSet()
            .assert().isEqualTo(PositiveRules.NINE_X_DETECTORS)
    }

    @Test
    fun `the 9x name rule should catch a 9x package, and not a Wow 10 package of a similar name`(@TempDir root: File) {
        File(root, "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/Old.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                import me.ahoo.wow.modeling.state.StateAggregate
                import me.ahoo.wow.api.aggregate.AggregateRef
                import me.ahoo.wow.query.engine.QueryEngine
                val bus = "me.ahoo.wow.command.CommandBus"
                import me.ahoo.wow.api.naming.TypeNames
                import me.ahoo.wow.api.naming.NamedBoundedContext
                """.trimIndent(),
            )
        }
        PositiveRules.nineXNameViolations(root).assert().containsExactly(
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/Old.kt:1: me.ahoo.wow.modeling.state.StateAggregate",
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/Old.kt:4: me.ahoo.wow.command.CommandBus",
            "${ArchitectureRules.RUNTIME.dir}/src/main/kotlin/Old.kt:6: me.ahoo.wow.api.naming.NamedBoundedContext",
        )
    }

    @Test
    fun `every wow key a configuration Wow ships sets should be one Wow 10 declares`() {
        PositiveRules.undeclaredConfigKeys(repositoryRoot, PositiveRules.CONFIG_DIRS).assert().isEmpty()
    }

    @Test
    fun `config dirs should cover every Wow benchmark server and exclude the Axon benchmark`() {
        PositiveRules.CONFIG_DIRS.assert()
            .containsAll(
                listOf(
                    "test/benchmarks/server",
                    "test/benchmarks/search-server",
                    "test/benchmarks/subscriptions-server",
                ),
            )
            .doesNotContain("test/benchmarks/axon-server")
    }

    @Test
    fun `the declared-key rule should read the metadata, nested YAML and properties, and open maps and lists`(
        @TempDir root: File,
    ) {
        File(root, "host/spring-boot/src/main/resources/META-INF/spring-configuration-metadata.json").apply {
            parentFile.mkdirs()
            writeText(
                """
                {"properties": [
                  {"name" : "wow.query.max-wait", "type" : "java.time.Duration"},
                  {"name" : "wow.elasticsearch.index-prefix", "type" : "java.lang.String"},
                  {"name" : "wow.aggregates", "type" : "java.util.Map<java.lang.String, me.ahoo.wow.spring.boot.WowProperties${'$'}Aggregate>"},
                  {"name" : "wow.http.request-facts", "type" : "java.util.List<java.lang.String>"}
                ]}
                """.trimIndent(),
            )
        }
        File(root, "examples/shop/src/main/resources/application.yaml").apply {
            parentFile.mkdirs()
            writeText(
                """
                # wow.command.bus: a comment
                spring:
                  application:
                    name: shop
                wow:
                  command:
                    bus:
                      type: kafka
                  elasticsearch:
                    index-prefix: shop
                  query:
                    maxWait: 1s
                  aggregates:
                    "[shop.order]":
                      tenant: t0
                """.trimIndent(),
            )
        }
        File(root, "platform/x/src/main/resources/application-dev.properties").apply {
            parentFile.mkdirs()
            writeText("wow.webflux.global-error.enabled=false\nwow.http.request-facts[0]=X-App\nother.key=1\n")
        }
        PositiveRules.undeclaredConfigKeys(root, listOf("examples", "platform")).assert().containsExactly(
            "examples/shop/src/main/resources/application.yaml: wow.command",
            "examples/shop/src/main/resources/application.yaml: wow.command.bus",
            "examples/shop/src/main/resources/application.yaml: wow.command.bus.type",
            "platform/x/src/main/resources/application-dev.properties: wow.webflux.global-error.enabled",
        )
    }

    @Test
    fun `the declared-key rule should read no hidden directory, a worktree's copies among them, but always its root`(
        @TempDir root: File,
    ) {
        // Another checkout's metadata, under .claude/worktrees as in the main checkout, declares the key; the
        // repository's own does not. The rule reads the repository's alone, which its test task declares (#6984).
        val metadata = "src/main/resources/META-INF/spring-configuration-metadata.json"
        File(root, "host/spring-boot/$metadata").apply {
            parentFile.mkdirs()
            writeText("""{"properties": [{"name" : "wow.query.max-wait", "type" : "java.time.Duration"}]}""")
        }
        File(root, ".claude/worktrees/other/host/spring-boot/$metadata").apply {
            parentFile.mkdirs()
            writeText("""{"properties": [{"name" : "wow.command.bus.type", "type" : "java.lang.String"}]}""")
        }
        File(root, "examples/shop/src/main/resources/application.properties").apply {
            parentFile.mkdirs()
            writeText("wow.command.bus.type=kafka\nwow.query.max-wait=1s\n")
        }
        // An application file of a hidden directory under the examples is no configuration Wow ships.
        File(root, "examples/.cache/src/main/resources/application.properties").apply {
            parentFile.mkdirs()
            writeText("wow.unknown.key=1\n")
        }
        // The root as the test task passes it, a relative path such as ../.., whose own name starts with a dot.
        val relative = File(root, "examples/..")
        PositiveRules.undeclaredConfigKeys(relative, listOf("examples")).assert().containsExactly(
            "examples/shop/src/main/resources/application.properties: wow.command.bus.type",
        )
    }

    @Test
    fun `the declared-key rule should catch inline flow YAML, multi-document YAML, and reordered metadata fields`(
        @TempDir root: File,
    ) {
        File(root, "host/spring-boot/src/main/resources/META-INF/spring-configuration-metadata.json").apply {
            parentFile.mkdirs()
            writeText(
                """
                {"properties": [
                  {"type": "java.time.Duration", "name": "wow.query.max-wait"},
                  {"name": "wow.http.request-facts", "description": "headers", "type": "java.util.List<java.lang.String>"}
                ]}
                """.trimIndent(),
            )
        }
        File(root, "examples/shop/src/main/resources/application.yaml").apply {
            parentFile.mkdirs()
            writeText(
                """
                wow: { query: { max-wait: 1s }, http: { request-facts: [X-App] }, unknown-flow: { nested: 1 }, items: [{ dead: 1 }] }
                ---
                spring:
                  config:
                    activate:
                      on-profile: prod
                wow:
                  second-doc: true
                """.trimIndent(),
            )
        }
        PositiveRules.undeclaredConfigKeys(root, listOf("examples")).assert().containsExactly(
            "examples/shop/src/main/resources/application.yaml: wow.unknown-flow",
            "examples/shop/src/main/resources/application.yaml: wow.unknown-flow.nested",
            "examples/shop/src/main/resources/application.yaml: wow.items",
            "examples/shop/src/main/resources/application.yaml: wow.items.dead",
            "examples/shop/src/main/resources/application.yaml: wow.second-doc",
        )
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
    }
}
