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

package me.ahoo.wow.openapi

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.ClassPathContracts
import me.ahoo.wow.manifest.ContractClasses
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestAssembly
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.spi.SystemCommandGroups
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The documents of the eShop's five services (decision D159), each from the Manifest its node serves, assembled as the
 * node assembles it, against the snapshots in `src/test/resources/openapi/`: a snapshot is what `GET /wow/openapi`
 * serves, the dataset routes on the one service that serves datasets ([DATASETS]). A change to the generator or to the eShop's contract shows here as a snapshot diff;
 * `-Dwow-test.snapshot.update=true` rewrites them.
 */
class EShopOpenApiSnapshotTest {
    @ParameterizedTest
    @ValueSource(strings = ["catalog", "basket", "ordering", "inventory", "payment"])
    fun `each eShop service's document should match its snapshot and be well formed`(context: String) {
        val document = ManifestOpenApi.write(manifest(context), OpenApiOptions.of(datasets = context in DATASETS))
        OpenApiChecks.check(document)
        assertSnapshot(document, SNAPSHOTS.resolve("eshop-$context-service.json"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["catalog", "basket", "ordering", "inventory", "payment"])
    fun `a public document should name no JVM class, which the Manifest's schemas carry`(context: String) {
        val manifest = manifest(context)
        OpenApiChecks.mapper.writeValueAsString(manifest.defs).assert().contains("\"$CLASS_KEYWORD\"")
        OpenApiChecks.mapper.writeValueAsString(ManifestOpenApi.write(manifest)).assert()
            .doesNotContain("\"$CLASS_KEYWORD\"")
            .doesNotContain("me.ahoo.wow.")
            .doesNotContain("java.")
    }

    @Test
    fun `a command result as the edge writes it should match the document's schema`() {
        val document = ManifestOpenApi.write(manifest("ordering"))
        OpenApiChecks.validate(document, WowSchemas.COMMAND_RESULT, COMMAND_RESULT).assert().isEmpty()
        OpenApiChecks.validate(document, WowSchemas.COMMAND_RESULT, """{"format":1}""").assert().isNotEmpty()
    }

    @Test
    fun `a missing snapshot should fail outside update mode`() {
        assumeFalse(UPDATE)
        val missing = Files.createTempDirectory("wow-openapi").resolve("missing.json")
        assertThrows<AssertionError> { assertSnapshot(mapOf("openapi" to "3.1.0"), missing) }
            .message.assert().contains("-Dwow-test.snapshot.update=true")
    }

    companion object {
        private val SNAPSHOTS: Path = Path.of("src/test/resources/openapi")
        private val UPDATE = System.getProperty("wow-test.snapshot.update").equals("true", ignoreCase = true)

        /** A result as `wow-http` writes it (`HttpJson`), every member set. */
        private const val COMMAND_RESULT = """{"format":1,"commandId":"c","requestId":"r","correlationId":"co",
            "ref":{"type":{"context":"c","name":"a"},"tenantId":"t","id":"i"},
            "hop":{"stage":"handled","context":"c","subscription":"s"},
            "function":{"kind":"saga","context":"c","processor":"p","name":"n"},"status":"failed","version":1,
            "duplicate":false,"error":{"code":"x","message":"m","violations":[{"path":"p","code":"c","message":"m"}]},
            "results":{},"derived":[],"signalTime":1,"transformedFrom":{"command":"x","aggregateId":"y"},
            "chainEnded":true,"pending":[{"stage":"committed","context":"c"}]}"""

        /**
         * The services whose nodes serve datasets, so whose documents list the dataset routes: the ordering's, whose
         * sales dataset (`META-INF/wow/dataset/eshop-ordering.sales.json`) its ClickHouse backend serves. Every other
         * service's node serves none, and its document lists none (#8636).
         */
        private val DATASETS = setOf("ordering")

        /**
         * The peer contracts each service's class path carries: the contexts whose api module its domain depends on
         * with `wow.contract` (its build file), whose jar is the one that holds the contract.
         */
        private val PEERS = mapOf("payment" to listOf("eshop-ordering"))

        /**
         * The Manifest the eShop service of [context] serves, assembled as its node assembles it (`ManifestLoader`,
         * [ManifestAssembly]): its domain's fragment, with its peer contracts ([PEERS]). The test's class path holds
         * every eShop domain, so it holds every service's peer contracts, of which each takes its own.
         */
        fun manifest(context: String): Manifest {
            val loader = javaClass.classLoader
            val source = "${Manifest.FRAGMENT_DIRECTORY}/eshop-$context/eshop-$context-domain.json"
            val bytes = checkNotNull(loader.getResourceAsStream(source)) { "$source is not on the class path" }
                .use { it.readBytes() }
            val fragment = ManifestTree.read(
                OpenApiChecks.mapper.readValue(bytes, Map::class.java),
                ManifestTree.ReadMode.Strict
            )
            val contracts = ClassPathContracts.load(loader, ManifestTree.ReadMode.Strict) {
                OpenApiChecks.mapper.readValue(it, Map::class.java)
            }.map { it.manifest }
            // A domain that depends on another contract is a service with another peer: list it in PEERS.
            contracts.flatMap { it.contexts }.map { it.name }.assert().describedAs("The contracts on the class path")
                .containsExactlyInAnyOrderElementsOf(PEERS.values.flatten().distinct())
            val peers = PEERS[context].orEmpty()
            return ManifestAssembly.assemble(
                listOf(ManifestFragment(source, fragment)),
                ServiceInfo("eshop-$context-service"),
                contracts.filter { contract -> contract.contexts.any { it.name in peers } },
                SystemCommandGroups.SENT_BY_A_SAGA.namesByClass,
                ContractClasses.locator(loader),
            )
        }

        fun assertSnapshot(document: Map<String, Any?>, snapshot: Path) {
            val actual = OpenApiChecks.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(document) + "\n"
            if (UPDATE) {
                snapshot.parent.createDirectories()
                snapshot.writeText(actual)
                return
            }
            if (!snapshot.exists()) {
                throw AssertionError(
                    "Missing snapshot $snapshot: run with -Dwow-test.snapshot.update=true to write it."
                )
            }
            actual.assert().isEqualTo(snapshot.readText())
        }
    }
}
