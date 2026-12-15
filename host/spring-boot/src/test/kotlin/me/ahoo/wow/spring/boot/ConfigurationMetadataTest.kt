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

package me.ahoo.wow.spring.boot

import me.ahoo.test.asserts.assert
import me.ahoo.wow.query.dataset.QueryDatasetProvider
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.sink.SinkProvider
import me.ahoo.wow.spi.store.StoreProvider
import me.ahoo.wow.spi.transport.TransportProvider
import me.ahoo.wow.spring.boot.config.ConfigurationKeys
import me.ahoo.wow.spring.boot.config.WowPropertiesBinder
import me.ahoo.wow.spring.boot.http.DatasetBffProperties
import me.ahoo.wow.spring.boot.http.DnsPeerDiscovery
import me.ahoo.wow.spring.boot.observability.ObservabilityProperties
import me.ahoo.wow.spring.boot.query.QueryProperties
import me.ahoo.wow.spring.boot.query.QueryStateProperties
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.core.type.filter.AnnotationTypeFilter
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Path
import java.util.ServiceLoader

/**
 * The host's Spring configuration metadata, `META-INF/spring-configuration-metadata.json`, generated
 * from its properties classes and their KDoc ([ConfigurationMetadata]): this test fails when the committed file is not
 * what the classes give, and `WOW_UPDATE_SNAPSHOTS=1` rewrites it.
 */
class ConfigurationMetadataTest {
    private val metadata = ConfigurationMetadata(
        ROOTS,
        providers = ServiceLoader.load(StoreProvider::class.java).filter { it.type in WOW_STORES }.sortedBy { it.type }
            .map { ConfigurationMetadata.ProviderOptions.of(it) } +
            ServiceLoader.load(TransportProvider::class.java).filter {
                it.type == KAFKA
            }.map { ConfigurationMetadata.ProviderOptions.of(it) } +
            ServiceLoader.load(SinkProvider::class.java).filter { it.type == CLICKHOUSE }.map { sink ->
                ConfigurationMetadata.ProviderOptions(
                    CLICKHOUSE,
                    sink.javaClass,
                    sink.options,
                    "The settings of ClickHouse: the connection the Sink and the dataset backend share, the Sink's " +
                        "and the datasets'. Experimental in 10.0 with wow-clickhouse, which is incubating: they may " +
                        "change without a deprecation cycle until the dataset and analytics modules are released stable.",
                )
            } +
            ServiceLoader.load(QueryDatasetProvider::class.java).filter {
                it.type in WOW_DATASETS
            }.sortedBy { it.type }.map { ConfigurationMetadata.ProviderOptions.of(it) } +
            ConfigurationMetadata.ProviderOptions.of(DnsPeerDiscovery()),
    )

    @Test
    fun `the committed keys under the maps should be what their value classes and the store providers give`() {
        val stores = ServiceLoader.load(StoreProvider::class.java).filter { it.type in WOW_STORES }.sortedBy { it.type }
            .map { ConfigurationMetadata.ProviderOptions.of(it) }
        val document = metadata.mapsDocument(
            ConfigurationKeys.MAPS.map { ConfigurationMetadata.MapKeys(it.name, it.entry, it.type) },
            storesMap = "wow.stores",
            stores = stores,
        )
        val (committed, expected) = metadata.committedMaps(MAPS, document)
        committed.assert().describedAs(
            "Run with ${ConfigurationMetadata.UPDATE}=1 to rewrite $MAPS."
        ).isEqualTo(expected)
        WowJson.mapper.readTree(expected)["properties"].toList().map { it["name"].asString() }.assert().contains(
            "wow.stores.<name>.type",
            "wow.stores.<name>.query.max-concurrent",
            "wow.stores.<name>.data-source",
            "wow.aggregates.[<context>.<aggregate>].routing",
            "wow.callers.<service>.commands",
        )
    }

    /**
     * The configuration key check binds the keys of the metadata as their types (#7515), so the metadata is made of
     * every properties class the host binds, at its prefix: a class left out would leave its keys refused, and one the
     * host no longer binds would leave keys accepted that nothing reads.
     */
    @Test
    fun `the properties classes the host binds should be the roots of the metadata, at their prefixes`() {
        val scanner = ClassPathScanningCandidateComponentProvider(false).apply {
            addIncludeFilter(AnnotationTypeFilter(ConfigurationProperties::class.java))
        }
        // None of the host's properties classes uses @ConfigurationProperties: all bind through Binder.get (#7639).
        scanner.findCandidateComponents(WowProperties::class.java.packageName)
            .map { it.beanClassName }
            .assert().isEmpty()
        WowPropertiesBinder.ROOTS.toSet().assert().isEqualTo(ROOTS.toSet())
    }

    @Test
    fun `the committed metadata should be what the properties classes give`() {
        val (committed, expected) = metadata.committed()
        committed.assert()
            .describedAs("Run with ${ConfigurationMetadata.UPDATE}=1 to rewrite ${ConfigurationMetadata.FILE}.")
            .isEqualTo(expected)
    }

    @Test
    fun `a size's default should be in the metadata as an operator writes it, as the reference shows it (#6854)`() {
        val metadata = JsonMapper.builder().build().readTree(
            javaClass.getResource("/META-INF/spring-configuration-metadata.json")!!.readText(),
        )
        val maxBytes = metadata["properties"].single { it["name"].asString() == "wow.shared-states.max-bytes" }
        maxBytes["defaultValue"]?.asString().assert().isEqualTo("64MB")
        maxBytes["type"].asString().assert().isEqualTo("org.springframework.util.unit.DataSize")
    }

    @Test
    fun `the keys the modules read from the environment should be in the metadata`() {
        val names = WowJson.mapper.readTree(metadata.document())["properties"].mapNotNull { it["name"]?.asString() }
        names.assert().contains(
            "wow.cosec.authorizer.enabled",
            "wow.cosec.cross-scope.roles",
            "wow.cosec.tenant-level.roles",
            "wow.cosec.mode",
            "wow.tenant.default",
            "wow.executor.max-in-flight",
            "wow.mongo.append-timeout",
            "wow.mongo.query-read-preference",
            "wow.postgres.append-timeout",
            "wow.postgres.operation-timeout",
            "wow.elasticsearch.refresh",
            "wow.kafka.bootstrap-servers",
            "wow.kafka.properties",
            "wow.kafka.topics.prefix",
            "wow.kafka.command-intake.enabled",
            "wow.kafka.topics.partition-refresh-interval",
            "wow.kafka.topics.configs",
            "wow.clickhouse.endpoint",
            "wow.clickhouse.sink.batch-size",
            "wow.clickhouse.sink.max-batch-bytes",
            "wow.clickhouse.sink.include-client-facts",
            "wow.clickhouse.query.settings",
        )
    }

    @Test
    fun `every key should have a plain description`() {
        metadata.undocumented().assert().describedAs("Write a KDoc on the property of each of these keys.").isEmpty()
        metadata.withIds().assert()
            .describedAs("Users cannot look up decision or review IDs: explain them in plain words instead.")
            .isEmpty()
    }

    private companion object {
        /** The keys under the maps of beans, read by the configuration reference (.github/scripts/docs-reference.mjs). */
        val MAPS: Path = Path.of("src/test/resources/configuration-maps.json")

        /** Wow's own store types, whose options the host's metadata lists; a third party's ship their own. */
        val WOW_STORES = setOf("postgres", "mongo", "elasticsearch")

        val WOW_DATASETS = setOf("clickhouse", "postgres")

        const val CLICKHOUSE = "clickhouse"

        const val KAFKA = "kafka"

        val ROOTS: List<Pair<Class<*>, String>> = listOf(
            WowProperties::class.java to WowProperties.PREFIX,
            QueryProperties::class.java to QueryProperties.PREFIX,
            QueryStateProperties::class.java to QueryStateProperties.PREFIX,
            ObservabilityProperties::class.java to ObservabilityProperties.PREFIX,
            DatasetBffProperties::class.java to DatasetBffProperties.PREFIX,
        )
    }
}
