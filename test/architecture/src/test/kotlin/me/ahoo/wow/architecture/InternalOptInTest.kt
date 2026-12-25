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

/**
 * The applications of the Wow modules build on their public API alone (review R2.5-7): no build or file opts in to
 * `InternalWowApi`; only the benchmark server's instrument of the node's queues and its tuning seam are on
 * [BENCHMARK_INSTRUMENTS].
 */
class InternalOptInTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })
            .canonicalFile

    @Test
    fun `no application of the Wow modules should opt in to their internal API`() {
        InternalOptInRules.internalOptIns(repositoryRoot, ALLOWED).assert().isEmpty()
        InternalOptInRules.staleOptIns(repositoryRoot, ALLOWED).assert()
            .describedAs("Remove these entries: their declarations no longer opt in.")
            .isEmpty()
    }

    @Test
    fun `the third-party store should opt in to nothing, its tests included`() {
        SurfaceRules.spiConsumerOptIns(repositoryRoot).assert().isEmpty()
    }

    @Test
    fun `third-party opt-in rule should catch an opt-in in a test`(@TempDir root: File) {
        File(root, "test/spi-consumer/src/test/kotlin").mkdirs()
        File(root, "test/spi-consumer/src/test/kotlin/AcmeTest.kt")
            .writeText("@OptIn(InternalWowApi::class)\nclass AcmeTest\n")
        File(root, "test/spi-consumer/build/generated").mkdirs()
        File(root, "test/spi-consumer/build/generated/Generated.kt").writeText("@OptIn(Any::class)\n")
        SurfaceRules.spiConsumerOptIns(root).assert()
            .containsExactly("test/spi-consumer/src/test/kotlin/AcmeTest.kt:1: @OptIn(InternalWowApi::class)")
    }

    @Test
    fun `internal opt-in rule should excuse an allowed declaration alone`(@TempDir root: File) {
        val server = ArchitectureRules.OPS_SERVER.dir
        val path = "$server/src/main/kotlin/me/ahoo/wow/ops/server/Reads.kt"
        root.writeSource(
            server,
            "me/ahoo/wow/ops/server/Reads.kt",
            "package me.ahoo.wow.ops.server\n\nimport me.ahoo.wow.api.annotation.InternalWowApi\n\n" +
                "@Bean\n@OptIn(InternalWowApi::class)\nfun reads() = Unit\n\n@OptIn(InternalWowApi::class)\nfun other() = Unit\n",
        )
        val allowed = mapOf("$path#reads" to "a host setting", "$path#gone" to "stale")
        InternalOptInRules.internalOptIns(root, allowed).assert().containsExactly(
            "$path:3: import me.ahoo.wow.api.annotation.InternalWowApi",
            "$path:9: @OptIn(InternalWowApi::class)",
        )
        InternalOptInRules.staleOptIns(root, allowed).assert().containsExactly("$path#gone")
    }

    @Test
    fun `internal opt-in rule should catch an application's opt-in in its sources or build only`(@TempDir root: File) {
        val server = ArchitectureRules.OPS_SERVER.dir
        root.writeSource(
            server,
            "me/ahoo/wow/ops/server/Bad.kt",
            "package me.ahoo.wow.ops.server\n\n@OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)\nfun bad() = Unit\n",
        )
        File(
            root,
            "$server/build.gradle.kts"
        ).writeText("kotlin { compilerOptions { optIn.add(\"InternalWowApi\") } }\n")
        File(root, "$server/src/test/kotlin/Fixture.kt").apply { parentFile.mkdirs() }
            .writeText("@OptIn(InternalWowApi::class)\nfun fixture() = Unit\n")
        // Wow's own modules opt in through the root build.
        root.writeSource(ArchitectureRules.RUNTIME.dir, "Own.kt", "@OptIn(InternalWowApi::class)\nfun own() = Unit\n")
        InternalOptInRules.internalOptIns(root).assert().containsExactly(
            "$server/build.gradle.kts:1: kotlin { compilerOptions { optIn.add(\"InternalWowApi\") } }",
            "$server/src/main/kotlin/me/ahoo/wow/ops/server/Bad.kt:3: " +
                "@OptIn(me.ahoo.wow.api.annotation.InternalWowApi::class)",
        )
    }

    @Test
    fun `user projects should include every platform domain and catch opt-ins in analytics-catalog-domain`(
        @TempDir root: File,
    ) {
        val platformDomains = ArchitectureRules.PLATFORM_MODULES.filter { it.name.endsWith("-domain") }
        InternalOptInRules.USER_PROJECTS.assert().containsAll(platformDomains)
        val domain = ArchitectureRules.ANALYTICS_CATALOG_DOMAIN.dir
        root.writeSource(
            domain,
            "me/ahoo/wow/analytics/catalog/domain/Bad.kt",
            "package me.ahoo.wow.analytics.catalog.domain\n\n@OptIn(InternalWowApi::class)\nfun bad() = Unit\n",
        )
        InternalOptInRules.internalOptIns(root).assert().containsExactly(
            "$domain/src/main/kotlin/me/ahoo/wow/analytics/catalog/domain/Bad.kt:3: @OptIn(InternalWowApi::class)",
        )
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"
        private const val BENCH_PIPELINE =
            "test/benchmarks/server/src/main/kotlin/me/ahoo/wow/benchmark/transfer/BenchPipeline.kt"
        private const val BENCH_TUNING =
            "test/benchmarks/server/src/main/kotlin/me/ahoo/wow/benchmark/transfer/BenchTuning.kt"

        /**
         * The benchmark server's instrument of the node's queues, off unless a run asks for it: the rule keeps an
         * application on the public API, and the benchmark's measured application still is; this class only reads the
         * node it measures (its append queue's counts, its hand-off logs, its subscriptions' positions) and calls
         * nothing on its write path. The one class, so a change to those types breaks it alone.
         */
        val BENCHMARK_INSTRUMENTS: Map<String, String> = mapOf(
            "$BENCH_PIPELINE#BenchPipeline" to "a never-published benchmark instrument reading the node's queues",
            "$BENCH_TUNING#BenchTuning" to
                "a never-published benchmark seam: one build run with the append queue's and snapshot writes' counts",
        )

        private const val CATALOG_WAREHOUSE =
            "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/" +
                "ClickHouseWarehouseCatalog.kt"
        private const val CATALOG_PRESENCE =
            "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/" +
                "ClickHouseCatalogPresence.kt"
        private const val CATALOG_DATASET_WAREHOUSE =
            "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/" +
                "ClickHouseDatasetWarehouse.kt"
        private const val CATALOG_INSERTER =
            "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/" +
                "CatalogInserterWatcher.kt"

        /**
         * The analytics catalog server's ClickHouse readers consume the internal `wow_catalog` and `system.*` metadata
         * protocol owned by `wow-clickhouse` so table/column/trust/SQL definitions live in one place rather than being
         * duplicated.
         */
        val CATALOG_PROTOCOL_READERS: Map<String, String> = mapOf(
            "$CATALOG_WAREHOUSE#ClickHouseWarehouseCatalog" to
                "reads wow_catalog rows and metadata through wow-clickhouse's ClickHouseCatalogProtocol",
            "$CATALOG_PRESENCE#ClickHouseCatalogPresence" to
                "checks wow_catalog presence and trustworthiness through wow-clickhouse's ClickHouseMetadata and ClickHouseCatalogProtocol",
            "$CATALOG_DATASET_WAREHOUSE#ClickHouseDatasetWarehouse" to
                "reads dataset view columns through wow-clickhouse's ClickHouseMetadata and ClickHouseCatalogProtocol",
            "$CATALOG_INSERTER#CatalogInserterWatcher" to
                "audits wow_catalog INSERT grants through wow-clickhouse's ClickHouseCatalogProtocol",
        )

        private const val CATALOG_ACTIONS =
            "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/" +
                "DatasetReferenceActions.kt"
        private const val CATALOG_DESCRIPTORS =
            "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/" +
                "PublishedDatasetDescriptors.kt"

        /**
         * The analytics catalog server's reading of a command body's schema goes through `wow-manifest`'s one reader of
         * an object's properties, so a spelling that reader takes is not refused by a copy of it.
         */
        val CATALOG_SCHEMA_READERS: Map<String, String> = mapOf(
            "$CATALOG_ACTIONS#inputsOf" to "lists a command body's properties through wow-manifest's SchemaProperties",
        )

        private const val OPS_CONFIGURATION =
            "platform/ops/ops-server/src/main/kotlin/me/ahoo/wow/ops/server/OpsConfiguration.kt"

        /**
         * The ops topology reader launches its background polling loop through `ServiceNode.launchWorker` so a fatal
         * error marks node liveness DOWN, following #10347.
         */
        val OPS_TOPOLOGY_LOOP: Map<String, String> = mapOf(
            "$OPS_CONFIGURATION#opsTopologyReader" to
                "runs the ops topology polling loop through ServiceNode.launchWorker (#10347)",
        )

        /**
         * The analytics catalog server decodes its published descriptors through `wow-query`'s one publication codec
         * so the catalog node and remote host subscribers decode identical publications identically.
         */
        val CATALOG_PUBLICATION_CODEC: Map<String, String> = mapOf(
            "$CATALOG_DESCRIPTORS#decode" to
                "decodes published dataset descriptors through wow-query's DatasetPublicationCodec",
            "$CATALOG_DESCRIPTORS#unavailableDataset" to
                "builds unavailable placeholders through wow-query's DatasetPublicationCodec",
        )

        private const val CONSOLE_RELAY_ROUTES =
            "platform/console-relay/src/main/kotlin/me/ahoo/wow/platform/console/ConsoleViewStoreRoutes.kt"

        /**
         * The console view-store relay shares `wow-http`'s pure relay header sets, RFC 9110 §7.6.1
         * `Connection`-nominated hop-by-hop predicate, and `RelayedRequests` filter alongside `wow-spring-boot`'s
         * `IdentityRelaying` policy so public/internal `Wow-*` handling, security headers, and trust rules stay in one
         * place.
         */
        val CONSOLE_RELAY_HEADERS: Map<String, String> = mapOf(
            "$CONSOLE_RELAY_ROUTES#router" to
                "shares wow-http's RelayedRequests filter and wow-spring-boot's IdentityRelaying policy",
            "$CONSOLE_RELAY_ROUTES#ViewStoreRelay" to
                "shares wow-http's RelayHeaders sets and Connection-nominated hop-by-hop predicate",
        )

        val ALLOWED: Map<String, String> = BENCHMARK_INSTRUMENTS + CATALOG_PROTOCOL_READERS +
            CATALOG_SCHEMA_READERS + OPS_TOPOLOGY_LOOP + CATALOG_PUBLICATION_CODEC + CONSOLE_RELAY_HEADERS
    }
}
