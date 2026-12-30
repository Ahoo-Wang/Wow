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
    fun `internal opt-in rule should excuse an allowed object by its name`(@TempDir root: File) {
        val server = ArchitectureRules.OPS_SERVER.dir
        val path = "$server/src/main/kotlin/me/ahoo/wow/ops/server/Wire.kt"
        root.writeSource(
            server,
            "me/ahoo/wow/ops/server/Wire.kt",
            "@file:OptIn(ExperimentalWowApi::class)\n\npackage me.ahoo.wow.ops.server\n\n" +
                "import me.ahoo.wow.api.annotation.InternalWowApi\n\n" +
                "@OptIn(InternalWowApi::class)\ninternal object Wire {\n    val feed = Unit\n}\n",
        )
        val allowed = mapOf("$path#Wire" to "reads the wire types")
        InternalOptInRules.internalOptIns(root, allowed).assert().isEmpty()
        InternalOptInRules.staleOptIns(root, allowed).assert().isEmpty()
        // A member's name is not the object's.
        val member = mapOf("$path#feed" to "not the declaration that opts in")
        InternalOptInRules.internalOptIns(root, member).assert().containsExactly(
            "$path:5: import me.ahoo.wow.api.annotation.InternalWowApi",
            "$path:7: @OptIn(InternalWowApi::class)",
        )
        InternalOptInRules.staleOptIns(root, member).assert().containsExactly("$path#feed")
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
    fun `user projects should include every platform module and catch opt-ins in platform apis and domains`(
        @TempDir root: File,
    ) {
        InternalOptInRules.USER_PROJECTS.assert().containsAll(ArchitectureRules.PLATFORM_MODULES)
        val domain = ArchitectureRules.ANALYTICS_CATALOG_DOMAIN.dir
        root.writeSource(
            domain,
            "me/ahoo/wow/analytics/catalog/domain/Bad.kt",
            "package me.ahoo.wow.analytics.catalog.domain\n\n@OptIn(InternalWowApi::class)\nfun bad() = Unit\n",
        )
        val opsApi = ArchitectureRules.OPS_API.dir
        val apiPath = "$opsApi/src/main/kotlin/me/ahoo/wow/ops/api/Sample.kt"
        root.writeSource(
            opsApi,
            "me/ahoo/wow/ops/api/Sample.kt",
            "package me.ahoo.wow.ops.api\n\nimport me.ahoo.wow.api.annotation.InternalWowApi\n\n" +
                "class Sample @InternalWowApi constructor(val id: String) {\n" +
                "    companion object {\n" +
                "        @OptIn(InternalWowApi::class)\n" +
                "        fun of(id: String) = Sample(id)\n\n" +
                "        @OptIn(InternalWowApi::class)\n" +
                "        fun sneaky() = Unit\n" +
                "    }\n" +
                "}\n",
        )
        InternalOptInRules.internalOptIns(root, mapOf("$apiPath#of" to "own factory")).assert().containsExactly(
            "$apiPath:3: import me.ahoo.wow.api.annotation.InternalWowApi",
            "$apiPath:10: @OptIn(InternalWowApi::class)",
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

        /**
         * The analytics catalog server's reading of a command body's schema goes through `wow-manifest`'s one reader of
         * an object's properties, so a spelling that reader takes is not refused by a copy of it.
         */
        val CATALOG_SCHEMA_READERS: Map<String, String> = mapOf(
            "$CATALOG_ACTIONS#inputsOf" to "lists a command body's properties through wow-manifest's SchemaProperties",
        )

        private const val CATALOG_RECOMPILER =
            "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/" +
                "DatasetUpgradeRecompiler.kt"

        /**
         * The analytics catalog server reports the failures it survives as the node's own steps and loops do, so that
         * they reach the runtime observers and the `loops` health rather than the log alone (#11565).
         */
        val CATALOG_FAILURE_REPORTING: Map<String, String> = mapOf(
            "$CATALOG_ACTIONS#manifestOf" to
                "emits NodeStepFailed(PEER_MANIFEST) through wow-spi's NodeStepFailed.of (#11565)",
            "$CATALOG_RECOMPILER#round" to
                "reports post-start recompilation failures to loops health through wow-runtime's reportRound (#11565)",
        )

        private const val CATALOG_COLUMNS =
            "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/" +
                "ClickHouseDatasetColumns.kt"
        private const val CATALOG_WATCHER =
            "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/" +
                "DatasetPublicationWatcher.kt"
        private const val CATALOG_FEED =
            "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/" +
                "DatasetPublicationsRoute.kt"
        private const val CATALOG_DESCRIPTORS =
            "platform/analytics/catalog/server/src/main/kotlin/me/ahoo/wow/analytics/catalog/server/" +
                "PublishedDatasetDescriptors.kt"

        /**
         * The analytics catalog server writes the publication feed its subscribers read, and reads it back as they do:
         * its wire types and its one codec are `wow-analytics-catalog-client`'s, internal to Wow.
         */
        val CATALOG_PUBLICATION_WIRE: Map<String, String> = mapOf(
            "$CATALOG_COLUMNS#ClickHouseDatasetColumns" to
                "writes a published column as wow-analytics-catalog-client's PublicationField",
            "$CATALOG_WATCHER#DatasetPublicationWatcher" to
                "serves a publication as a subscriber does, through wow-analytics-catalog-client's PublicationCodec",
            "$CATALOG_FEED#PublicationFeed" to
                "answers the feed with wow-analytics-catalog-client's Publication as its items",
            "$CATALOG_FEED#DatasetPublicationsRoute" to
                "lists wow-analytics-catalog-client's Publication of each dataset for the feed",
            "$CATALOG_DESCRIPTORS#PublishedDatasetDescriptors" to
                "writes a compiled dataset as wow-analytics-catalog-client's Publication and decodes it",
        )

        private const val OPS_CONFIGURATION =
            "platform/ops/ops-server/src/main/kotlin/me/ahoo/wow/ops/server/OpsConfiguration.kt"

        /**
         * The ops topology reader reads `ServiceNode.standby`, so that a node on standby is not taken for one whose
         * polling loop (`ServiceNode.launchWorker`, #10347) fails.
         */
        val OPS_TOPOLOGY_LOOP: Map<String, String> = mapOf(
            "$OPS_CONFIGURATION#opsTopologyReader" to
                "reads ServiceNode.standby for the ops topology polling loop (#10347)",
        )

        private const val VIEW_STORE_CONFIGURATION =
            "platform/view-store/view-store-server/src/main/kotlin/me/ahoo/wow/viewstore/server/" +
                "ViewStoreConfiguration.kt"

        /**
         * The view store's capabilities route reads `wow.query.budgets.http.max-page-size` from the host's bound
         * `QueryProperties` bean so the key and its default live in one place (#10493).
         */
        val VIEW_STORE_LIMITS: Map<String, String> = mapOf(
            "$VIEW_STORE_CONFIGURATION#viewStoreCapabilitiesRoute" to
                "reads wow.query.budgets.http.max-page-size from the host's bound QueryProperties bean (#10493)",
        )

        private const val OPS_PARKED_RECORDS =
            "platform/ops/ops-api/src/main/kotlin/me/ahoo/wow/ops/api/parked/ParkedRecords.kt"
        private const val VIEW_STORE_SYSTEM_VIEW =
            "platform/view-store/view-store-api/src/main/kotlin/me/ahoo/wow/viewstore/api/SystemView.kt"
        private const val VIEW_STORE_VIEW_ENTRY =
            "platform/view-store/view-store-api/src/main/kotlin/me/ahoo/wow/viewstore/api/ViewEntry.kt"

        /**
         * The platform API modules' `of` factories call their own classes' `@InternalWowApi` constructors so fields can
         * be added later without breaking callers.
         */
        val PLATFORM_API_FACTORIES: Map<String, String> = mapOf(
            "$OPS_PARKED_RECORDS#of" to "factory calls its own class's @InternalWowApi constructor",
            "$VIEW_STORE_SYSTEM_VIEW#of" to "factories call their own classes' @InternalWowApi constructors",
            "$VIEW_STORE_VIEW_ENTRY#of" to "factory calls its own class's @InternalWowApi constructor",
        )

        val ALLOWED: Map<String, String> = BENCHMARK_INSTRUMENTS + CATALOG_PROTOCOL_READERS +
            CATALOG_SCHEMA_READERS + CATALOG_FAILURE_REPORTING + CATALOG_PUBLICATION_WIRE + OPS_TOPOLOGY_LOOP +
            VIEW_STORE_LIMITS + PLATFORM_API_FACTORIES
    }
}
