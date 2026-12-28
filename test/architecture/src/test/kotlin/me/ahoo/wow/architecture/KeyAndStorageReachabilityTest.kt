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
 * Guards the trade-offs principle (`documentation/designs/principles.md`, line 144): every declared `wow.*`
 * configuration key and every persisted storage field/column across backends and `core/spi` must be reachable from
 * deployable main code, explicitly deprecated, or documented as an evolution-reserved format field
 * ([KeyAndStorageReachabilityRules]).
 */
class KeyAndStorageReachabilityTest {
    private val repositoryRoot: File =
        File(requireNotNull(System.getProperty(REPOSITORY_ROOT)) { "System property $REPOSITORY_ROOT is not set." })
            .canonicalFile

    @Test
    fun `every declared wow configuration key should be bound and read by deployable main code or deprecated`() {
        val audit = KeyAndStorageReachabilityRules.auditWowKeys(repositoryRoot)
        // Completeness floors prove metadata and provider options are actually scanned.
        (audit.metadataKeysScanned >= 340).assert()
            .describedAs("Expected >= 340 wow.* metadata keys scanned, got ${audit.metadataKeysScanned}")
            .isTrue()
        (audit.providerOptionsScanned >= 60).assert()
            .describedAs("Expected >= 60 ProviderOption declarations scanned, got ${audit.providerOptionsScanned}")
            .isTrue()
        audit.violations.assert()
            .describedAs("Remove dead wow.* keys/options or mark released ones deprecated.")
            .isEmpty()
    }

    @Test
    fun `every persisted storage field and column should be used by deployable main code or documented`() {
        val audit = KeyAndStorageReachabilityRules.auditStorageFields(repositoryRoot)
        // Completeness floors cover all Postgres tables (incl. UNLOGGED & $RETRY_COLUMNS) and ClickHouse constant cols.
        (audit.postgresTablesScanned >= 14).assert()
            .describedAs("Expected >= 14 Postgres tables scanned, got ${audit.postgresTablesScanned}")
            .isTrue()
        (audit.postgresColumnsScanned >= 140).assert()
            .describedAs("Expected >= 140 Postgres columns scanned, got ${audit.postgresColumnsScanned}")
            .isTrue()
        (audit.clickHouseColumnsScanned >= 55).assert()
            .describedAs("Expected >= 55 ClickHouse columns scanned, got ${audit.clickHouseColumnsScanned}")
            .isTrue()
        (audit.mongoConstantsScanned >= 200).assert()
            .describedAs("Expected >= 200 Mongo constants scanned, got ${audit.mongoConstantsScanned}")
            .isTrue()
        (audit.elasticsearchConstantsScanned >= 45).assert()
            .describedAs("Expected >= 45 Elasticsearch constants scanned, got ${audit.elasticsearchConstantsScanned}")
            .isTrue()
        audit.violations.assert()
            .describedAs("Remove unused storage fields/columns or document format-evolution reservation.")
            .isEmpty()
    }

    @Test
    fun `negative control should catch same-file nested key collisions, cross-provider option collisions, and list concat`(
        @TempDir root: File,
    ) {
        val projects = listOf(
            WowProject("host", "host/spring-boot"),
            WowProject("mongo", "backends/mongo"),
            WowProject("postgres", "backends/postgres"),
        )
        seedWowKeyFixtures(root)

        KeyAndStorageReachabilityRules.wowKeyViolations(root, projects).assert().containsExactly(
            "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/FakeMongoProvider.kt: " +
                "ProviderOption DEAD_CONCAT (\"dead-concat\") is declared but never read in main code",
            "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/FakeMongoProvider.kt: " +
                "ProviderOption DEAD_OPT (\"dead-opt\") is declared but never read in main code",
            "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/FakePgProvider.kt: " +
                "ProviderOption SCHEMA (\"schema\") is declared but never read in main code",
            "wow.alpha.dead-flag: property 'me.ahoo.wow.sample.OuterProperties\$Alpha.deadFlag' " +
                "is never read by deployable main code",
            "wow.alpha.enabled: property 'me.ahoo.wow.sample.OuterProperties\$Alpha.enabled' " +
                "is never read by deployable main code",
        )
    }

    @Test
    fun `negative control should catch same-module const collisions, UNLOGGED or expanded DDL, write-only SQL, and CH consts`(
        @TempDir root: File,
    ) {
        val projects = listOf(
            WowProject("postgres", "backends/postgres"),
            WowProject("mongo", "backends/mongo"),
            WowProject("clickhouse", "backends/clickhouse"),
            WowProject("elasticsearch", "backends/elasticsearch"),
            WowProject("spi", "core/spi"),
        )
        seedStorageFieldFixtures(root)

        KeyAndStorageReachabilityRules.storageFieldViolations(
            root,
            projects,
            evolutionReserved = mapOf(
                "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/Tables.kt:used_col" to "stale",
            ),
            trackedDefects = emptyMap(),
        ).assert().containsExactly(
            "stale storage allowlist entry (field is now used or removed): " +
                "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/Tables.kt:used_col",
            "unused storage field/column: " +
                "backends/clickhouse/src/main/kotlin/me/ahoo/wow/clickhouse/sink/ClickHouseCatalog.kt:unused_ch_const",
            "unused storage field/column: " +
                "backends/elasticsearch/src/main/kotlin/me/ahoo/wow/elasticsearch/snapshot/" +
                "ElasticsearchSnapshotDocuments.kt:UNUSED_ES",
            "unused storage field/column: " +
                "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/log/MongoEventLog.kt:BOTH_DEAD",
            "unused storage field/column: " +
                "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/log/MongoEventLog.kt:SHARED_NAME",
            "unused storage field/column: " +
                "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/log/MongoOther.kt:BOTH_DEAD",
            "unused storage field/column: " +
                "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/Tables.kt:expanded_unused",
            "unused storage field/column: " +
                "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/Tables.kt:kotlin_var_masked",
            "unused storage field/column: " +
                "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/Tables.kt:unlogged_unused",
            "unused storage field/column: " +
                "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/Tables.kt:write_only_col",
            "unused storage field/column: " +
                "core/spi/src/main/kotlin/me/ahoo/wow/spi/json/query/RecordFields.kt:UNUSED_SPI",
        )
    }

    @Test
    fun `negative control should excuse no key by another type, another key, or an import of the same name`(
        @TempDir root: File,
    ) {
        SHARED_NAME_KEYS.forEach { (path, content) -> writeFile(root, path, content.trimIndent()) }

        KeyAndStorageReachabilityRules.wowKeyViolations(root, listOf(WowProject("host", "host/spring-boot")))
            .assert().containsExactly(
                "wow.aggregates.[<c>.<a>].query.snapshot.store: property " +
                    "'me.ahoo.wow.sample.QuerySnapshotProperties.store' is never read by deployable main code",
                "wow.http.manifest.enabled: property 'me.ahoo.wow.sample.HttpProperties\$Manifest.enabled' " +
                    "is never read by deployable main code",
                "wow.jobs.<name>.retry.max-attempts: no property that leads to " +
                    "me.ahoo.wow.sample.RetryProperties is read by deployable main code",
                "wow.log.store: property 'me.ahoo.wow.sample.LogProperties.store' is never read by deployable main code",
            )
    }

    @Test
    fun `negative control should not take an option for read because a getter, a nullable list, or a set lists it`(
        @TempDir root: File,
    ) {
        val provider = "backends/clickhouse/src/main/kotlin/me/ahoo/wow/clickhouse/ListingProvider.kt"
        writeFile(root, provider, LISTING_PROVIDER.trimIndent())

        KeyAndStorageReachabilityRules.wowKeyViolations(root, listOf(WowProject("clickhouse", "backends/clickhouse")))
            .assert().isEqualTo(
                listOf("BUILT", "GETTER", "NEXT_LINE", "NONNULL", "SET").map {
                    "$provider: ProviderOption DEAD_${it}_OPT (\"dead-${it.lowercase().replace('_', '-')}\") " +
                        "is declared but never read in main code"
                },
            )
    }

    @Test
    fun `negative control should tell the constants of two objects in one file apart, in it and from another`(
        @TempDir root: File,
    ) {
        SIBLING_CONSTANTS.forEach { (path, content) -> writeFile(root, path, content.trimIndent()) }

        val file = "core/spi/src/main/kotlin/me/ahoo/wow/spi/json/Fields.kt"
        KeyAndStorageReachabilityRules.storageFieldViolations(
            root,
            listOf(WowProject("spi", "core/spi")),
            evolutionReserved = emptyMap(),
            trackedDefects = emptyMap(),
        ).assert().containsExactly(
            "unused storage field/column: $file:HeldFields.LOST",
            "unused storage field/column: $file:ObjB.CROSS",
            "unused storage field/column: $file:ObjB.DUP",
        )
    }

    @Test
    fun `negative control should excuse no column by another table's SQL, a char literal, a log line, or a sentence`(
        @TempDir root: File,
    ) {
        MASKED_COLUMNS.forEach { (path, content) -> writeFile(root, path, content.trimIndent()) }

        val postgres = "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/PostgresEventLogTables.kt"
        val clickHouse = "backends/clickhouse/src/main/kotlin/me/ahoo/wow/clickhouse/sink/ClickHouseCatalog.kt"
        val sinkSchema = "backends/clickhouse/src/main/kotlin/me/ahoo/wow/clickhouse/sink/ClickHouseSinkSchema.kt"
        KeyAndStorageReachabilityRules.storageFieldViolations(
            root,
            listOf(WowProject("postgres", "backends/postgres"), WowProject("clickhouse", "backends/clickhouse")),
            evolutionReserved = emptyMap(),
            trackedDefects = emptyMap(),
        ).assert().containsExactly(
            "unused storage field/column: $clickHouse:context",
            "unused storage field/column: $sinkSchema:service",
            "unused storage field/column: $postgres:kotlin_only",
            "unused storage field/column: $postgres:logged_only",
            "unused storage field/column: $postgres:single_line_dead",
            "unused storage field/column: $postgres:status",
        )
    }

    @Test
    fun `string literals should be found after a quote in a char literal, an escaped one included`() {
        SourceLexer.extractStringLiterals(
            """val a = '"'; val b = "one"; val c = '\''; val d = "two"; val e = '\\'; val f = "it's"; val g = "three"""",
        ).assert().containsExactly("one", "two", "it's", "three")
    }

    private fun seedWowKeyFixtures(root: File) {
        val files = mapOf(
            "host/spring-boot/src/main/resources/META-INF/spring-configuration-metadata.json" to SYNTHETIC_METADATA,
            // Two nested classes in ONE file sharing `enabled`: only beta.enabled is read; alpha.enabled must fail!
            "host/spring-boot/src/main/kotlin/me/ahoo/wow/sample/OuterProperties.kt" to
                "package me.ahoo.wow.sample\n" +
                "class OuterProperties {\n" +
                "    var alpha: Alpha = Alpha()\n" +
                "    var beta: Beta = Beta()\n" +
                "    fun toConfig() = beta.enabled\n" +
                "    class Alpha { var enabled: Boolean = true; var deadFlag: Boolean = false; var oldKey: String? = null }\n" +
                "    class Beta { var enabled: Boolean = true }\n" +
                "}\n",
            "host/spring-boot/src/main/kotlin/me/ahoo/wow/sample/OuterWiring.kt" to
                "package me.ahoo.wow.sample\nclass OuterWiring(val outer: OuterProperties) { fun on() = outer.toConfig() }\n",
            // Test-only reads must never count as deployable main-code reads.
            "host/spring-boot/src/test/kotlin/me/ahoo/wow/sample/OuterPropertiesTest.kt" to
                "package me.ahoo.wow.sample\nclass OuterPropertiesTest { fun f(o: OuterProperties) = o.alpha.enabled && o.alpha.deadFlag }\n",
            "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/FakeMongoProvider.kt" to
                "package me.ahoo.wow.mongo\n" +
                "class FakeMongoProvider {\n" +
                "    override val options: List<ProviderOption<*>> = BASE + listOf(DEAD_CONCAT)\n" +
                "    fun readActive(s: Map<String, String>) = s.option(ACTIVE_OPT)\n" +
                "    companion object {\n" +
                "        val ACTIVE_OPT = ProviderOption.string(\"active-opt\", \"used\")\n" +
                "        val DEAD_OPT = ProviderOption.string(\"dead-opt\", \"unused\")\n" +
                "        val DEAD_CONCAT = ProviderOption.string(\"dead-concat\", \"unused concat\")\n" +
                "        private val BASE: List<ProviderOption<*>> = listOf(ACTIVE_OPT, DEAD_OPT)\n" +
                "    }\n" +
                "}\n",
            // Unrelated SCHEMA constant in Mongo must NOT mask unread SCHEMA ProviderOption in Postgres!
            "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/OtherSchema.kt" to
                "package me.ahoo.wow.mongo\nobject OtherSchema { const val SCHEMA = \"s\"; fun x() = SCHEMA }\n",
            "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/FakePgProvider.kt" to
                "package me.ahoo.wow.postgres\n" +
                "class FakePgProvider {\n" +
                "    override val options: List<ProviderOption<*>> = ALL\n" +
                "    companion object {\n" +
                "        val SCHEMA = ProviderOption.string(\"schema\", \"unused despite mongo SCHEMA\")\n" +
                "        val ALL: List<ProviderOption<*>> = listOf(SCHEMA)\n" +
                "    }\n" +
                "}\n",
            "backends/mongo/src/main/resources/META-INF/services/me.ahoo.wow.spi.store.StoreProvider" to
                "me.ahoo.wow.mongo.FakeMongoProvider\n",
            "backends/postgres/src/main/resources/META-INF/services/me.ahoo.wow.spi.store.StoreProvider" to
                "me.ahoo.wow.postgres.FakePgProvider\n",
        )
        files.forEach { (path, content) -> writeFile(root, path, content) }
    }

    private fun seedStorageFieldFixtures(root: File) {
        val fixtures = mapOf(
            "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres/Tables.kt" to
                "package me.ahoo.wow.postgres\nobject Tables {\n" +
                "    private val EXTRA = \"expanded_unused TEXT NOT NULL\"\n" +
                "    const val DDL = \"\"\"CREATE TABLE IF NOT EXISTS wow_sample (\n" +
                "        used_col TEXT NOT NULL,\n" +
                "        write_only_col TEXT NOT NULL,\n" +
                "        kotlin_var_masked TEXT NOT NULL,\n" +
                "        \$EXTRA\n" +
                "    )\"\"\"\n" +
                "    const val LIFE_DDL = \"\"\"CREATE UNLOGGED TABLE IF NOT EXISTS wow_life (\n" +
                "        unlogged_unused TEXT NOT NULL\n" +
                "    )\"\"\"\n" +
                "    const val INSERT = \"INSERT INTO wow_sample (used_col, write_only_col) VALUES (?, ?)\"\n" +
                "    const val SELECT = \"SELECT used_col FROM wow_sample\"\n" +
                "    fun noise(kotlin_var_masked: String) = kotlin_var_masked\n" +
                "}\n",
            // Two files in backends/mongo sharing SHARED_NAME (one dead, one used) and BOTH_DEAD (both dead).
            "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/log/MongoEventLog.kt" to
                "package me.ahoo.wow.mongo.log\nclass MongoEventLog {\n" +
                "    internal companion object {\n" +
                "        const val SHARED_NAME = \"shared\"\n" +
                "        const val BOTH_DEAD = \"dead\"\n" +
                "    }\n" +
                "}\n",
            "backends/mongo/src/main/kotlin/me/ahoo/wow/mongo/log/MongoOther.kt" to
                "package me.ahoo.wow.mongo.log\nclass MongoOther {\n" +
                "    fun useShared() = SHARED_NAME\n" +
                "    companion object {\n" +
                "        const val SHARED_NAME = \"shared\"\n" +
                "        const val BOTH_DEAD = \"dead\"\n" +
                "    }\n" +
                "}\n",
            "backends/clickhouse/src/main/kotlin/me/ahoo/wow/clickhouse/sink/ClickHouseCatalog.kt" to
                "package me.ahoo.wow.clickhouse.sink\nobject ClickHouseCatalog {\n" +
                "    const val UNUSED_CH_CONST = \"unused_ch_const\"\n" +
                "    val cols = listOf(ClickHouseColumn(\"used_ch\", \"String\"), ClickHouseColumn(UNUSED_CH_CONST, \"String\"))\n" +
                "    const val SQL = \"SELECT used_ch FROM wow_catalog\"\n" +
                "    fun noise(unused_ch_const: String) = unused_ch_const\n" +
                "}\n",
            "backends/elasticsearch/src/main/kotlin/me/ahoo/wow/elasticsearch/snapshot/ElasticsearchSnapshotDocuments.kt" to
                "package me.ahoo.wow.elasticsearch.snapshot\nobject ElasticsearchSnapshotDocuments {\n" +
                "    const val USED_ES = \"used_es\"\n    const val UNUSED_ES = \"unused_es\"\n    fun field() = USED_ES\n" +
                "}\n",
            "core/spi/src/main/kotlin/me/ahoo/wow/spi/json/query/RecordFields.kt" to
                "package me.ahoo.wow.spi.json.query\nobject RecordFields {\n" +
                "    const val USED_SPI = \"used_spi\"\n    const val UNUSED_SPI = \"unused_spi\"\n    fun field() = USED_SPI\n" +
                "}\n",
        )
        fixtures.forEach { (path, content) -> writeFile(root, path, content) }
    }

    private fun writeFile(root: File, relativePath: String, content: String) {
        File(root, relativePath).apply {
            parentFile.mkdirs()
            writeText(content)
        }
    }

    private companion object {
        const val REPOSITORY_ROOT = "wow-test.repository.root"

        val SYNTHETIC_METADATA = """
            {
              "properties": [
                { "name": "wow.alpha.enabled", "sourceType": "me.ahoo.wow.sample.OuterProperties${'$'}Alpha" },
                { "name": "wow.alpha.dead-flag", "sourceType": "me.ahoo.wow.sample.OuterProperties${'$'}Alpha" },
                {
                  "name": "wow.alpha.old-key",
                  "sourceType": "me.ahoo.wow.sample.OuterProperties${'$'}Alpha",
                  "deprecation": { "reason": "replaced" }
                },
                { "name": "wow.beta.enabled", "sourceType": "me.ahoo.wow.sample.OuterProperties${'$'}Beta" },
                { "name": "wow.mongo.active-opt", "sourceType": "me.ahoo.wow.mongo.FakeMongoProvider" },
                { "name": "wow.postgres.schema", "sourceType": "me.ahoo.wow.postgres.FakePgProvider" }
              ]
            }
        """.trimIndent()

        private const val HOST_SOURCES = "host/spring-boot/src/main/kotlin/me/ahoo/wow"

        /**
         * Keys that share a class's simple name, their last two segments, or their last one with something that is
         * read, or only imported; `wow.snapshot.store`, `wow.http.client.enabled` and `wow.subs.*` alone are read.
         */
        val SHARED_NAME_KEYS = mapOf(
            "host/spring-boot/src/main/resources/META-INF/spring-configuration-metadata.json" to """
                {
                  "properties": [
                    { "name": "wow.http.manifest.enabled", "sourceType": "me.ahoo.wow.sample.HttpProperties${'$'}Manifest" },
                    { "name": "wow.http.client.enabled", "sourceType": "me.ahoo.wow.sample.HttpProperties${'$'}Client" },
                    { "name": "wow.snapshot.store", "sourceType": "me.ahoo.wow.sample.SnapshotProperties" },
                    { "name": "wow.aggregates.[<c>.<a>].snapshot.store", "sourceType": "me.ahoo.wow.sample.AggregateSnapshotProperties" },
                    { "name": "wow.aggregates.[<c>.<a>].query.snapshot.store", "sourceType": "me.ahoo.wow.sample.QuerySnapshotProperties" },
                    { "name": "wow.log.store", "sourceType": "me.ahoo.wow.sample.LogProperties" },
                    { "name": "wow.subs.<name>.retry.max-attempts", "sourceType": "me.ahoo.wow.sample.RetryProperties" },
                    { "name": "wow.jobs.<name>.retry.max-attempts", "sourceType": "me.ahoo.wow.sample.RetryProperties" }
                  ]
                }
            """,
            "$HOST_SOURCES/sample/RootProperties.kt" to """
                package me.ahoo.wow.sample

                class RootProperties {
                    var http: HttpProperties = HttpProperties()
                    var snapshot: SnapshotProperties = SnapshotProperties()
                    var log: LogProperties = LogProperties()
                    var aggregates: MutableMap<String, AggregateProperties> = LinkedHashMap()
                    var subs: MutableMap<String, SubProperties> = LinkedHashMap()
                    var jobs: MutableMap<String, JobProperties> = LinkedHashMap()
                }

                class HttpProperties {
                    var manifest: Manifest = Manifest()
                    var client: Client = Client()

                    class Manifest { var enabled: Boolean = false }
                    class Client { var enabled: Boolean = false }
                }

                class SnapshotProperties { var store: String? = null }
                class LogProperties { var store: String? = null }
                class AggregateProperties {
                    var snapshot: AggregateSnapshotProperties = AggregateSnapshotProperties()
                    var query: QueryProperties = QueryProperties()
                }
                class QueryProperties { var snapshot: QuerySnapshotProperties = QuerySnapshotProperties() }
                class AggregateSnapshotProperties { var store: String? = null }
                class QuerySnapshotProperties { var store: String? = null }
                class SubProperties { var retry: RetryProperties = RetryProperties() }
                class JobProperties { var retry: RetryProperties = RetryProperties() }
                class RetryProperties {
                    var maxAttempts: Int = 1
                    fun attempts(): Int = maxAttempts
                }
            """,
            "$HOST_SOURCES/other/Manifest.kt" to "package me.ahoo.wow.other\n\nclass Manifest(val enabled: Boolean)\n",
            "$HOST_SOURCES/store/Foo.kt" to "package me.ahoo.wow.store\n\nclass Foo\n",
            "$HOST_SOURCES/wiring/Wiring.kt" to """
                package me.ahoo.wow.wiring

                import me.ahoo.wow.other.Manifest
                import me.ahoo.wow.sample.RootProperties
                import me.ahoo.wow.store.Foo

                class Wiring(private val properties: RootProperties, private val manifest: Manifest, private val foo: Foo) {
                    fun served() = manifest.enabled && properties.http.client.enabled

                    fun placed() = listOf(properties.snapshot.store) +
                        properties.aggregates.map { (_, aggregate) -> aggregate.snapshot.store }

                    fun unread() = listOf(properties.log, properties.jobs, foo) +
                        properties.aggregates.values.map { it.query.snapshot }

                    fun attempts() = properties.subs.mapValues { (_, sub) -> sub.retry.attempts() }
                }
            """,
        )

        /** Options listed in every way a list is written, and one that is read inside a list. */
        const val LISTING_PROVIDER = """
            package me.ahoo.wow.clickhouse

            class ListingProvider {
                override val aggregateOptions: List<ProviderOption<*>> get() = listOf(DEAD_GETTER_OPT)
                override val options: List<ProviderOption<*>>
                    get() = OTHERS + DEAD_NEXT_LINE_OPT
                val some = listOfNotNull(DEAD_NONNULL_OPT)
                val built = buildList { add(DEAD_BUILT_OPT) }
                val joined = some + setOf(DEAD_SET_OPT, ListingProvider.DEAD_GETTER_OPT)

                fun read(settings: Settings) = listOf(settings.option(READ_IN_LIST_OPT))

                companion object {
                    val DEAD_GETTER_OPT = ProviderOption.string("dead-getter", "listed by a getter")
                    val DEAD_NEXT_LINE_OPT = ProviderOption.string("dead-next-line", "listed by a getter of its own line")
                    val DEAD_NONNULL_OPT = ProviderOption.string("dead-nonnull", "listed by listOfNotNull")
                    val DEAD_BUILT_OPT = ProviderOption.string("dead-built", "listed by buildList")
                    val DEAD_SET_OPT = ProviderOption.string("dead-set", "listed by setOf")
                    val READ_IN_LIST_OPT = ProviderOption.string("read-in-list", "read as a list is made")
                }
            }
        """

        private const val SPI_SOURCES = "core/spi/src/main/kotlin/me/ahoo/wow/spi/json"

        /** Constants of one name in the objects of one file, of which one object's are used. */
        val SIBLING_CONSTANTS = mapOf(
            "$SPI_SOURCES/Fields.kt" to """
                package me.ahoo.wow.spi.json

                object ObjA {
                    const val DUP: String = "dup"
                    const val CROSS: String = "cross"
                    val used = listOf(DUP)
                }

                object ObjB {
                    const val DUP: String = "dup"
                    const val CROSS: String = "cross"
                }

                class HeldFields {
                    val path = "${'$'}KEPT.x"

                    companion object {
                        const val KEPT: String = "kept"
                        const val LOST: String = "lost"
                        const val IMPORTED: String = "imported"
                    }
                }

                object OtherFields {
                    const val LOST: String = "lost"
                    fun lost() = LOST
                }
            """,
            "$SPI_SOURCES/use/Reader.kt" to """
                package me.ahoo.wow.spi.json.use

                import me.ahoo.wow.spi.json.HeldFields.Companion.IMPORTED
                import me.ahoo.wow.spi.json.ObjA
                import me.ahoo.wow.spi.json.ObjB

                class Reader(private val other: ObjB) {
                    fun fields() = listOf(ObjA.CROSS, IMPORTED)
                }
            """,
        )

        private const val PG_SOURCES = "backends/postgres/src/main/kotlin/me/ahoo/wow/postgres"

        /** Dead columns whose names stand in another table's SQL, in code, in log lines and in sentences. */
        val MASKED_COLUMNS = mapOf(
            "$PG_SOURCES/PostgresEventLogTables.kt" to """
                package me.ahoo.wow.postgres

                object PostgresEventLogTables {
                    private const val QUOTE = '"'
                    fun quoted(kotlin_only: String) = QUOTE + kotlin_only.replace('\'', '"') + QUOTE

                    const val DDL = ${"\"\"\""}
                        CREATE TABLE IF NOT EXISTS wow_log (
                            tenant_id text NOT NULL,
                            kotlin_only text NOT NULL,
                            logged_only text NOT NULL,
                            status text NOT NULL
                        )
                    ${"\"\"\""}
                    const val FORMAT_DDL =
                        "CREATE TABLE IF NOT EXISTS wow_fmt (tenant_id text PRIMARY KEY, single_line_dead integer NOT NULL)"
                }
            """,
            "$PG_SOURCES/PostgresEventLog.kt" to """
                package me.ahoo.wow.postgres

                class PostgresEventLog {
                    fun create() = run(PostgresEventLogTables.DDL)
                    fun read() = run("SELECT tenant_id FROM wow_log")
                    fun warn() = log.warn("The logged_only of {} is not readable.", this)
                }
            """,
            "$PG_SOURCES/timer/PostgresTimerTables.kt" to """
                package me.ahoo.wow.postgres.timer

                object PostgresTimerTables {
                    const val DDL = ${"\"\"\""}
                        CREATE TABLE IF NOT EXISTS wow_timer (
                            status text NOT NULL
                        )
                    ${"\"\"\""}
                    const val DUE = "SELECT 1 FROM wow_timer WHERE status IN ('pending', 'firing')"
                }
            """,
            "backends/clickhouse/src/main/kotlin/me/ahoo/wow/clickhouse/sink/ClickHouseCatalog.kt" to """
                package me.ahoo.wow.clickhouse.sink

                object ClickHouseCatalog {
                    const val SERVICE = "service"
                    const val REASON = "a context without rows"
                    val columns = listOf(
                        ClickHouseColumn("context", "String"),
                        ClickHouseColumn("format", "UInt32"),
                        ClickHouseColumn(SERVICE, "String"),
                    )

                    fun read(row: Row): String {
                        logger.warn { "context" }
                        require(row.has("format")) { "context" }
                        return row.get(SERVICE) ?: throw IllegalStateException("context")
                    }
                }
            """,
            "backends/clickhouse/src/main/kotlin/me/ahoo/wow/clickhouse/sink/ClickHouseSinkSchema.kt" to """
                package me.ahoo.wow.clickhouse.sink

                object ClickHouseSinkSchema {
                    val columns = listOf(
                        ClickHouseColumn("id", "String"),
                        ClickHouseColumn("service", "String"),
                    )
                    const val SQL = "SELECT id FROM wow_sink"
                }
            """,
        )
    }
}
