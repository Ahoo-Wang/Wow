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

@file:OptIn(InternalWowApi::class, WowSpi::class)

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.config.WowConfigurationException
import me.ahoo.wow.spring.boot.ConfigurationMetadata
import me.ahoo.wow.spring.boot.config.ConfigurationKeys
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.env.MockEnvironment
import java.net.URL
import java.util.Collections
import java.util.Enumeration

/**
 * The module's own keys (design rules K1, K8): their metadata, generated from [DatasetCatalogProperties] and shipped in
 * the module, so a host accepts them with the module on the class path and refuses them without it.
 * `WOW_UPDATE_SNAPSHOTS=1` rewrites the metadata.
 */
class DatasetCatalogMetadataTest {
    private val metadata =
        ConfigurationMetadata(listOf(DatasetCatalogProperties::class.java to DatasetCatalogProperties.PREFIX))

    @Test
    fun `the committed metadata should be what the properties class gives`() {
        val (committed, expected) = metadata.committed()
        committed.assert()
            .describedAs("Run with ${ConfigurationMetadata.UPDATE}=1 to rewrite ${ConfigurationMetadata.FILE}.")
            .isEqualTo(expected)
        metadata.undocumented().assert().isEmpty()
        metadata.withIds().assert().isEmpty()
    }

    @Test
    fun `a host should accept the module's keys with the module, and refuse them as unknown without it`() {
        listOf(
            "wow.query.dataset.catalog.enabled" to "true",
            "wow.query.dataset.precedence" to "catalog-first",
        ).forEach { (key, value) ->
            val environment = MockEnvironment().withProperty(key, value)
            ConfigurationKeys.of(javaClass.classLoader).check(environment)
            val refused = assertThrows<WowConfigurationException> {
                ConfigurationKeys.of(WithoutModule(javaClass.classLoader)).check(environment)
            }
            // The host knows nothing of the catalog, so it names the key and no module.
            refused.message.assert().contains(key).doesNotContain("analytics-catalog-client")
        }
    }

    private class WithoutModule(parent: ClassLoader) : ClassLoader(parent) {
        override fun getResources(name: String): Enumeration<URL> = Collections.enumeration(
            super.getResources(name).toList()
                .filterNot { "/catalog/client/" in it.path || "analytics-catalog-client" in it.path },
        )
    }
}
